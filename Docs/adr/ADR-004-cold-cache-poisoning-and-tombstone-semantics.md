# ADR-004: Cold-Cache Poisoning Protection & Deletion Semantics

- **Status:** Accepted *(Updated 2026-12-28: Centralized `RedisLuaScripts` across ZSET and Membership SET stores; Emoji write switched to evict-then-rewarm)*
- **Date:** 2026-11-28 (Updated 2026-12-28)
- **Components:** `infrastructure/cache/RedisLuaScripts.java`, `infrastructure/cache/*RedisStore.java`, `service/*/Delete*Service.java`, `service/*/Read*Service.java`, `service/storage/EmojiService.java`, `repository/implementation/*Repository.java`

---

## Context

1. **Cold-Cache Poisoning:** Because Read Services treat any non-empty Redis index (`!ids.isEmpty()`) as a cache hit and skip MySQL, blindly executing `ZADD` or `SADD` on a write when an index key is cold (evicted, expired, or never hydrated) creates a 1-element partial index. Subsequent reads then return only that 1 record and hide all historical MySQL records until expiry.
2. **Bounded Index Memory:** Without trimming, high-traffic chat ZSETs grow unbounded in Redis RAM.
3. **Divergent Deletion Semantics:** Chat timelines (`Message`, `DirectMessage`) must preserve conversation structure and reply anchors via visible placeholders ("Message has been deleted"), whereas structural/catalog entities (`Channel`, `Post`, `Comment`, `Event`, `CustomEmoji`, `Team`, `Membership`) must vanish from active listings once deleted.

## Cold-Cache Guard & Deletion Decision Flow

```mermaid
flowchart TD
    WRITE["Transactional Write Committed (afterCommit)"] --> KIND{"Index Structure Type?"}

    KIND -->|"7 ZSET Stores (Msg, DM, Channel, Post, Comment, Event, Inbox)"| ZLUA["RedisLuaScripts.ZSET_ADD_IF_EXISTS"]
    ZLUA --> ZEX{"EXISTS KEYS[1] == 1?"}
    ZEX -->|"Yes (Warm Index)"| ZADD["ZADD 0 %019d + ZREMRANGEBYRANK 0 -(MAX+1) + EXPIRE jitteredTTL"]
    ZEX -->|"No (Cold Index)"| ZNOOP["Return 0 (No-Op) -> Next Page-1 Read Hydrates Full Top-N From MySQL"]

    KIND -->|"Membership SET Stores (MBS_IN_TEAMS, USER_MBS)"| SLUA["RedisLuaScripts.SET_ADD_IF_EXISTS"]
    SLUA --> SEX{"EXISTS KEYS[1] == 1?"}
    SEX -->|"Yes (Warm Set)"| SADD["SADD member + EXPIRE jitteredTTL"]
    SEX -->|"No (Cold Set)"| SNOOP["Return 0 (No-Op) -> Next Read Runs SET_REPLACE_ATOMIC From MySQL"]

    KIND -->|"Team Custom Emoji Hash (TEAM_EMOJIS)"| EEVICT["EmojiService.createEmoji -> evictTeamEmojis(teamId) (DEL hash)"]
    EEVICT --> EWARM["Next GET /emojis Re-Warms Complete Hash From MySQL"]
```

## Decision

### 1. Centralized Atomic Lua Guards (`RedisLuaScripts`)
All cold-cache index guards live in `infrastructure/cache/RedisLuaScripts.java` using Java 21 Text Blocks:
- **`ZSET_ADD_IF_EXISTS` (all 7 ZSET stores):** Atomically checks `EXISTS KEYS[1] == 1`; if warm, inserts `%019d` with score `0`, trims oldest entries via `ZREMRANGEBYRANK 0 -(MAX_INDEX_SIZE + 1)`, and refreshes jittered TTL. If cold, returns `0` without poisoning the index (the entity's detail key is still cached).
  - `MAX_INDEX_SIZE` caps: **`300`** (`MessageRedisStore`, `DirectMessageRedisStore`), **`500`** (`CommentRedisStore`, `PostRedisStore`, `EventRedisStore`, `TeamChannelRedisStore`), **`1,000`** (`PrivateSessionRedisStore`).
- **`SET_ADD_IF_EXISTS` (`MembershipRedisStore`):** Atomically guards `MBS_IN_TEAMS` (storing `userId` strings) and `USER_MBS` (storing `teamId` strings) against cold-set poisoning in a single Redis RTT (superseding earlier 2-RTT `hasKey` checks).
- **`SET_REPLACE_ATOMIC` (`MembershipRedisStore`):** Atomically replaces a membership Set (`DEL` -> chunked `SADD` in slices of `500` to avoid Lua `unpack` stack overflow -> `EXPIRE`) during MySQL cold-hydration.
- **Emoji Evict-Then-Rewarm (`EmojiService` + `EmojiRedisStore`):** On emoji creation (`EmojiService.createEmoji`), `afterCommit()` calls `emojiRedisStore.evictTeamEmojis(teamId)` (`DEL TEAM_EMOJIS`), eliminating partial-hash races entirely; the next `GET /emojis` hydrates the entire active emoji hash from MySQL.

### 2. Two Distinct Deletion Models

| Domain Group | Model | MySQL Mutation | Redis Index Mutation | Redis Detail Mutation | Read & Hydration Behavior |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **`Message`, `DirectMessage`** | **Visible Tombstone** | `status = "DELETED"`, `content = "Message has been deleted"` (or `"Message have been deleted"` for DM) | **Retain ID in ZSET** (no `ZREM`) | `DEL` detail key (`evictMessage` / `evictDirectMessage`) | Cursor queries do **not** filter `DELETED`; Read Services hydrate the tombstone row from MySQL, re-cache it, and render it to keep timelines and reply links coherent. |
| **`Channel`, `Post`, `Comment`, `Event`** | **Hidden Soft-Delete** | `status = "DELETED"` (`Comment` also sets `content = "COMMENT HAS BEEN DELETED"`) | **`ZREM` ID from ZSET** (plus cascade-delete child index when deleting Channel or Post) | `DEL` detail key | Repository cursor queries filter `status != 'DELETED'`; Read Services defensively skip `DELETED` entries (`continue`). |
| **`CustomEmoji`** | **Hidden Soft-Delete (Name-Reusable)** | `status = "DELETED"`; recreating same `(teamId, emojiName)` hard-deletes & flushes prior `DELETED` row (`findDeletedByTeamIdAndEmojiName`) before insert | `HDEL` field (`evictEmoji(teamId, emojiName)`) + MinIO object delete | Same hash field | `findByTeamIdAndStatus(teamId, "DEFAULT")` + `findActiveByTeamIdAndEmojiName` exclude `DELETED`; builder skips `DELETED`. |
| **`Team`** | **Hidden Soft-Delete + Cascade** | `status = "DELETED"` + bulk soft-delete memberships (`status = "DELETED"`) | Evict `TEAM_INFO`, `TEAM_SEARCH_NAME`, `TEAM_CHANNELS`, `TEAM_POST_INDEX`, `TEAM_EVENT_INDEX`, `TEAM_EMOJIS`, `USER_TEAM_MBS`, `MBS_IN_TEAMS`, and `SREM` `teamId` from each member's `USER_MBS` | `DEL TEAM_INFO` & `TEAM_SEARCH_NAME` | `ReadTeamService` excludes `DELETED` teams (and `PENDING` memberships on bulk GET) and never writes `DELETED` rows back into Redis. |
| **`Membership`** | **Hidden Soft-Delete + In-Place Reactivation** | `status = "DELETED"` (`updated_at = now`); re-joining or admin re-add reactivates the same row under `uk_membership_user_team` (`DELETED -> ACTIVE` or `PENDING`) | `SREM` `userId` from `MBS_IN_TEAMS` and `teamId` from `USER_MBS` | `DEL USER_TEAM_MBS` | Active queries filter `status = 'ACTIVE'`; `AccessGuard` rejects `PENDING` and `DELETED` memberships with `403 Forbidden`. |

## Behavioral Nuances & Protection Guarantees

- **Tombstone-Resurrection & Double-Delete Guard:** Every edit and delete service rejects already-`DELETED` entities with `409 Conflict` (or `404 Not Found` if the parent resource is deleted), blocking resurrection and duplicate `DELETE_*` events.
- **Reply-Target Comment Hydration:** `ReadCommentService` hydrates reply parents via `findAllById` without filtering `DELETED`, so replies to a deleted comment still display `"COMMENT HAS BEEN DELETED"`.
- **Plain-Text Tombstone Content:** `DeleteMessageService` and `DeleteDirectMessageService` overwrite `content` with a plain string rather than JSON; clients must check `status === "DELETED"` before JSON-parsing message content.
