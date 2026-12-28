# ADR-006: HTTP Idempotency (`IK_LOG`) & After-Commit Side-Effect Discipline

- **Status:** Accepted *(Updated 2026-12-28: Migrated `IK::` key to `RedisKey.IK_LOG` inside centralized fail-closed `TicketRedisStore`)*
- **Date:** 2026-11-28 (Updated 2026-12-28)
- **Components:** `annotation/Idempotent.java`, `configuration/WebMvcConfig.java`, `filter/rest/IdempotencyInterceptor.java`, `infrastructure/cache/TicketRedisStore.java`, `infrastructure/constants/RedisKey.java`, `service/*/*Service.java`

---

## Context

Web and mobile clients retry POST/PUT/DELETE mutations after network timeouts or gateway disconnects. Without server-side idempotency, retries mint duplicate Snowflake-keyed records and emit duplicate WebSocket events. Equally, mutating Redis or publishing to RabbitMQ *before* MySQL commits causes phantom cache entries and false realtime pushes whenever a transaction rolls back.

## Idempotency State Machine (`RedisKey.IK_LOG`)

```mermaid
stateDiagram-v2
    [*] --> ABSENT : No key in Redis
    ABSENT --> STARTED : preHandle() SETNX IK_LOG key = STARTED (TTL 24h)
    STARTED --> STARTED : Concurrent duplicate request -> 409 Conflict
    STARTED --> ABSENT : afterCompletion() ex != null OR status >= 400 -> DEL key
    STARTED --> COMMITTED_STATUS : afterCompletion() status < 400 -> SET HTTP status (TTL 24h)
    COMMITTED_STATUS --> COMMITTED_STATUS : Retry within 24h -> Short-circuit & replay cached HTTP status
    COMMITTED_STATUS --> ABSENT : 24h TTL expires
```

## Decision

### 1. Declarative REST Idempotency (`@Idempotent` + `IdempotencyInterceptor` + `TicketRedisStore`)
- Registered on `/api/**` in `WebMvcConfig`; activates **only** when the controller handler method carries `@Idempotent`.
- **Required Headers:** `X-Idempotency-Key` and `X-User-Id` (returns HTTP `400 Bad Request` immediately if either is absent or blank).
- **Standardized Key Pattern (`RedisKey.IK_LOG`):** `peacockxt:ik:{userId}:{method}:{requestURI}:{idempotencyKey}` with TTL **24 hours**. Including `{method}` prevents collisions between `POST`, `PUT`, and `DELETE` sharing the same URI and key.
- **Fail-Closed Execution (`TicketRedisStore`):** `IdempotencyInterceptor` delegates exclusively to `TicketRedisStore`:
  - `buildIdempotencyKey(userId, method, url, idempotencyKey)`
  - `acquireIdempotencyLock(ikKey, "STARTED")` -> atomic `SETNX` returning null-safe primitive `boolean` (`Boolean.TRUE.equals(...)`).
  - `findIdempotencyStatus(ikKey)` -> differentiates `"STARTED"` (`409 Conflict`) from numeric status replay (e.g., `200`, `201`, `204`).
  - `saveIdempotencyStatus(ikKey, finalStatus)` / `deleteIdempotencyLog(ikKey)` in `afterCompletion`.
- Because `TicketRedisStore` intentionally bypasses `RedisOperationGuard`, a Redis outage fails `@Idempotent` writes fast rather than silently permitting duplicate mutations.

### 2. After-Commit Side-Effect Discipline
Every `@Transactional` write service executes in a strict four-phase sequence:
1. **Validate & Authorize:** `@Valid` Bean Validation at controller boundary -> `AccessGuard` RBAC/ABAC/lifecycle checks -> local domain invariants.
2. **Persist to MySQL:** `repository.save(...)` / bulk `@Modifying` update.
3. **Schedule Realtime Event:** `localEventDispatcher.dispatchToRabbitMQ(...)` (registers `TransactionSynchronization.afterCommit()`).
4. **Schedule Cache Sync:** `TransactionSynchronizationManager.registerSynchronization(afterCommit -> ...)` invoking `*RedisStore` (`cache*` / `evict*` / Lua index updates).

## Invariants

- On duplicate idempotent replays of `2xx` responses, `IdempotencyInterceptor` replays the cached HTTP status code only (empty body). Clients consuming JSON creation responses (`POST /memberships`, `POST /invites`, `PUT /users/me`, etc.) must handle status-only replay responses cleanly.
- Never execute `*RedisStore` mutations or `rabbitTemplate.convertAndSend` eagerly before MySQL commits inside `@Transactional`.
- `Update*` services prefer **cache eviction (`DEL`)** over blind overwrite to eliminate concurrent write-reorder races (`UpdateTeamService` updates `TEAM_INFO` and evicts `TEAM_SEARCH_NAME` for both old and new normalized names after commit).

## Consequences

- **Pros:** Safe client retries on timeouts, zero duplicate records/broadcasts, zero cache or event pollution on rollback, and centralized keyspace governance under `RedisKey.IK_LOG` + `TicketRedisStore`.
- **Cons:** `@Idempotent` endpoints require Redis availability (intentional fail-closed safety trade-off).
