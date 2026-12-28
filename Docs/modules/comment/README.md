# Module: Comment (`comment`)

> **Scope:** Post-anchored threaded comments (text and webhook-committed file attachments), strict reply-target validation (forbidding replies to deleted or cross-post comments), cursor-paginated reads with single-batch reply hydration, creator-only editing, creator/admin soft-deletion with catalog index removal plus reply-quote placeholder masking (`"COMMENT HAS BEEN DELETED"`), and transactional realtime fan-out to `/topic/post.{postId}`.

| Layer | Class | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/CommentController.java` | Exposes `/api/v1/posts/{postId}/comments` REST endpoints with `@Idempotent` mutation guards and optional `X-Team-Id` cross-check on reads |
| Services | `service/comment/CreateCommentService.java`, `ReadCommentService.java`, `UpdateCommentService.java`, `DeleteCommentService.java` | Implements `@Transactional` create/update/soft-delete use cases, reply-target validation, cursor pagination, and single-batch reply hydration |
| Automated Actor | `service/storage/MinioWebhookService.java`, `service/storage/PrivateStorageService.java` | Issues upload tickets (`COMMENT_FILE`) and invokes `CreateCommentService.createComment` upon MinIO `s3:ObjectCreated:*` webhook delivery |
| Access Guard | `security/guard/AccessGuard.java` | Enforces `Post -> Team -> ACTIVE Membership` hierarchy via `requirePostAccess(userId, postId, expectedTeamId, requireWrite)` |
| Pure Provider | `service/provider/CommentProvider.java` | Read-only cached `findById(commentId)` and static `toCacheComment(Comment)` mapper used for reply-target verification |
| Cache Store | `infrastructure/cache/CommentRedisStore.java` | Manages `POST_COMMENT_INDEX` ZSET (cap `500`), `COMMENT_DATA` values, Lua `ZSET_ADD_IF_EXISTS`, pipelined `RedisBatch`, and index/item eviction |
| Cache Infrastructure | `infrastructure/cache/RedisLuaScripts.java`, `RedisCacheUtils.java`, `RedisBatch.java`, `RedisOperationGuard.java`, `TicketRedisStore.java`, `service/RedisRetryManager.java` | Atomic Lua ZSET guard, `%019d` lex IDs, `[0..1799s]` TTL jitter, circuit breaker, async invalidation retries, and `IK_LOG` idempotency |
| Cache Model | `infrastructure/cache/models/CacheComment.java` | Immutable Java 21 `record` mirroring `comment` rows for Redis serialization |
| Repository | `repository/implementation/CommentRepository.java` | Provides `findById`, `findAllById`, and `findActiveCommentIdsByPostIdBeforeCursor` |
| Entity & Constants | `models/Comment.java`, `models/constant/EntityStatus.java`, `models/constant/TeamRole.java` | MySQL `comment` table (`idx_comment_post_id_status`) and canonical `DEFAULT`/`EDITED`/`DELETED` + team role enums |
| DTOs & Events | `CreateCommentRequest.java`, `UpdateCommentRequest.java`, `CommentResponse.java`, `CommentPayload.java`, `RealtimeEvent.java`, `WebsocketDestination.java`, `LocalEventDispatcher.java` | Java 21 request records, comment response with flattened reply metadata, and RabbitMQ/STOMP event dispatching |

---

## 1. Overview & Actors

The `comment` module provides nested discussion threads anchored to a parent `Post`, supporting text replies, zero-trust file attachments, creator editing, and team-admin moderation. Every request traverses `Post -> Team -> Membership` via `AccessGuard.requirePostAccess`, immediately rejecting access if either the parent post or parent team is soft-deleted.

- **Active Team Readers (`READER`):** Permitted to read paginated comments on any active post in their team (`GET`) and subscribe to `/topic/post.{postId}`; strictly blocked from creating, editing, or deleting comments (`403 FORBIDDEN`).
- **Active Team Writers (`MEMBER`, `LEADER`):** Permitted to read and post comments (including replies to active comments in the same post), and to edit (`PUT`) or soft-delete (`DELETE`) only comments they personally created (`comment.createBy == userId`).
- **Team Administrators (`OWNER`, `ADMIN`):** Permitted to read, create, and **moderate (soft-delete) any comment** inside their team's posts (`DELETE`). Editing another member's comment (`PUT`) remains **strictly Creator-only** (`403 FORBIDDEN`).
- **Automated System Actor (`MinioWebhookService`):** After a client uploads a `COMMENT_FILE` attachment directly to MinIO using a pre-signed policy issued by `PrivateStorageService`, MinIO invokes `MinioWebhookService`, which atomically consumes the `UPLOAD_TICKET`, builds a structured JSON attachment payload (`type`, `contentPayload`, `fileKey`, `fileName`, `mimeType`, `fileSize`), and delegates to `CreateCommentService.createComment(userId, ticket.postId(), contentJson, ticket.replyToId())`.

### REST API Inventory

Base Path: `/api/v1/posts/{postId}/comments`

| Method | Path | `@Idempotent` | Required Headers | Allowed Actors | Request DTO & Constraints | Success Response |
| :--- | :--- | :---: | :--- | :--- | :--- | :--- |
| `GET` | `/api/v1/posts/{postId}/comments` | No | `X-User-Id` *(optional `X-Team-Id` cross-checked against `post.teamId()`; optional `X-Membership-Id` ignored)* | Any `ACTIVE` member of the post's team (`OWNER`, `ADMIN`, `LEADER`, `MEMBER`, `READER`) | Query `?cursorId={snowflakeId}` *(optional `Long`; descending pagination, page size `50`)* | `200 OK` -> `List<CommentResponse>` (`commentId`, `senderId`, `content`, `createdAt`, `status`, `replyToId`, `replyContent`, `replierId`) |
| `POST` | `/api/v1/posts/{postId}/comments` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | `ACTIVE` team writer (`OWNER`, `ADMIN`, `LEADER`, `MEMBER`) + internal `MinioWebhookService` (`COMMENT_FILE`) | `CreateCommentRequest` (`record`): `content` (`@NotBlank`: `"Comment content must not be blank"`), `replyToId` (optional `Long`) | `201 Created` *(empty body)* |
| `PUT` | `/api/v1/posts/{postId}/comments/{commentId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | `ACTIVE` team writer who is **strictly the Comment Creator** (`createBy == userId`) | `UpdateCommentRequest` (`record`): `content` (`@NotBlank`: `"Comment content must not be blank"`) | `200 OK` *(empty body)* |
| `DELETE` | `/api/v1/posts/{postId}/comments/{commentId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | `ACTIVE` team writer who is **Comment Creator** OR **Team Admin** (`OWNER`/`ADMIN`) | None | `200 OK` *(empty body)* |

---

## 2. States, Roles & Glossary

### Comment Lifecycle Semantics (Soft-Delete Catalog with Reply-Quote Placeholder Masking)

`Comment` follows **Soft-Delete Catalog Semantics** for top-level listing (unlike `Message` tombstones that stay in the timeline index):
1. When deleted, `DeleteCommentService` removes the comment ID from `POST_COMMENT_INDEX` (`ZREM`) and evicts `COMMENT_DATA` (`DEL`).
2. `CommentRepository.findActiveCommentIdsByPostIdBeforeCursor` filters `c.status <> 'DELETED'`, and `ReadCommentService.commentResponseListBuilder` skips top-level `DELETED` comments.
3. Unlike `Message`, creating a **new** reply pointing to a `DELETED` comment is strictly rejected with `409 CONFLICT` (`"Cannot reply to a deleted comment"`).
4. **Reply-Quote Safety Detail:** `DeleteCommentService` also overwrites `comment.content` to `"COMMENT HAS BEEN DELETED"`. When `ReadCommentService` hydrates `replyIds` for surviving active comments that replied *before* the target was deleted, `getCommentInfo(replyIds)` loads that target record and exposes `replyContent = "COMMENT HAS BEEN DELETED"` — preserving thread context without leaking deleted content.

| Status (`EntityStatus`) | Description | Indexed in `POST_COMMENT_INDEX`? | Returned as Top-Level Comment? | New Replies Allowed? | Mutable? |
| :--- | :--- | :---: | :---: | :---: | :---: |
| `DEFAULT` | Initial status upon comment creation (`CreateCommentService`) | Yes | Yes | Yes | Yes (`PUT` / `DELETE`) |
| `EDITED` | Updated content via `UpdateCommentService` | Yes | Yes | Yes | Yes (`PUT` / `DELETE`) |
| `DELETED` | Terminal soft-delete (`content = "COMMENT HAS BEEN DELETED"`) via `DeleteCommentService` | **No** (`ZREM`) | **No** (excluded; hydrated only as masked `replyContent` for existing replies) | **No** (`409 CONFLICT`) | **No** (`409 CONFLICT`) |

### Team Role Capability Matrix

| Team Role (`TeamRole`) | Read Comments (`GET`) | Create Comment (`POST`) | Edit Own Comment (`PUT`) | Edit Others' Comment (`PUT`) | Delete Own Comment (`DELETE`) | Delete Others' Comment (`DELETE`) |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: |
| `OWNER` | Allow | Allow | Allow | Deny (`403`) | Allow | Allow |
| `ADMIN` | Allow | Allow | Allow | Deny (`403`) | Allow | Allow |
| `LEADER` | Allow | Allow | Allow | Deny (`403`) | Allow | Deny (`403`) |
| `MEMBER` | Allow | Allow | Allow | Deny (`403`) | Allow | Deny (`403`) |
| `READER` | Allow | Deny (`403`) | Deny (`403`) | Deny (`403`) | Deny (`403`) | Deny (`403`) |
| Non-member / `PENDING` / `DELETED` | Deny (`403`) | Deny (`403`) | Deny (`403`) | Deny (`403`) | Deny (`403`) | Deny (`403`) |

### Comment Lifecycle State Machine

```mermaid
stateDiagram-v2
    [*] --> DEFAULT : POST /comments or MinIO COMMENT_FILE webhook
    DEFAULT --> EDITED : PUT /comments/:commentId (Creator only)
    EDITED --> EDITED : PUT /comments/:commentId (Subsequent creator edit)
    DEFAULT --> DELETED : DELETE /comments/:commentId (Creator or Team Admin)
    EDITED --> DELETED : DELETE /comments/:commentId (Creator or Team Admin)
    DELETED --> [*] : Terminal Soft-Delete (ZREM POST_COMMENT_INDEX + Overwrite Masked Content)
```

### Redis Keyspace & Domain Glossary

| Artifact / Concept | Exact Identifier / Pattern | Details & Configuration |
| :--- | :--- | :--- |
| `RedisKey.POST_COMMENT_INDEX` | `peacockxt:post:%s:comment_index` | `ZSET` storing 19-digit zero-padded Snowflake IDs (`%019d`, `score = 0.0`). Base TTL `3 days` + `[0..1799s]` jitter. Capped at `MAX_INDEX_SIZE = 500` (`CACHE_INDEX_LIMIT = 500`, `DEFAULT_LIMIT = 50`). Evicted in full by `DeletePostService`. |
| `RedisKey.COMMENT_DATA` | `peacockxt:comment:%s` | `VALUE` storing JSON-serialized `CacheComment`. Base TTL `7 days` + `[0..1799s]` jitter. Batch-written via `RedisBatch.multiSetWithTtl` (chunks of `250`). |
| `RedisKey.IK_LOG` | `peacockxt:ik:%s:%s:%s:%s` | `VALUE` managed by `TicketRedisStore` (`24 hours` TTL, fail-closed) guarding `POST`, `PUT`, and `DELETE`. |
| `CommentRedisStore` | `infrastructure/cache/CommentRedisStore.java` | Methods: `cacheCommentAndIndex` (SET + Lua `ZSET_ADD_IF_EXISTS`, trim `-501`), `cacheComments`, `cacheComment`, `cacheCommentIndex`, `findComment`, `findComments` (`MGET`), `findCommentIdsBefore`, `evictComment`, `removeCommentFromIndex`, `evictPostCommentIndex`. |
| `CacheComment` | `infrastructure/cache/models/CacheComment.java` | Java 21 `record(Long commentId, String content, String status, Long createBy, Long updateBy, LocalDateTime createAt, LocalDateTime updateAt, Long replyToId, Long postId)`. |
| `RedisLuaScripts.ZSET_ADD_IF_EXISTS` | Atomic Lua script | Appends `%019d` ID only if `POST_COMMENT_INDEX` already exists (`EXISTS == 1`), trims to `500` (`ZREMRANGEBYRANK 0 -501`), and refreshes TTL. Prevents partial-index poisoning on cold posts. |
| MySQL Table & Index | `comment` / `idx_comment_post_id_status` | Composite index `(post_id, comment_id, status)` serves `CommentRepository.findActiveCommentIdsByPostIdBeforeCursor`. |
| Realtime Routing | `WebsocketDestination.POST` (`/topic/post.{postId}`) | Dispatched via `LocalEventDispatcher` to RabbitMQ `the.direct.exchange` on `afterCommit()`. Events: `CREATE_COMMENT`, `UPDATE_COMMENT`, `DELETE_COMMENT` carrying `CommentPayload` (`commentId`, `createBy`, `updateBy`, `replyToId`, `postId` serialized via `ToStringSerializer`, `@JsonInclude(NON_NULL)`). |

---

## 3. Main Flows (Happy Paths)

### 3.1 Create Comment & Attachment Webhook (`POST /api/v1/posts/{postId}/comments`)

```mermaid
sequenceDiagram
    participant Client
    participant Webhook as MinioWebhookService
    participant Ctrl as CommentController
    participant Svc as CreateCommentService
    participant Guard as AccessGuard
    participant Prov as CommentProvider
    participant DB as CommentRepository
    participant Disp as LocalEventDispatcher
    participant Redis as CommentRedisStore

    alt Direct REST Comment
        Client->>Ctrl: POST /api/v1/posts/{postId}/comments (@Idempotent, @Valid)
        Ctrl->>Svc: createComment(userId, postId, content, replyToId)
    else MinIO File Attachment (TYPE_COMMENT_FILE)
        Webhook->>Webhook: Consume UPLOAD_TICKET + markUploadCommitted + build JSON content
        Webhook->>Svc: createComment(userId, postId, contentJson, replyToId)
    end

    Svc->>Guard: requirePostAccess(userId, postId, null, true)
    Guard-->>Svc: Verified ACTIVE Post + non-READER Membership
    opt replyToId != null
        Svc->>Prov: findById(replyToId)
        Prov-->>Svc: CacheComment (Verify exists, postId matches, AND status != DELETED)
    end
    Svc->>DB: save(Comment{snowflakeId, content, status="DEFAULT", replyToId, postRef})
    Svc->>Disp: dispatchToRabbitMQ(CREATE_COMMENT -> /topic/post.{postId})
    Note over DB,Redis: MySQL Transaction Commits
    Disp-->>Disp: afterCommit -> publish CREATE_COMMENT to RabbitMQ
    Svc-->>Redis: afterCommit -> cacheCommentAndIndex (SET COMMENT_DATA + Lua ZSET_ADD_IF_EXISTS trim -501)
    opt Direct REST Request
        Ctrl-->>Client: 201 Created
    end
```

1. Entry occurs either through `CommentController.createComment` (`@Idempotent`, `@Valid CreateCommentRequest`) or internally via `MinioWebhookService` for `TYPE_COMMENT_FILE` uploads (serialized JSON attachment payload).
2. `CreateCommentService.createComment` executes `accessGuard.requirePostAccess(userId, postId, null, true)`, verifying that the post and parent team are active and the caller is an `ACTIVE` non-`READER` member.
3. If `replyToId != null`, `commentProvider.findById(replyToId)` validates three invariants strictly: target exists (`404`), target belongs to the same `postId` (`404`), and target is not `DELETED` (`409`).
4. The service mints a Snowflake `commentId`, initializes `status = "DEFAULT"`, `createAt = updateAt = now`, `createBy = updateBy = userId`, persists the `Comment` with a lazy `Post` reference, and stages `CREATE_COMMENT` to `/topic/post.{postId}`.
5. On `afterCommit()`, RabbitMQ receives `CREATE_COMMENT` and `commentRedisStore.cacheCommentAndIndex` caches `COMMENT_DATA` (7d + jitter) and executes Lua `ZSET_ADD_IF_EXISTS` on `POST_COMMENT_INDEX` (3d + jitter, max `500`).

### 3.2 Cursor-Paginated Read with Single-Batch Reply Hydration (`GET /api/v1/posts/{postId}/comments`)

```mermaid
flowchart TD
    Start["GET /api/v1/posts/{postId}/comments?cursorId=... (optional X-Team-Id)"] --> Auth["AccessGuard.requirePostAccess(userId, postId, teamId, false)"]
    Auth --> ZSet["CommentRedisStore.findCommentIdsBefore(postId, cursorId, 50)"]
    ZSet --> Hit{"Cached IDs non-empty?"}
    Hit -- "Yes" --> Hydrate["getCommentInfo(commentIds): MGET COMMENT_DATA"]
    Hit -- "No" --> First{"cursorId == null?"}
    First -- "Yes (First page)" --> DbWarm["MySQL: findActiveCommentIdsByPostIdBeforeCursor(postId, Long.MAX_VALUE, 500)"]
    DbWarm --> EmptyWarm{"Empty?"}
    EmptyWarm -- "Yes" --> RetEmpty["Return 200 OK empty list"]
    EmptyWarm -- "No" --> WarmIdx["cacheCommentIndex(postId, dbIds) + slice top 50"]
    WarmIdx --> Hydrate
    First -- "No (Deep scroll)" --> DbDeep["MySQL: findActiveCommentIdsByPostIdBeforeCursor(postId, cursorId, 50)"]
    DbDeep --> EmptyDeep{"Empty?"}
    EmptyDeep -- "Yes" --> RetEmpty
    EmptyDeep -- "No" --> Hydrate
    Hydrate --> Pool["Build Map pool + compute missingIds"]
    Pool --> HasMiss{"missingIds non-empty?"}
    HasMiss -- "Yes" --> DbEntities["MySQL: commentRepository.findAllById(missingIds)"]
    DbEntities --> CacheBatch["cacheComments -> RedisBatch.multiSetWithTtl (chunks of 250)"]
    CacheBatch --> ExtractReplies["Collect deduplicated replyToId values from page"]
    HasMiss -- "No" --> ExtractReplies
    ExtractReplies --> HasReplies{"replyIds non-empty?"}
    HasReplies -- "Yes" --> HydrateReplies["Batch getCommentInfo(replyIds) -> replyMap"]
    HasReplies -- "No" --> BuildResp["Skip top-level DELETED comments + attach same-post reply metadata"]
    HydrateReplies --> BuildResp
    BuildResp --> Done["Return 200 OK List of CommentResponse"]
```

1. `ReadCommentService.readComment` invokes `accessGuard.requirePostAccess(userId, postId, teamId, false)` — if the client supplied optional `X-Team-Id`, `AccessGuard` additionally enforces cross-team ownership against `post.teamId()`.
2. `getCommentIds` queries `POST_COMMENT_INDEX` (`ZREVRANGE 0 49` when `cursorId == null`, or `ZREVRANGEBYLEX` `< cursorId`, limit `50`). On cold first-page miss, MySQL loads up to `CACHE_INDEX_LIMIT = 500` active comment IDs (`c.status <> 'DELETED'`) via `idx_comment_post_id_status`, warms `POST_COMMENT_INDEX`, and returns the top `50`. Deep-scroll misses query `50` IDs from MySQL without writing to Redis.
3. `getCommentInfo` batch-hydrates `COMMENT_DATA` via Redis `MGET`, loads misses via `commentRepository.findAllById(missingIds)`, and backfills Redis in pipelined chunks (`RedisBatch.multiSetWithTtl`).
4. Distinct non-null `replyToId` values across the page are collected and hydrated in a **single batch call** to `getCommentInfo(replyIds)`.
5. `commentResponseListBuilder` skips any top-level comment whose status is `DELETED`, attaches reply metadata (`replyToId`, `replyContent`, `replierId`) only when `postId.equals(replyComment.postId())` (including masked `"COMMENT HAS BEEN DELETED"` content if a parent was deleted later), and returns `200 OK`.

### 3.3 Update Comment (`PUT /api/v1/posts/{postId}/comments/{commentId}`)

```mermaid
sequenceDiagram
    participant Client
    participant Ctrl as CommentController
    participant Svc as UpdateCommentService
    participant Guard as AccessGuard
    participant DB as CommentRepository
    participant Disp as LocalEventDispatcher
    participant Redis as CommentRedisStore

    Client->>Ctrl: PUT /api/v1/posts/{postId}/comments/{commentId} (@Idempotent, @Valid)
    Ctrl->>Svc: updateComment(userId, commentId, newContent, postId)
    Svc->>Guard: requirePostAccess(userId, postId, null, true)
    Guard-->>Svc: Active Post + ACTIVE non-READER Membership
    Svc->>DB: findById(commentId)
    Svc->>Svc: Verify postId match, status != DELETED, userId == createBy (Creator ONLY)
    Svc->>DB: save(Comment{content=newContent, status="EDITED", updateBy, updateAt})
    Svc->>Disp: dispatchToRabbitMQ(UPDATE_COMMENT -> /topic/post.{postId})
    Note over DB,Redis: MySQL Transaction Commits
    Disp-->>Disp: afterCommit -> publish UPDATE_COMMENT to RabbitMQ
    Svc-->>Redis: afterCommit -> evictComment(commentId) (safeInvalidate DEL COMMENT_DATA)
    Ctrl-->>Client: 200 OK
```

1. `UpdateCommentService.updateComment` checks `accessGuard.requirePostAccess(userId, postId, null, true)`.
2. It fetches the comment via `commentRepository.findById(commentId)` and verifies post scoping (`postId.equals(comment.getPostId())`), non-deleted status (`409`), and strict creator ownership (`userId.equals(comment.getCreateBy())`, `403`).
3. It sets `content = newContent`, `status = "EDITED"`, `updateAt = now`, `updateBy = userId`, saves to MySQL, and stages `UPDATE_COMMENT` (`commentId`, `postId`, `content`, `status`, `updateAt`, `updateBy`) to `/topic/post.{postId}`.
4. On `afterCommit()`, `commentRedisStore.evictComment(commentId)` deletes `COMMENT_DATA` via `safeInvalidate`.

### 3.4 Soft-Delete Comment (`DELETE /api/v1/posts/{postId}/comments/{commentId}`)

```mermaid
sequenceDiagram
    participant Client
    participant Ctrl as CommentController
    participant Svc as DeleteCommentService
    participant Guard as AccessGuard
    participant DB as CommentRepository
    participant Disp as LocalEventDispatcher
    participant Redis as CommentRedisStore

    Client->>Ctrl: DELETE /api/v1/posts/{postId}/comments/{commentId} (@Idempotent)
    Ctrl->>Svc: deleteComment(userId, postId, commentId)
    Svc->>Guard: requirePostAccess(userId, postId, null, true)
    Guard-->>Svc: Active Post + ACTIVE non-READER CacheMembership
    Svc->>DB: findById(commentId)
    Svc->>Svc: Verify postId match, status != DELETED, Creator OR Team Admin
    Svc->>DB: save(Comment{content="COMMENT HAS BEEN DELETED", status="DELETED", updateBy, updateAt})
    Svc->>Disp: dispatchToRabbitMQ(DELETE_COMMENT -> /topic/post.{postId})
    Note over DB,Redis: MySQL Transaction Commits
    Disp-->>Disp: afterCommit -> publish DELETE_COMMENT to RabbitMQ
    Svc-->>Redis: afterCommit -> evictComment(commentId) (DEL COMMENT_DATA)
    Svc-->>Redis: afterCommit -> removeCommentFromIndex(postId, commentId) (ZREM POST_COMMENT_INDEX)
    Ctrl-->>Client: 200 OK
```

1. `DeleteCommentService.deleteComment` enforces `accessGuard.requirePostAccess(userId, postId, null, true)` (blocking `READER`s and deleted posts/teams).
2. It fetches the comment via `commentRepository.findById(commentId)` and checks post scoping, non-deleted state, and Creator-or-Team-Admin authorization (`userId == createBy || TeamRole.isTeamAdmin(membership.role())`).
3. It overwrites `content = "COMMENT HAS BEEN DELETED"`, sets `status = "DELETED"`, updates `updateAt` and `updateBy`, persists to MySQL, and stages `DELETE_COMMENT` (`commentId`, `postId`, `status`, `content`) to `/topic/post.{postId}`.
4. On `afterCommit()`, both `evictComment(commentId)` (`DEL COMMENT_DATA`) and `removeCommentFromIndex(postId, commentId)` (`ZREM POST_COMMENT_INDEX`) run via `safeInvalidate`.

---

## 4. Business Rules

### Authorization, Reply Validation & Lifecycle Decision Flow

```mermaid
flowchart TD
    Req["Incoming Comment Request"] --> Op{"Operation?"}
    Op -- "GET Read" --> GRead["requirePostAccess(userId, postId, optionalTeamId, false)"]
    GRead -- "Pass" --> DoRead["Paginate ZSET/MySQL + Batch Hydrate + Batch Replies"]

    Op -- "POST Create" --> GCreate["requirePostAccess(userId, postId, null, true)"]
    GCreate -- "Pass" --> HasReply{"replyToId != null?"}
    HasReply -- "No" --> DoCreate["Persist DEFAULT + afterCommit Cache & Lua Index"]
    HasReply -- "Yes" --> FindReply["commentProvider.findById(replyToId)"]
    FindReply --> Exists{"Reply exists?"}
    Exists -- "No" --> ErrR404A["404 NOT_FOUND: Replied comment not found"]
    Exists -- "Yes" --> SamePost{"reply.postId == postId?"}
    SamePost -- "No" --> ErrR404B["404 NOT_FOUND: Cannot reply to a comment from another post"]
    SamePost -- "Yes" --> ReplyDel{"reply.status == DELETED?"}
    ReplyDel -- "Yes" --> ErrR409["409 CONFLICT: Cannot reply to a deleted comment"]
    ReplyDel -- "No" --> DoCreate

    Op -- "PUT / DELETE" --> GMut["requirePostAccess(userId, postId, null, true)"]
    GMut -- "Pass" --> LoadCmt["commentRepository.findById(commentId)"]
    LoadCmt --> InPost{"Exists AND postId matches?"}
    InPost -- "No" --> Err404["404 NOT_FOUND: Comment not found in this post"]
    InPost -- "Yes" --> IsDel{"status == DELETED?"}
    IsDel -- "Yes" --> Err409["409 CONFLICT: Cannot edit / already deleted"]
    IsDel -- "No" --> IsPut{"Is PUT Edit?"}
    IsPut -- "Yes" --> CreatorOnly{"userId == createBy?"}
    CreatorOnly -- "No" --> Err403E["403 FORBIDDEN: Only the creator can edit this comment"]
    CreatorOnly -- "Yes" --> DoEdit["Persist EDITED + evictComment"]
    IsPut -- "No (DELETE)" --> CreatorOrAdmin{"userId == createBy OR OWNER/ADMIN?"}
    CreatorOrAdmin -- "No" --> Err403D["403 FORBIDDEN: Creator or Team Admin required"]
    CreatorOrAdmin -- "Yes" --> DoDel["Persist DELETED + Masked Content + evictComment + ZREM"]
```

### Rule Catalog

| Rule ID | Category | Specification |
| :--- | :--- | :--- |
| `BR-CMT-01` | Validation | `CreateCommentRequest` and `UpdateCommentRequest` enforce `@NotBlank(message = "Comment content must not be blank")` on `content`; `replyToId` on create is optional (`Long`). |
| `BR-CMT-02` | Idempotency | `POST`, `PUT`, and `DELETE` are protected by `@Idempotent` via `IdempotencyInterceptor` + `TicketRedisStore` (`IK_LOG`, 24h TTL). Failed mutations clear `IK_LOG`; completed retries replay `201` or `200`. |
| `BR-CMT-03` | Hierarchy & Optional Team Cross-Check | Every endpoint enforces `Post -> Team -> ACTIVE Membership` via `AccessGuard.requirePostAccess`. On `GET`, if the optional `X-Team-Id` header is provided, `AccessGuard` verifies `expectedTeamId.equals(post.teamId())` (`404 "Post does not belong to this team"` on mismatch). |
| `BR-CMT-04` | Reader Write Block | `POST`, `PUT`, and `DELETE` all pass `requireWrite = true` to `AccessGuard.requirePostAccess`, blocking `READER` members (`403 "Readers do not have write permission"`) — unlike `Message` deletion where `READER`s may delete own historical messages. |
| `BR-CMT-05` | Strict Reply Validation | On `POST`, when `replyToId != null`, `CreateCommentService` verifies: (1) target exists (`404 "Replied comment not found"`), (2) target belongs to the same post (`404 "Cannot reply to a comment from another post"`), and (3) target is not `DELETED` (`409 "Cannot reply to a deleted comment"`). |
| `BR-CMT-06` | Cross-Post IDOR Prevention | `UpdateCommentService` and `DeleteCommentService` verify `postId.equals(comment.getPostId())` (`404 "Comment not found in this post"`). `ReadCommentService.commentResponseListBuilder` also verifies `postId.equals(replyComment.postId())` before populating reply quote fields. |
| `BR-CMT-07` | Soft-Delete Immutability | Editing (`PUT`) or re-deleting (`DELETE`) a comment with `status == "DELETED"` fails with `409 CONFLICT` (`"Cannot edit a deleted comment"` / `"Comment is already deleted"`). |
| `BR-CMT-08` | Creator-Only Edit vs. Admin Delete | Updating (`PUT`) requires strictly `userId.equals(comment.getCreateBy())` (`403 "Only the creator can edit this comment"`). Soft-deleting (`DELETE`) permits either the creator OR a Team Admin (`OWNER`/`ADMIN`) (`403 "User must be Creator or Team Admin to delete this comment"`). |
| `BR-CMT-09` | Hybrid Delete Semantics | Deleting a comment sets `status = "DELETED"`, overwrites `content = "COMMENT HAS BEEN DELETED"`, evicts `COMMENT_DATA`, and removes the ID from `POST_COMMENT_INDEX` (`ZREM`). Top-level reads exclude `DELETED` entries, while reply hydration for surviving children renders the masked placeholder text. |
| `BR-CMT-10` | Cold-Cache Guard & Window | `CommentRedisStore.cacheCommentAndIndex` caches `COMMENT_DATA` (7d + jitter) and executes `RedisLuaScripts.ZSET_ADD_IF_EXISTS` on `POST_COMMENT_INDEX` (3d + jitter, max `500`, trim `-501`). Page size is `50`. |
| `BR-CMT-11` | Single-Batch Reply Hydration | `ReadCommentService` extracts deduplicated `replyToId` values across the 50-item page and resolves them in one single batched `getCommentInfo(replyIds)` call (`MGET` + single SQL `IN`). |
| `BR-CMT-12` | Attachment Webhook Compensation | `MinioWebhookService` handles `TYPE_COMMENT_FILE` by consuming `UPLOAD_TICKET`, marking `UPLOAD_TICKET_COMMITTED` (24h), and calling `CreateCommentService.createComment`. Any failure (e.g., parent post or replied comment deleted mid-upload) unmarks the committed key and deletes the orphaned MinIO object. |
| `BR-CMT-13` | Post Delete Cascade | When the parent post is soft-deleted, `DeletePostService` calls `commentRedisStore.evictPostCommentIndex(postId)` on `afterCommit()`. Individual `COMMENT_DATA` keys expire via 7-day TTL while `AccessGuard` blocks access immediately (`404`). |

---

## 5. Edge Cases & Error Handling

| Scenario | Trigger / Condition | Rule Ref | HTTP Status | Error Code | Exact Message & System Behavior |
| :--- | :--- | :--- | :---: | :--- | :--- |
| Blank or null comment content | `content` null, empty, or whitespace on `POST`/`PUT` | `BR-CMT-01` | `400` | `VALIDATION_ERROR` | `"Comment content must not be blank"`. |
| Missing `X-Idempotency-Key` / `X-User-Id` on write | Absent/blank header on `POST`/`PUT`/`DELETE` | `BR-CMT-02` | `400` | *(plain text)* | `"Missing X-Idempotency-Key header"` or `"Missing X-UserId header"` from `IdempotencyInterceptor`. |
| Missing `X-User-Id` on `GET` | Required header omitted on `GET /comments` | `BR-CMT-03` | `400` | `VALIDATION_ERROR` | Spring `MissingRequestHeaderException` handled by `GlobalExceptionHandler`. |
| Invalid `X-User-Id` (`<= 0`) | Header `<= 0` passed to `AccessGuard` | `BR-CMT-03` | `401` | `UNAUTHORIZED` | `"User authentication is required"`. |
| Invalid `postId` (`<= 0`) | Path variable `postId <= 0` | `BR-CMT-03` | `400` | `VALIDATION_ERROR` | `"Valid post ID is required"`. |
| Concurrent duplicate mutation | Same `IK_LOG` while `"STARTED"` | `BR-CMT-02` | `409` | *(plain text)* | `"Request is already in progress"`. |
| Replayed completed mutation | Same `IK_LOG` within 24h after commit | `BR-CMT-02` | `201` / `200` | *(none)* | Replays stored HTTP status without duplicating comment or WebSocket events. |
| Missing or deleted parent post | Post absent or `post.status == "DELETED"` | `BR-CMT-03` | `404` | `NOT_FOUND` | `"Post not found"`. |
| Mismatched optional `X-Team-Id` on `GET` | `X-Team-Id` provided and `!= post.teamId()` | `BR-CMT-03` | `404` | `NOT_FOUND` | `"Post does not belong to this team"`. |
| Deleted parent team | Post's team has `status == "DELETED"` | `BR-CMT-03` | `404` | `NOT_FOUND` | `"Team not found"`. |
| Non-member / `PENDING` / `DELETED` membership | Caller not `ACTIVE` in post's team | `BR-CMT-03` | `403` | `FORBIDDEN` | `"You are not a member of this team"`, `"Your membership is pending approval"`, or `"You are not an active member of this team"`. |
| `READER` attempts create/edit/delete | `READER` calls `POST`, `PUT`, or `DELETE` | `BR-CMT-04` | `403` | `FORBIDDEN` | `"Readers do not have write permission"`. |
| Reply target does not exist | `replyToId` not found in cache or DB on `POST` | `BR-CMT-05` | `404` | `NOT_FOUND` | `"Replied comment not found"`. |
| Reply target belongs to another post | `replyTarget.postId != postId` on `POST` | `BR-CMT-05` | `404` | `NOT_FOUND` | `"Cannot reply to a comment from another post"`. |
| Reply target is deleted | `replyTarget.status == "DELETED"` on `POST` | `BR-CMT-05` | `409` | `CONFLICT` | `"Cannot reply to a deleted comment"`. |
| Cross-post or missing comment on `PUT`/`DELETE` | `comment == null` or `!postId.equals(comment.getPostId())` | `BR-CMT-06` | `404` | `NOT_FOUND` | `"Comment not found in this post"`. |
| Edit deleted comment | `PUT` on comment with `status == "DELETED"` | `BR-CMT-07` | `409` | `CONFLICT` | `"Cannot edit a deleted comment"`. |
| Double delete comment | `DELETE` on comment with `status == "DELETED"` | `BR-CMT-07` | `409` | `CONFLICT` | `"Comment is already deleted"`. |
| Non-creator (including `OWNER`/`ADMIN`) edits comment | `userId != comment.createBy` on `PUT` | `BR-CMT-08` | `403` | `FORBIDDEN` | `"Only the creator can edit this comment"`. |
| Non-creator `MEMBER`/`LEADER` deletes comment | `userId != comment.createBy` and not `OWNER`/`ADMIN` on `DELETE` | `BR-CMT-08` | `403` | `FORBIDDEN` | `"User must be Creator or Team Admin to delete this comment"`. |
| Surviving reply quotes later-deleted comment | Active comment has `replyToId` pointing to a comment deleted afterward | `BR-CMT-09`, `BR-CMT-11` | `200` | *(none)* | Deleted comment is omitted from top-level list, while surviving reply displays `replyContent = "COMMENT HAS BEEN DELETED"`. |
| Empty post comments or end of cursor | No active comments exist or none `< cursorId` | `BR-CMT-10` | `200` | *(none)* | Returns `[]` cleanly; skips reply batch query. |
| MinIO webhook fails during `TYPE_COMMENT_FILE` | Parent post or reply target deleted before webhook fires | `BR-CMT-12` | `200` *(webhook ack)* | *(logged & compensated)* | `MinioWebhookService` catches exception, calls `unmarkUploadCommitted(ticketId)`, and deletes the orphaned MinIO object. |
| Redis circuit open (`RedisOperationGuard`) | 5 consecutive Redis errors open circuit for 15s | `BR-CMT-10` | `200` / `201` | *(none)* | `GET` falls back to MySQL; `safeWrite` skips caching; `safeInvalidate` (`evictComment`, `removeCommentFromIndex`) retries via `RedisRetryManager`. `@Idempotent` writes fail closed (`500`) if `TicketRedisStore` fails. |
