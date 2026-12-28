# ADR-002: 64-bit Snowflake ID Generation & Lexicographical ZSET Cursor Pagination

- **Status:** Accepted *(Updated 2026-12-28: Standardized `*RedisStore`, `RedisCacheUtils.formatLexId`, and JPA cursor repositories)*
- **Date:** 2026-11-28 (Updated 2026-12-28)
- **Components:** `service/SnowflakeIdGenerator.java`, `infrastructure/cache/RedisCacheUtils.java`, `infrastructure/cache/*RedisStore.java`, `repository/implementation/*Repository.java`

---

## Context

1. **Offset Pagination Degradation:** SQL `OFFSET N` scans and discards `N` rows per page and drifts under concurrent inserts. Monotonic 64-bit time-ordered Snowflake IDs enable O(log N) keyset pagination (`id < :cursorId ORDER BY id DESC`) backed by covering composite B-Tree indexes.
2. **IEEE-754 Double Precision Loss in Redis ZSETs:** Redis ZSET scores are IEEE-754 64-bit floating-point numbers (`double`), whose exact integer precision caps at $2^{53} \approx 9.007 \times 10^{15}$. Because `SnowflakeIdGenerator` shifts millisecond timestamps since `2024-01-01` left by 22 bits, live Snowflake IDs exceed $2^{53}$. Using Snowflake IDs as ZSET `score` truncates low bits (`cursorId - 1 == cursorId`), producing duplicate or skipped timeline entries.
3. **Java 21 Virtual Thread Compatibility:** Intrinsic `synchronized` monitors can pin virtual threads during lock contention; `ReentrantLock` avoids pinning.

## Snowflake 64-Bit Layout & Cursor Pagination Flow

```mermaid
flowchart LR
    subgraph BITS["64-Bit Signed Long Snowflake Layout (Epoch: 2024-01-01T00:00:00Z = 1704067200000L)"]
        B0["Bit 63: Sign (0)"] --> B1["Bits 62..22: 41-bit Timestamp Delta (~69 years)"]
        B1 --> B2["Bits 21..12: 10-bit workerId (0..1023)"]
        B2 --> B3["Bits 11..0: 12-bit sequence (0..4095 / ms)"]
    end

    B3 --> FMT["RedisCacheUtils.formatLexId(id) -> %019d"]
    FMT --> ZSET["Redis ZSET (StringRedisTemplate, score = 0.0, exact byte-lex order)"]
```

```mermaid
flowchart TD
    REQ["Read Request (ownerId, cursorId, limit)"] --> Q1{"cursorId == null?"}

    Q1 -->|"Yes (Page 1 / Hot Head)"| R1["Redis ZREVRANGE key 0 (limit - 1)"]
    R1 --> H1{"Non-empty?"}
    H1 -->|"Yes (Cache Hit)"| HYDRATE["Batch multiGet Detail Keys + SQL IN Miss Backfill"]
    H1 -->|"No (Cold / Open Circuit)"| DB1["MySQL find*BeforeCursor(ownerId, Long.MAX_VALUE, PageRequest(0, cacheLimit))"]
    DB1 --> WARM["Warm ZSET via cache*Index(ownerId, ids) + Trim to MAX_INDEX_SIZE"]
    WARM --> SLICE["Slice first limit IDs"] --> HYDRATE

    Q1 -->|"No (Scroll Older)"| R2["Redis ZREVRANGEBYLEX key (formatLexId(cursorId) - LIMIT 0 limit"]
    R2 --> H2{"Non-empty?"}
    H2 -->|"Yes (Inside Hot Window)"| HYDRATE
    H2 -->|"No (Deeper Than Window or Cold)"| DB2["MySQL find*BeforeCursor(ownerId, cursorId, PageRequest(0, limit))"]
    DB2 -->|"NEVER write historical IDs back into hot-head ZSET"| HYDRATE
```

## Decision

1. **Snowflake Generator (`SnowflakeIdGenerator`):**
   - Epoch: `2024-01-01T00:00:00Z` (`1704067200000L`).
   - Layout: `41-bit timestamp delta | 10-bit workerId (0..1023) | 12-bit sequence (0..4095)` — up to 4,096 IDs/ms per worker across 1,024 workers.
   - Concurrency: Protected by `ReentrantLock` (`@PostConstruct` validates `0 <= workerId <= 1023`).
   - Clock regression guard: Throws `RuntimeException` if `currentTime < lastTimestamp`; waits until the next millisecond when `sequence` wraps to `0`.
2. **Zero-Padded Lexicographical ZSET Indexing (`score = 0.0`):**
   - All 7 ZSET stores (`MessageRedisStore`, `DirectMessageRedisStore`, `CommentRedisStore`, `PostRedisStore`, `EventRedisStore`, `TeamChannelRedisStore`, `PrivateSessionRedisStore`) store members via `StringRedisTemplate`.
   - Every Snowflake ID is formatted via `RedisCacheUtils.formatLexId(Long id)` (`"%019d".formatted(id)` — matching `Long.MAX_VALUE = 9223372036854775807`) with `score = 0.0`.
   - With identical scores, Redis sorts ZSET members purely by lexicographical byte order, yielding exact 64-bit numeric order with zero precision loss.
   - ZSET pagination and write logic is intentionally kept explicit inside each `*RedisStore` rather than hidden behind a generic abstraction, while sharing `RedisLuaScripts.ZSET_ADD_IF_EXISTS` and `RedisCacheUtils.formatLexId`.
3. **Standardized Keyset Cursor Repositories & Covering Indexes:**

| Domain | ZSET Store & Cap | Standardized JPA Cursor Method (Java 21 Text Block) | Aligned MySQL Composite Index |
| :--- | :--- | :--- | :--- |
| **Message** | `MessageRedisStore` (`300`) | `MessageRepository.findMessageIdsByChannelIdBeforeCursor` | `idx_channel_message (channel_id, message_id)` |
| **DirectMessage** | `DirectMessageRedisStore` (`300`) | `DirectMessageRepository.findMessageIdsBySessionIdBeforeCursor` | `idx_session_message (session_id, message_id)` |
| **Channel** | `TeamChannelRedisStore` (`500`) | `ChannelRepository.findActiveChannelIdsByTeamIdBeforeCursor` | `idx_channel_team_id_status (team_id, channel_id, status)` |
| **Post** | `PostRedisStore` (`500`) | `PostRepository.findActivePostIdsByTeamIdBeforeCursor` | `idx_post_team_id_status (team_id, post_id, status)` |
| **Comment** | `CommentRedisStore` (`500`) | `CommentRepository.findActiveCommentIdsByPostIdBeforeCursor` | `idx_comment_post_id_status (post_id, comment_id, status)` |
| **Event** | `EventRedisStore` (`500`) | `EventRepository.findActiveEventIdsByTeamIdBeforeCursor` | `idx_event_team_id_status (team_id, event_id, status)` |
| **PrivateSession** | `PrivateSessionRedisStore` (`1,000`) | `PrivateSessionRepository.findSessionIdsByUserId` | `idx_connector_receiver (connector_id, receiver_id)`, `idx_receiver (receiver_id)` |

## Invariants

- All Snowflake IDs stored in ZSETs **must** be non-negative (`>= 0`) and encoded with `RedisCacheUtils.formatLexId`.
- Every member in a lex ZSET **must** have `score = 0.0` (never mix scored and zero-scored members in the same key).
- Historical cursor fallback reads (`cursorId != null`) **must never** backfill into the hot-head ZSET index (doing so creates gaps between the head and tail).

## Consequences

- **Pros:** Exact 64-bit ordering, zero drift under concurrent writes, O(log N + M) Redis hot-head reads, covering B-Tree scans on deep MySQL history.
- **Cons:** Forward/backward cursor-only navigation (no random "jump to page N").
