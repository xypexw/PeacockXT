# ADR-002: 64-bit Snowflake ID Generation & Lexicographical ZSET Cursor Pagination

- **Status:** Accepted
- **Date:** 2026-11-28
- **Components:** `service/SnowflakeIdGenerator.java`, `infrastructure/cache/*RedisDao.java`, `repository/implementation/*Repository.java`

---

## Context

1. **ID Generation & Ordering:** Offset-based pagination (`OFFSET N`) degrades linearly on MySQL at high page depths and drifts under concurrent inserts. Time-ordered 64-bit Snowflake IDs enable monotonic `id < :cursorId ORDER BY id DESC` keyset pagination with covering composite B-Tree indexes.
2. **IEEE-754 Double Precision Loss in Redis ZSETs:** Redis ZSET scores are IEEE-754 64-bit floating-point numbers (`double`), which represent integers accurately only up to $2^{53} \approx 9.007 \times 10^{15}$. Because `SnowflakeIdGenerator` uses a 2024-01-01 epoch shifted left by 22 bits, all real Snowflake IDs exceed $2^{53}$. Storing Snowflake IDs as ZSET `score` truncates the lowest bits (`cursorId - 1 == cursorId`), causing duplicate rows or skipped pages.
3. **Virtual Thread Pinning:** Using `synchronized` on ID generation can pin Java 21 virtual threads during lock contention.

## Decision

1. **Snowflake Layout (`SnowflakeIdGenerator`):**
   - Epoch: `2024-01-01T00:00:00Z` (`1704067200000L`)
   - Bit allocation: `41-bit timestamp delta | 10-bit workerId (0..1023) | 12-bit sequence (0..4095)`
   - Concurrency: Guarded by `ReentrantLock` (not `synchronized`) to remain Java 21 virtual-thread friendly.
   - Clock regression protection: Throws `RuntimeException` if `currentTime < lastTimestamp`.
2. **Lexicographical ZSET Indexing (Score = `0.0`):**
   - All 7 ZSET index DAOs (`MessageRedisDao`, `DirectMessageRedisDao`, `CommentRedisDao`, `PostRedisDao`, `EventRedisDao`, `TeamChannelRedisDao`, `PrivateSessionRedisDao`) use `StringRedisTemplate`.
   - Every Snowflake `Long` ID is encoded as a fixed-width **19-digit zero-padded decimal string**: `String.format("%019d", id)` (since `Long.MAX_VALUE` is 19 digits: `9223372036854775807`).
   - Every ZSET member is inserted with `score = 0.0`, forcing Redis to sort purely by lexicographical byte order — which matches exact 64-bit unsigned numeric order with zero precision loss.
3. **Cursor Read & Deep-History Fallback Protocol:**
   - **Page 1 (`cursorId == null`):** Read `ZREVRANGE key 0 (limit - 1)`. On cache miss, query MySQL for the top `cacheLimit` (`300` or `500`) IDs (`id < Long.MAX_VALUE ORDER BY id DESC`), warm the ZSET via `save*IndexesBatch`, and return the first `limit` IDs.
   - **Subsequent Pages (`cursorId != null`):** Read `ZREVRANGEBYLEX key (formatId(cursorId) - LIMIT 0 limit`. If Redis returns empty (either cold cache or user scrolled deeper than the cached 300/500 window), query MySQL directly for `limit` IDs (`id < :cursorId ORDER BY id DESC`) and **do not** write those historical IDs back into the hot-head ZSET (preventing ZSET gap corruption).
4. **Aligned MySQL Composite Indexes:**
   - `channel`: `idx_channel_team_id_status (team_id, channel_id, status)`
   - `message`: `idx_channel_message (channel_id, message_id)`
   - `direct_message`: `idx_session_message (session_id, message_id)`
   - `post`: `idx_post_team_id_status (team_id, post_id, status)`
   - `comment`: `idx_comment_post_id_status (post_id, comment_id, status)`
   - `event`: `idx_event_team_id_status (team_id, event_id, status)`

## Invariants

- All Snowflake IDs stored in ZSETs must be non-negative (`>= 0`) and formatted via `%019d`.
- All members in a given ZSET key **must** have `score = 0.0` (never mix legacy non-zero scored members; run `FLUSHDB` when upgrading from older cache formats).
- Historical cursor fallback (`cursorId != null`) **must never** backfill into the ZSET index.

## Consequences

- **Pros:** Exact 64-bit ordering, zero pagination drift, O(log N + M) Redis reads, index-only covering scans on MySQL fallback.
- **Cons:** Clients must use the last returned ID as `cursorId` (no random page jumps like "page 7").
