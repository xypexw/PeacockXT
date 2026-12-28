# ADR-008: Centralized `AccessGuard`, Pure Providers, 3-State Membership & Invite Tickets

- **Status:** Accepted *(Updated 2026-12-28: Added `requireBatchResourceAccess`, Lua-guarded `MembershipRedisStore` storing `userId`/`teamId` sets without `MBS_INFO`, and Lua-backed Team Invite Links)*
- **Date:** 2026-12-12 (Updated 2026-12-28)
- **Components:** `security/guard/AccessGuard.java`, `exception/AppException.java`, `exception/ErrorCode.java`, `controller/GlobalExceptionHandler.java`, `service/provider/*Provider.java`, `infrastructure/cache/MembershipRedisStore.java`, `infrastructure/cache/TicketRedisStore.java`, `infrastructure/cache/RedisLuaScripts.java`, `models/Membership.java`, `service/membership/*Service.java`

---

## Context

Scattered policy classes, read-through providers that also wrote/validated business state, inconsistent `400` business exceptions, and legacy trust in client-supplied `X-Membership-Id` / `X-User-Role` headers made authorization brittle and error-prone. Introducing `PENDING` approval, soft-deleted `DELETED` memberships, batch private downloads, and multi-use Team Invite Links required a single authoritative enforcement choke point and strictly pure data providers.

## `AccessGuard` Decision Hierarchy & 3-State Membership Lifecycle

```mermaid
flowchart TD
    CALL["Incoming REST / Storage / WebSocket Call (X-User-Id)"] --> AUTH["requireAuthenticatedUserId / requireActiveCaller"]
    AUTH -->|"userId <= 0 or missing/unknown"| E401["401 UNAUTHORIZED"]
    AUTH -->|"UserStatus BANNED/SUSPENDED/DELETED/INACTIVE"| E403U["403 FORBIDDEN"]

    AUTH --> RES{"Resource Scope?"}
    RES -->|"Team / Channel / Post"| PARENT["Verify Active Non-DELETED Parent (+ expectedTeamId anti-IDOR)"]
    PARENT -->|"Missing or DELETED or Cross-Team"| E404["404 NOT_FOUND"]
    PARENT --> MBS["Lookup USER_TEAM_MBS(userId, teamId) via MembershipProvider"]
    MBS -->|"Absent / PENDING / DELETED"| E403M["403 FORBIDDEN"]
    MBS -->|"ACTIVE"| ROLE{"Required Permission Level?"}
    ROLE -->|"Member (Read / WS)"| OK["Return Guard-that-Returns Record"]
    ROLE -->|"Writer (Create/Edit/Upload)"| CHK_W{"Role == READER?"}
    CHK_W -->|"Yes"| E403R["403 FORBIDDEN"]
    CHK_W -->|"No (MEMBER/LEADER/ADMIN/OWNER)"| OK
    ROLE -->|"Admin (Manage Team/Members/Invites)"| CHK_A{"OWNER or ADMIN?"}
    CHK_A -->|"No"| E403A["403 FORBIDDEN"]
    CHK_A -->|"Yes"| OK

    RES -->|"PrivateSession (DM)"| SESS["Verify Non-DELETED Session & caller in (connectorId, receiverId)"]
    SESS -->|"Not Participant"| E403S["403 FORBIDDEN"]
    SESS -->|"Participant"| OK

    RES -->|"Batch Private Downloads"| BATCH["requireBatchResourceAccess(): Batch multiGet Channels/Posts/Sessions + Single getActiveTeamIdsOfUser()"]
    BATCH --> OK
```

```mermaid
stateDiagram-v2
    [*] --> ACTIVE : CreateTeam (OWNER) / Join PUBLIC / Admin Add / Accept Invite Link
    [*] --> PENDING : Self-Service Join PRIVATE Team
    PENDING --> ACTIVE : Admin Approve / Admin Direct Add / Accept Invite Link
    PENDING --> DELETED : User Cancels Request or Admin Rejects
    ACTIVE --> DELETED : Member Leaves (not last OWNER) / Admin Kicks / Team Soft-Deleted
    DELETED --> ACTIVE : Re-Join PUBLIC / Admin Re-Add / Accept Invite Link (In-place row reactivation)
    DELETED --> PENDING : Re-Join PRIVATE Team (In-place row reactivation)
```

## Decision

### 1. Pure Read-Only `*Provider` Layer (`service/provider/*`)
All 9 providers (`UserProvider`, `TeamProvider`, `MembershipProvider`, `ChannelProvider`, `PostProvider`, `MessageProvider`, `CommentProvider`, `DirectMessageProvider`, `PrivateSessionProvider`) are strictly read-through caches:
- Expose `Optional<Cache*> findById(Long id)`, batch `Map<Long, Cache*> findByIds(Collection<Long> ids)` (single `multiGet` + single SQL `IN` on miss + pipelined cache backfill), `MembershipProvider.findByUserAndTeam(userId, teamId)`, `MembershipProvider.getActiveTeamIdsOfUser(userId)`, and static `toCache*` record builders.
- Zero `has*()` helpers, zero writes/deletes, zero custom DB exception wrappers.

### 2. Single Centralized Choke Point (`security/guard/AccessGuard`)
Uses the **Guard-that-Returns** pattern so callers reuse verified `Cache*` records without redundant lookups:
- `requireAuthenticatedUserId`, `requireActiveCaller`, `requireActiveTargetUser`, `requireActiveTeam`.
- `requireTeamAccess` -> `TeamAccess(CacheTeam, CacheMembership)`, `requireTeamMember`, `requireTeamWriter`, `requireTeamAdmin`.
- `requireChannelAccess` -> `ChannelAccess(CacheChannel, CacheMembership)`, `requirePostAccess` -> `PostAccess(CachePost, CacheMembership)`.
- `requireSessionParticipant` -> `CachePrivateSession`.
- `requireBatchResourceAccess(userId, channelIds, postIds, sessionIds)` -> batch-validates multi-resource private storage downloads in O(1) Redis/SQL round-trips (falling back to `requireTeamMember` only on a mismatched team to return exact `PENDING` vs. non-member `403` messages).

### 3. Semantic Exception & Error Contract
`AppException` + `ErrorCode` (`VALIDATION_ERROR` `400`, `UNAUTHORIZED` `401`, `FORBIDDEN` `403`, `NOT_FOUND` `404`, `CONFLICT` `409`, `PAYLOAD_TOO_LARGE` `413`, `INTERNAL_ERROR` `500`) handled centrally by `GlobalExceptionHandler` returning `ErrorResponse(error, message, traceId)`.

### 4. 3-State Membership, Simplified Redis Sets & Lua Invite Tickets
- **Membership Entity & Redis Model:** `membership` enforces `uk_membership_user_team (user_id, team_id)` and `idx_membership_team_status (team_id, status)`. In Redis (`MembershipRedisStore`), entity records live solely at `USER_TEAM_MBS` (`peacockxt:mbs:u:{userId}:t:{teamId}`); `MBS_IN_TEAMS` (`peacockxt:teams:{teamId}:mbs`) stores **active `userId` strings**, and `USER_MBS` (`peacockxt:user:{userId}:mbs`) stores **active `teamId` strings** guarded atomically by `RedisLuaScripts.SET_ADD_IF_EXISTS` and `SET_REPLACE_ATOMIC` (`MBS_INFO` does not exist).
- **Soft-Delete & In-Place Reactivation:** Leaving, kicking, rejecting, or team deletion transitions `status -> DELETED`. Re-joining or re-adding reuses the existing `(userId, teamId)` row in-place, preserving `membershipId` without violating `uk_membership_user_team`.
- **Team Invite Links (`POST /teams/{id}/invites`, `GET /invites/{code}`, `POST /invites/{code}/accept`, `DELETE /teams/{id}/invites/{code}`):**
  - Stored in fail-closed `TicketRedisStore` (`RedisKey.TEAM_INVITE_TICKET`, TTL `5m..7d`, default `24h`, optional `maxUses` `1..1000`, 9-byte `SecureRandom` Base64URL code).
  - `CacheInviteTicket` annotates `teamId` and `createdBy` with `@JsonFormat(shape = JsonFormat.Shape.STRING)` so Lua `cjson` never corrupts 64-bit Snowflakes.
  - `acceptInvite` verifies the caller is not already `ACTIVE` **before** atomically decrementing/deleting the ticket via `RedisLuaScripts.CONSUME_INVITE_TICKET` (`KEEPTTL`), joining directly as `ACTIVE` even for `PRIVATE` teams.

## Invariants

- Never reintroduce `has*()` or write methods into `*Provider` classes.
- Never trust client-supplied `X-Membership-Id` or `X-User-Role`; always resolve membership via `AccessGuard`.
- `MBS_IN_TEAMS` (userIds) and `USER_MBS` (teamIds) **must** contain exclusively `ACTIVE` memberships — never `PENDING` or `DELETED`.
- `acceptInvite` **must** verify caller is not already `ACTIVE` before invoking `CONSUME_INVITE_TICKET` so existing members cannot burn limited-use invite tokens.
