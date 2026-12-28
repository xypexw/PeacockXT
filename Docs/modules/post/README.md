# Module: Post (`post`)

> **Scope:** Team discussion board posts (create, cursor-paginated feed listing, single post detail retrieval, creator-only editing, and creator/admin soft-deletion), soft-delete catalog semantics, lexicographical Redis ZSET indexing, cross-module `POST_COMMENT_INDEX` cascade invalidation, and transactional realtime fan-out to `/topic/team.{teamId}`.

| Layer | Class | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/PostController.java` | Exposes `/api/v1/teams/{teamId}/posts` REST endpoints and nested Java 21 request records (`CreatePostRequest`, `UpdatePostRequest`) |
| Services | `service/post/CreatePostService.java`, `ReadPostService.java`, `UpdatePostService.java`, `DeletePostService.java` | Implements `@Transactional` create/update/delete use cases, cursor-paginated feed and detail reads, and `afterCommit()` cache/event hooks |
| Access Guard | `security/guard/AccessGuard.java` | Enforces `requireTeamMember`, `requireTeamWriter`, `requirePostAccess` (`Post -> Team -> Membership`), and `requireBatchResourceAccess` |
| Pure Provider | `service/provider/PostProvider.java` | Read-only cache-aside `findById(postId)`, batch `findByIds(postIds)`, and static `toCachePost(Post)` mapper |
| Cache Stores | `infrastructure/cache/PostRedisStore.java`, `infrastructure/cache/CommentRedisStore.java` | Manages `TEAM_POST_INDEX` ZSET (cap `500`), `POST_DATA` values, Lua `ZSET_ADD_IF_EXISTS`, pipelined `RedisBatch`, and child `POST_COMMENT_INDEX` eviction |
| Cache Infrastructure | `infrastructure/cache/RedisLuaScripts.java`, `RedisCacheUtils.java`, `RedisBatch.java`, `RedisOperationGuard.java`, `TicketRedisStore.java`, `service/RedisRetryManager.java` | Atomic Lua ZSET guard, `%019d` lex IDs, `[0..1799s]` TTL jitter, circuit breaker, async invalidation retries, and `IK_LOG` idempotency |
| Cache Model | `infrastructure/cache/models/CachePost.java` | Immutable Java 21 `record` mirroring `post` rows for Redis serialization |
| Repository | `repository/implementation/PostRepository.java` | Provides `findById`, `findAllById`, and `findActivePostIdsByTeamIdBeforeCursor` |
| Entity & Constants | `models/Post.java`, `models/constant/EntityStatus.java`, `models/constant/TeamRole.java` | MySQL `post` table (`idx_post_team_id_status`) and canonical `DEFAULT`/`UPDATED`/`DELETED` + team role enums |
| DTOs & Events | `PostResponse.java`, `PostPayload.java`, `RealtimeEvent.java`, `WebsocketDestination.java`, `LocalEventDispatcher.java` | Feed/detail response serialization and RabbitMQ/STOMP event dispatching |

---

## 1. Overview & Actors

The `post` module provides a team-scoped structured discussion feed where members publish long-form topics (`title` + `description`) that anchor nested `Comment` threads and private file attachments. All access checks are resolved server-side through `AccessGuard` against active team memberships and strict post-to-team ownership boundaries.

- **Active Team Readers (`READER`):** Permitted to paginate the team post feed (`GET /posts`) and view individual post details (`GET /posts/{postId}`); strictly blocked from creating, editing, or deleting posts (`403 FORBIDDEN`).
- **Active Team Writers (`MEMBER`, `LEADER`):** Permitted to read and publish posts; permitted to edit (`PUT`) and soft-delete (`DELETE`) **only posts they personally created** (`post.createBy == userId`).
- **Team Administrators (`OWNER`, `ADMIN`):** Permitted to read, create, and **moderate (soft-delete) any post** in the team. Notably, editing a post's content (`PUT`) remains **strictly Creator-only** — even `OWNER`/`ADMIN` cannot alter another user's post body.
- **Automated / Cross-Module System Actors:** `DeleteTeamService` calls `postRedisStore.evictTeamPostIndex(teamId)` on `afterCommit()` when a parent team is soft-deleted; `PostProvider` supplies cached `CachePost` records to `AccessGuard` for downstream `Comment`, `PrivateStorageService`, and `WebSocketSecurityService` (`/topic/post.{postId}`) authorization.

### REST API Inventory

Base Path: `/api/v1/teams/{teamId}/posts`

| Method | Path | `@Idempotent` | Required Headers | Allowed Actors | Request DTO & Constraints | Success Response |
| :--- | :--- | :---: | :--- | :--- | :--- | :--- |
| `GET` | `/api/v1/teams/{teamId}/posts` | No | `X-User-Id` *(optional `X-Membership-Id` ignored)* | Any `ACTIVE` team member (`OWNER`, `ADMIN`, `LEADER`, `MEMBER`, `READER`) | Query `?cursorPostId={snowflakeId}` *(optional `Long`; descending pagination, page size `40`)* | `200 OK` -> `List<PostResponse>` (`postId` String, `title`, `description`, `status`, `createAt`, `updateAt`, `createBy` String) |
| `GET` | `/api/v1/teams/{teamId}/posts/{postId}` | No | `X-User-Id` *(optional `X-Membership-Id` ignored)* | Any `ACTIVE` team member (`OWNER`, `ADMIN`, `LEADER`, `MEMBER`, `READER`) | None *(cross-team ownership enforced against `{teamId}`)* | `200 OK` -> `PostResponse` |
| `POST` | `/api/v1/teams/{teamId}/posts` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | `ACTIVE` team writer (`OWNER`, `ADMIN`, `LEADER`, `MEMBER`) | `PostController.CreatePostRequest`: `title` (`@NotBlank`: `"Post title must not be blank"`), `description` (optional `String`) | `201 Created` *(empty body)* |
| `PUT` | `/api/v1/teams/{teamId}/posts/{postId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | `ACTIVE` team writer who is **strictly the Post Creator** (`createBy == updaterId`) | `PostController.UpdatePostRequest`: `title` (`@NotBlank`: `"Post title must not be blank"`), `description` (optional `String`) | `200 OK` *(empty body)* |
| `DELETE` | `/api/v1/teams/{teamId}/posts/{postId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | `ACTIVE` team writer who is **Post Creator** OR **Team Admin** (`OWNER`/`ADMIN`) | None | `200 OK` *(empty body)* |

---

## 2. States, Roles & Glossary

### Post Lifecycle Semantics (Soft-Delete Catalog Model)

`Post` adheres strictly to **Soft-Delete Catalog Semantics** (unlike `Message` tombstones): soft-deleted posts are removed from `TEAM_POST_INDEX` (`ZREM`), excluded by MySQL index fallback queries (`p.status <> 'DELETED'`), skipped during feed assembly, and rejected as `404 NOT_FOUND` (`"Post not found"`) on detail views, comment endpoints, file attachment uploads/downloads, and WebSocket subscriptions. Note also that editing a post transitions `status` to `EntityStatus.UPDATED` (`"UPDATED"`), distinguishing it from `Channel`/`Message`/`Comment` which use `"EDITED"`.

| Status (`EntityStatus`) | Description | Indexed in `TEAM_POST_INDEX`? | Returned by Feed / Detail `GET`? | Mutable? |
| :--- | :--- | :---: | :---: | :---: |
| `DEFAULT` | Initial status assigned on post creation (`CreatePostService`) | Yes | Yes | Yes (`PUT` / `DELETE`) |
| `UPDATED` | Assigned whenever `title` or `description` is edited (`UpdatePostService`) | Yes | Yes | Yes (`PUT` / `DELETE`) |
| `DELETED` | Terminal soft-delete state (`DeletePostService`); cascades `POST_COMMENT_INDEX` eviction | **No** (`ZREM`) | **No** (`404` on detail; excluded from feed) | **No** (`409 CONFLICT`) |

### Team Role Capability Matrix

| Team Role (`TeamRole`) | Feed & Detail (`GET`) | Create Post (`POST`) | Edit Own Post (`PUT`) | Edit Others' Post (`PUT`) | Delete Own Post (`DELETE`) | Delete Others' Post (`DELETE`) |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: |
| `OWNER` | Allow | Allow | Allow | Deny (`403`) | Allow | Allow |
| `ADMIN` | Allow | Allow | Allow | Deny (`403`) | Allow | Allow |
| `LEADER` | Allow | Allow | Allow | Deny (`403`) | Allow | Deny (`403`) |
| `MEMBER` | Allow | Allow | Allow | Deny (`403`) | Allow | Deny (`403`) |
| `READER` | Allow | Deny (`403`) | Deny (`403`) | Deny (`403`) | Deny (`403`) | Deny (`403`) |
| Non-member / `PENDING` / `DELETED` | Deny (`403`) | Deny (`403`) | Deny (`403`) | Deny (`403`) | Deny (`403`) | Deny (`403`) |

### Post Lifecycle State Machine

```mermaid
stateDiagram-v2
    [*] --> DEFAULT : POST /posts (CreatePostService)
    DEFAULT --> UPDATED : PUT /posts/:postId (Creator only)
    UPDATED --> UPDATED : PUT /posts/:postId (Subsequent creator edit)
    DEFAULT --> DELETED : DELETE /posts/:postId (Creator or Team Admin)
    UPDATED --> DELETED : DELETE /posts/:postId (Creator or Team Admin)
    DELETED --> [*] : Terminal Soft-Delete (ZREM TEAM_POST_INDEX + DEL POST_COMMENT_INDEX)
```

### Redis Keyspace & Domain Glossary

| Artifact / Concept | Exact Identifier / Pattern | Details & Configuration |
| :--- | :--- | :--- |
| `RedisKey.TEAM_POST_INDEX` | `peacockxt:team:%s:post_index` | `ZSET` storing 19-digit zero-padded Snowflake IDs (`%019d`, `score = 0.0`). Base TTL `3 days` + `[0..1799s]` jitter. Capped at `MAX_INDEX_SIZE = 500` (`ReadPostService.CACHE_LIMIT = 500`, `LIMIT = 40`). |
| `RedisKey.POST_DATA` | `peacockxt:post:%s` | `VALUE` storing JSON-serialized `CachePost`. Base TTL `7 days` + `[0..1799s]` jitter. Batch-written via `RedisBatch.multiSetWithTtl` (chunks of `250`). |
| `RedisKey.POST_COMMENT_INDEX` *(cascade)* | `peacockxt:post:%s:comment_index` | `ZSET` owned by `CommentRedisStore`; evicted via `commentRedisStore.evictPostCommentIndex(postId)` when a post is soft-deleted. |
| `RedisKey.IK_LOG` | `peacockxt:ik:%s:%s:%s:%s` | `VALUE` managed by `TicketRedisStore` (`24 hours` TTL, fail-closed) guarding `POST`, `PUT`, and `DELETE`. |
| `PostRedisStore` | `infrastructure/cache/PostRedisStore.java` | Methods: `cachePostAndIndex` (SET + Lua `ZSET_ADD_IF_EXISTS`, trim `-501`), `cachePosts`, `findPost`, `findPosts` (`MGET`), `findPostIdsBefore`, `evictPost`, `removePostFromIndex`, `evictTeamPostIndex`, `cacheTeamPostIndex`. |
| `CachePost` | `infrastructure/cache/models/CachePost.java` | Java 21 `record(Long postId, String title, String description, String status, LocalDateTime createAt, LocalDateTime updateAt, Long createBy, Long updateBy, Long teamId)`. |
| MySQL Table & Index | `post` / `idx_post_team_id_status` | Composite index `(team_id, post_id, status)` serves `PostRepository.findActivePostIdsByTeamIdBeforeCursor`. |
| Realtime Routing | `WebsocketDestination.TEAM` (`/topic/team.{teamId}`) | Dispatched via `LocalEventDispatcher` to RabbitMQ `the.direct.exchange` on `afterCommit()`. Events: `CREATE_POST`, `UPDATE_POST`, `DELETE_POST` carrying `PostPayload` (`postId`, `createBy`, `updateBy`, `teamId` serialized via `ToStringSerializer`, `@JsonInclude(NON_NULL)`). |

---

## 3. Main Flows (Happy Paths)

### 3.1 Create Post (`POST /api/v1/teams/{teamId}/posts`)

```mermaid
sequenceDiagram
    participant Client
    participant Idemp as IdempotencyInterceptor
    participant Ctrl as PostController
    participant Svc as CreatePostService
    participant Guard as AccessGuard
    participant DB as PostRepository
    participant Disp as LocalEventDispatcher
    participant Redis as PostRedisStore

    Client->>Idemp: POST /api/v1/teams/{teamId}/posts (X-Idempotency-Key, X-User-Id)
    Idemp->>Idemp: TicketRedisStore.acquireIdempotencyLock(IK_LOG, "STARTED")
    Idemp->>Ctrl: Forward @Valid CreatePostRequest
    Ctrl->>Svc: createPost(userId, teamId, title, description)
    Svc->>Guard: requireTeamWriter(userId, teamId)
    Guard-->>Svc: Verified ACTIVE non-READER CacheMembership
    Svc->>DB: save(Post{snowflakeId, title, description, status="DEFAULT", teamRef})
    Svc->>Disp: dispatchToRabbitMQ(CREATE_POST -> /topic/team.{teamId})
    Note over DB,Redis: MySQL Transaction Commits
    Disp-->>Disp: afterCommit -> publish CREATE_POST to RabbitMQ
    Svc-->>Redis: afterCommit -> cachePostAndIndex (SET POST_DATA + Lua ZSET_ADD_IF_EXISTS trim -501)
    Ctrl-->>Idemp: 201 Created
    Idemp->>Idemp: saveIdempotencyStatus(IK_LOG, "201")
    Idemp-->>Client: 201 Created
```

1. `IdempotencyInterceptor` acquires `IK_LOG = "STARTED"` and Bean Validation validates `@NotBlank` `title`.
2. `CreatePostService.createPost` invokes `accessGuard.requireTeamWriter(userId, teamId)` to confirm the team is active and the caller is an `ACTIVE` non-`READER` member.
3. A 64-bit Snowflake `postId` is generated, `status = "DEFAULT"`, `createAt = updateAt = now`, `createBy = updateBy = userId`, and the entity is saved with a lazy `Team` proxy reference.
4. `LocalEventDispatcher` stages `CREATE_POST` (`PostPayload` with all fields populated) routed to `/topic/team.{teamId}`.
5. On `afterCommit()`, `CREATE_POST` publishes to RabbitMQ and `postRedisStore.cachePostAndIndex` writes `POST_DATA` (7d + jitter) and executes `RedisLuaScripts.ZSET_ADD_IF_EXISTS` on `TEAM_POST_INDEX` (3d + jitter, max `500`, no-op when cold).

### 3.2 Cursor-Paginated Feed & Single Detail Read (`GET /posts` & `GET /posts/{postId}`)

```mermaid
flowchart TD
    Entry{"Endpoint?"}
    Entry -- "GET /posts/{postId} (Detail)" --> DetailGuard["AccessGuard.requirePostAccess(userId, postId, teamId, false)"]
    DetailGuard --> DetailCache["PostProvider.findById -> POST_DATA or MySQL + Verify teamId & status != DELETED"]
    DetailCache --> DetailResp["Map verified CachePost -> 200 OK PostResponse"]

    Entry -- "GET /posts?cursorPostId=... (Feed)" --> FeedGuard["AccessGuard.requireTeamMember(userId, teamId)"]
    FeedGuard --> ZSet["PostRedisStore.findPostIdsBefore(teamId, cursorPostId, 40)"]
    ZSet --> Hit{"Cached IDs non-empty?"}
    Hit -- "Yes" --> Hydrate["MGET POST_DATA via findPosts(postIdsToFetch)"]
    Hit -- "No" --> First{"cursorPostId == null?"}
    First -- "Yes (First page)" --> DbWarm["MySQL: findActivePostIdsByTeamIdBeforeCursor(teamId, Long.MAX_VALUE, 500)"]
    DbWarm --> WarmEmpty{"Empty?"}
    WarmEmpty -- "Yes" --> RetEmpty["Return 200 OK empty list"]
    WarmEmpty -- "No" --> WarmIdx["cacheTeamPostIndex(teamId, dbIds) + slice top 40"]
    WarmIdx --> Hydrate
    First -- "No (Deep scroll)" --> DbDeep["MySQL: findActivePostIdsByTeamIdBeforeCursor(teamId, cursorPostId, 40)"]
    DbDeep --> DeepEmpty{"Empty?"}
    DeepEmpty -- "Yes" --> RetEmpty
    DeepEmpty -- "No" --> Hydrate
    Hydrate --> Pool["Build Map pool + compute missingIds"]
    Pool --> HasMiss{"missingIds non-empty?"}
    HasMiss -- "Yes" --> DbEntities["MySQL: postRepository.findAllById(missingIds)"]
    DbEntities --> CacheBatch["cachePosts -> RedisBatch.multiSetWithTtl (chunks of 250)"]
    CacheBatch --> Filter["Preserve order + skip null or status == DELETED"]
    HasMiss -- "No" --> Filter
    Filter --> FeedResp["Return 200 OK List of PostResponse"]
```

1. **Detail Read (`getPostDetail`):** Delegates directly to `accessGuard.requirePostAccess(userId, postId, teamId, false)` (Guard-that-Returns), which fetches `CachePost` via `PostProvider`, verifies `status != "DELETED"`, checks cross-team ownership (`post.teamId == teamId`), verifies `ACTIVE` team membership, and maps the verified `CachePost` to `PostResponse` with zero duplicate queries.
2. **Feed Read (`getPosts`):** Enforces `accessGuard.requireTeamMember(userId, teamId)` and queries `TEAM_POST_INDEX` (`ZREVRANGE 0 39` or `ZREVRANGEBYLEX` `< cursorPostId`, limit `40`).
3. On cold first-page miss (`cursorPostId == null`), MySQL loads up to `CACHE_LIMIT = 500` active post IDs (`p.status <> 'DELETED'`) via `idx_post_team_id_status`, warms `TEAM_POST_INDEX`, and returns the top `40`. Deep-scroll misses (`cursorPostId != null`) fetch `40` IDs from MySQL without writing to the ZSET.
4. `POST_DATA` values are hydrated via Redis `MGET`, misses are fetched via `postRepository.findAllById(missingIds)` and cached in pipelined chunks (`RedisBatch.multiSetWithTtl`), and any `DELETED` entries are skipped while preserving descending Snowflake order.

### 3.3 Update Post (`PUT /api/v1/teams/{teamId}/posts/{postId}`)

```mermaid
sequenceDiagram
    participant Client
    participant Ctrl as PostController
    participant Svc as UpdatePostService
    participant Guard as AccessGuard
    participant DB as PostRepository
    participant Disp as LocalEventDispatcher
    participant Redis as PostRedisStore

    Client->>Ctrl: PUT /api/v1/teams/{teamId}/posts/{postId} (@Idempotent, @Valid)
    Ctrl->>Svc: updatePost(postId, updaterId, title, description, teamId)
    Svc->>Guard: requireTeamWriter(updaterId, teamId)
    Guard-->>Svc: Verified ACTIVE non-READER Membership
    Svc->>DB: findById(postId)
    Svc->>Svc: Verify teamId match, status != DELETED, updaterId == createBy (Creator ONLY)
    Svc->>DB: save(Post{title, description, status="UPDATED", updateBy, updateAt})
    Svc->>Disp: dispatchToRabbitMQ(UPDATE_POST -> /topic/team.{teamId})
    Note over DB,Redis: MySQL Transaction Commits
    Disp-->>Disp: afterCommit -> publish UPDATE_POST to RabbitMQ
    Svc-->>Redis: afterCommit -> evictPost(postId) (safeInvalidate DEL POST_DATA)
    Ctrl-->>Client: 200 OK
```

1. `UpdatePostService.updatePost` verifies `accessGuard.requireTeamWriter(updaterId, teamId)`.
2. It fetches the post via `postRepository.findById(postId)` and verifies team ownership (`teamId.equals(post.getTeamId())`), non-deleted status, and strict creator identity (`updaterId.equals(post.getCreateBy())`).
3. It sets `status = EntityStatus.UPDATED.getValue()` (`"UPDATED"`), updates `title`, `description`, `updateBy`, and `updateAt`, and persists to MySQL.
4. `LocalEventDispatcher` stages `UPDATE_POST` (`PostPayload` carrying `postId`, `teamId`, `updateBy`, `updateAt`, `createAt`, `title`, `description`; `status` and `createBy` omitted via `@JsonInclude(NON_NULL)`).
5. On `afterCommit()`, `postRedisStore.evictPost(postId)` deletes `POST_DATA` via `safeInvalidate`.

### 3.4 Soft-Delete Post & Comment Index Cascade (`DELETE /api/v1/teams/{teamId}/posts/{postId}`)

```mermaid
sequenceDiagram
    participant Client
    participant Ctrl as PostController
    participant Svc as DeletePostService
    participant Guard as AccessGuard
    participant DB as PostRepository
    participant Disp as LocalEventDispatcher
    participant PostRedis as PostRedisStore
    participant CmtRedis as CommentRedisStore

    Client->>Ctrl: DELETE /api/v1/teams/{teamId}/posts/{postId} (@Idempotent)
    Ctrl->>Svc: deletePost(postId, updaterId, teamId)
    Svc->>Guard: requireTeamWriter(updaterId, teamId)
    Guard-->>Svc: CacheMembership (ACTIVE, non-READER)
    Svc->>DB: findById(postId)
    Svc->>Svc: Verify teamId match, status != DELETED, Creator OR Team Admin
    Svc->>DB: save(Post{status="DELETED", updateBy, updateAt})
    Svc->>Disp: dispatchToRabbitMQ(DELETE_POST -> /topic/team.{teamId})
    Note over DB,CmtRedis: MySQL Transaction Commits
    Disp-->>Disp: afterCommit -> publish DELETE_POST to RabbitMQ
    Svc-->>PostRedis: afterCommit -> evictPost(postId) (DEL POST_DATA)
    Svc-->>PostRedis: afterCommit -> removePostFromIndex(teamId, postId) (ZREM TEAM_POST_INDEX)
    Svc-->>CmtRedis: afterCommit -> evictPostCommentIndex(postId) (DEL POST_COMMENT_INDEX)
    Ctrl-->>Client: 200 OK
```

1. `DeletePostService.deletePost` enforces `accessGuard.requireTeamWriter(updaterId, teamId)`.
2. It fetches the post via `postRepository.findById(postId)` and verifies team ownership, non-deleted state, and Creator-or-Team-Admin authorization (`updaterId == createBy || TeamRole.isTeamAdmin(membership.role())`).
3. It sets `status = "DELETED"`, updates `updateBy` and `updateAt`, persists to MySQL, and stages `DELETE_POST` (`PostPayload(postId, teamId)`) to `/topic/team.{teamId}`.
4. On `afterCommit()`, three `safeInvalidate` calls run: `postRedisStore.evictPost(postId)`, `postRedisStore.removePostFromIndex(teamId, postId)`, and cross-module `commentRedisStore.evictPostCommentIndex(postId)`. Individual `COMMENT_DATA` keys expire via 7-day TTL while `AccessGuard.requirePostAccess` blocks all comment reads/writes immediately (`404`).

---

## 4. Business Rules

### Authorization & Lifecycle Decision Flow

```mermaid
flowchart TD
    Req["Incoming Post Request"] --> Op{"Operation?"}
    Op -- "GET Feed" --> GFeed["AccessGuard.requireTeamMember(userId, teamId)"]
    GFeed -- "Pass" --> DoFeed["Paginate TEAM_POST_INDEX / MySQL + MGET Hydrate"]

    Op -- "GET Detail" --> GDetail["AccessGuard.requirePostAccess(userId, postId, teamId, false)"]
    GDetail -- "Pass" --> DoDetail["Return verified CachePost as PostResponse"]

    Op -- "POST Create" --> GWrite["AccessGuard.requireTeamWriter(userId, teamId)"]
    GWrite -- "Pass" --> DoCreate["Persist DEFAULT Post + afterCommit Cache & Lua Index"]

    Op -- "PUT Update" --> GWUpd["AccessGuard.requireTeamWriter(updaterId, teamId)"]
    GWUpd -- "Pass" --> LoadUpd["postRepository.findById(postId)"]
    LoadUpd --> OwnUpd{"Exists AND teamId matches?"}
    OwnUpd -- "No" --> Err404["404 NOT_FOUND: Post not found in this team"]
    OwnUpd -- "Yes" --> DelUpd{"status == DELETED?"}
    DelUpd -- "Yes" --> Err409U["409 CONFLICT: Cannot update a deleted post"]
    DelUpd -- "No" --> CreatorOnly{"updaterId == createBy?"}
    CreatorOnly -- "No" --> Err403U["403 FORBIDDEN: Only the post creator can edit this post"]
    CreatorOnly -- "Yes" --> DoUpd["Persist UPDATED + evictPost"]

    Op -- "DELETE Soft-Delete" --> GWDel["AccessGuard.requireTeamWriter(updaterId, teamId)"]
    GWDel -- "Pass" --> LoadDel["postRepository.findById(postId)"]
    LoadDel --> OwnDel{"Exists AND teamId matches?"}
    OwnDel -- "No" --> Err404
    OwnDel -- "Yes" --> DelChk{"status == DELETED?"}
    DelChk -- "Yes" --> Err409D["409 CONFLICT: Post is already deleted"]
    DelChk -- "No" --> CreatorOrAdmin{"updaterId == createBy OR OWNER/ADMIN?"}
    CreatorOrAdmin -- "No" --> Err403D["403 FORBIDDEN: Creator or team admin required"]
    CreatorOrAdmin -- "Yes" --> DoDel["Persist DELETED + evictPost + ZREM + evictPostCommentIndex"]
```

### Rule Catalog

| Rule ID | Category | Specification |
| :--- | :--- | :--- |
| `BR-POST-01` | Validation | `PostController.CreatePostRequest` and `UpdatePostRequest` enforce `@NotBlank(message = "Post title must not be blank")` on `title`; `description` is optional (`TEXT`). |
| `BR-POST-02` | Idempotency | `POST`, `PUT`, and `DELETE` are protected by `@Idempotent` via `IdempotencyInterceptor` + `TicketRedisStore` (`IK_LOG`, 24h TTL). Failed executions delete `IK_LOG` for safe retry; successful replays return the cached HTTP status (`201`/`200`). |
| `BR-POST-03` | Read Authorization | `GET /posts` requires `AccessGuard.requireTeamMember(userId, teamId)`. `GET /posts/{postId}` requires `AccessGuard.requirePostAccess(userId, postId, teamId, false)`, verifying active post, matching `teamId`, active parent team, and `ACTIVE` membership (all roles including `READER`). |
| `BR-POST-04` | Write Authorization | `POST`, `PUT`, and `DELETE` require `AccessGuard.requireTeamWriter(userId, teamId)`, rejecting `READER`, `PENDING`, `DELETED`, and non-member callers with `403 FORBIDDEN`. |
| `BR-POST-05` | Cross-Team IDOR Prevention | `GET /posts/{postId}` (`AccessGuard.requirePostAccess`) rejects mismatched `teamId` with `404` (`"Post does not belong to this team"`). `PUT` and `DELETE` verify `teamId.equals(post.getTeamId())` and reject mismatches with `404` (`"Post not found in this team"`). |
| `BR-POST-06` | Soft-Delete Immutability | Editing or re-deleting a `DELETED` post returns `409 CONFLICT` (`"Cannot update a deleted post"` on `PUT`; `"Post is already deleted"` on `DELETE`). Detail reads on a `DELETED` post return `404 NOT_FOUND` (`"Post not found"`). |
| `BR-POST-07` | Creator-Only Edit vs. Admin Delete | Editing (`PUT`) is strictly restricted to the post creator (`updaterId.equals(post.getCreateBy())` — Team Admins cannot edit others' posts). Soft-deletion (`DELETE`) allows either the post creator OR a Team Admin (`OWNER`/`ADMIN`). |
| `BR-POST-08` | Status Transition Values | Creation sets `status = "DEFAULT"`; edits set `status = "UPDATED"` (`EntityStatus.UPDATED`); soft-deletion sets `status = "DELETED"`. |
| `BR-POST-09` | Cold-Cache Guard & Window | `PostRedisStore.cachePostAndIndex` writes `POST_DATA` (7d + jitter) and executes `RedisLuaScripts.ZSET_ADD_IF_EXISTS` on `TEAM_POST_INDEX` (3d + jitter, max `500`, trim `-501`). Page size is `40` via `?cursorPostId=...`. |
| `BR-POST-10` | Update Cache-Aside Eviction | `UpdatePostService` evicts `POST_DATA` via `safeInvalidate` on `afterCommit()`, preventing concurrent stale cache overwrites. |
| `BR-POST-11` | Delete Cascade Cleanup | `DeletePostService` runs three `safeInvalidate` operations on `afterCommit()`: `evictPost(postId)`, `removePostFromIndex(teamId, postId)`, and cross-module `commentRedisStore.evictPostCommentIndex(postId)`. Individual `COMMENT_DATA` entries expire naturally via 7-day TTL while `AccessGuard.requirePostAccess` blocks access immediately. |
| `BR-POST-12` | Team Delete Cascade | When a team is soft-deleted, `DeleteTeamService` calls `postRedisStore.evictTeamPostIndex(teamId)` on `afterCommit()`. |
| `BR-POST-13` | Transactional Dispatch & Resilience | RabbitMQ `LocalEventDispatcher` publications and Redis mutations execute strictly on `afterCommit()`. `RedisOperationGuard` opens for 15s after 5 consecutive failures; reads fall back to MySQL, writes skip retry, and invalidations enqueue in `RedisRetryManager`. |

---

## 5. Edge Cases & Error Handling

| Scenario | Trigger / Condition | Rule Ref | HTTP Status | Error Code | Exact Message & System Behavior |
| :--- | :--- | :--- | :---: | :--- | :--- |
| Blank or null post title | `title` null, empty, or whitespace on `POST`/`PUT` | `BR-POST-01` | `400` | `VALIDATION_ERROR` | `"Post title must not be blank"`. |
| Missing `X-Idempotency-Key` / `X-User-Id` on write | Absent/blank header on `POST`/`PUT`/`DELETE` | `BR-POST-02` | `400` | *(plain text)* | `"Missing X-Idempotency-Key header"` or `"Missing X-UserId header"` from `IdempotencyInterceptor`. |
| Missing `X-User-Id` on `GET` | Required header omitted on `GET /posts` or `GET /posts/{postId}` | `BR-POST-03` | `400` | `VALIDATION_ERROR` | Spring `MissingRequestHeaderException` handled by `GlobalExceptionHandler`. |
| Invalid `X-User-Id` (`<= 0`) | Header `<= 0` passed to `AccessGuard` | `BR-POST-03` | `401` | `UNAUTHORIZED` | `"User authentication is required"`. |
| Invalid `teamId` or `postId` (`<= 0`) | Path variable `<= 0` | `BR-POST-03` | `400` | `VALIDATION_ERROR` | `"Valid team ID is required"` or `"Valid post ID is required"`. |
| Concurrent duplicate mutation | Same `IK_LOG` while `"STARTED"` | `BR-POST-02` | `409` | *(plain text)* | `"Request is already in progress"`. |
| Replayed completed mutation | Same `IK_LOG` within 24h after commit | `BR-POST-02` | `201` / `200` | *(none)* | Replays stored HTTP status without duplicate persistence or WebSocket broadcast. |
| Missing or deleted team | Parent team absent or `DELETED` | `BR-POST-03` | `404` | `NOT_FOUND` | `"Team not found"`. |
| Non-member / `PENDING` / `DELETED` membership | Caller not `ACTIVE` in `teamId` | `BR-POST-03` | `403` | `FORBIDDEN` | `"You are not a member of this team"`, `"Your membership is pending approval"`, or `"You are not an active member of this team"`. |
| `READER` attempts create/update/delete | `READER` invokes `POST`, `PUT`, or `DELETE` | `BR-POST-04` | `403` | `FORBIDDEN` | `"Readers do not have write permission"`. |
| Cross-team IDOR on `GET /posts/{postId}` | Post exists in another team | `BR-POST-05` | `404` | `NOT_FOUND` | `"Post does not belong to this team"` from `AccessGuard.requirePostAccess`. |
| Cross-team IDOR or missing post on `PUT`/`DELETE` | `post == null` or `!teamId.equals(post.getTeamId())` | `BR-POST-05` | `404` | `NOT_FOUND` | `"Post not found in this team"`. |
| Detail `GET` on deleted or missing post | `post` absent or `status == "DELETED"` | `BR-POST-06` | `404` | `NOT_FOUND` | `"Post not found"` from `AccessGuard.requirePostAccess`. |
| Edit deleted post | `PUT` targeting `status == "DELETED"` | `BR-POST-06` | `409` | `CONFLICT` | `"Cannot update a deleted post"`. |
| Double delete post | `DELETE` targeting `status == "DELETED"` | `BR-POST-06` | `409` | `CONFLICT` | `"Post is already deleted"`. |
| Non-creator (including `OWNER`/`ADMIN`) edits post | `updaterId != post.createBy` on `PUT` | `BR-POST-07` | `403` | `FORBIDDEN` | `"Only the post creator can edit this post"`. |
| Non-creator `MEMBER`/`LEADER` deletes post | `updaterId != post.createBy` and not `OWNER`/`ADMIN` on `DELETE` | `BR-POST-07` | `403` | `FORBIDDEN` | `"Only the post creator or team admin can delete this post"`. |
| Empty team feed or end of cursor | No active posts or none `< cursorPostId` | `BR-POST-09` | `200` | *(none)* | Returns `[]` cleanly without polluting `TEAM_POST_INDEX`. |
| Cold `TEAM_POST_INDEX` during `POST` | Post created before any feed read warmed Redis | `BR-POST-09` | `201` | *(none)* | `POST_DATA` cached; Lua `ZSET_ADD_IF_EXISTS` returns `0` (no-op); next first-page read warms up to `500` active IDs from MySQL. |
| Redis outage / circuit open | `RedisOperationGuard` opens for 15s after 5 failures | `BR-POST-13` | `200` / `201` | *(none)* | Reads fall back to MySQL; `safeWrite` skips caching; `safeInvalidate` evictions retry via `RedisRetryManager`. `@Idempotent` writes fail closed (`500`) if `TicketRedisStore` fails. |
