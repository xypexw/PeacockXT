# Module: Channel (`channel`)

> **Scope:** Team channel lifecycle management (create, cursor-paginated list, update, and soft-delete), server-authoritative team membership and RBAC enforcement via `AccessGuard`, lexicographical Redis ZSET indexing with cold-cache poisoning protection, cross-module `CHANNEL_MSG_INDEX` cascade invalidation, and transactional `afterCommit()` realtime fan-out to `/topic/team.{teamId}`.

| Layer | Class | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/ChannelController.java` | Exposes `/api/v1/teams/{teamId}/channels` REST endpoints with `@Idempotent` mutation guards and `@Valid` request validation |
| Services | `service/channel/CreateChannelService.java`, `ReadChannelService.java`, `UpdateChannelService.java`, `DeleteChannelService.java` | Encapsulates `@Transactional` write use cases, cursor-paginated reads, creator/admin authorization, and `afterCommit()` cache hooks |
| Access Guard | `security/guard/AccessGuard.java` | Central `requireTeamMember`, `requireTeamWriter`, `requireChannelAccess`, and `requireBatchResourceAccess` enforcement |
| Pure Provider | `service/provider/ChannelProvider.java` | Read-only cache-aside `findById(channelId)`, batch `findByIds(channelIds)`, and static `toCacheChannel(Channel)` mapper |
| Cache Stores | `infrastructure/cache/TeamChannelRedisStore.java`, `infrastructure/cache/MessageRedisStore.java` | Manages `TEAM_CHANNELS` ZSET, `CHANNEL_INFO` values, Lua `ZSET_ADD_IF_EXISTS`, pipelined `RedisBatch`, and child `CHANNEL_MSG_INDEX` eviction |
| Cache Infrastructure | `infrastructure/cache/RedisLuaScripts.java`, `RedisCacheUtils.java`, `RedisBatch.java`, `RedisOperationGuard.java`, `TicketRedisStore.java`, `service/RedisRetryManager.java` | Atomic Lua ZSET guard, `%019d` lex ID formatting, `[0..1799s]` TTL jitter, circuit breaker, async invalidation retries, and `IK_LOG` idempotency |
| Cache Model | `infrastructure/cache/models/CacheChannel.java` | Immutable Java 21 `record` mirroring `channel` rows for Redis serialization |
| Repository | `repository/implementation/ChannelRepository.java` | Spring Data JPA repository providing `findById`, `findAllById`, and `findActiveChannelIdsByTeamIdBeforeCursor` |
| Entity & Constants | `models/Channel.java`, `models/constant/EntityStatus.java`, `models/constant/TeamRole.java` | MySQL `channel` table (`idx_channel_team_id_status`) and canonical `DEFAULT`/`EDITED`/`DELETED` + team role enums |
| DTOs & Events | `CreateChannelRequest.java`, `UpdateChannelRequest.java`, `ChannelResponse.java`, `ChannelPayload.java`, `RealtimeEvent.java`, `WebsocketDestination.java`, `LocalEventDispatcher.java` | Request validation, API response serialization, and RabbitMQ/STOMP event dispatching |

---

## 1. Overview & Actors

The `channel` module manages discussion rooms scoped to a parent `Team`, solving ordered channel catalog discovery, metadata editing, and safe soft-deletion without leaving orphaned message indexes in Redis. Every operation resolves the caller's authoritative membership and team role directly from `AccessGuard` rather than trusting client-supplied role or `X-Membership-Id` headers.

- **Active Team Readers (`READER`):** Permitted to list active channels in their team (`GET`) and subscribe to team-level WebSocket updates; strictly blocked from creating, updating, or deleting channels (`403 FORBIDDEN`).
- **Active Team Writers (`MEMBER`, `LEADER`):** Permitted to list and create channels, and to update or soft-delete only channels they personally created (`channel.createBy == userId`).
- **Team Administrators (`OWNER`, `ADMIN`):** Permitted to list and create channels, and to update or soft-delete **any** active channel inside their team regardless of creator.
- **Automated / Cross-Module System Actors:** `DeleteTeamService` invokes `teamChannelRedisStore.evictTeamChannelIndex(teamId)` on `afterCommit()` when a parent team is soft-deleted; `ChannelProvider` supplies cached channel state to `AccessGuard` for downstream `Message`, `PrivateStorageService`, and `WebSocketSecurityService` authorization.

### REST API Inventory

Base Path: `/api/v1/teams/{teamId}/channels`

| Method | Path | `@Idempotent` | Required Headers | Allowed Actors | Request DTO & Constraints | Success Response |
| :--- | :--- | :---: | :--- | :--- | :--- | :--- |
| `GET` | `/api/v1/teams/{teamId}/channels` | No | `X-User-Id` *(optional `X-Membership-Id` ignored)* | Any `ACTIVE` team member (`OWNER`, `ADMIN`, `LEADER`, `MEMBER`, `READER`) | Query `?cursorId={snowflakeId}` *(optional `Long`; descending pagination, max 40 items)* | `200 OK` -> `List<ChannelResponse>` (`channelId` String, `name`, `description`, `status`, `createBy` Long) |
| `POST` | `/api/v1/teams/{teamId}/channels` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | `ACTIVE` team writer (`OWNER`, `ADMIN`, `LEADER`, `MEMBER`) | `CreateChannelRequest`: `name` (`@NotBlank`: `"Channel name cannot be blank"`), `description` (optional `String`) | `201 Created` *(empty body)* |
| `PUT` | `/api/v1/teams/{teamId}/channels/{channelId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | `ACTIVE` team writer who is **Channel Creator** OR **Team Admin** (`OWNER`/`ADMIN`) | `UpdateChannelRequest`: `name` (`@NotBlank`: `"Channel name cannot be blank"`), `description` (optional `String`) | `200 OK` *(empty body)* |
| `DELETE` | `/api/v1/teams/{teamId}/channels/{channelId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | `ACTIVE` team writer who is **Channel Creator** OR **Team Admin** (`OWNER`/`ADMIN`) | None | `204 No Content` *(empty body)* |

---

## 2. States, Roles & Glossary

### Channel Lifecycle Semantics (Soft-Delete Catalog Model)

Unlike the `Message` module (which uses Tombstone semantics where deleted records remain visible in timeline indexes with placeholder text), `Channel` follows **Soft-Delete Catalog Semantics**: once transitioned to `DELETED`, a channel is immediately removed from `TEAM_CHANNELS` (`ZREM`), excluded from MySQL index fallback queries (`c.status <> 'DELETED'`), filtered out of `ReadChannelService` responses, and treated as non-existent (`404 NOT_FOUND`) by `AccessGuard.requireChannelAccess`.

| Status (`EntityStatus`) | Description | Indexed in `TEAM_CHANNELS`? | Returned by `GET /channels`? | Mutable? |
| :--- | :--- | :---: | :---: | :---: |
| `DEFAULT` | Initial status assigned on channel creation (`CreateChannelService`) | Yes | Yes | Yes (`PUT` / `DELETE`) |
| `EDITED` | Assigned whenever `name` or `description` is modified (`UpdateChannelService`) | Yes | Yes | Yes (`PUT` / `DELETE`) |
| `DELETED` | Terminal soft-delete state (`DeleteChannelService`); cascades `CHANNEL_MSG_INDEX` eviction | **No** (`ZREM`) | **No** (excluded) | **No** (`409 CONFLICT`) |

### Team Role Capability Matrix

| Team Role (`TeamRole`) | List Channels (`GET`) | Create Channel (`POST`) | Update Own Channel (`PUT`) | Update Others' Channel (`PUT`) | Delete Own Channel (`DELETE`) | Delete Others' Channel (`DELETE`) |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: |
| `OWNER` | Allow | Allow | Allow | Allow | Allow | Allow |
| `ADMIN` | Allow | Allow | Allow | Allow | Allow | Allow |
| `LEADER` | Allow | Allow | Allow | Deny (`403`) | Allow | Deny (`403`) |
| `MEMBER` | Allow | Allow | Allow | Deny (`403`) | Allow | Deny (`403`) |
| `READER` | Allow | Deny (`403`) | Deny (`403`) | Deny (`403`) | Deny (`403`) | Deny (`403`) |
| Non-member / `PENDING` / `DELETED` | Deny (`403`) | Deny (`403`) | Deny (`403`) | Deny (`403`) | Deny (`403`) | Deny (`403`) |

### Channel Lifecycle State Machine

```mermaid
stateDiagram-v2
    [*] --> DEFAULT : POST /channels (CreateChannelService)
    DEFAULT --> EDITED : PUT /channels/:channelId (Creator or Team Admin)
    EDITED --> EDITED : PUT /channels/:channelId (Subsequent edit)
    DEFAULT --> DELETED : DELETE /channels/:channelId (Creator or Team Admin)
    EDITED --> DELETED : DELETE /channels/:channelId (Creator or Team Admin)
    DELETED --> [*] : Terminal Soft-Delete (Removed from TEAM_CHANNELS + Evict CHANNEL_MSG_INDEX)
```

### Redis Keyspace & Domain Glossary

| Artifact / Concept | Exact Identifier / Pattern | Details & Configuration |
| :--- | :--- | :--- |
| `RedisKey.TEAM_CHANNELS` | `peacockxt:team:%s:channels` | `ZSET` storing 19-digit zero-padded Snowflake IDs (`RedisCacheUtils.formatLexId` -> `%019d`, `score = 0.0`). Base TTL `7 days` + `[0..1799s]` random jitter (`RedisCacheUtils.addJitter`). Capped at `MAX_INDEX_SIZE = 500` (`ReadChannelService.CACHE_LIMIT = 500`, `PAGE_LIMIT = 40`). |
| `RedisKey.CHANNEL_INFO` | `peacockxt:channel:%s:info` | `VALUE` storing JSON-serialized `CacheChannel`. Base TTL `7 days` + `[0..1799s]` jitter. Batch-written via `RedisBatch.multiSetWithTtl` (pipelined chunks of `250`). |
| `RedisKey.CHANNEL_MSG_INDEX` *(cascade)* | `peacockxt:channel:%s:msg_index` | `ZSET` owned by `MessageRedisStore`; evicted via `messageRedisStore.evictChannelMessageIndex(channelId)` when a channel is soft-deleted. |
| `RedisKey.IK_LOG` | `peacockxt:ik:%s:%s:%s:%s` | `VALUE` (`userId`, `method`, `url`, `idempotencyKey`) managed by `TicketRedisStore` (fail-closed, `24 hours` TTL). Prevents duplicate mutations on `POST`, `PUT`, `DELETE`. |
| `TeamChannelRedisStore` | `infrastructure/cache/TeamChannelRedisStore.java` | Methods used by `channel`: `indexTeamChannel`, `removeChannelFromIndex`, `evictTeamChannelIndex`, `findChannelIdsBefore`, `cacheTeamChannelIndex`, `cacheChannel`, `findChannel`, `existsChannel`, `evictChannel`, `cacheChannels`, `findChannels`. |
| `CacheChannel` | `infrastructure/cache/models/CacheChannel.java` | Java 21 `record(Long channelId, String name, String description, String status, Long createBy, Long updateBy, LocalDateTime createAt, LocalDateTime updateAt, Long teamId)`. |
| `RedisLuaScripts.ZSET_ADD_IF_EXISTS` | Atomic Lua script | Checks `EXISTS KEYS[1] == 1`; if warm, executes `ZADD 0 ARGV[1]`, `ZREMRANGEBYRANK 0 -(MAX_INDEX_SIZE+1)` (`-501`), and `EXPIRE`; returns `0` (no-op) when cold to prevent partial-index poisoning. |
| MySQL Table & Index | `channel` / `idx_channel_team_id_status` | Composite index `(team_id, channel_id, status)` directly serves `ChannelRepository.findActiveChannelIdsByTeamIdBeforeCursor`. |
| Realtime Routing | `WebsocketDestination.TEAM` (`/topic/team.{teamId}`) | Published via `LocalEventDispatcher` to RabbitMQ `the.direct.exchange` on `afterCommit()`. Events: `CREATE_CHANNEL`, `UPDATE_CHANNEL`, `DELETE_CHANNEL` carrying `ChannelPayload` (`channelId` and `teamId` serialized as strings via `ToStringSerializer`, `@JsonInclude(NON_NULL)`). |

---

## 3. Main Flows (Happy Paths)

### 3.1 Create Channel (`POST /api/v1/teams/{teamId}/channels`)

```mermaid
sequenceDiagram
    participant Client
    participant Idemp as IdempotencyInterceptor
    participant Ctrl as ChannelController
    participant Svc as CreateChannelService
    participant Guard as AccessGuard
    participant DB as ChannelRepository
    participant Disp as LocalEventDispatcher
    participant Redis as TeamChannelRedisStore

    Client->>Idemp: POST /api/v1/teams/{teamId}/channels (X-Idempotency-Key, X-User-Id)
    Idemp->>Idemp: TicketRedisStore.acquireIdempotencyLock(IK_LOG, "STARTED")
    Idemp->>Ctrl: Forward validated request
    Ctrl->>Svc: createChannel(name, description, userId, teamId)
    Svc->>Guard: requireTeamWriter(userId, teamId)
    Guard-->>Svc: Verified ACTIVE non-READER CacheMembership
    Svc->>DB: save(Channel{snowflakeId, status="DEFAULT", teamRef})
    Svc->>Disp: dispatchToRabbitMQ(CREATE_CHANNEL -> /topic/team.{teamId})
    Svc->>Svc: Register TransactionSynchronization.afterCommit()
    Note over DB,Disp: MySQL Transaction Commits
    Disp-->>Disp: afterCommit -> publish CREATE_CHANNEL to RabbitMQ the.direct.exchange
    Svc-->>Redis: afterCommit -> indexTeamChannel (Lua ZSET_ADD_IF_EXISTS, trim -501)
    Svc-->>Redis: afterCommit -> cacheChannel (SET CHANNEL_INFO + 7d jitter)
    Ctrl-->>Idemp: 201 Created
    Idemp->>Idemp: saveIdempotencyStatus(IK_LOG, "201")
    Idemp-->>Client: 201 Created
```

1. `IdempotencyInterceptor` acquires an atomic `SETNX` lock in `TicketRedisStore` (`IK_LOG = "STARTED"`, 24h TTL), and Spring validates `@Valid CreateChannelRequest` (non-blank `name`).
2. `CreateChannelService.createChannel` invokes `accessGuard.requireTeamWriter(userId, teamId)` to verify the caller is authenticated, the parent team is active, and the caller holds an `ACTIVE` non-`READER` membership.
3. The service generates a 64-bit Snowflake `channelId`, attaches a lazy `Team` proxy via `teamRepository.getReferenceById(teamId)`, initializes `status = "DEFAULT"` with `createAt = updateAt = now` and `createBy = updateBy = userId`, and persists the `Channel` in MySQL.
4. `LocalEventDispatcher` stages a `CREATE_CHANNEL` event (`ChannelPayload` with `channelId`, `name`, `description`, `status`, `createAt`, `teamId`) routed to `/topic/team.{teamId}` for `afterCommit()` publication.
5. Once the database transaction commits, `afterCommit()` publishes the RabbitMQ event, runs `teamChannelRedisStore.indexTeamChannel` (Lua `ZSET_ADD_IF_EXISTS` — safely no-ops if `TEAM_CHANNELS` is cold, or inserts + trims to 500 + refreshes TTL if warm), and caches `CHANNEL_INFO` via `cacheChannel`.
6. `IdempotencyInterceptor.afterCompletion` overwrites `IK_LOG` with `"201"` and returns `201 Created`.

### 3.2 Cursor-Paginated Read Channels (`GET /api/v1/teams/{teamId}/channels`)

```mermaid
flowchart TD
    Start["GET /api/v1/teams/{teamId}/channels?cursorId=..."] --> Auth["AccessGuard.requireTeamMember(userId, teamId)"]
    Auth --> ZSetLookup["TeamChannelRedisStore.findChannelIdsBefore(teamId, cursorId, 40)"]
    ZSetLookup --> HasIdx{"Cached IDs non-empty?"}
    HasIdx -- "Yes (ZREVRANGE / ZREVRANGEBYLEX hit)" --> Hydrate["MGET CHANNEL_INFO via findChannels(ids)"]
    HasIdx -- "No (Cold index or beyond 500 window)" --> IsFirst{"cursorId == null?"}
    IsFirst -- "Yes (First page)" --> DbWarm["MySQL: findActiveChannelIdsByTeamIdBeforeCursor(teamId, Long.MAX_VALUE, 500)"]
    DbWarm --> WarmEmpty{"DB IDs empty?"}
    WarmEmpty -- "Yes" --> ReturnEmpty["Return 200 OK empty list"]
    WarmEmpty -- "No" --> WriteZSet["cacheTeamChannelIndex(teamId, dbIds) + slice top 40"]
    WriteZSet --> Hydrate
    IsFirst -- "No (Deep pagination)" --> DbDeep["MySQL: findActiveChannelIdsByTeamIdBeforeCursor(teamId, cursorId, 40)"]
    DbDeep --> DeepEmpty{"DB IDs empty?"}
    DeepEmpty -- "Yes" --> ReturnEmpty
    DeepEmpty -- "No" --> Hydrate
    Hydrate --> Pool["Build Map pool + compute missingIds"]
    Pool --> HasMiss{"missingIds non-empty?"}
    HasMiss -- "Yes" --> DbEntities["MySQL: channelRepository.findAllById(missingIds)"]
    DbEntities --> BatchCache["cacheChannels -> RedisBatch.multiSetWithTtl (chunks of 250)"]
    BatchCache --> Assemble["Reorder by channelIds + filter out status == DELETED"]
    HasMiss -- "No" --> Assemble
    Assemble --> Resp["Return 200 OK List of ChannelResponse"]
```

1. `ReadChannelService.readChannels` enforces `accessGuard.requireTeamMember(userId, teamId)`, allowing all `ACTIVE` team roles including `READER`.
2. `getChannelIds` queries `TEAM_CHANNELS` via `findChannelIdsBefore(teamId, cursorId, 40)`: executes `ZREVRANGE 0 39` when `cursorId == null`, or `ZREVRANGEBYLEX (-, (formatLexId(cursorId)] LIMIT 0 40` when paginating backward.
3. On index miss with `cursorId == null`, it queries up to `CACHE_LIMIT = 500` active channel IDs (`c.status <> 'DELETED'`) from MySQL using `idx_channel_team_id_status`, warms `TEAM_CHANNELS` (capped to 500 entries with 7-day + jitter TTL), and slices the top `40`. On index miss with `cursorId != null`, it queries `40` IDs `< cursorId` directly from MySQL without mutating the ZSET.
4. `getChannels` batch-fetches `CHANNEL_INFO` keys via Redis `MGET` into a `HashMap<Long, CacheChannel>` pool, queries only missing IDs via `channelRepository.findAllById(missingIds)`, and backfills Redis via `RedisBatch.multiSetWithTtl` (pipelined in chunks of 250).
5. Results are re-ordered to match the descending Snowflake ID sequence from step 2, defensively filtered to drop any `DELETED` channel, and mapped to `List<ChannelResponse>`.

### 3.3 Update Channel (`PUT /api/v1/teams/{teamId}/channels/{channelId}`)

```mermaid
sequenceDiagram
    participant Client
    participant Ctrl as ChannelController
    participant Svc as UpdateChannelService
    participant Guard as AccessGuard
    participant DB as ChannelRepository
    participant Disp as LocalEventDispatcher
    participant Redis as TeamChannelRedisStore

    Client->>Ctrl: PUT /api/v1/teams/{teamId}/channels/{channelId} (@Idempotent, @Valid)
    Ctrl->>Svc: updateChannel(channelId, name, description, userId, teamId)
    Svc->>Guard: requireTeamWriter(userId, teamId)
    Guard-->>Svc: CacheMembership (ACTIVE, non-READER)
    Svc->>DB: findById(channelId)
    Svc->>Svc: Verify team ownership, status != DELETED, Creator OR Team Admin
    Svc->>DB: save(Channel{name, description, status="EDITED", updateBy, updateAt})
    Svc->>Disp: dispatchToRabbitMQ(UPDATE_CHANNEL -> /topic/team.{teamId})
    Note over DB,Redis: MySQL Transaction Commits
    Disp-->>Disp: afterCommit -> publish UPDATE_CHANNEL to RabbitMQ
    Svc-->>Redis: afterCommit -> evictChannel(channelId) (safeInvalidate DEL CHANNEL_INFO)
    Ctrl-->>Client: 200 OK
```

1. After `@Idempotent` lock acquisition and `@Valid UpdateChannelRequest` validation, `UpdateChannelService` checks `accessGuard.requireTeamWriter(userId, teamId)`.
2. The service loads `Channel` from MySQL via `findById(channelId)` and verifies three invariants in order: existence & team ownership (`teamId.equals(channel.getTeamId())`), non-deleted status (`status != "DELETED"`), and permission (`userId == createBy` or `TeamRole.isTeamAdmin(membership.role())`).
3. It updates `name`, `description`, `updateBy = userId`, `updateAt = LocalDateTime.now()`, and transitions `status` to `EntityStatus.EDITED` (`"EDITED"`), saving to MySQL.
4. `LocalEventDispatcher` queues `UPDATE_CHANNEL` (`ChannelPayload` with `channelId`, `name`, `description`, `status="EDITED"`, `teamId`) to `/topic/team.{teamId}`.
5. On `afterCommit()`, `teamChannelRedisStore.evictChannel(channelId)` deletes `CHANNEL_INFO` via `safeInvalidate` (delegating to `RedisRetryManager` on transient Redis failure) so subsequent reads repopulate fresh state from MySQL.

### 3.4 Soft-Delete Channel & Cascade Eviction (`DELETE /api/v1/teams/{teamId}/channels/{channelId}`)

```mermaid
sequenceDiagram
    participant Client
    participant Ctrl as ChannelController
    participant Svc as DeleteChannelService
    participant Guard as AccessGuard
    participant DB as ChannelRepository
    participant Disp as LocalEventDispatcher
    participant ChRedis as TeamChannelRedisStore
    participant MsgRedis as MessageRedisStore

    Client->>Ctrl: DELETE /api/v1/teams/{teamId}/channels/{channelId} (@Idempotent)
    Ctrl->>Svc: deleteChannel(channelId, userId, teamId)
    Svc->>Guard: requireTeamWriter(userId, teamId)
    Guard-->>Svc: CacheMembership (ACTIVE, non-READER)
    Svc->>DB: findById(channelId)
    Svc->>Svc: Verify team ownership, status != DELETED, Creator OR Team Admin
    Svc->>DB: save(Channel{status="DELETED", updateBy, updateAt})
    Svc->>Disp: dispatchToRabbitMQ(DELETE_CHANNEL -> /topic/team.{teamId})
    Note over DB,MsgRedis: MySQL Transaction Commits
    Disp-->>Disp: afterCommit -> publish DELETE_CHANNEL to RabbitMQ
    Svc-->>ChRedis: afterCommit -> evictChannel(channelId) (DEL CHANNEL_INFO)
    Svc-->>ChRedis: afterCommit -> removeChannelFromIndex(teamId, channelId) (ZREM TEAM_CHANNELS)
    Svc-->>MsgRedis: afterCommit -> evictChannelMessageIndex(channelId) (DEL CHANNEL_MSG_INDEX)
    Ctrl-->>Client: 204 No Content
```

1. After `@Idempotent` lock acquisition, `DeleteChannelService` verifies `accessGuard.requireTeamWriter(userId, teamId)`.
2. The service loads `Channel` via `channelRepository.findById(channelId)` and verifies team ownership, non-deleted state, and Creator-or-Team-Admin authorization.
3. It sets `status = "DELETED"`, `updateBy = userId`, `updateAt = LocalDateTime.now()`, and persists the soft-delete to MySQL.
4. `LocalEventDispatcher` stages `DELETE_CHANNEL` (`ChannelPayload` with `channelId`, `teamId`, `status="DELETED"`) to `/topic/team.{teamId}`.
5. On `afterCommit()`, three `safeInvalidate` operations execute: `evictChannel(channelId)` (`DEL CHANNEL_INFO`), `removeChannelFromIndex(teamId, channelId)` (`ZREM TEAM_CHANNELS`), and cross-module `messageRedisStore.evictChannelMessageIndex(channelId)` (`DEL CHANNEL_MSG_INDEX`). Individual `MESSAGE_DATA` keys are not scanned and expire via their 7-day TTL while `AccessGuard` blocks access immediately.
6. The endpoint returns `204 No Content`.

---

## 4. Business Rules

### Authorization & Lifecycle Decision Flow

```mermaid
flowchart TD
    Req["Incoming Channel Request"] --> OpType{"Operation Type?"}
    OpType -- "GET Read" --> GuardRead["AccessGuard.requireTeamMember(userId, teamId)"]
    GuardRead -- "Fail" --> ErrAuth["401 / 400 / 404 / 403"]
    GuardRead -- "Pass (Any ACTIVE role)" --> ExecRead["Execute ReadChannelService"]

    OpType -- "POST / PUT / DELETE" --> GuardWrite["AccessGuard.requireTeamWriter(userId, teamId)"]
    GuardWrite -- "Fail (Non-member / PENDING / READER)" --> ErrWrite["401 / 400 / 404 / 403"]
    GuardWrite -- "Pass (ACTIVE Writer)" --> IsCreate{"Is POST Create?"}
    IsCreate -- "Yes" --> ExecCreate["Persist DEFAULT Channel + afterCommit Cache & Event"]
    IsCreate -- "No (PUT / DELETE)" --> LoadCh["channelRepository.findById(channelId)"]
    LoadCh --> ExistsTeam{"Channel exists AND teamId matches?"}
    ExistsTeam -- "No" --> Err404["404 NOT_FOUND: Channel not found in this team"]
    ExistsTeam -- "Yes" --> IsDeleted{"status == DELETED?"}
    IsDeleted -- "Yes" --> Err409["409 CONFLICT: Cannot update / already deleted"]
    IsDeleted -- "No" --> PermCheck{"userId == createBy OR OWNER / ADMIN?"}
    PermCheck -- "No" --> Err403["403 FORBIDDEN: Creator or team admin required"]
    PermCheck -- "Yes" --> ExecMut["Persist EDITED / DELETED + afterCommit Evictions & Event"]
```

### Rule Catalog

| Rule ID | Category | Specification |
| :--- | :--- | :--- |
| `BR-CH-01` | Validation | Both `CreateChannelRequest` and `UpdateChannelRequest` enforce `@NotBlank(message = "Channel name cannot be blank")` on `name`; `description` is optional and stored as MySQL `TEXT`. |
| `BR-CH-02` | Idempotency | All channel mutations (`POST`, `PUT`, `DELETE`) are annotated with `@Idempotent`. Missing `X-Idempotency-Key` or `X-User-Id` fails fast in `IdempotencyInterceptor` with `400`; concurrent duplicates return `409`; completed duplicates replay the stored HTTP status (`201`/`200`/`204`) from `IK_LOG` (24h TTL). Failed requests (`>= 400` or exception) delete `IK_LOG` so clients may retry. |
| `BR-CH-03` | Trust Boundary | `X-Membership-Id` header is optional and completely ignored by all channel services. Membership status (`ACTIVE`) and role are resolved authoritatively server-side via `AccessGuard`. |
| `BR-CH-04` | Read Authorization | `GET /channels` requires `AccessGuard.requireTeamMember(userId, teamId)`: caller must be authenticated (`userId > 0`), parent team must exist and not be `DELETED` (`404`), and caller must hold an `ACTIVE` membership (`PENDING`, `DELETED`, or non-member -> `403`). All roles including `READER` may read. |
| `BR-CH-05` | Write Authorization | `POST`, `PUT`, and `DELETE` require `AccessGuard.requireTeamWriter(userId, teamId)`, blocking `READER` memberships with `403 FORBIDDEN` (`"Readers do not have write permission"`). |
| `BR-CH-06` | Cross-Team IDOR Prevention | `UpdateChannelService` and `DeleteChannelService` load the channel by `channelId` and enforce `teamId.equals(channel.getTeamId())`. Requests referencing a channel from another team return `404 NOT_FOUND` (`"Channel not found in this team"`), avoiding cross-team existence disclosure. |
| `BR-CH-07` | Soft-Delete Immutability | Modifying or deleting a channel whose `status` equals `EntityStatus.DELETED` is rejected with `409 CONFLICT` (`"Cannot update a deleted channel"` on `PUT`; `"Channel is already deleted"` on `DELETE`). |
| `BR-CH-08` | Creator vs. Admin ABAC | Updating or deleting a channel requires either `userId.equals(channel.getCreateBy())` OR `TeamRole.isTeamAdmin(membership.role())` (`OWNER` or `ADMIN`). Non-creator `LEADER`/`MEMBER` callers receive `403 FORBIDDEN`. |
| `BR-CH-09` | Lifecycle Status Values | Channel creation sets `status = "DEFAULT"`; channel updates set `status = "EDITED"` (not `"UPDATED"`); channel soft-deletes set `status = "DELETED"`. |
| `BR-CH-10` | Cold-Cache Guard (Lua) | On channel creation, `TeamChannelRedisStore.indexTeamChannel` executes `RedisLuaScripts.ZSET_ADD_IF_EXISTS` inside `afterCommit()`. If `TEAM_CHANNELS` does not exist in Redis, the script is a no-op so cold reads trigger a full 500-item MySQL warm-up instead of seeing a single-item partial index. |
| `BR-CH-11` | Index Window & Pagination | `TEAM_CHANNELS` ZSET stores 19-digit zero-padded Snowflake IDs (`%019d`, `score = 0.0`), capped at `MAX_INDEX_SIZE = 500` (`ZREMRANGEBYRANK 0 -501`). Page size is `40`. Deep pagination (`cursorId != null`) missing Redis falls back to MySQL for `40` rows without mutating the ZSET. |
| `BR-CH-12` | Update Cache-Aside Eviction | On update `afterCommit()`, `UpdateChannelService` deletes `CHANNEL_INFO` (`safeInvalidate`) instead of writing through, preventing concurrent read/write races from pinning stale cache values. |
| `BR-CH-13` | Delete Cascade Cleanup | On delete `afterCommit()`, `DeleteChannelService` executes three `safeInvalidate` calls: `evictChannel(channelId)`, `removeChannelFromIndex(teamId, channelId)`, and cross-module `messageRedisStore.evictChannelMessageIndex(channelId)`. Individual `MESSAGE_DATA` keys expire naturally via 7-day TTL while `AccessGuard.requireChannelAccess` immediately rejects access to `DELETED` channels (`404`). |
| `BR-CH-14` | Transactional Atomicity & Resilience | All Redis writes/evictions and RabbitMQ `LocalEventDispatcher` broadcasts execute strictly inside `TransactionSynchronization.afterCommit()`. Redis failures trip `RedisOperationGuard` (5 consecutive failures -> 15s open circuit); reads fall back to MySQL, writes skip retry to avoid stale overwrites, and invalidations enqueue into `RedisRetryManager` (max queue 5,000, 3 retries every 5s). |

---

## 5. Edge Cases & Error Handling

| Scenario | Trigger / Condition | Rule Ref | HTTP Status | Error Code | Exact Message & System Behavior |
| :--- | :--- | :--- | :---: | :--- | :--- |
| Blank or null channel name | `name` is null, empty, or whitespace in `POST`/`PUT` body | `BR-CH-01` | `400` | `VALIDATION_ERROR` | `"Channel name cannot be blank"` (handled by `GlobalExceptionHandler.handleValidationException`). |
| Missing `X-Idempotency-Key` | Absent/blank header on `POST`, `PUT`, or `DELETE` | `BR-CH-02` | `400` | *(plain text)* | `IdempotencyInterceptor` aborts before controller with plain body `"Missing X-Idempotency-Key header"`. |
| Missing `X-User-Id` on mutation | Absent/blank header on `@Idempotent` endpoint | `BR-CH-02` | `400` | *(plain text)* | `IdempotencyInterceptor` aborts before controller with plain body `"Missing X-UserId header"`. |
| Missing `X-User-Id` on `GET` | Absent `X-User-Id` header on `GET /channels` | `BR-CH-04` | `400` | `VALIDATION_ERROR` | Spring `MissingRequestHeaderException` handled by `GlobalExceptionHandler.handleBadRequestBinding`. |
| Invalid `X-User-Id` (`<= 0`) | Header present as `0` or negative `Long` | `BR-CH-04` | `401` | `UNAUTHORIZED` | `"User authentication is required"` from `AccessGuard.requireAuthenticatedUserId`. |
| Invalid `teamId` (`<= 0`) | Path variable `teamId <= 0` | `BR-CH-04` | `400` | `VALIDATION_ERROR` | `"Valid team ID is required"` from `AccessGuard.requireActiveTeam`. |
| Concurrent duplicate mutation | Same `(userId, method, url, X-Idempotency-Key)` while `IK_LOG == "STARTED"` | `BR-CH-02` | `409` | *(plain text)* | `IdempotencyInterceptor` blocks request with `"Request is already in progress"`. |
| Replayed completed mutation | Same idempotency key within 24h after success | `BR-CH-02` | `201` / `200` / `204` | *(none)* | Replays cached HTTP status code directly without re-executing service or emitting duplicate events. |
| Non-existent or deleted team | Parent team missing or `team.status == "DELETED"` | `BR-CH-04` | `404` | `NOT_FOUND` | `"Team not found"` from `AccessGuard.requireActiveTeam`. |
| Non-member / `PENDING` / `DELETED` membership | Caller lacks `ACTIVE` membership in `teamId` | `BR-CH-03`, `BR-CH-04` | `403` | `FORBIDDEN` | `"You are not a member of this team"`, `"Your membership is pending approval"`, or `"You are not an active member of this team"`. |
| `READER` attempts create/update/delete | `ACTIVE` member with role `READER` calls `POST`/`PUT`/`DELETE` | `BR-CH-05` | `403` | `FORBIDDEN` | `"Readers do not have write permission"` from `AccessGuard.requireTeamWriter`. |
| Cross-team IDOR or unknown `channelId` | `channel == null` or `!teamId.equals(channel.getTeamId())` on `PUT`/`DELETE` | `BR-CH-06` | `404` | `NOT_FOUND` | `"Channel not found in this team"`. |
| Update deleted channel | `PUT` targeting channel with `status == "DELETED"` | `BR-CH-07` | `409` | `CONFLICT` | `"Cannot update a deleted channel"`. |
| Double delete channel | `DELETE` targeting channel with `status == "DELETED"` | `BR-CH-07` | `409` | `CONFLICT` | `"Channel is already deleted"`. |
| Non-creator `MEMBER`/`LEADER` edits channel | `userId != channel.createBy` and role is not `OWNER`/`ADMIN` on `PUT` | `BR-CH-08` | `403` | `FORBIDDEN` | `"Only channel creator or team admin can update this channel"`. |
| Non-creator `MEMBER`/`LEADER` deletes channel | `userId != channel.createBy` and role is not `OWNER`/`ADMIN` on `DELETE` | `BR-CH-08` | `403` | `FORBIDDEN` | `"Only channel creator or team admin can delete this channel"`. |
| Empty team or end of cursor pagination | No active channels exist or none have `channelId < cursorId` | `BR-CH-11` | `200` | *(none)* | Returns `[]` cleanly without caching an empty ZSET. |
| Cold `TEAM_CHANNELS` ZSET during create | New channel created while `TEAM_CHANNELS` is absent in Redis | `BR-CH-10` | `201` | *(none)* | Lua `ZSET_ADD_IF_EXISTS` returns `0` (no-op); `CHANNEL_INFO` is still cached; next first-page read warms up to 500 IDs from MySQL. |
| Redis outage / circuit open | `RedisOperationGuard` opens for 15s after 5 consecutive failures | `BR-CH-14` | `200` / `201` / `204` | *(none)* | `GET` reads fall back transparently to MySQL; `safeWrite` cache warming skips cleanly; `safeInvalidate` evictions enqueue in `RedisRetryManager` (up to 3 retries every 5s). Note: `@Idempotent` `TicketRedisStore` is fail-closed and throws `500 INTERNAL_ERROR` if Redis is unreachable. |
| Database rollback on write error | Exception thrown inside `@Transactional` before commit | `BR-CH-14` | `500` / `409` | `INTERNAL_ERROR` / `CONFLICT` | `afterCommit()` hooks never execute (no phantom Redis entries or WebSocket events); `IdempotencyInterceptor` deletes `IK_LOG`. |
