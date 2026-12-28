# Module: Private Session (`privatesession`)

> **Scope:** 1-on-1 direct-message conversation sessions with canonical user-pair ordering (`connector_id = min(u1, u2)`, `receiver_id = max(u1, u2)`), single-session uniqueness enforcement, dual-participant Redis ZSet inbox indexing (`MAX_INDEX_SIZE = 1,000`), Map-pool batch hydration, and cached participant lookup powering Direct Messages, Private Storage, and WebSocket handshakes.

| Layer | Class | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/PrivateSessionController.java` | Exposes `GET /api/v1/users/me/private-sessions`, `GET /api/v1/users/me/private-sessions/with/{targetUserId}`, and `@Idempotent` `POST /api/v1/private-sessions` |
| Write Service | `service/privatesession/CreatePrivateSession.java` | Validates caller/target liveness, blocks self-DM, normalizes canonical `(min, max)` pair, persists session, and updates Redis after commit |
| Read Service | `service/privatesession/ReadPrivateSession.java` | Serves full user inbox (ZSet + Map-pool batch hydration) and O(1) partner pair lookup (`getSinglePrivateSessionByUser`) |
| Pure Provider | `service/provider/PrivateSessionProvider.java` | Read-only cache-aside `findById(sessionId)`, batch `findByIds(sessionIds)`, and `toCachePrivateSession` mapper consumed by `AccessGuard` |
| Access Guard | `security/guard/AccessGuard.java` | Enforces `requireActiveCaller`, `requireActiveTargetUser`, `requireSessionParticipant`, and batch session checks (`requireBatchResourceAccess`) |
| Redis Store | `infrastructure/cache/PrivateSessionRedisStore.java` | Manages `USER_INBOX_INDEX` ZSET (`MAX_INDEX_SIZE = 1,000`) and `PRIVATE_SESSION_INFO` VALUE via `RedisLuaScripts`, `RedisBatch`, and `RedisOperationGuard` |
| Cache Model | `infrastructure/cache/models/CachePrivateSession.java` | Java 21 `record` mirroring `private_session` columns (`id`, `connectorId`, `receiverId`, `createAt`, `status`, `createBy`) |
| Request / Response DTOs | `CreatePrivateSessionRequest.java`, `PrivateSessionResponse.java` | Validated creation payload (`@NotNull targetUserId`) and partner-oriented response (`privateSessionId`, `partnerId`) |
| Repository | `repository/implementation/PrivateSessionRepository.java` | JPA queries `findSessionIdsByUserId`, `findByConnectorIdAndReceiverId`, plus inherited `findById`, `findAllById`, `save` |
| Entity | `models/PrivateSession.java` | MySQL `private_session` table with `UNIQUE (connector_id, receiver_id)`, `idx_connector_receiver`, and `idx_receiver` |

---

## 1. Overview & Actors

The Private Session module manages the lifecycle and discovery of 1-on-1 direct-message rooms between any two active users in PeacockXTR, independent of team boundaries. To guarantee that at most one private session ever exists between two users `{A, B}` regardless of who initiates it, the module enforces canonical user-pair normalization (`min(A, B)`, `max(A, B)`) in both service logic and MySQL unique constraints while maintaining reverse-chronological per-user inbox indexes in Redis.

**Allowed Actors:**
- **Active Authenticated Users (`UserStatus` NOT in `{BANNED, DELETED, SUSPENDED, INACTIVE}`):** May list their own private session inbox, look up an existing session with another active user, and create a new 1-on-1 session with any other active user (self-sessions are forbidden).
- **Session Participants (`userId == connectorId || userId == receiverId`):** Verified downstream via `AccessGuard.requireSessionParticipant` (backed by `PrivateSessionProvider`) to read/write Direct Messages, upload/download `DM_FILE` private attachments, and subscribe to `/topic/session.{sessionId}` WebSocket streams.
- **Automated System Actors:**
  - **`IdempotencyInterceptor`:** Deduplicates retried `POST /api/v1/private-sessions` requests via `IK_LOG` (`24h` TTL).
  - **`RedisRetryManager`:** Retries failed invalidations when `RedisOperationGuard` trips (note: cache writes intentionally fail-open without queued retries to avoid stale resurrection).

### REST API Entry-Point Inventory

| Method / Protocol | Path | `@Idempotent` | Required Headers / Params | Allowed Actors | Request & Constraints | Success Response |
| :--- | :--- | :---: | :--- | :--- | :--- | :--- |
| `GET` (REST) | `/api/v1/users/me/private-sessions` | No | `X-User-Id` (`Long`) | Active Caller | None (returns cached inbox up to `1,000` newest sessions, or full DB list on cold miss while caching top `1,000`) | `200 OK` -> `List<PrivateSessionResponse>` (`privateSessionId`, `partnerId`) |
| `GET` (REST) | `/api/v1/users/me/private-sessions/with/{targetUserId}` | No | `X-User-Id` (`Long`), path `targetUserId` (`Long > 0`) | Active Caller (Target must be Active User) | None | `200 OK` -> `PrivateSessionResponse(privateSessionId, partnerId)` |
| `POST` (REST) | `/api/v1/private-sessions` | **Yes** | `X-Idempotency-Key`, `X-User-Id` (`Long`) | Active Caller | JSON `CreatePrivateSessionRequest(@NotNull targetUserId)` (`targetUserId > 0`, `!= caller`, active target, no existing pair) | `201 Created` (empty body) |

---

## 2. States, Roles & Glossary

### Session Statuses, User Statuses & Participant Roles

| Category | Value | Source Enum / Field | Meaning & Behavior |
| :--- | :--- | :--- | :--- |
| Session Status | `DEFAULT` | `EntityStatus.DEFAULT` | Active 1-on-1 private session created by `CreatePrivateSession`. Permitted for Direct Messages, `DM_FILE` attachments, and WebSocket `PRIVATE_SESSION` connections. |
| Session Status | `DELETED` | `EntityStatus.DELETED` | Defensive terminal state checked by `AccessGuard.requireSessionParticipant` and `AccessGuard.requireBatchResourceAccess` (returns `404 NOT_FOUND` `"Private session not found"`). No public REST delete endpoint is currently exposed. |
| Participant Role | `connectorId` | `PrivateSession.connectorId` | Canonical **smaller** user ID (`Math.min(u1, u2)`). Stored as the first column of `UNIQUE (connector_id, receiver_id)`. |
| Participant Role | `receiverId` | `PrivateSession.receiverId` | Canonical **larger** user ID (`Math.max(u1, u2)`). Stored as the second column of `UNIQUE (connector_id, receiver_id)` and indexed separately via `idx_receiver`. |
| Audit Actor | `createBy` | `PrivateSession.createBy` | Original caller's `X-User-Id` who initiated `POST /api/v1/private-sessions` (preserved even when caller is the larger ID). |
| Allowed User Status | `ACTIVE`, `DEFAULT` | `UserStatus` | Non-blocked user accounts permitted as caller or target user. |
| Blocked User Status | `INACTIVE`, `SUSPENDED`, `BANNED`, `DELETED` | `UserStatus.isBlocked` | Rejected by `AccessGuard.requireActiveCaller` and `requireActiveTargetUser` (`403 FORBIDDEN`). |

### Private Session & Inbox Cache Lifecycle State Machine

```mermaid
stateDiagram-v2
    [*] --> NonExistent: Pair (u1, u2) has no session row
    NonExistent --> Active_DEFAULT: POST /api/v1/private-sessions (canonical min/max saved)
    note right of Active_DEFAULT
        DB: status='DEFAULT', connectorId=min(u1,u2), receiverId=max(u1,u2)
        afterCommit():
        1. Lua ZSET_ADD_IF_EXISTS on USER_INBOX_INDEX(u1) and USER_INBOX_INDEX(u2)
        2. SET PRIVATE_SESSION_INFO(sessionId) [TTL 7d + jitter]
    end note

    Active_DEFAULT --> Active_DEFAULT: GET inbox / partner lookup / DM access (warms cold cache keys)
    Active_DEFAULT --> Defensive_DELETED: Administrative or future soft-delete (status='DELETED')
    note right of Defensive_DELETED
        AccessGuard rejects DM/Storage/WS access with 404 Not Found.
        PrivateSessionRedisStore.evictSession(sessionId) available for invalidation.
    end note
```

### Redis Keyspace, Cache Models, MySQL Schema & Event Glossary

| Artifact / Key | Exact Pattern / Name | Type / Structure | TTL / Capacity / Constraints | Owner / Class |
| :--- | :--- | :--- | :--- | :--- |
| `RedisKey.USER_INBOX_INDEX` | `peacockxt:user:{userId}:inbox` | Redis `ZSET` (`String` `%019d` zero-padded Snowflake ID, `score = 0.0`) | `7 days` + `0..1,799s` jitter; capped at `MAX_INDEX_SIZE = 1,000` (`trimStop = -1001`) | `PrivateSessionRedisStore` (`stringRedisTemplate`) |
| `RedisKey.PRIVATE_SESSION_INFO` | `peacockxt:private_session:{sessionId}:info` | Redis `VALUE` (JSON `CachePrivateSession`) | `7 days` + `0..1,799s` jitter | `PrivateSessionRedisStore` (`privateSessionRedisTemplate`) |
| `RedisKey.IK_LOG` | `peacockxt:ik:{userId}:{method}:{url}:{idempotencyKey}` | Redis `VALUE` (`"STARTED"` or HTTP status code) | `24 hours` | `TicketRedisStore` + `IdempotencyInterceptor` |
| `RedisLuaScripts.ZSET_ADD_IF_EXISTS` | Centralized Lua script | Atomic `EXISTS` -> `ZADD 0 %019d` -> `ZREMRANGEBYRANK 0 -1001` -> `EXPIRE` | Returns `1` if warm index updated, `0` no-op if cold (anti-poisoning) | `RedisLuaScripts`, called by `PrivateSessionRedisStore.indexSessionForParticipants` |
| `CachePrivateSession` | Java 21 `record` | `(Long id, Long connectorId, Long receiverId, LocalDateTime createAt, String status, Long createBy)` | 1:1 flat mirror of `private_session` | `infrastructure/cache/models/CachePrivateSession.java` |
| `PrivateSessionResponse` | REST Response DTO | `(Long privateSessionId, Long partnerId)` | `partnerId` dynamically computed relative to caller | `dto/response/PrivateSessionResponse.java` |
| MySQL `private_session` | Table `private_session` | Columns: `id` (PK Snowflake), `connector_id` (`NOT NULL`), `receiver_id` (`NOT NULL`), `create_at`, `status`, `create_by` | `UNIQUE (connector_id, receiver_id)`, `INDEX idx_connector_receiver (connector_id, receiver_id)`, `INDEX idx_receiver (receiver_id)` | `models/PrivateSession.java`, `PrivateSessionRepository.java` |
| Realtime Events | None published | `PrivateSessionPayload` exists as reserved DTO (`id`, `connectorId`, `receiverId`, `status`) | `CreatePrivateSession` does **not** dispatch to RabbitMQ/WebSocket | `dto/event/PrivateSessionPayload.java` *(unused)* |

---

## 3. Main Flows (Happy Paths)

### 3.1 Create Private Session (Canonical Pair + Dual-Inbox Lua ZSet Indexing)

```mermaid
sequenceDiagram
    participant C as Client (Initiator)
    participant IDEM as IdempotencyInterceptor
    participant CTRL as PrivateSessionController
    participant SVC as CreatePrivateSession
    participant AG as AccessGuard
    participant DB as MySQL (private_session)
    participant STORE as PrivateSessionRedisStore (Redis)

    C->>IDEM: POST /api/v1/private-sessions (+ X-Idempotency-Key, X-User-Id, {targetUserId})
    IDEM->>IDEM: SETNX IK_LOG = "STARTED" (TTL 24h)
    IDEM->>CTRL: Forward validated request (@Valid)
    CTRL->>SVC: createPrivateSession(receiverId=targetUserId, connectorId=X-User-Id) [@Transactional]
    SVC->>AG: requireActiveCaller(connectorId)
    SVC->>AG: requireActiveTargetUser(receiverId)
    SVC->>SVC: Check !connectorId.equals(receiverId) (400 if self-DM)
    SVC->>SVC: Canonicalize smallerId = min(u1, u2), largerId = max(u1, u2)
    SVC->>DB: findByConnectorIdAndReceiverId(smallerId, largerId)
    Note over SVC,DB: Must be empty (409 "Private session already exists" if present)
    SVC->>DB: save(PrivateSession: Snowflake ID, connectorId=smallerId, receiverId=largerId, createBy=caller, status="DEFAULT")
    SVC->>SVC: Register TransactionSynchronization.afterCommit()
    Note over DB,STORE: MySQL transaction commits
    SVC->>STORE: indexSessionForParticipants(receiverId, connectorId, sessionId)
    STORE->>STORE: Lua ZSET_ADD_IF_EXISTS on peacockxt:user:{receiverId}:inbox (cap 1000)
    STORE->>STORE: Lua ZSET_ADD_IF_EXISTS on peacockxt:user:{connectorId}:inbox (cap 1000)
    SVC->>STORE: cacheSession(CachePrivateSession) -> SET PRIVATE_SESSION_INFO (TTL 7d + jitter)
    CTRL-->>IDEM: 201 Created
    IDEM->>IDEM: Persist IK_LOG = "201" (TTL 24h)
    IDEM-->>C: 201 Created
```

1. `IdempotencyInterceptor` locks `IK_LOG` (`SETNX`, `24h` TTL) and `@Valid` ensures `CreatePrivateSessionRequest.targetUserId` is non-null.
2. Inside `@Transactional`, `CreatePrivateSession` verifies both users via `AccessGuard.requireActiveCaller(connectorId)` and `AccessGuard.requireActiveTargetUser(receiverId)`, then rejects self-DM attempts (`connectorId.equals(receiverId)`).
3. The service normalizes `smallerId = Math.min(receiverId, connectorId)` and `largerId = Math.max(receiverId, connectorId)` and checks `findByConnectorIdAndReceiverId(smallerId, largerId)` to fail fast with `409 CONFLICT` on duplicates.
4. A new `PrivateSession` with a Snowflake ID, `status = "DEFAULT"`, `createBy = caller`, and `createAt = now` is saved into MySQL (guarded by `UNIQUE (connector_id, receiver_id)` against concurrent races).
5. Strictly on `afterCommit()`, `PrivateSessionRedisStore.indexSessionForParticipants` runs `RedisLuaScripts.ZSET_ADD_IF_EXISTS` on **both** participants' `USER_INBOX_INDEX` ZSETs (appending `%019d` at `score = 0.0`, trimming oldest beyond `1,000`, and refreshing `7d + jitter` TTL only if the inbox key is already warm).
6. Finally, `cacheSession` writes `PRIVATE_SESSION_INFO` (`7d + jitter` TTL), and the controller responds with `201 Created`.

### 3.2 Read User Inbox (ZSet Index + Map-Pool Batch Hydration)

```mermaid
flowchart TD
    REQ["GET /api/v1/users/me/private-sessions (Header: X-User-Id)"] --> GUARD["AccessGuard.requireActiveCaller(userId)"]
    GUARD --> ZGET["PrivateSessionRedisStore.findUserInboxSessionIds(userId) [ZREVRANGE 0 -1]"]
    ZGET -->|"Hit (non-empty Long Set)"| MGET["PrivateSessionRedisStore.findSessions(ids) [MGET PRIVATE_SESSION_INFO]"]
    ZGET -->|"Miss / Empty / Circuit Open"| DBIDX["PrivateSessionRepository.findSessionIdsByUserId(userId) [ORDER BY id DESC]"]
    DBIDX -->|"Empty"| EMPTY["200 OK: []"]
    DBIDX -->|"Non-empty"| WARMIDX["PrivateSessionRedisStore.cacheUserInboxIndex(userId, ids) [ZADD + ZREMRANGEBYRANK 0 -1001 + EXPIRE]"]
    WARMIDX --> MGET
    MGET --> POOL["Build HashMap pool (sessionId -> CachePrivateSession) & collect missingIds"]
    POOL --> MISS{"missingIds empty?"}
    MISS -->|"No"| DBENT["PrivateSessionRepository.findAllById(missingIds)"]
    DBENT --> PIPE["PrivateSessionRedisStore.cacheSessions(toCache) [RedisBatch pipelined SETEX chunks of 250]"]
    PIPE --> REORDER["Reassemble CachePrivateSession list preserving descending ID order"]
    MISS -->|"Yes"| REORDER
    REORDER --> PARTNER["Compute partnerId = (connectorId == userId ? receiverId : connectorId)"]
    PARTNER --> RESP["200 OK: PrivateSessionResponse list"]
```

1. `ReadPrivateSession.getPrivateSessionByUser` validates caller liveness via `AccessGuard.requireActiveCaller(userId)`.
2. `getPrivateSessionIds` fetches the user's `USER_INBOX_INDEX` ZSet in reverse lexicographical order (`ZREVRANGE 0 -1`), placing the newest Snowflake session IDs first.
3. On a Redis miss or empty ZSet, it queries `PrivateSessionRepository.findSessionIdsByUserId(userId)` (`WHERE connectorId = :userId OR receiverId = :userId ORDER BY id DESC`) and warms `USER_INBOX_INDEX` via `cacheUserInboxIndex` (trimming beyond `MAX_INDEX_SIZE = 1,000`).
4. `getPrivateSessionByIds` executes a single batch `MGET` (`findSessions`), populates a `HashMap` pool, queries MySQL `findAllById(missingIds)` strictly for cache misses, and backfills Redis via pipelined `SETEX` (`RedisBatch.multiSetWithTtl`, chunks of `250`, `7d + jitter` TTL).
5. The service reconstructs the session list in the exact descending order of `indexes` and resolves `partnerId` dynamically for each session (`connectorId.equals(userId) ? receiverId : connectorId`).

### 3.3 Read Single Private Session with Target User (O(1) Pair Lookup)

```mermaid
sequenceDiagram
    participant C as Client
    participant CTRL as PrivateSessionController
    participant SVC as ReadPrivateSession
    participant AG as AccessGuard
    participant DB as MySQL (private_session)
    participant STORE as PrivateSessionRedisStore (Redis)

    C->>CTRL: GET /api/v1/users/me/private-sessions/with/{targetUserId} (+ X-User-Id)
    CTRL->>SVC: getSinglePrivateSessionByUser(userId, targetId)
    SVC->>AG: requireActiveCaller(userId)
    SVC->>AG: requireActiveTargetUser(targetId)
    SVC->>SVC: Canonicalize smallerId = min(userId, targetId), largerId = max(userId, targetId)
    SVC->>DB: findByConnectorIdAndReceiverId(smallerId, largerId) [O(1) UNIQUE index]
    alt Not found
        SVC-->>C: 404 NOT_FOUND ("Private session not found")
    else Found
        SVC->>STORE: cacheSession(toCachePrivateSession(foundSession)) [SET PRIVATE_SESSION_INFO]
        SVC-->>C: 200 OK PrivateSessionResponse(privateSessionId, partnerId=targetId)
    end
```

1. `ReadPrivateSession.getSinglePrivateSessionByUser` enforces both `requireActiveCaller(userId)` and `requireActiveTargetUser(targetId)`.
2. It normalizes `(smallerId, largerId)` using `Math.min` and `Math.max`.
3. Because Redis keys `PRIVATE_SESSION_INFO` by `sessionId` rather than by user pair, the service executes a direct O(1) MySQL lookup against `UNIQUE (connector_id, receiver_id)` via `findByConnectorIdAndReceiverId`.
4. If absent, it throws `404 NOT_FOUND` (`"Private session not found"`); if found, it warms `PRIVATE_SESSION_INFO` in Redis and returns `PrivateSessionResponse(foundSession.getId(), targetId)`.

---

## 4. Business Rules

| Rule ID | Category | Rule Specification (Verified Directly from Source) | Enforcing Class |
| :--- | :--- | :--- | :--- |
| `BR-PS-01` | Identity & Liveness | Every endpoint MUST verify caller authenticity and active account status via `AccessGuard.requireActiveCaller(userId)` (`401` if `<= 0` or missing in DB; `403` if status in `{BANNED, DELETED, SUSPENDED, INACTIVE}`). Partner-scoped operations (`createPrivateSession`, `getSinglePrivateSessionByUser`) MUST also enforce `AccessGuard.requireActiveTargetUser(targetId)` (`400` if `<= 0`, `404` if missing, `403` if blocked). | `CreatePrivateSession`, `ReadPrivateSession`, `AccessGuard` |
| `BR-PS-02` | Self-DM Prohibition | A user MUST NOT create a private session with themselves. `CreatePrivateSession` explicitly checks `connectorId.equals(receiverId)` and throws `400 VALIDATION_ERROR` (`"Cannot create a private session with yourself"`). | `CreatePrivateSession` |
| `BR-PS-03` | Canonical Pair Ordering | Every persisted and queried session pair MUST normalize `connectorId = Math.min(u1, u2)` and `receiverId = Math.max(u1, u2)` so `{A, B}` and `{B, A}` always map to the exact same unique key. The original initiator's user ID is preserved in `createBy`. | `CreatePrivateSession`, `ReadPrivateSession` |
| `BR-PS-04` | Pair Uniqueness | At most one `PrivateSession` row may exist per unordered pair `{u1, u2}`. Enforced by an upfront `findByConnectorIdAndReceiverId` check (`409 CONFLICT`) and backed by MySQL `UNIQUE (connector_id, receiver_id)` against concurrent cross-initiation races. | `CreatePrivateSession`, `PrivateSession`, `GlobalExceptionHandler` |
| `BR-PS-05` | Request Validation | `CreatePrivateSessionRequest.targetUserId` MUST be non-null (`@NotNull(message = "Target user ID is required")`), validated via `@Valid` before service invocation. | `PrivateSessionController`, `CreatePrivateSessionRequest` |
| `BR-PS-06` | Anti-Poisoning Dual-Inbox Indexing | On `CreatePrivateSession` DB commit (`afterCommit()`), `PrivateSessionRedisStore.indexSessionForParticipants` MUST invoke `RedisLuaScripts.ZSET_ADD_IF_EXISTS` on both participants' `USER_INBOX_INDEX` keys (`score = 0.0`, `%019d` lex ID, trim `0..-1001`, TTL `7d + 0..1,799s` jitter). Cold inbox keys MUST remain uncreated so a write never leaves a 1-item partial inbox in Redis. | `CreatePrivateSession`, `PrivateSessionRedisStore`, `RedisLuaScripts` |
| `BR-PS-07` | Inbox Cap & Ordering | `USER_INBOX_INDEX` stores zero-padded 19-digit Snowflake IDs with uniform `score = 0.0` so Redis sorts purely lexicographically; `findUserInboxSessionIds` reads `ZREVRANGE 0 -1` (newest session IDs first) and `cacheUserInboxIndex` trims to at most `MAX_INDEX_SIZE = 1,000` entries. | `PrivateSessionRedisStore`, `RedisCacheUtils` |
| `BR-PS-08` | Batch Hydration & Order Preservation | `ReadPrivateSession.getPrivateSessionByIds` and `PrivateSessionProvider.findByIds` MUST batch-load from Redis via `MGET` (`findSessions`), fall back to MySQL `findAllById` only for missing IDs, write back via pipelined `SETEX` (`RedisBatch.multiSetWithTtl`, chunks of `250`), and preserve the original descending inbox order. | `ReadPrivateSession`, `PrivateSessionProvider`, `PrivateSessionRedisStore`, `RedisBatch` |
| `BR-PS-09` | Partner Resolution | `PrivateSessionResponse.partnerId` MUST always represent the *other* user relative to the caller (`connectorId.equals(userId) ? receiverId : connectorId`). | `ReadPrivateSession` |
| `BR-PS-10` | Downstream Participant Guard | `AccessGuard.requireSessionParticipant(userId, sessionId)` (and `requireBatchResourceAccess`) MUST resolve sessions via `PrivateSessionProvider.findById` / `findByIds` (using `PrivateSessionRedisStore.findSession` single lookup), reject missing or `DELETED` sessions with `404 NOT_FOUND`, and reject any user where `userId != connectorId && userId != receiverId` with `403 FORBIDDEN`. | `AccessGuard`, `PrivateSessionProvider`, `PrivateSessionRedisStore` |
| `BR-PS-11` | HTTP Idempotency | `POST /api/v1/private-sessions` MUST carry `@Idempotent`, enforcing `X-Idempotency-Key` + `X-User-Id` deduplication via `IdempotencyInterceptor` (`IK_LOG`, `24h` TTL). Failed requests (`>= 400` or exception) delete `IK_LOG` so clients may retry safely. | `PrivateSessionController`, `IdempotencyInterceptor` |
| `BR-PS-12` | No Realtime Broadcast | `CreatePrivateSession` does NOT publish RabbitMQ or WebSocket events. Clients discover sessions via `GET /api/v1/users/me/private-sessions` or `GET /api/v1/users/me/private-sessions/with/{targetUserId}`. | `CreatePrivateSession` |
| `BR-PS-13` | Redis Circuit Breaker | All `PrivateSessionRedisStore` operations execute through `RedisOperationGuard`: reads (`findSession`, `findSessions`, `findUserInboxSessionIds`) fail open to MySQL; writes (`cacheSession`, `cacheSessions`, `cacheUserInboxIndex`, `indexSessionForParticipants`) fail open without retry queuing; `evictSession` delegates failures to `RedisRetryManager`. | `PrivateSessionRedisStore`, `RedisOperationGuard`, `RedisRetryManager` |

### Decision Tree: Canonical Creation & Participant Access Rules

```mermaid
flowchart TD
    START["POST /api/v1/private-sessions (caller=X-User-Id, body.targetUserId)"] --> VALID{"@Valid targetUserId != null?"}
    VALID -->|"No"| E400A["400 VALIDATION_ERROR: Target user ID is required"]
    VALID -->|"Yes"| CALLER{"AccessGuard.requireActiveCaller(caller)"}
    CALLER -->|"Invalid / missing"| E401["401 UNAUTHORIZED"]
    CALLER -->|"Blocked status"| E403A["403 FORBIDDEN: User account is blocked or deleted"]
    CALLER -->|"Active"| TARGET{"AccessGuard.requireActiveTargetUser(target)"}
    TARGET -->|"target <= 0"| E400B["400 VALIDATION_ERROR: Valid target user ID is required"]
    TARGET -->|"Not found"| E404["404 NOT_FOUND: Target user does not exist"]
    TARGET -->|"Blocked status"| E403B["403 FORBIDDEN: Target user account is blocked or deleted"]
    TARGET -->|"Active"| SELF{"caller.equals(target)?"}
    SELF -->|"Yes"| E400C["400 VALIDATION_ERROR: Cannot create a private session with yourself"]
    SELF -->|"No"| NORM["smallerId = min(caller, target), largerId = max(caller, target)"]
    NORM --> DUP{"findByConnectorIdAndReceiverId(smallerId, largerId) exists?"}
    DUP -->|"Yes"| E409A["409 CONFLICT: Private session already exists"]
    DUP -->|"No"| SAVE{"MySQL INSERT (UNIQUE connector_id, receiver_id)"}
    SAVE -->|"Concurrent race constraint violation"| E409B["409 CONFLICT: Resource conflict or constraint violation"]
    SAVE -->|"Committed"| REDIS["afterCommit: Dual Lua ZSET_ADD_IF_EXISTS + SET PRIVATE_SESSION_INFO -> 201 Created"]
```

---

## 5. Edge Cases & Error Handling

| Scenario | Trigger / Condition | Rule Ref | HTTP / WS Status | Error Code | Exact Message & System Behavior |
| :--- | :--- | :---: | :---: | :--- | :--- |
| Null `targetUserId` in request body | `CreatePrivateSessionRequest.targetUserId` is null | `BR-PS-05` | `400 Bad Request` | `VALIDATION_ERROR` | `"Target user ID is required"` |
| Non-positive `targetUserId` | `targetUserId <= 0` in create body or `/with/{targetUserId}` path | `BR-PS-01` | `400 Bad Request` | `VALIDATION_ERROR` | `"Valid target user ID is required"` |
| Self-DM creation attempt | `X-User-Id` equals `request.targetUserId()` | `BR-PS-02` | `400 Bad Request` | `VALIDATION_ERROR` | `"Cannot create a private session with yourself"` |
| Self-lookup via `/with/{myOwnId}` | Caller passes own ID to `GET /with/{targetUserId}` | `BR-PS-03` | `404 Not Found` | `NOT_FOUND` | `"Private session not found"` (no self-session row exists under `(id, id)`) |
| Missing or non-positive `X-User-Id` | Missing header on non-`@Idempotent` GET, or `userId <= 0` | `BR-PS-01` | `400` / `401` | `VALIDATION_ERROR` / `UNAUTHORIZED` | Missing header: `400`; `userId <= 0`: `401` `"User authentication is required"` |
| Caller does not exist in DB | `userProvider.findById(userId)` is empty | `BR-PS-01` | `401 Unauthorized` | `UNAUTHORIZED` | `"User does not exist"` |
| Caller account is blocked/deleted | Caller `status` in `{BANNED, DELETED, SUSPENDED, INACTIVE}` | `BR-PS-01` | `403 Forbidden` | `FORBIDDEN` | `"User account is blocked or deleted"` |
| Target user does not exist | `userProvider.findById(targetUserId)` is empty | `BR-PS-01` | `404 Not Found` | `NOT_FOUND` | `"Target user does not exist"` |
| Target user account is blocked/deleted | Target `status` in `{BANNED, DELETED, SUSPENDED, INACTIVE}` | `BR-PS-01` | `403 Forbidden` | `FORBIDDEN` | `"Target user account is blocked or deleted"` |
| Duplicate session already exists | Session already exists for `(min(u1, u2), max(u1, u2))` | `BR-PS-04` | `409 Conflict` | `CONFLICT` | `"Private session already exists"` |
| Simultaneous A->B and B->A creation race | Both requests pass upfront `SELECT` and race on `INSERT` | `BR-PS-04` | `409 Conflict` | `CONFLICT` | `"Resource conflict or constraint violation"` (`DataIntegrityViolationException` from `UNIQUE (connector_id, receiver_id)` handled by `GlobalExceptionHandler`; `IK_LOG` cleared) |
| Partner session not yet created | `GET /with/{targetUserId}` finds no row for `(min, max)` | `BR-PS-03` | `404 Not Found` | `NOT_FOUND` | `"Private session not found"` |
| Missing `X-Idempotency-Key` on `POST` | Header absent or blank on `POST /api/v1/private-sessions` | `BR-PS-11` | `400 Bad Request` | Plain text | `"Missing X-Idempotency-Key header"` |
| Concurrent duplicate `POST` with same key | `IK_LOG` holds `"STARTED"` | `BR-PS-11` | `409 Conflict` | Plain text | `"Request is already in progress"` |
| Replayed `POST` after previous `201` | `IK_LOG` holds `"201"` | `BR-PS-11` | `201 Created` | — | Short-circuited by `IdempotencyInterceptor` without touching MySQL |
| Non-participant accesses session downstream | Caller is neither `connectorId` nor `receiverId` (DM / Storage / WS) | `BR-PS-10` | `403 Forbidden` | `FORBIDDEN` | `"You are not a participant of this private session"` (HTTP `403` on WS handshake) |
| Invalid or deleted `sessionId` downstream | `sessionId <= 0` or missing/`DELETED` session in `AccessGuard` | `BR-PS-10` | `400` / `404` | `VALIDATION_ERROR` / `NOT_FOUND` | `<= 0`: `400` `"Valid private session ID is required"`; missing/`DELETED`: `404` `"Private session not found"` |
| User has `> 1,000` private sessions | Inbox exceeds `MAX_INDEX_SIZE = 1,000` | `BR-PS-07` | `200 OK` | — | Cached `USER_INBOX_INDEX` keeps the `1,000` newest Snowflake IDs (`ZREMRANGEBYRANK 0 -1001`); older sessions beyond 1,000 are still reachable via `GET /with/{targetUserId}` (direct DB unique-index lookup) |
| Cold inbox during `POST /private-sessions` | One or both users' `USER_INBOX_INDEX` key does not exist in Redis | `BR-PS-06` | `201 Created` | — | `ZSET_ADD_IF_EXISTS` returns `0` (no-op); cold key stays absent until the user's next `GET /users/me/private-sessions` performs a full DB load |
| Redis unavailable / Circuit Breaker open | `5` consecutive Redis failures open circuit for `15,000 ms` | `BR-PS-13` | `200 OK` / `500` | `INTERNAL_ERROR` (on `@Idempotent` `POST`) | `GET` endpoints fail open to MySQL seamlessly (`safeRead`); `@Idempotent` `POST` fails closed via `TicketRedisStore` (`500 INTERNAL_ERROR`) to preserve idempotency guarantees |
