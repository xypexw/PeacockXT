# PeacockXTR Technical Documentation

> **Audience:** Backend Engineers, Frontend/BFF Integrators, QA Testers, and AI Coding Agents.
> **Standard:** Diagram-first, source-verified specification. Every REST endpoint, STOMP destination, `BR-*` business rule, Redis keyspace pattern, Lua script, MySQL index, and error contract documented here reflects the live Java 21 / Spring Boot `3.5.6` codebase.

---

## 1. Documentation Blueprint & Reading Order

Every domain specification under `Docs/modules/*` and `Docs/websocket/` follows a standardized **5-Section Specification Contract** so engineering, product, and QA share one unambiguous source of truth:

1. **Overview & Actors** — Problem solved, permitted actors (Anonymous, Authenticated User, Team Roles `OWNER`/`ADMIN`/`LEADER`/`MEMBER`/`READER`, System Actors such as MinIO Webhook / Spring `@Scheduled` / RabbitMQ listeners), REST/WS endpoint inventory, and component ownership.
2. **States, Roles & Glossary** — Entity/membership/ticket lifecycles (`stateDiagram-v2`), domain enums, and exact Redis keyspace/TTL glossary upfront.
3. **Main Flows (Happy Paths)** — End-to-end Mermaid `sequenceDiagram` and `flowchart` diagrams paired with concise numbered execution steps.
4. **Business Rules (`BR-<MOD>-##`)** — Every `if`/`else`, `switch`/`case`, DTO `@Valid` constraint, `AccessGuard` RBAC/ABAC check, Lua atomic invariant, and cold-cache rule translated into uniquely coded rules for unambiguous QA bug reports and code reviews.
5. **Edge Cases & Error Handling** — Exhaustive matrix of boundary conditions, double-click `@Idempotent` replays, race conditions, cross-scope IDOR attempts, Redis circuit-breaker open paths, and exact HTTP/WS error responses.

### System Module Map

```mermaid
flowchart LR
    CLIENT["Web / Mobile Clients"] --> EDGE["APISIX Gateway & BFF"]
    EDGE -->|"REST HTTP + Trusted Headers"| REST["REST Controllers (16 Controllers)"]
    EDGE -->|"WS Upgrade + Single-Use Ticket"| WS["STOMP WebSocket Gateway"]
    CLIENT -.->|"Direct S3 PostPolicy Multipart"| MINIO["MinIO Object Storage (Public & Private Buckets)"]
    MINIO -->|"Authenticated Webhook (Bearer Secret)"| WEBHOOK["MinioWebhookController -> MinioWebhookService"]

    subgraph MONOLITH["PeacockXTR Modular Monolith (Java 21 + Spring Boot 3.5.6)"]
        REST --> INTERCEPT["MDCLogFilter + IdempotencyInterceptor (IK_LOG)"]
        INTERCEPT --> GUARD["AccessGuard (Single RBAC/ABAC & Lifecycle Choke Point)"]
        GUARD --> PROVIDERS["9 Pure Read-Through *Providers"]
        REST --> SERVICES["Domain Use-Case Services (12 Modules)"]
        WEBHOOK --> SERVICES
        SERVICES --> REPOS["12 JPA Repositories (Java 21 Text Blocks)"]
        SERVICES --> STORES["10 Fail-Open *RedisStores + RedisOperationGuard"]
        SERVICES --> TICKETS["1 Fail-Closed TicketRedisStore (Lua & Atomic GETDEL)"]
        SERVICES --> DISP["LocalEventDispatcher (afterCommit)"]
        PROVIDERS --> REPOS
        PROVIDERS --> STORES
    end

    REPOS --> MYSQL[("MySQL 8 (12 Tables)")]
    STORES --> REDIS[("Redis (30 RedisKeys, 14 Cache* Records)")]
    TICKETS --> REDIS
    DISP --> RMQ["RabbitMQ Direct Exchange (the.direct.exchange)"]
    RMQ --> NODEQ["Per-Node AnonymousQueue + DynamicBindingInstaller"]
    NODEQ --> WS
```

### Recommended Reading Order

| Role / Goal | Start Here | Next | Reference As Needed |
| :--- | :--- | :--- | :--- |
| **New Backend Engineer / AI Agent** | [ARCHITECTURE.md](./ARCHITECTURE.md) | [ADR-008](./adr/ADR-008-access-guard-pure-providers-and-membership-lifecycle.md) & [ADR-003](./adr/ADR-003-cache-models-decoupling-and-redis-resilience.md) | Target domain `Docs/modules/<domain>/README.md` |
| **BFF / Frontend Integrator** | [ADR-001](./adr/ADR-001-bff-trust-and-gateway-headers.md) & [ADR-006](./adr/ADR-006-http-idempotency-and-transactional-after-commit.md) | [websocket/README.md](./websocket/README.md) & [asyncapi.yaml](./asyncapi.yaml) | [modules/Storage/README.md](./modules/Storage/README.md) & target domain doc |
| **QA Engineer / Tester** | Target domain's Section 2 (States) & Section 4 (`BR-*` Rules) | Target domain's Section 5 (Edge Cases & Error Matrix) | [ARCHITECTURE.md](./ARCHITECTURE.md) Section 5 (Global Error Contract) |
| **Caching / Redis / Performance Work** | [ADR-002](./adr/ADR-002-snowflake-id-and-lex-zset-pagination.md), [ADR-003](./adr/ADR-003-cache-models-decoupling-and-redis-resilience.md), [ADR-004](./adr/ADR-004-cold-cache-poisoning-and-tombstone-semantics.md) | [ARCHITECTURE.md](./ARCHITECTURE.md) Section 4 (30-Key Redis Master Map) | Target domain doc |

---

## 2. Architecture & Architecture Decision Records (ADRs)

| Document | Architectural Scope & Key Decisions |
| :--- | :--- |
| [ARCHITECTURE.md](./ARCHITECTURE.md) | Java 21 runtime stack, modular-monolith dependency rules, full 12-table MySQL ER diagram, 30-key Redis master map, 14 `Cache*` records, 11 `*RedisStore` stores, resilience circuit breaker, global error contract, and 8 non-negotiable invariants |
| [asyncapi.yaml](./asyncapi.yaml) | Machine-readable AsyncAPI 3.0.0 schema for all Server-Pub WebSocket `SocketEvent<T>` payloads and `/topic/*` destinations |
| [ADR-001: BFF Trust Model & Gateway Headers](./adr/ADR-001-bff-trust-and-gateway-headers.md) | APISIX/BFF perimeter JWT validation, trusted `X-User-Id`/`X-Trace-Id`/`X-Idempotency-Key` headers, untrusted legacy `X-Membership-Id`/`X-User-Role`, OAuth2/Local auth endpoints, and `MDCLogFilter` |
| [ADR-002: 64-bit Snowflake ID & Lex ZSET Pagination](./adr/ADR-002-snowflake-id-and-lex-zset-pagination.md) | `ReentrantLock` Snowflake layout (`2024-01-01` epoch), 19-digit zero-padded `RedisCacheUtils.formatLexId` (`"%019d"`), `score = 0.0` `ZREVRANGEBYLEX`, MySQL cursor fallback, and aligned composite B-Tree indexes |
| [ADR-003: Cache Records Decoupling & Redis Resilience](./adr/ADR-003-cache-models-decoupling-and-redis-resilience.md) | 14 immutable Java 21 `Cache*` records (`CacheUser` drops `password`), 11 `*RedisStore` classes (destreamed hot path), 15 typed `RedisTemplate`s, `RedisOperationGuard` circuit breaker vs. fail-closed `TicketRedisStore`, `RedisBatch`, and `RedisRetryManager` |
| [ADR-004: Cold-Cache Poisoning & Deletion Semantics](./adr/ADR-004-cold-cache-poisoning-and-tombstone-semantics.md) | Centralized `RedisLuaScripts` (`ZSET_ADD_IF_EXISTS`, `SET_ADD_IF_EXISTS`, `SET_REPLACE_ATOMIC`), ZSET trimming + jittered TTL, evict-then-rewarm `EmojiService`, chat Tombstones vs. catalog soft-deletes |
| [ADR-005: Server-Pub WebSocket & RabbitMQ Backplane](./adr/ADR-005-server-pub-websocket-and-rabbitmq-backplane.md) | Read-only Server-Pub STOMP over WebSocket, single-use `WS_TICKET` (`GETDEL`), lock-free GCRA rate limiter, RabbitMQ `the.direct.exchange`, per-node `AnonymousQueue` + `DynamicBindingInstaller` ref-counting |
| [ADR-006: HTTP Idempotency & After-Commit Side Effects](./adr/ADR-006-http-idempotency-and-transactional-after-commit.md) | `@Idempotent` + `IdempotencyInterceptor` backed by fail-closed `TicketRedisStore` (`RedisKey.IK_LOG`), 24h status replay / `409` in-flight guard, and `TransactionSynchronization.afterCommit()` discipline |
| [ADR-007: Zero-Trust MinIO Upload & APISIX Storage Proxy](./adr/ADR-007-zero-trust-minio-upload-and-apisix-storage-proxy.md) | `PublicStorageService` / `PrivateStorageService`, S3 `UploadPolicyResponse`, `CacheUploadTicket` + `UPLOAD_TICKET_COMMITTED` in `TicketRedisStore`, constant-time Bearer webhook auth, compensation cleanup, and APISIX S3 V4 proxy |
| [ADR-008: AccessGuard, Pure Providers & Membership Lifecycle](./adr/ADR-008-access-guard-pure-providers-and-membership-lifecycle.md) | Guard-that-Returns `AccessGuard` (including `requireBatchResourceAccess`), 9 pure read-only `*Provider`s, semantic `AppException`/`ErrorCode`, 3-state membership (`ACTIVE`/`PENDING`/`DELETED`), and Lua-backed Invite Links |

---

## 3. Domain & Realtime Module Catalog

| Module | Base API Prefix | MySQL Table(s) | Primary Redis Store(s) | Realtime Topic | `BR-*` Prefix | Spec |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **User & Auth** | `/api/auth`, `/api/v1/users` | `user`, `user_oauth_identity` | `UserSessionRedisStore` | None | `BR-USR-*` | [modules/user](./modules/user/README.md) |
| **Team** | `/api/v1/teams` | `team` | `TeamChannelRedisStore` | `/topic/team.{id}` | `BR-TEAM-*` | [modules/team](./modules/team/README.md) |
| **Membership, RBAC & Invites** | `/api/v1/teams/{teamId}/memberships`, `/api/v1/users/me/memberships`, `/api/v1/teams/{teamId}/invites`, `/api/v1/invites/{code}` | `membership` | `MembershipRedisStore`, `TicketRedisStore` | None | `BR-MBS-*` | [modules/membership](./modules/membership/README.md) |
| **Channel** | `/api/v1/teams/{teamId}/channels` | `channel` | `TeamChannelRedisStore` | `/topic/team.{id}` | `BR-CH-*` | [modules/channel](./modules/channel/README.md) |
| **Message** | `/api/v1/channels/{channelId}/messages` | `message` | `MessageRedisStore` | `/topic/channel.{id}` | `BR-MSG-*` | [modules/message](./modules/message/README.md) |
| **Private Session** | `/api/v1/private-sessions`, `/api/v1/users/me/private-sessions` | `private_session` | `PrivateSessionRedisStore` | None | `BR-PS-*` | [modules/privatesession](./modules/privatesession/README.md) |
| **Direct Message** | `/api/v1/private-sessions/{sessionId}/messages` | `direct_message` | `DirectMessageRedisStore` | `/topic/session.{id}` | `BR-DM-*` | [modules/directmessage](./modules/directmessage/README.md) |
| **Post** | `/api/v1/teams/{teamId}/posts` | `post` | `PostRedisStore` | `/topic/team.{id}` | `BR-POST-*` | [modules/post](./modules/post/README.md) |
| **Comment** | `/api/v1/posts/{postId}/comments` | `comment` | `CommentRedisStore` | `/topic/post.{id}` | `BR-CMT-*` | [modules/comment](./modules/comment/README.md) |
| **Event** | `/api/v1/teams/{teamId}/events` | `event` | `EventRedisStore` | `/topic/team.{id}` | `BR-EVT-*` | [modules/event](./modules/event/README.md) |
| **Custom Emoji** | `/api/v1/teams/{teamId}/emojis` | `custom_emoji` | `EmojiRedisStore` | `/topic/team.{id}` | `BR-EMJ-*` | [modules/emoji](./modules/emoji/README.md) |
| **Object Storage & Webhook** | `/api/v1/public-storage`, `/api/v1/private-storage`, `/api/minio/webhook` | Delegates to target domain | `TicketRedisStore` + MinIO `Public/PrivateStorageUploader` | Delegates to target domain | `BR-STR-*` | [modules/Storage](./modules/Storage/README.md) |
| **WebSocket Realtime** | `/ws`, `/ws-sockjs`, `/api/v1/ws-ticket` | None (ephemeral) | `TicketRedisStore` (`WS_TICKET`) + RabbitMQ | `/topic/{team,channel,post,session,user}.{id}` | `BR-WS-*` | [websocket](./websocket/README.md) |
