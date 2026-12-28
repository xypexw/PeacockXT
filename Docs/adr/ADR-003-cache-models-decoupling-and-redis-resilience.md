# ADR-003: Immutable Java 21 Cache Records, `*RedisStore` Architecture & Redis Resilience

- **Status:** Accepted *(Updated 2026-12-28: Migrated all 14 `Cache*` models to Java 21 `record`s, renamed `*RedisDao` to `*RedisStore`, consolidated `TicketRedisStore`, destreamed hot path)*
- **Date:** 2026-11-28 (Updated 2026-12-28)
- **Components:** `infrastructure/cache/models/*`, `infrastructure/cache/*RedisStore.java`, `infrastructure/cache/RedisLuaScripts.java`, `infrastructure/cache/RedisCacheUtils.java`, `infrastructure/cache/RedisOperationGuard.java`, `infrastructure/cache/RedisBatch.java`, `configuration/RedisConfig.java`, `configuration/JacksonConfig.java`, `service/RedisRetryManager.java`

---

## Context

Early iterations serialized JPA `@Entity` objects directly into Redis via Jackson + `Hibernate6Module`, leading to `MismatchedInputException` on lazy proxies, tight schema coupling, slow Redis outage stalls, scattered raw `StringRedisTemplate` calls across services, and unnecessary Stream allocation overhead on hot cache loops.

## Cache Layer & Resilience Architecture

```mermaid
flowchart TD
    SVC["Domain Services & 9 *Providers"] --> STORES["10 Fail-Open *RedisStore Classes (Zero Streams, Owner-First Params)"]
    SVC --> TSTORE["1 Fail-Closed TicketRedisStore (WS / Upload / Invite / IK_LOG)"]

    STORES --> UTILS["RedisCacheUtils (addJitter, formatLexId, parseLongSet, buildKeys)"]
    STORES --> LUA["RedisLuaScripts (ZSET_ADD_IF_EXISTS, SET_ADD_IF_EXISTS, SET_REPLACE_ATOMIC)"]
    TSTORE --> LUA2["RedisLuaScripts.CONSUME_INVITE_TICKET"]

    STORES --> GUARD["RedisOperationGuard (Threshold = 5, Open = 15s)"]
    GUARD -->|"safeRead()"| READ["RedisTemplate / StringRedisTemplate -> Fallback on Failure"]
    GUARD -->|"safeWrite()"| WRITE["RedisBatch (Chunks of 250) -> Drop on Failure (No Stale Retry)"]
    GUARD -->|"safeInvalidate()"| INV["DEL / ZREM / SREM / HDEL"]
    INV -.->|"On Failure or Open Circuit"| RETRY["RedisRetryManager (Bounded Queue 5,000, @Scheduled 5s, Batch 100, Max 3 Retries)"]

    TSTORE -->|"Direct Fail-Closed Execution"| REDIS[("Redis")]
    READ --> REDIS
    WRITE --> REDIS
    INV --> REDIS
    RETRY --> REDIS
```

## Decision

### 1. 14 Immutable Java 21 `Cache*` `record`s (`infrastructure/cache/models/`)
Every value stored in Redis is an immutable `@Builder public record` with scalar foreign keys and zero JPA annotations:
- **Domain Entity Records (11):** `CacheUser`, `CacheTeam`, `CacheMembership`, `CacheChannel`, `CacheMessage`, `CachePrivateSession`, `CacheDirectMessage`, `CachePost`, `CacheComment`, `CacheEvent`, `CacheCustomEmoji`.
- **Search & Ticket Records (3):** `CacheTeamSearchResult`, `CacheInviteTicket` (`@JsonFormat(shape = JsonFormat.Shape.STRING)` on `teamId` and `createdBy` so Lua's 53-bit `cjson` numbers never truncate 64-bit Snowflakes), `CacheUploadTicket`.
- **Credential Hygiene:** `CacheUser` has **no `password` component** at the type level, guaranteeing Argon2id hashes can never be serialized into Redis.
- **Typed `RedisConfig` Templates (15 beans):** `RedisConfig` creates per-record `RedisTemplate<String, Cache*>` beans (plus `redisTemplate` and `longRedisTemplate`) backed by `StringRedisSerializer` keys and `Jackson2JsonRedisSerializer` using a copy of `globalObjectMapper` (`BlackbirdModule`, `JavaTimeModule`, ISO-8601 dates, `FAIL_ON_UNKNOWN_PROPERTIES = false`, zero `Hibernate6Module`).

### 2. 11 `*RedisStore` Classes & Coding Standards
Renamed all `*RedisDao` classes to `*RedisStore` to accurately reflect their Redis-specific keyspace, ZSET/SET/HASH, and Lua semantics:
- **10 Fail-Open Cache Stores:** `UserSessionRedisStore`, `TeamChannelRedisStore`, `MembershipRedisStore`, `MessageRedisStore`, `DirectMessageRedisStore`, `PostRedisStore`, `CommentRedisStore`, `EventRedisStore`, `EmojiRedisStore`, `PrivateSessionRedisStore`.
- **1 Fail-Closed Security Store:** `TicketRedisStore` — consolidates `TEAM_INVITE_TICKET`, `WS_TICKET`, `UPLOAD_TICKET`, `UPLOAD_TICKET_COMMITTED`, and `IK_LOG` so zero raw `RedisTemplate`/`StringRedisTemplate` usage leaks outside `infrastructure/cache/` and `RedisConfig`.
- **Unified Conventions:**
  - Standardized verbs: `find*`, `cache*`, `evict*`, `index*`, `remove*FromIndex`, `replace*Index`, `exists*`, `is*`.
  - **Owner-first parameter ordering:** Always `(ownerId, childId/childIds)` — e.g., `indexTeamMember(teamId, userId)`, `indexUserTeam(userId, teamId)`, `cacheTeamPostIndex(teamId, postIds)`, `findMembershipsByTeam(teamId, userIds)`.
  - **Null-safe primitive `boolean`:** Every existence/lock predicate returns primitive `boolean` via `Boolean.TRUE.equals(...)`, eliminating unboxing `NullPointerException`s.
  - **Destreamed hot path:** Zero `.stream()` pipelines across `infrastructure/cache/` — uses pre-sized `ArrayList`, `HashMap.newHashMap`, and `LinkedHashSet.newLinkedHashSet` loops.

### 3. Circuit Breaker & Split Write/Invalidate Semantics (`RedisOperationGuard`)
- **Circuit Breaker:** Opens for `OPEN_WINDOW_MS = 15,000 ms` after `FAILURE_THRESHOLD = 5` consecutive Redis failures; resets immediately on the first successful probe after the window elapses.
- **`safeRead(action, fallback, name)`:** Returns `fallback` (`null`, `List.of()`, `Set.of()`, `Map.of()`, `false`) when open or failing so Read Services/Providers fall back cleanly to MySQL.
- **`safeWrite(action, name)`:** Best-effort cache population. Never queued to `RedisRetryManager` on failure to prevent stale payload resurrection later.
- **`safeInvalidate(action, name)`:** Cache eviction (`DEL`, `ZREM`, `SREM`, `HDEL`). Delegated to `RedisRetryManager.execute(action)` on failure or open circuit so stale entries are purged once Redis recovers.

### 4. Bounded Retry Queue (`RedisRetryManager`) & Chunked Pipelining (`RedisBatch`)
- **`RedisRetryManager`:** Bounded `LinkedBlockingQueue<>(5_000)` protects JVM heap; `@Scheduled(fixedDelay = 5_000)` drains up to `BATCH_SIZE = 100` tasks/cycle with `MAX_RETRIES = 3` attempts. `executeAsync` uses Java 21 virtual threads (`Thread.ofVirtual().name("redis-backfill-", ...)`).
- **`RedisBatch`:** Pipelines `SETEX` (`multiSetWithTtl`, fallback TTL `3,600s`) and `SREM` (`multiSetRemove`, `multiSetRemovePairs`) in chunks of `CHUNK_SIZE = 250` to cap memory pressure and avoid blocking Redis's single-threaded event loop.

### 5. Map-Based Batch Hydration Pattern
All Read Services and `*Provider.findByIds` methods hydrate entity details via a `Map<Long, Cache*>` pool:
1. `multiGet` from Redis -> insert non-null hits into `pool` (gracefully handles partial hits or open-circuit empty list).
2. Query MySQL `findAllById(missingIds)` -> populate `pool` and write missing entries back via `RedisBatch.multiSetWithTtl` with jittered TTL (`baseTtl + 0..1799s`).
3. Assemble ordered output by iterating the original ID sequence and reading `pool.get(id)`.

## Invariants

- `infrastructure/cache/*` must have **zero imports** from `com.github.peacockxt.models.*`.
- Every cache store write applies jitter (`RedisCacheUtils.addJitter`, `0..1799s`) to prevent synchronized expiry stampedes.
- `TicketRedisStore` **must never** wrap operations in `RedisOperationGuard` (fail-closed by design).

## Consequences

- **Pros:** Compile-time immutability via Java 21 records, zero Hibernate proxy bugs, zero password leakage into Redis, low-allocation destreamed hot loops, graceful MySQL fallback during Redis degradation, and strict fail-closed security for tickets/idempotency.
- **Cons:** Explicit `Entity -> Cache*` builder conversion inside `*Provider`s and services (kept inline deliberately for zero reflection magic).
