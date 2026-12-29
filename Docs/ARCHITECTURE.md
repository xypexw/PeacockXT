# PeacockXTR System Architecture

> **Runtime:** Java 21 (LTS) · Spring Boot `3.5.6` · Gradle (`build.gradle`)
> **Architecture Style:** Layered Modular Monolith with Fail-Open Cache-Aside, Fail-Closed Security Tickets, Zero-Trust Direct Object Storage, and Horizontal Server-Pub Realtime Fan-Out.

---

## 1. Technology Stack & Core Infrastructure

| Layer | Technology / Library | Purpose & Configuration Notes |
| :--- | :--- | :--- |
| **Core Runtime** | Java 21, Spring Boot `3.5.6`, `@EnableScheduling` | Virtual threads (`Thread.ofVirtual()`) for async Redis backfill; Java 21 `record` cache models & Text Block JPQL/Lua scripts |
| **Relational DB** | MySQL 8, Spring Data JPA / Hibernate | Authoritative System of Record across 12 tables with Snowflake `BIGINT` primary keys and cursor-aligned composite B-Tree indexes |
| **Cache & Locks** | Redis, Spring Data Redis, Commons Pool2 | 15 typed `RedisTemplate` beans (`RedisConfig`), 10 fail-open `*RedisStore` classes, 1 fail-closed `TicketRedisStore`, 4 atomic Lua scripts (`RedisLuaScripts`) |
| **Serialization** | Jackson + `BlackbirdModule` + `JavaTimeModule` | `JacksonConfig`: ISO-8601 dates (`WRITE_DATES_AS_TIMESTAMPS = false`), `FAIL_ON_UNKNOWN_PROPERTIES = false`; zero `Hibernate6Module` |
| **Auth & Crypto** | JJWT `0.11.5` (HS256), Argon2id (`bcprov-jdk18on:1.81`), Google API Client `2.9.3` | Local Argon2id password auth (`PasswordConfig`), Google OIDC ID token verification (`GoogleOAuth2Verifier`), short-lived access + 7-day refresh JWTs |
| **Object Storage** | MinIO Java SDK `8.6.0` (region pinned `us-east-1`) | Offline S3 `PostPolicy` signing (`UploadPolicyResponse`), presigned GET downloads, authenticated `s3:ObjectCreated:*` webhook commit |
| **Realtime Backplane** | RabbitMQ (Spring AMQP) + Spring WebSocket STOMP | Direct Exchange `the.direct.exchange`, ephemeral per-node `AnonymousQueue`, dynamic ref-counted bindings (`DynamicBindingInstaller`), read-only STOMP with GCRA rate limiting |
| **Observability & Docs** | Spring Actuator, Micrometer Prometheus, Logback ECS `8.11` (`StructuredLogEncoder`), Springdoc OpenAPI `2.8.16` | `LoggingStandard` centralizes canonical ECS `event.action`/`category`/`outcome`/`labels.*`; `MDCLogFilter` (`@Order(1)`) populates `trace.id`, `user.id`, `http.request.method`, `url.path` (API JSON `ErrorResponse` retains `"traceId"`) |
| **Testing** | JUnit 5, Spring Boot Test, Testcontainers (`mysql`, `rabbitmq`, Redis container) | End-to-end integration test suite verifying real MySQL, Redis Lua scripts, and RabbitMQ backplane |

---

## 2. End-to-End Modular Monolith Topology

Every business domain follows a symmetrical vertical slice (`controller` -> `service/<domain>` -> `AccessGuard` / `*Provider` / `*Repository` / `*RedisStore` / `LocalEventDispatcher`) bound by strict horizontal dependency rules.

```mermaid
flowchart TD
    GW["API Gateway / BFF (APISIX)"] -->|"X-User-Id, X-Idempotency-Key, X-Trace-Id"| MDC["MDCLogFilter (@Order 1)"]
    MDC --> IK["IdempotencyInterceptor (/api/**, @Idempotent)"]
    IK -->|"Fail-Closed IK_LOG"| TSTORE["TicketRedisStore (No Circuit Breaker)"]
    IK --> CTRL["controller/* (Thin HTTP Boundary + @Valid)"]

    CTRL --> SVC["service/<domain>/* (Create / Read / Update / Delete)"]
    SVC --> GUARD_AUTH["security/guard/AccessGuard (Guard-that-Returns RBAC/ABAC)"]
    GUARD_AUTH --> PROV["service/provider/* (9 Pure Read-Through *Providers)"]
    SVC --> PROV
    SVC --> REPO["repository/implementation/* (12 JPA Repositories)"]
    SVC --> CSTORE["infrastructure/cache/*RedisStore (10 Fail-Open Stores)"]
    SVC --> TSTORE
    SVC --> DISP["infrastructure/messagequeue/LocalEventDispatcher"]

    PROV --> REPO
    PROV --> CSTORE

    CSTORE --> CB["RedisOperationGuard (Circuit Breaker) + RedisBatch + RedisLuaScripts"]
    CB -.->|"safeInvalidate failures ONLY"| RETRY["RedisRetryManager (Queue 5,000, 5s Scheduler, Virtual Threads)"]

    REPO --> MYSQL[("MySQL 8")]
    CB --> REDIS[("Redis")]
    TSTORE --> REDIS

    DISP -->|"afterCommit()"| RMQ["RabbitMQ Direct Exchange: the.direct.exchange"]
    RMQ --> NODEQ["Per-Node AnonymousQueue (DynamicBindingInstaller)"]
    NODEQ --> LISTENER["DirectMessageListener"]
    LISTENER --> STOMP["SimpMessagingTemplate -> /topic/* (Read-Only Server-Pub WS)"]
```

### Package Responsibilities & Dependency Rules

| Package | Components | Strict Architectural Rules |
| :--- | :--- | :--- |
| `controller/` | 16 REST controllers + `GlobalExceptionHandler` | Thin HTTP routing, header/param extraction, `@Valid`, `@Idempotent`, and status mapping. **Zero** business logic, **zero** direct repository or `*RedisStore` calls. |
| `filter/rest/` | `MDCLogFilter`, `IdempotencyInterceptor` | Cross-cutting request correlation (`X-Trace-Id`) and declarative `@Idempotent` deduplication via `TicketRedisStore`. |
| `filter/websocket/` | `WsTicketHandshakeInterceptor`, `WebSocketBindingInterceptor`, `WebSocketSecurityService` | Single-use `GETDEL` ticket auth during HTTP upgrade, read-only STOMP command whitelist, lock-free `AtomicLong` GCRA rate limiter, and dynamic RabbitMQ topic binding. |
| `security/guard/` | `AccessGuard` | Single authorization & lifecycle choke point shared by REST services, Storage services, and WebSocket security. Resolves authoritative `(X-User-Id, teamId)` membership; includes `requireBatchResourceAccess` to eliminate N+1 checks on batch downloads. |
| `security/oauth2/` | `OAuth2TokenVerifier`, `GoogleOAuth2Verifier`, `OAuth2VerifierRegistry`, `OAuth2UserInfo` | Strategy registry for external OIDC/OAuth2 providers (`GOOGLE`); verifies cryptographic ID token signatures and extracts normalized identity claims. |
| `service/<domain>/` | Single-responsibility use-case services (`Create*`, `Read*`, `Update*`/`Edit*`, `Delete*`, `storage/*`, `user/*`) | Owns `@Transactional` boundaries, domain invariants (Locality of Behavior), MySQL persistence, `afterCommit()` Redis mutations/invalidations, and `LocalEventDispatcher` calls. |
| `service/provider/` | 9 read-through providers (`User`, `Team`, `Membership`, `Channel`, `Post`, `Message`, `Comment`, `DirectMessage`, `PrivateSession`) | **Strictly read-only:** `findById`, `findByIds` (batch `multiGet` + SQL `IN` backfill), `MembershipProvider.findByUserAndTeam`, `MembershipProvider.getActiveTeamIdsOfUser`, and static `toCache*` record mappers. Zero writes, zero business rules. |
| `models/` & `models/constant/` | 12 JPA `@Entity` classes & 6 domain constant enums (`EntityStatus`, `MembershipStatus`, `OAuth2Provider`, `TeamRole`, `TeamType`, `UserStatus`) | Canonical persistence schema and status/role parsers. **JPA entities are never serialized into Redis.** |
| `repository/implementation/` | 12 Spring Data JPA repositories | Java 21 Text Block `@Query` definitions using scalar FK columns (`c.teamId`, `p.teamId`, `m.channelId`, `dm.sessionId`, `e.teamId`, `c.postId`) and standardized keyset cursor methods (`findActive*IdsBy*BeforeCursor`). |
| `infrastructure/cache/models/` | **14 immutable Java 21 `record`s** (`@Builder`) | `CacheChannel`, `CacheComment`, `CacheCustomEmoji`, `CacheDirectMessage`, `CacheEvent`, `CacheInviteTicket`, `CacheMembership`, `CacheMessage`, `CachePost`, `CachePrivateSession`, `CacheTeam`, `CacheTeamSearchResult`, `CacheUploadTicket`, `CacheUser` (no `password` field). |
| `infrastructure/cache/` | **11 `*RedisStore` classes** + `RedisLuaScripts` + `RedisCacheUtils` + `RedisBatch` + `RedisOperationGuard` | Zero imports from `models/*`; zero `.stream()` pipelines (destreamed hot path); owner-first parameter order `(ownerId, childIds)`; null-safe primitive `boolean` predicates; ZSET logic kept explicitly inline per ZSET store. |
| `infrastructure/constants/` | `RedisKey` (30 entries), `RealtimeEvent` (22 events), `WebsocketDestination` (5 scopes) | Single source of truth for Redis key formats/TTLs and RabbitMQ/STOMP routing keys. |
| `infrastructure/storage/` | `PublicStorageUploader`, `PrivateStorageUploader` | Offline MinIO S3 `PostPolicy` and presigned GET URL generation plus internal object deletion. |
| `infrastructure/messagequeue/` | `LocalEventDispatcher`, `DirectMessageListener`, `DynamicBindingInstaller` | Bridges transactional writes (`afterCommit()`) to RabbitMQ and fans out to local STOMP sessions. |

---

## 3. Core MySQL Domain Entity-Relationship Diagram

All 12 relational tables use application-generated 64-bit Snowflake IDs (`BIGINT`) as primary keys (zero `AUTO_INCREMENT`), enabling distributed writes and exact keyset pagination.

```mermaid
erDiagram
    user {
        BIGINT user_id PK
        VARCHAR user_name UK
        VARCHAR email UK
        VARCHAR password
        VARCHAR system_role
        VARCHAR status
        VARCHAR avatar_url
        TEXT bio
        DATETIME create_at
    }
    user_oauth_identity {
        BIGINT identity_id PK
        BIGINT user_id FK
        VARCHAR provider
        VARCHAR provider_user_id
        VARCHAR provider_email
        DATETIME create_at
    }
    team {
        BIGINT team_id PK
        VARCHAR name
        TEXT description
        VARCHAR type
        VARCHAR status
        BIGINT create_by
        DATETIME create_at
    }
    membership {
        BIGINT membership_id PK
        BIGINT user_id FK
        BIGINT team_id FK
        VARCHAR role
        VARCHAR status
        DATETIME joined_at
        DATETIME updated_at
    }
    channel {
        BIGINT channel_id PK
        BIGINT team_id FK
        VARCHAR name
        TEXT description
        VARCHAR status
        BIGINT create_by
    }
    message {
        BIGINT message_id PK
        BIGINT channel_id FK
        BIGINT reply_to_id
        TEXT content
        VARCHAR status
        BIGINT create_by
    }
    post {
        BIGINT post_id PK
        BIGINT team_id FK
        VARCHAR title
        TEXT content
        VARCHAR status
        BIGINT create_by
    }
    comment {
        BIGINT comment_id PK
        BIGINT post_id FK
        BIGINT reply_to_id
        TEXT content
        VARCHAR status
        BIGINT create_by
    }
    event {
        BIGINT event_id PK
        BIGINT team_id FK
        VARCHAR title
        DATETIME start_time
        DATETIME end_time
        VARCHAR status
        BIGINT create_by
    }
    custom_emoji {
        BIGINT emoji_id PK
        BIGINT team_id FK
        VARCHAR emoji_name
        VARCHAR image_url
        VARCHAR status
        BIGINT create_by
    }
    private_session {
        BIGINT session_id PK
        BIGINT connector_id FK
        BIGINT receiver_id FK
        VARCHAR status
        DATETIME create_at
    }
    direct_message {
        BIGINT message_id PK
        BIGINT session_id FK
        BIGINT reply_to_id
        TEXT content
        VARCHAR status
        BIGINT create_by
    }

    user ||--o{ user_oauth_identity : "links OIDC identities"
    user ||--o{ membership : "joins teams"
    team ||--o{ membership : "has members (UK user_id, team_id)"
    team ||--o{ channel : "contains channels"
    channel ||--o{ message : "contains messages"
    team ||--o{ post : "contains posts"
    post ||--o{ comment : "has comments"
    team ||--o{ event : "schedules events"
    team ||--o{ custom_emoji : "owns emojis (UK team_id, emoji_name)"
    user ||--o{ private_session : "initiates or receives (UK connector, receiver)"
    private_session ||--o{ direct_message : "contains DMs"
```

---

## 4. Redis Resilience, Transactional Discipline & Master Keyspace

### 4.1 Split Fail-Open vs. Fail-Closed Redis Architecture

PeacockXTR intentionally splits its 11 Redis stores into two distinct resilience classes:

```mermaid
flowchart LR
    subgraph FAILOPEN["10 Fail-Open Cache Stores (via RedisOperationGuard)"]
        S1["UserSession / TeamChannel / Membership / Message / DirectMessage / Post / Comment / Event / Emoji / PrivateSession"]
        S1 -->|"safeRead()"| R_OK["Hit -> Return Cache* / Index"]
        S1 -->|"Open Circuit or Error"| R_FB["Fast-Fail Fallback -> Transparent MySQL Read"]
        S1 -->|"safeWrite()"| W_ERR["Error -> Log & Skip Retry (No Stale Resurrection)"]
        S1 -->|"safeInvalidate()"| I_ERR["Error -> Enqueue to RedisRetryManager (Max 5,000, 3 Retries)"]
    end

    subgraph FAILCLOSED["1 Fail-Closed Security Store (Direct Redis)"]
        T1["TicketRedisStore (WS_TICKET, UPLOAD_TICKET, UPLOAD_TICKET_COMMITTED, TEAM_INVITE_TICKET, IK_LOG)"]
        T1 -->|"Redis Healthy"| T_OK["Atomic GETDEL / SETNX / Lua CONSUME_INVITE_TICKET"]
        T1 -->|"Redis Down"| T_ERR["Propagate Failure -> Block Replay / Duplicate Mutation"]
    end
```

### 4.2 `RedisOperationGuard` Circuit Breaker State Machine

```mermaid
stateDiagram-v2
    [*] --> CLOSED
    CLOSED --> CLOSED : Success -> reset consecutiveFailures = 0
    CLOSED --> CLOSED : Failure < 5 -> consecutiveFailures++
    CLOSED --> OPEN : Failure >= 5 -> circuitOpenUntil = now + 15,000ms
    OPEN --> OPEN : now < circuitOpenUntil -> fast-fail reads/writes; route invalidations to RedisRetryManager
    OPEN --> HALF_PROBE : now >= circuitOpenUntil -> next request probes Redis
    HALF_PROBE --> CLOSED : Probe succeeds -> consecutiveFailures = 0, circuitOpenUntil = 0
    HALF_PROBE --> OPEN : Probe fails -> consecutiveFailures >= 5 -> reopen for 15,000ms
```

### 4.3 Transactional Write, `@Idempotent` & `afterCommit()` Sequence

```mermaid
sequenceDiagram
    participant C as Client / BFF
    participant IK as IdempotencyInterceptor
    participant TS as TicketRedisStore
    participant SVC as @Transactional Service
    participant AG as AccessGuard
    participant DB as MySQL 8
    participant CS as *RedisStore
    participant RMQ as RabbitMQ (LocalEventDispatcher)

    C->>IK: POST/PUT/DELETE + X-Idempotency-Key + X-User-Id
    IK->>TS: acquireIdempotencyLock(peacockxt:ik:..., "STARTED", 24h)
    alt Lock Already Exists
        TS-->>IK: false
        IK->>TS: findIdempotencyStatus(ikKey)
        alt Status == "STARTED"
            IK-->>C: 409 Conflict ("Request is already in progress")
        else Status is 2xx HTTP code
            IK-->>C: Replay cached HTTP status (short-circuit)
        end
    else Lock Acquired
        TS-->>IK: true
        IK->>SVC: Invoke controller -> service
        SVC->>AG: Verify caller, active parent, RBAC/ABAC
        SVC->>DB: INSERT / UPDATE entity
        SVC->>RMQ: Register afterCommit() event dispatch
        SVC->>CS: Register afterCommit() cache write/evict
        DB-->>SVC: COMMIT OK
        Note over CS,RMQ: Only executed after MySQL transaction commits
        SVC->>RMQ: convertAndSend("the.direct.exchange", destination, InternalEvent)
        SVC->>CS: Execute Lua/DEL/SETEX cache sync
        SVC-->>IK: 200 / 201 / 204 Response
        IK->>TS: saveIdempotencyStatus(ikKey, statusCode, 24h)
        IK-->>C: HTTP Response + X-Trace-Id
    end
```

> **Failure Rollback Behavior:** If `AccessGuard`, business validation, or MySQL throws (`ex != null` or HTTP status `>= 400`), MySQL rolls back, zero `afterCommit()` hooks fire, and `IdempotencyInterceptor.afterCompletion()` deletes `IK_LOG` so the client may safely retry.

### 4.4 Master `RedisKey` Keyspace Reference (All 30 Keys)

All cache-store writes apply random jitter (`0..1799s` via `RedisCacheUtils.addJitter`) on top of the base TTL unless marked **Exact TTL**.

| # | `RedisKey` Enum | Key Pattern | Type | Base TTL | TTL Policy | Owning `*RedisStore` | Value Contract |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| 1 | `USER_PROFILE` | `peacockxt:user:%s:profile` | `VALUE` | `7d` | Jittered | `UserSessionRedisStore` | `CacheUser` record (no password) |
| 2 | `USER_MAPPING_USERNAME` | `peacockxt:user:mapping:username:%s` | `VALUE` | `7d` | Jittered | `UserSessionRedisStore` | `Long` userId (lowercase username) |
| 3 | `SESSION_TOKEN` | `peacockxt:session:token:%s` | `VALUE` | `15m` | Exact | `UserSessionRedisStore` | Access token session entry |
| 4 | `REFRESH_TOKEN` | `peacockxt:session:refresh_token:%s` | `VALUE` | `7d` | Exact | `UserSessionRedisStore` | `Long` userId bound to refresh JWT |
| 5 | `USER_ONLINE` | `peacockxt:user:%s:online` | `VALUE` | `10s` | Exact | `UserSessionRedisStore` | Presence heartbeat marker |
| 6 | `TEAM_INFO` | `peacockxt:team:%s:info` | `VALUE` | `3d` | Jittered | `TeamChannelRedisStore` | `CacheTeam` record |
| 7 | `TEAM_SEARCH_NAME` | `peacockxt:team:search:name:%s` | `VALUE` | `5m` | Exact/Short | `TeamChannelRedisStore` | `CacheTeamSearchResult` record |
| 8 | `MBS_IN_TEAMS` | `peacockxt:teams:%s:mbs` | `SET` | `7d` | Jittered | `MembershipRedisStore` | Active `userId` strings (Lua guarded) |
| 9 | `USER_MBS` | `peacockxt:user:%s:mbs` | `SET` | `7d` | Jittered | `MembershipRedisStore` | Active `teamId` strings (Lua guarded) |
| 10 | `USER_TEAM_MBS` | `peacockxt:mbs:u:%s:t:%s` | `VALUE` | `7d` | Jittered | `MembershipRedisStore` | `CacheMembership` record |
| 11 | `TEAM_CHANNELS` | `peacockxt:team:%s:channels` | `ZSET` | `7d` | Jittered | `TeamChannelRedisStore` | `%019d` `channelId`s (max 500, score `0.0`) |
| 12 | `CHANNEL_INFO` | `peacockxt:channel:%s:info` | `VALUE` | `7d` | Jittered | `TeamChannelRedisStore` | `CacheChannel` record |
| 13 | `USER_INBOX_INDEX` | `peacockxt:user:%s:inbox` | `ZSET` | `7d` | Jittered | `PrivateSessionRedisStore` | `%019d` `sessionId`s (max 1,000, score `0.0`) |
| 14 | `PRIVATE_SESSION_INFO` | `peacockxt:private_session:%s:info` | `VALUE` | `7d` | Jittered | `PrivateSessionRedisStore` | `CachePrivateSession` record |
| 15 | `CHANNEL_MSG_INDEX` | `peacockxt:channel:%s:msg_index` | `ZSET` | `3d` | Jittered | `MessageRedisStore` | `%019d` `messageId`s (max 300, score `0.0`) |
| 16 | `MESSAGE_DATA` | `peacockxt:message:%s` | `VALUE` | `7d` | Jittered | `MessageRedisStore` | `CacheMessage` record |
| 17 | `SESSION_MSG_INDEX` | `peacockxt:session:%s:msg_index` | `ZSET` | `3d` | Jittered | `DirectMessageRedisStore` | `%019d` `messageId`s (max 300, score `0.0`) |
| 18 | `DIRECT_MESSAGE_DATA` | `peacockxt:direct_message:%s` | `VALUE` | `7d` | Jittered | `DirectMessageRedisStore` | `CacheDirectMessage` record |
| 19 | `TEAM_EMOJIS` | `peacockxt:team:%s:emojis` | `HASH` | `7d` | Jittered | `EmojiRedisStore` | Field `emojiName` -> `CacheCustomEmoji` record |
| 20 | `TEAM_EVENT_INDEX` | `peacockxt:team:%s:event_index` | `ZSET` | `3d` | Jittered | `EventRedisStore` | `%019d` `eventId`s (max 500, score `0.0`) |
| 21 | `EVENT_DATA` | `peacockxt:event:%s` | `VALUE` | `7d` | Jittered | `EventRedisStore` | `CacheEvent` record |
| 22 | `TEAM_POST_INDEX` | `peacockxt:team:%s:post_index` | `ZSET` | `3d` | Jittered | `PostRedisStore` | `%019d` `postId`s (max 500, score `0.0`) |
| 23 | `POST_DATA` | `peacockxt:post:%s` | `VALUE` | `7d` | Jittered | `PostRedisStore` | `CachePost` record |
| 24 | `POST_COMMENT_INDEX` | `peacockxt:post:%s:comment_index` | `ZSET` | `3d` | Jittered | `CommentRedisStore` | `%019d` `commentId`s (max 500, score `0.0`) |
| 25 | `COMMENT_DATA` | `peacockxt:comment:%s` | `VALUE` | `7d` | Jittered | `CommentRedisStore` | `CacheComment` record |
| 26 | `UPLOAD_TICKET` | `peacockxt:upload:ticket:%s` | `VALUE` | `35m` | Exact (15m private) | `TicketRedisStore` | `CacheUploadTicket` record JSON (atomic `GETDEL`) |
| 27 | `UPLOAD_TICKET_COMMITTED` | `peacockxt:upload:ticket:%s:committed` | `VALUE` | `24h` | Exact | `TicketRedisStore` | `"{bucket}/{objectKey}"` webhook retry guard |
| 28 | `WS_TICKET` | `peacockxt:ws_ticket:%s` | `VALUE` | `30s` | Exact | `TicketRedisStore` | `userId` string (atomic `GETDEL`) |
| 29 | `TEAM_INVITE_TICKET` | `peacockxt:invite:ticket:%s` | `VALUE` | `24h` | Configurable (5m..7d) | `TicketRedisStore` | `CacheInviteTicket` record (Lua `CONSUME_INVITE_TICKET`) |
| 30 | `IK_LOG` | `peacockxt:ik:%s:%s:%s:%s` | `VALUE` | `24h` | Exact | `TicketRedisStore` | `"STARTED"` or committed HTTP status code |

---

## 5. Global Error Handling Contract

Managed centrally by `controller/GlobalExceptionHandler.java` (`@RestControllerAdvice`). Every JSON error returns `ErrorResponse`:

```json
{
  "error": "FORBIDDEN",
  "message": "Readers do not have write permission",
  "traceId": "7f3f9a6e-5c2a-48b4-8b81-2e4d6c88a901"
}
```

| Exception / Trigger | HTTP Status | `error` Code | Typical Origin |
| :--- | :--- | :--- | :--- |
| `AppException.badRequest` / `@Valid` (`MethodArgumentNotValidException`, `ConstraintViolationException`, missing header/param, malformed JSON/type mismatch) | `400 Bad Request` | `VALIDATION_ERROR` | Blank fields, invalid `TeamType`/`TeamRole`, inverted event timestamps, invalid Snowflake ID (`<= 0`), path traversal, blocked MIME |
| `AppException.unauthorized` | `401 Unauthorized` | `UNAUTHORIZED` | Missing/invalid/unknown `X-User-Id`, wrong password, invalid/unverified OAuth2 token |
| `AppException.forbidden` | `403 Forbidden` | `FORBIDDEN` | Non-member, `PENDING`/`DELETED` membership, `READER` write attempt, non-author/non-admin mutation, non-participant DM, modifying/removing `OWNER`, blocked user (`BANNED`/`SUSPENDED`/`DELETED`/`INACTIVE`), invalid refresh token |
| `AppException.notFound` | `404 Not Found` | `NOT_FOUND` | Unknown entity, soft-deleted parent team/channel/post/session, expired/invalid invite link, cross-scope target or reply target IDOR |
| `AppException.conflict` / `DataIntegrityViolationException` | `409 Conflict` | `CONFLICT` | Double delete, editing/replying to `DELETED` entity, duplicate username/email/membership/pending/emoji/session, approving non-`PENDING`, last `OWNER` leaving |
| `AppException.payloadTooLarge` | `413 Payload Too Large` | `PAYLOAD_TOO_LARGE` | Private storage `batch-download-urls` exceeding 100 unique objects |
| `ResponseStatusException` | Preserved status | HTTP status name | Explicit Spring status exceptions |
| `DataAccessException` / Fallback `Exception` | `500 Internal Server Error` | `INTERNAL_ERROR` | MySQL/JPA or unexpected runtime errors (logged once at `ERROR` with stack trace; sanitized message returned) |
| Idempotency conflicts (`IdempotencyInterceptor`) | `400` / `409` / cached `2xx` | Plain text or empty body | Missing `X-Idempotency-Key`/`X-User-Id`, concurrent `"STARTED"` lock, or cached status replay |

---

## 6. Global Engineering Invariants (Do Not Break)

1. **Zero JPA Entities in Redis:** Every `*RedisStore` accepts and returns only immutable Java 21 `Cache*` `record`s from `infrastructure/cache/models/`. Never re-enable `Hibernate6Module`. `CacheUser` has no `password` component at all.
2. **Zero `double` Scores for Snowflake IDs:** All 7 ZSET stores must encode IDs via `RedisCacheUtils.formatLexId(id)` (`"%019d".formatted(id)`) with `score = 0.0` in `StringRedisTemplate` and paginate via `ZREVRANGE` / `ZREVRANGEBYLEX`.
3. **Centralized Fail-Closed Tickets:** All security-sensitive tickets (`WS_TICKET`, `UPLOAD_TICKET`, `UPLOAD_TICKET_COMMITTED`, `TEAM_INVITE_TICKET`) and `IK_LOG` must live exclusively in `TicketRedisStore` (bypassing `RedisOperationGuard`). Zero raw `RedisTemplate` or `StringRedisTemplate` calls are allowed outside `infrastructure/cache/` and `RedisConfig`.
4. **Always Guard Cache & MQ Side Effects After DB Commit:** Both `*RedisStore` updates/evictions and `LocalEventDispatcher.dispatchToRabbitMQ(...)` inside `@Transactional` methods must run inside `TransactionSynchronization.afterCommit()`.
5. **Never Queue Cache Writes to `RedisRetryManager`:** Only cache invalidations (`safeInvalidate`) are retried via `RedisRetryManager` to prevent stale write resurrection.
6. **Zero Stream Pipelines & Owner-First Ordering in `infrastructure/cache/`:** Keep all `*RedisStore` hot paths free of `.stream()` overhead, place the owning key ID first in method signatures (`(teamId, userIds)`, `(userId, teamIds)`), keep ZSET logic explicit per store, and return null-safe primitive `boolean` for existence checks.
7. **Server-Pub Only for Realtime Events:** Clients never mutate state via STOMP frames. All writes enter through REST (or authenticated MinIO webhooks) -> MySQL commit -> `LocalEventDispatcher` -> RabbitMQ -> WebSocket fan-out.
8. **Single Authorization Choke Point (`AccessGuard`) & Pure Providers:** Route all caller, team, channel, post, private-session, and batch resource checks through `AccessGuard` (ignoring spoofable `X-Membership-Id` / `X-User-Role`). Keep all 9 `*Provider` classes strictly read-only.
