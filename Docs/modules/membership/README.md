# Module: Membership, RBAC & Invite Tickets (`membership`)

> **Scope:** 3-state team-user membership lifecycle (`ACTIVE`, `PENDING`, `DELETED`), self-service team joining (`PUBLIC -> ACTIVE`, `PRIVATE -> PENDING`), admin direct add & approval workflows, in-place reactivation under `UNIQUE(user_id, team_id)`, 5-tier RBAC (`OWNER`, `ADMIN`, `LEADER`, `MEMBER`, `READER`), cold-poisoning-safe Redis bidirectional Sets (`MBS_IN_TEAMS`, `USER_MBS`), and fail-closed Redis Invite Link Tickets redeemed atomically via Lua (`CONSUME_INVITE_TICKET`).

| Layer | Class | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/MembershipController.java` | 13 REST endpoints under `/api/v1`: membership reads, self-join, admin add/approve/role-update, soft-delete, and invite ticket create/preview/accept/revoke |
| Services | `service/membership/CreateMembershipService.java`, `ReadMembershipService.java`, `UpdateMembershipService.java`, `DeleteMembershipService.java` | Owner bootstrap, direct add, join, invite ticket lifecycle, active/pending reads, role updates, approvals, single soft-delete, and team-delete bulk cascade |
| Access Guard | `security/guard/AccessGuard.java` | Centralized Guard-that-Returns enforcement: `requireActiveCaller`, `requireActiveTargetUser`, `requireActiveTeam`, `requireTeamAccess`, `requireTeamMember`, `requireTeamWriter`, `requireTeamAdmin`, `requireBatchResourceAccess` |
| Pure Provider | `service/provider/MembershipProvider.java` | Read-only cached `findById`, `findByUserAndTeam`, `getActiveTeamIdsOfUser`, and static `toCacheMembership` mapper |
| Cache Stores | `infrastructure/cache/MembershipRedisStore.java`, `TicketRedisStore.java`, `RedisLuaScripts.java`, `RedisBatch.java`, `RedisOperationGuard.java` | `USER_TEAM_MBS` entity cache, Lua-guarded `MBS_IN_TEAMS`/`USER_MBS` active Sets, fail-closed `TEAM_INVITE_TICKET` + Lua `CONSUME_INVITE_TICKET`, and `IK_LOG` |
| Cache Models | `infrastructure/cache/models/CacheMembership.java`, `CacheInviteTicket.java` | Java 21 `record` cache models (with `@JsonFormat(STRING)` Snowflake safety on `CacheInviteTicket`) |
| Repository & Entity | `repository/implementation/MembershipRepository.java`, `models/Membership.java` | MySQL `membership` table (`uk_membership_user_team`, `idx_membership_team_user`, `idx_membership_team_status`) and active/pending/bulk-soft-delete JPQL queries |
| Constants & DTOs | `MembershipStatus`, `TeamRole`, `TeamType`, `CreateMembershipRequest`, `UpdateMembershipRequest`, `CreateInviteRequest`, `MembershipResponse`, `InviteTicketResponse` | Canonical statuses, role hierarchy/assignability, and request/response contracts |

---

## 1. Overview & Actors

The `membership` module is the authoritative RBAC and workspace-access engine of PeacockXTR. Every team-scoped REST call, private storage upload/download, and STOMP WebSocket subscription delegates to `AccessGuard`, which verifies live `ACTIVE` membership state from `USER_TEAM_MBS` / MySQL rather than trusting client-supplied role headers. The module also manages short-lived, cryptographically random invite links stored in fail-closed Redis (`TicketRedisStore`) that allow invited users to bypass `PRIVATE` team approval queues atomically.

> **Realtime Note:** Membership mutations commit to MySQL and synchronize Redis inside `TransactionSynchronization.afterCommit()`. Dedicated membership WebSocket events are not emitted by `CreateMembershipService`, `UpdateMembershipService`, or `DeleteMembershipService`; bulk team deletion indirectly notifies members via `DeleteTeamService`'s `DELETE_TEAM` event on `/topic/team.{teamId}`.

**Authorized Actors:**
- **Active Authenticated Users (`AccessGuard.requireActiveCaller`):** Allowed to list their own active memberships (`/users/me/memberships`), self-join any active team (`/teams/{teamId}/memberships/join`), preview an invite code (`/invites/{code}`), and redeem an invite code (`/invites/{code}/accept`).
- **Pending Applicants (Self only):** Allowed to cancel their own `PENDING` membership request via `DELETE /api/v1/teams/{teamId}/memberships/{membershipId}` (`isSelf` bypasses `requireTeamAdmin`). Blocked from all team read/write endpoints (`403`: `"Your membership is pending approval"`).
- **Active Team Members (`OWNER`, `ADMIN`, `LEADER`, `MEMBER`, `READER` via `requireTeamMember`):** Allowed to view active team roster (`/teams/{teamId}/memberships`), view their own team membership (`/teams/{teamId}/memberships/me`), and leave the team (unless they are the last active `OWNER`).
- **Team Administrators (`OWNER`, `ADMIN` with `ACTIVE` status via `requireTeamAdmin`):** Allowed to view `PENDING` join requests, directly add active members, approve pending requests, update roles of non-`OWNER` active members, kick non-`OWNER` members / reject pending requests, create invite links, and revoke team invite links.
- **Automated System Actors:** `CreateTeamService` invokes `createOwnerMembership`; `DeleteTeamService` invokes `softDeleteTeamMemberships`; `RedisRetryManager` (`@Scheduled(fixedDelay = 5_000)`) drains failed cache invalidations.

### REST API Inventory

Base path: `/api/v1`

| Method | Path | `@Idempotent` | Required Headers | Allowed Actors | Request DTO & Constraints | Success Response |
| :--- | :--- | :---: | :--- | :--- | :--- | :--- |
| `GET` | `/api/v1/teams/{teamId}/memberships` | No | `X-User-Id` | Active team member (any role) | Path `teamId` | `200 OK` -> `List<MembershipResponse>` *(ACTIVE members only)* |
| `GET` | `/api/v1/teams/{teamId}/memberships/pending` | No | `X-User-Id` | Active `OWNER` or `ADMIN` | Path `teamId` | `200 OK` -> `List<MembershipResponse>` *(PENDING requests, `joinedAt ASC`, direct DB)* |
| `GET` | `/api/v1/users/me/memberships` | No | `X-User-Id` | Active authenticated user | None | `200 OK` -> `List<MembershipResponse>` *(caller's ACTIVE memberships)* |
| `GET` | `/api/v1/teams/{teamId}/memberships/me` | No | `X-User-Id` | Active team member (any role) | Path `teamId` | `200 OK` -> `MembershipResponse` |
| `POST` | `/api/v1/teams/{teamId}/memberships/join` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | Active authenticated user | Path `teamId` | `201 Created` -> `MembershipResponse` (`ACTIVE` on `PUBLIC`, `PENDING` on `PRIVATE`, role `MEMBER`) |
| `POST` | `/api/v1/teams/{teamId}/memberships` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | Active `OWNER` or `ADMIN` | `@Valid CreateMembershipRequest`: `targetUserId` (`@NotNull`), `role` (`@NotBlank`; assignable: `ADMIN`/`LEADER`/`MEMBER`/`READER`) | `201 Created` -> `MembershipResponse` (`ACTIVE`) |
| `PUT` | `/api/v1/teams/{teamId}/memberships/{membershipId}/approve` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | Active `OWNER` or `ADMIN` | Path `teamId`, `membershipId` | `200 OK` -> `MembershipResponse` (`PENDING -> ACTIVE`) |
| `PUT` | `/api/v1/teams/{teamId}/memberships/{membershipId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | Active `OWNER` or `ADMIN` | `@Valid UpdateMembershipRequest`: `role` (`@NotBlank`; assignable: `ADMIN`/`LEADER`/`MEMBER`/`READER`) | `200 OK` (empty body) |
| `DELETE` | `/api/v1/teams/{teamId}/memberships/{membershipId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | Self (leave/cancel) OR Active `OWNER`/`ADMIN` (kick/reject) | Path `teamId`, `membershipId` | `200 OK` (empty body) |
| `POST` | `/api/v1/teams/{teamId}/invites` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | Active `OWNER` or `ADMIN` | `@Valid @RequestBody(required=false) CreateInviteRequest`: `role` (optional; default `MEMBER`), `expiresInMinutes` (`5..10080`, default `1440`), `maxUses` (`1..1000`, `null` = unlimited) | `201 Created` -> `InviteTicketResponse` |
| `GET` | `/api/v1/invites/{code}` | No | `X-User-Id` *(Spring `required=false`; `AccessGuard` enforces `401`/`403`)* | Active authenticated user | Path `code` (non-blank invite code) | `200 OK` -> `InviteTicketResponse` *(non-destructive preview)* |
| `POST` | `/api/v1/invites/{code}/accept` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | Active authenticated user | Path `code` (non-blank invite code) | `201 Created` -> `MembershipResponse` *(joins directly as `ACTIVE` even on `PRIVATE` teams)* |
| `DELETE` | `/api/v1/teams/{teamId}/invites/{code}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | Active `OWNER` or `ADMIN` | Path `teamId`, `code` | `204 No Content` |

---

## 2. States, Roles & Glossary

### Membership Statuses, RBAC Roles & Invite States

| Dimension | Canonical Values | Code Enum / Store | Permissions & Lifecycle Semantics |
| :--- | :--- | :--- | :--- |
| **Membership Status** | `ACTIVE` | `MembershipStatus.ACTIVE` | Full access per `TeamRole`. Indexed in `MBS_IN_TEAMS` and `USER_MBS`. Required by `AccessGuard.requireTeamAccess`. |
| **Membership Status** | `PENDING` | `MembershipStatus.PENDING` | Created when self-joining a `PRIVATE` team. **Never added to `MBS_IN_TEAMS`/`USER_MBS`**. Rejected with `403` on team resources; visible only via `/pending` to `OWNER`/`ADMIN`. |
| **Membership Status** | `DELETED` | `MembershipStatus.DELETED` | Soft-deleted via leave, kick, reject, cancel, or team deletion. Evicted from all Redis caches; row retained in MySQL and cleanly reactivated on future join/add/invite acceptance. |
| **Team Role** | `OWNER` | `TeamRole.OWNER` | Highest admin role. Minted only by `CreateTeamService` (`createOwnerMembership`). **Not assignable** via API. Cannot be modified by `PUT` or kicked by others; last active `OWNER` cannot leave. |
| **Team Role** | `ADMIN` | `TeamRole.ADMIN` | Team administrator (`TeamRole.isTeamAdmin` returns `true`). Can manage team metadata, delete team, add/approve/update/kick non-`OWNER` members, and create/revoke invites. |
| **Team Role** | `LEADER` | `TeamRole.LEADER` | Assignable writer role (`requireTeamWriter` passes; `requireTeamAdmin` rejects). |
| **Team Role** | `MEMBER` | `TeamRole.MEMBER` | Default role for self-join and invite links when omitted. Assignable writer role (`requireTeamWriter` passes). |
| **Team Role** | `READER` | `TeamRole.READER` | Read-only member. Passes `requireTeamMember`; blocked by `requireTeamWriter` (`403`: `"Readers do not have write permission"`). |
| **Invite Ticket** | Active / Decremented / Exhausted / Expired / Revoked | `CacheInviteTicket` in `TicketRedisStore` | Exists in Redis only while TTL > 0 and uses remain (`remainingUses == null` means unlimited until TTL expiry). |

### Membership & Invite Ticket State Transitions

```mermaid
stateDiagram-v2
    state "Membership Lifecycle (MySQL + USER_TEAM_MBS)" as MbsState {
        [*] --> ACTIVE : Team Creator (OWNER) / Join PUBLIC / Admin Add / Accept Invite
        [*] --> PENDING : Self-Join PRIVATE Team
        PENDING --> ACTIVE : PUT /approve or Admin Add or Accept Invite
        PENDING --> DELETED : DELETE (Self Cancel, Admin Reject, or Team Deleted)
        ACTIVE --> DELETED : DELETE (Self Leave if not last OWNER, Admin Kick, or Team Deleted)
        DELETED --> ACTIVE : Re-Join PUBLIC / Admin Add / Accept Invite (in-place row reactivation)
        DELETED --> PENDING : Re-Join PRIVATE (in-place row reactivation)
    }

    state "Invite Ticket Lifecycle (Redis TEAM_INVITE_TICKET)" as InvState {
        [*] --> ISSUED : POST /teams/:teamId/invites (TTL 5m..7d)
        ISSUED --> ISSUED : GET /invites/:code (Preview) or Accept (unlimited uses)
        ISSUED --> DECREMENTED : Accept via Lua CONSUME_INVITE_TICKET (rem > 1, KEEPTTL)
        DECREMENTED --> DECREMENTED : Accept (rem > 1, KEEPTTL)
        ISSUED --> EXHAUSTED : Accept Last Use (rem == 1 -> Lua DEL)
        DECREMENTED --> EXHAUSTED : Accept Last Use (rem == 1 -> Lua DEL)
        ISSUED --> REVOKED : DELETE /teams/:teamId/invites/:code
        DECREMENTED --> REVOKED : DELETE /teams/:teamId/invites/:code
        ISSUED --> EXPIRED : Redis TTL Elapsed
        DECREMENTED --> EXPIRED : Redis TTL Elapsed
        EXHAUSTED --> [*]
        REVOKED --> [*]
        EXPIRED --> [*]
    }
```

### Redis Keyspace, Lua Scripts & Domain Glossary

| Term / `RedisKey` | Redis Pattern / Script / Table | Type / Storage | Base TTL + Jitter | Store / Component | Details & Fields |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `RedisKey.USER_TEAM_MBS` | `peacockxt:mbs:u:{userId}:t:{teamId}` | `VALUE` (JSON) | `7 days` + `0..1799s` | `MembershipRedisStore` (`membershipRedisTemplate`) | Stores `CacheMembership` record: `(membershipId, userId, teamId, role, status, joinedAt)`. Primary O(1) lookup backing `AccessGuard`, `MembershipProvider`, and batch membership hydration (`MGET` / `RedisBatch.multiSetWithTtl`). |
| `RedisKey.MBS_IN_TEAMS` | `peacockxt:teams:{teamId}:mbs` | `SET` (`String` userId) | `7 days` + `0..1799s` | `MembershipRedisStore` (`stringRedisTemplate`) | **ACTIVE member `userId`s only**. Updated via Lua `SET_ADD_IF_EXISTS` (never creates partial cold set); backfilled atomically via Lua `SET_REPLACE_ATOMIC`. |
| `RedisKey.USER_MBS` | `peacockxt:user:{userId}:mbs` | `SET` (`String` teamId) | `7 days` + `0..1799s` | `MembershipRedisStore` (`stringRedisTemplate`) | **ACTIVE `teamId`s only**. Updated via Lua `SET_ADD_IF_EXISTS`; backfilled atomically via Lua `SET_REPLACE_ATOMIC`. Backs `MembershipProvider.getActiveTeamIdsOfUser`. |
| `RedisKey.TEAM_INVITE_TICKET` | `peacockxt:invite:ticket:{code}` | `VALUE` (JSON) | Default `24 hours` (`5m..7d` custom, no jitter) | `TicketRedisStore` (**fail-closed**, no circuit fallback) | Stores `CacheInviteTicket` record: `(code, @JsonFormat(STRING) teamId, role, @JsonFormat(STRING) createdBy, remainingUses, expiresAt)`. `teamId` and `createdBy` serialized as JSON strings so Lua's 53-bit `cjson` numbers never truncate 64-bit Snowflake IDs. |
| `RedisKey.IK_LOG` | `peacockxt:ik:{userId}:{method}:{url}:{ik}` | `VALUE` (`String`) | `24 hours` (no jitter) | `TicketRedisStore` (**fail-closed**) | Enforces `@Idempotent` on all 9 mutating membership/invite endpoints. |
| Lua `SET_ADD_IF_EXISTS` | `RedisLuaScripts.SET_ADD_IF_EXISTS` | Lua Script | Refreshes TTL | `MembershipRedisStore` | `if EXISTS == 1 then SADD + EXPIRE return 1 else return 0`. Prevents cold-index poisoning (avoiding a 1-member set hiding existing DB members). |
| Lua `SET_REPLACE_ATOMIC` | `RedisLuaScripts.SET_REPLACE_ATOMIC` | Lua Script | Sets TTL | `MembershipRedisStore` | `DEL` + chunked `SADD` (chunks of `500` to avoid Lua `unpack` stack overflow) + `EXPIRE`. Used on cache-miss backfill from MySQL. |
| Lua `CONSUME_INVITE_TICKET` | `RedisLuaScripts.CONSUME_INVITE_TICKET` | Lua Script | Preserves `KEEPTTL` | `TicketRedisStore` | Atomic `GET` -> `cjson.decode` -> if `remainingUses == null` return raw; if `<= 0` `DEL` & return `nil`; if `== 1` `DEL` & return raw; else decrement, `SET ... KEEPTTL`, return raw. |
| Table `membership` | MySQL `membership` | Relational | Persistent | `MembershipRepository` / `Membership.java` | PK `membership_id` (Snowflake ID); `UNIQUE uk_membership_user_team (user_id, team_id)`; `INDEX idx_membership_team_user (team_id, user_id)`; `INDEX idx_membership_team_status (team_id, status)`. |

---

## 3. Main Flows (Happy Paths)

### 3.1 Self-Service Join (`PUBLIC` vs `PRIVATE`) & Admin Approval

```mermaid
sequenceDiagram
    participant User as Joining User
    participant Admin as Team OWNER / ADMIN
    participant Ctrl as MembershipController
    participant CreateSvc as CreateMembershipService
    participant UpdSvc as UpdateMembershipService
    participant Guard as AccessGuard
    participant DB as MembershipRepository (MySQL)
    participant Redis as MembershipRedisStore

    rect rgb(235, 245, 255)
        Note over User,Redis: Flow A - Self-Service Join (POST /teams/{teamId}/memberships/join)
        User->>Ctrl: POST /api/v1/teams/{teamId}/memberships/join (+ IK, X-User-Id)
        Ctrl->>CreateSvc: joinTeam(userId, teamId)
        CreateSvc->>Guard: requireActiveCaller(userId) & requireActiveTeam(teamId)
        CreateSvc->>CreateSvc: Determine status (PUBLIC -> ACTIVE, PRIVATE -> PENDING)
        CreateSvc->>DB: findByUserIdAndTeamId(userId, teamId)
        alt Existing DELETED row
            CreateSvc->>DB: Reactivate row in-place (role=MEMBER, status=targetStatus)
        else No existing row
            CreateSvc->>DB: Insert new Membership (Snowflake ID, role=MEMBER, status=targetStatus)
        end
        DB-->>CreateSvc: Transaction COMMIT
        CreateSvc->>Redis: cacheMembership(USER_TEAM_MBS) [7d + jitter]
        alt targetStatus == ACTIVE (PUBLIC team)
            CreateSvc->>Redis: Lua SET_ADD_IF_EXISTS on MBS_IN_TEAMS & USER_MBS
        else targetStatus == PENDING (PRIVATE team)
            Note over Redis: Never added to MBS_IN_TEAMS or USER_MBS
        end
        CreateSvc-->>User: 201 Created MembershipResponse
    end

    rect rgb(240, 250, 240)
        Note over Admin,Redis: Flow B - Admin Approval (PUT /teams/{teamId}/memberships/{membershipId}/approve)
        Admin->>Ctrl: PUT /api/v1/teams/{teamId}/memberships/{membershipId}/approve (+ IK, X-User-Id)
        Ctrl->>UpdSvc: approveMembership(teamId, membershipId, approverId)
        UpdSvc->>Guard: requireTeamAdmin(approverId, teamId)
        UpdSvc->>DB: findById(membershipId) -> verify same teamId & status == PENDING
        UpdSvc->>DB: Update status=ACTIVE, joinedAt=now, updatedAt=now -> COMMIT
        UpdSvc->>Redis: cacheMembership(USER_TEAM_MBS) + Lua SET_ADD_IF_EXISTS (MBS_IN_TEAMS, USER_MBS)
        UpdSvc-->>Admin: 200 OK MembershipResponse (status=ACTIVE)
    end
```

1. **Self-Service Join:** `CreateMembershipService.joinTeam` verifies the active caller and active team, derives target status from `team.type()` (`PUBLIC -> ACTIVE`, `PRIVATE -> PENDING`), and inspects `findByUserIdAndTeamId`.
2. Any prior `DELETED` row is reactivated in place to preserve `uk_membership_user_team` uniqueness (assigning `role = MEMBER` and refreshing `joinedAt`/`updatedAt`).
3. Inside `afterCommit()`, `USER_TEAM_MBS` is always cached so `AccessGuard` immediately knows the `PENDING` or `ACTIVE` state; `MBS_IN_TEAMS` and `USER_MBS` are updated via `SET_ADD_IF_EXISTS` **only when `status == ACTIVE`**.
4. **Admin Approval:** `UpdateMembershipService.approveMembership` validates `requireTeamAdmin`, verifies `target.teamId == teamId` and `status == PENDING`, promotes to `ACTIVE`, and in `afterCommit()` writes `USER_TEAM_MBS` and runs `SET_ADD_IF_EXISTS` on both active index sets.

### 3.2 Invite Link Creation, Preview & Atomic Lua Redemption

```mermaid
sequenceDiagram
    participant Admin as Team OWNER / ADMIN
    participant Invitee as Invited User
    participant Ctrl as MembershipController
    participant Svc as CreateMembershipService
    participant Guard as AccessGuard
    participant Ticket as TicketRedisStore (Fail-Closed)
    participant DB as MembershipRepository (MySQL)
    participant MbsRedis as MembershipRedisStore

    Admin->>Ctrl: POST /api/v1/teams/{teamId}/invites (+ IK, X-User-Id, CreateInviteRequest?)
    Ctrl->>Svc: createInvite(adminUserId, teamId, request)
    Svc->>Guard: requireTeamAdmin & requireActiveTeam
    Svc->>Svc: Validate role (default MEMBER), TTL (5..10080m, default 1440m), maxUses (1..1000 or null)
    Svc->>Svc: Generate 9-byte SecureRandom Base64URL code (12 chars)
    Svc->>Ticket: saveInviteTicket(CacheInviteTicket, ttl) -> SET peacockxt:invite:ticket:{code}
    Svc-->>Admin: 201 Created InviteTicketResponse

    Invitee->>Ctrl: GET /api/v1/invites/{code} (+ X-User-Id)
    Ctrl->>Svc: previewInvite(userId, code)
    Svc->>Guard: requireActiveCaller & findInviteTicket (non-destructive) & requireActiveTeam
    Svc-->>Invitee: 200 OK InviteTicketResponse (teamName, teamDescription, role, remainingUses, expiresAt)

    Invitee->>Ctrl: POST /api/v1/invites/{code}/accept (+ IK, X-User-Id)
    Ctrl->>Svc: acceptInvite(userId, code)
    Svc->>Guard: requireActiveCaller(userId)
    Note over Svc,DB: Pre-flight checks BEFORE consuming a ticket use
    Svc->>Ticket: findInviteTicket(code) -> requireActiveTeam(teamId)
    Svc->>DB: findByUserIdAndTeamId -> reject 409 if already ACTIVE
    Note over Svc,Ticket: Atomic Lua consumption
    Svc->>Ticket: consumeInviteTicket(code) [Lua CONSUME_INVITE_TICKET]
    Svc->>DB: Upsert Membership (status=ACTIVE even for PRIVATE team, role=consumed.role) -> COMMIT
    Svc->>MbsRedis: afterCommit -> cacheMembership + indexTeamMember + indexUserTeam
    Svc-->>Invitee: 201 Created MembershipResponse (status=ACTIVE)
```

1. **Create Invite:** Admin/Owner requests an invite link; `CreateMembershipService` generates 9 cryptographically random bytes encoded via URL-safe unpadded Base64 (12 characters) and persists `CacheInviteTicket` into fail-closed `TicketRedisStore` with exact user-requested TTL (`5m..7d`, default `24h`).
2. **Preview Invite:** Any active user inspects team metadata and remaining uses via `GET /api/v1/invites/{code}` without decrementing `remainingUses`.
3. **Pre-Flight Before Consumption:** `acceptInvite` verifies the ticket exists, the target team is not `DELETED`, and the caller is not already an `ACTIVE` member **before** decrementing the ticket—guaranteeing duplicate clicks or existing members never burn a limited invite slot.
4. **Atomic Redemption:** `TicketRedisStore.consumeInviteTicket` runs `RedisLuaScripts.CONSUME_INVITE_TICKET` atomically (decrementing `remainingUses` with `KEEPTTL`, or `DEL` on the last use).
5. **Direct `ACTIVE` Activation:** Inside `@Transactional`, the user joins directly as `ACTIVE` with the ticket's validated assignable role (even on `PRIVATE` teams, promoting any existing `PENDING` or reactivating any `DELETED` row), followed by `afterCommit()` Redis cache updates.

### 3.3 Soft-Delete Membership (Leave / Kick / Reject / Cancel) & Team-Delete Cascade

```mermaid
sequenceDiagram
    participant Actor as Self User or Team Admin
    participant Ctrl as MembershipController
    participant Svc as DeleteMembershipService
    participant Guard as AccessGuard
    participant DB as MembershipRepository (MySQL)
    participant Redis as MembershipRedisStore

    Actor->>Ctrl: DELETE /api/v1/teams/{teamId}/memberships/{membershipId} (+ IK, X-User-Id)
    Ctrl->>Svc: deleteMembership(teamId, membershipId, requesterId)
    Svc->>Guard: requireAuthenticatedUserId(requesterId) & requireActiveTeam(teamId)
    Svc->>DB: findById(membershipId) -> verify same teamId & not already DELETED
    alt requesterId != target.userId (Kick / Reject)
        Svc->>Guard: requireTeamAdmin(requesterId, teamId)
        Svc->>Svc: Reject 403 if target is ACTIVE OWNER
    else requesterId == target.userId (Self Leave / Cancel)
        alt target is ACTIVE OWNER
            Svc->>DB: countByTeamIdAndRoleAndStatus(teamId, OWNER, ACTIVE)
            Svc->>Svc: Reject 409 if ownerCount <= 1
        end
    end
    Svc->>DB: Set status=DELETED, updatedAt=now -> save & COMMIT
    Svc->>Redis: afterCommit -> evictMembership(USER_TEAM_MBS)
    Svc->>Redis: afterCommit -> SREM MBS_IN_TEAMS & SREM USER_MBS
    Ctrl-->>Actor: 200 OK
```

1. `DeleteMembershipService.deleteMembership` checks caller identity (`requireAuthenticatedUserId`), confirms the team is active, loads the target membership, enforces same-team scoping (`404`), and rejects already-`DELETED` rows (`409`).
2. **Admin Kick/Reject (`!isSelf`):** Requires `requireTeamAdmin` and forbids removing an `ACTIVE` `OWNER` (`403`).
3. **Self Leave/Cancel (`isSelf`):** Allows `PENDING` applicants to cancel their own request and non-owner `ACTIVE` members to leave immediately; if the caller is an `ACTIVE` `OWNER`, queries active owner count and blocks leaving when `ownerCount <= 1` (`409`).
4. On commit, `USER_TEAM_MBS` is deleted and both active Sets (`MBS_IN_TEAMS`, `USER_MBS`) drop the respective ID via `RedisOperationGuard.safeInvalidate` (retried by `RedisRetryManager` if Redis is down).
5. **Team-Delete Bulk Cascade (`softDeleteTeamMemberships`):** Called by `DeleteTeamService`, executes bulk JPQL `softDeleteAllByTeamId` and in `afterCommit()` batch-deletes all `USER_TEAM_MBS` keys, pipelines `SREM` on each member's `USER_MBS` via `RedisBatch.multiSetRemove`, and deletes `MBS_IN_TEAMS`.

### 3.4 Bidirectional Index-Backed Read & Atomic Chunked Set Backfill

```mermaid
flowchart TD
    Start["Read Active Memberships (/teams/{teamId}/memberships or /users/me/memberships)"] --> Auth["AccessGuard (requireTeamMember or requireActiveCaller)"]
    Auth --> ReadSet["Redis SMEMBERS (MBS_IN_TEAMS or USER_MBS)"]
    ReadSet --> HitSet{"Set non-empty?"}
    HitSet -->|"Yes"| IdList["Use cached ID list (userIds or teamIds)"]
    HitSet -->|"No (Miss / Empty)"| DbIdx["MySQL Projection (findActiveUserIdsByTeamId or findActiveTeamIdsByUserId)"]
    DbIdx --> DbEmpty{"DB IDs empty?"}
    DbEmpty -->|"Yes"| RetEmpty["200 OK (empty list)"]
    DbEmpty -->|"No"| Replace["Lua SET_REPLACE_ATOMIC (DEL + chunked 500-item SADD + EXPIRE 7d+jitter)"]
    Replace --> IdList

    IdList --> MGet["MembershipRedisStore MGET USER_TEAM_MBS"]
    MGet --> Missing{"Any missing keys?"}
    Missing -->|"Yes"| DbBatch["MySQL findByTeamIdAndUserIdIn or findByUserIdAndTeamIdIn"]
    DbBatch --> BatchCache["RedisBatch.multiSetWithTtl(USER_TEAM_MBS, 7d+jitter)"]
    BatchCache --> FilterActive["Filter strictly status == ACTIVE (guards against stale set entries)"]
    Missing -->|"No"| FilterActive
    FilterActive --> Out["200 OK List of MembershipResponse"]
```

1. Active list queries (`getTeamMemberships`, `getMemberMemberships`) resolve member `userId`s or `teamId`s first from `MBS_IN_TEAMS` / `USER_MBS`.
2. On a cold cache miss, MySQL projection returns only `status = 'ACTIVE'` IDs and backfills Redis via `RedisLuaScripts.SET_REPLACE_ATOMIC`, which slices `SADD` into batches of `500` to prevent Lua `unpack` stack overflows on large teams.
3. Entity records are batch-loaded with a single `MGET` on `USER_TEAM_MBS`; misses are hydrated in one SQL `IN` query and pipelined back via `RedisBatch.multiSetWithTtl`.
4. A final `MembershipStatus.isActive(m.status())` filter ensures no `PENDING` or `DELETED` row can ever leak into active membership responses.

---

## 4. Business Rules

### Membership RBAC, Delete Authorization & Invite Redemption Decision Matrix

```mermaid
flowchart TD
    Action{"Operation Type"} -->|"Update Role (PUT /{membershipId})"| UpdAdmin["requireTeamAdmin(updaterId, teamId)"]
    UpdAdmin --> UpdRole{"Role in ADMIN/LEADER/MEMBER/READER?"}
    UpdRole -->|"No (e.g. OWNER or invalid)"| E400Role["400 VALIDATION_ERROR: Role must be one of ADMIN, LEADER, MEMBER, READER"]
    UpdRole -->|"Yes"| UpdScope{"Target exists & target.teamId == teamId?"}
    UpdScope -->|"No"| E404Mbs["404 NOT_FOUND: Membership not found in this team"]
    UpdScope -->|"Yes"| UpdActive{"target.status == ACTIVE?"}
    UpdActive -->|"No"| E409Act["409 CONFLICT: Only active memberships can have their role updated"]
    UpdActive -->|"Yes"| UpdOwner{"target.role == OWNER?"}
    UpdOwner -->|"Yes"| E403Own["403 FORBIDDEN: Cannot modify team owner role"]
    UpdOwner -->|"No"| DoUpd["Update role in DB -> afterCommit evict USER_TEAM_MBS -> 200 OK"]

    Action -->|"Delete Membership (DELETE /{membershipId})"| DelScope["requireAuthenticatedUserId + requireActiveTeam + target in team & !DELETED"]
    DelScope --> IsSelf{"requesterId == target.userId?"}
    IsSelf -->|"No"| DelAdmin["requireTeamAdmin(requesterId, teamId)"]
    DelAdmin --> KickOwn{"target is ACTIVE OWNER?"}
    KickOwn -->|"Yes"| E403Kick["403 FORBIDDEN: Cannot remove team owner"]
    KickOwn -->|"No"| DoDel["Set status=DELETED -> afterCommit evict USER_TEAM_MBS + SREM both Sets"]
    IsSelf -->|"Yes"| SelfOwn{"target is ACTIVE OWNER?"}
    SelfOwn -->|"No (member leave or pending cancel)"| DoDel
    SelfOwn -->|"Yes"| CntOwn{"Active OWNER count <= 1?"}
    CntOwn -->|"Yes"| E409Last["409 CONFLICT: Last team owner cannot leave - delete the team instead"]
    CntOwn -->|"No"| DoDel

    Action -->|"Accept Invite (POST /invites/{code}/accept)"| InvPre["requireActiveCaller + findInviteTicket + requireActiveTeam"]
    InvPre --> AlreadyAct{"Existing membership is ACTIVE?"}
    AlreadyAct -->|"Yes (do NOT burn ticket)"| E409Alr["409 CONFLICT: You are already an active member of this team"]
    AlreadyAct -->|"No"| LuaCon["Lua CONSUME_INVITE_TICKET (GET/decode/decrement or DEL)"]
    LuaCon -->|"Returns nil (race/expired)"| E404Inv["404 NOT_FOUND: Invite link is invalid or expired"]
    LuaCon -->|"Returns CacheInviteTicket"| DoJoin["Upsert ACTIVE membership (bypasses PRIVATE PENDING) -> afterCommit cache + index Sets"]
```

### Numbered Business Rules (`BR-MBS-*`)

- **BR-MBS-01 (Centralized `ACTIVE` Membership Gate):** `AccessGuard.requireTeamAccess(userId, teamId)` always resolves membership server-side via `MembershipProvider.findByUserAndTeam(userId, teamId)`. Missing membership returns `403 FORBIDDEN` (`"You are not a member of this team"`), `PENDING` returns `403` (`"Your membership is pending approval"`), and `DELETED`/other returns `403` (`"You are not an active member of this team"`). Optional client headers (`X-Membership-Id`) are completely ignored for authorization.
- **BR-MBS-02 (5-Tier Role Semantics & Assignability):** `TeamRole` defines `OWNER`, `ADMIN`, `LEADER`, `MEMBER`, `READER`. Only `ADMIN`, `LEADER`, `MEMBER`, and `READER` are assignable via `TeamRole.normalizeAssignable` (case-insensitive trimmed uppercase). Attempting to assign `OWNER` or any unknown role via direct add, role update, or invite creation fails with `400 VALIDATION_ERROR` (`"Role must be one of ADMIN, LEADER, MEMBER, READER"`).
- **BR-MBS-03 (Writer vs. Admin Enforcement):** `AccessGuard.requireTeamWriter` blocks `READER` (`403`: `"Readers do not have write permission"`). `AccessGuard.requireTeamAdmin` permits only `ACTIVE` `OWNER` or `ADMIN` (`403`: `"Only team OWNER or ADMIN can perform this action"`).
- **BR-MBS-04 (Self-Service Join Behavior by `TeamType`):** `POST /teams/{teamId}/memberships/join` sets `role = MEMBER` and `status = ACTIVE` for `PUBLIC` teams, or `status = PENDING` for `PRIVATE` teams. Rejects callers who are already `ACTIVE` (`409`: `"You are already an active member of this team"`) or `PENDING` (`409`: `"Your join request is already pending approval"`).
- **BR-MBS-05 (In-Place Row Reactivation under `uk_membership_user_team`):** Because MySQL enforces `UNIQUE(user_id, team_id)`, self-join, admin direct add, and invite acceptance always query `findByUserIdAndTeamId` first and reactivate existing `DELETED` (or promote `PENDING` on admin add/invite) rows in place rather than inserting duplicate rows.
- **BR-MBS-06 (Admin Direct Add Validation):** `POST /teams/{teamId}/memberships` enforces `requireTeamAdmin`, assignable `role`, and `AccessGuard.requireActiveTargetUser(targetUserId)` (`400` if `<= 0`, `404` if missing, `403` if blocked/deleted). Rejects if target is already `ACTIVE` (`409`: `"User is already an active member of this team"`); promotes `PENDING` or reactivates `DELETED` rows directly to `ACTIVE`.
- **BR-MBS-07 (Pending List & Approval Workflow):** `GET /teams/{teamId}/memberships/pending` is admin-only and queries MySQL directly (`findByTeamIdAndStatusOrderByJoinedAtAsc`, never reading from `MBS_IN_TEAMS`). `PUT /teams/{teamId}/memberships/{membershipId}/approve` enforces same-team ownership (`404`) and `status == PENDING` (`409`: `"Only pending memberships can be approved"`), transitioning to `ACTIVE` and updating both active Redis Sets after commit.
- **BR-MBS-08 (Role Update Invariants):** `PUT /teams/{teamId}/memberships/{membershipId}` enforces `requireTeamAdmin`, assignable role, same-team ownership (`404`), `ACTIVE` target status (`409`: `"Only active memberships can have their role updated"`), and owner immutability (`403`: `"Cannot modify team owner role"`). Post-commit evicts `USER_TEAM_MBS` (`evictMembership`) so subsequent guard checks reload the new role.
- **BR-MBS-09 (Owner Protection & Last-Owner Leave Guard):** On `DELETE /teams/{teamId}/memberships/{membershipId}`, an `ADMIN` or another `OWNER` cannot remove an `ACTIVE` `OWNER` (`403`: `"Cannot remove team owner"`). An `ACTIVE` `OWNER` cannot leave themselves if `countByTeamIdAndRoleAndStatus(teamId, "OWNER", "ACTIVE") <= 1` (`409`: `"Last team owner cannot leave; delete the team instead"`).
- **BR-MBS-10 (Cold-Index Poisoning Prevention):** `MembershipRedisStore.indexTeamMember` and `indexUserTeam` execute `RedisLuaScripts.SET_ADD_IF_EXISTS`, adding to `MBS_IN_TEAMS`/`USER_MBS` **only if the Set key already exists in Redis**. If a Set key is cold/evicted, writes remain no-ops until the next cache-miss read executes `SET_REPLACE_ATOMIC` with the full active roster from MySQL. `PENDING` memberships are never added to either Set.
- **BR-MBS-11 (Invite Ticket Configuration & Entropy):** `POST /teams/{teamId}/invites` generates a 9-byte `SecureRandom` Base64URL code (`12` chars). Optional `CreateInviteRequest` defaults to `role = MEMBER`, `expiresInMinutes = 1440` (`24h`, allowed `5..10080`), and `maxUses = null` (unlimited; if set, allowed `1..1000`). Passing a blank string for `role` is rejected (`400`).
- **BR-MBS-12 (Pre-Flight Protection Before Ticket Consumption):** `POST /invites/{code}/accept` verifies the invite exists, the team is active, and the caller is not already `ACTIVE` **before** running `consumeInviteTicket`, preventing existing active members from wasting a limited invite slot.
- **BR-MBS-13 (Atomic Lua Consumption & 64-Bit Snowflake Safety):** `RedisLuaScripts.CONSUME_INVITE_TICKET` atomically validates and decrements `remainingUses` (`KEEPTTL` when `rem > 1`, `DEL` when `rem == 1` or `<= 0`, no mutation when `rem == null`). `CacheInviteTicket` annotates `teamId` and `createdBy` with `@JsonFormat(shape = JsonFormat.Shape.STRING)` so Lua `cjson` never rounds 64-bit Snowflake IDs to 53-bit doubles.
- **BR-MBS-14 (Invite Private-Team Bypass & Cross-Team Revocation Isolation):** Accepting a valid invite grants `ACTIVE` membership immediately even on `PRIVATE` teams (bypassing `PENDING` and promoting any existing `PENDING` row). `DELETE /teams/{teamId}/invites/{code}` validates `ticket != null && teamId.equals(ticket.teamId())` (`404`: `"Invite link not found in this team"`), preventing cross-team invite revocation (IDOR), and returns `204 No Content`.
- **BR-MBS-15 (Fail-Closed Ticket & Idempotency Store vs. Circuit-Broken Entity Cache):** `TicketRedisStore` (`TEAM_INVITE_TICKET`, `IK_LOG`) operates **fail-closed** (propagating Redis exceptions rather than bypassing security checks). `MembershipRedisStore` operates behind `RedisOperationGuard` (`5` consecutive failures -> `15s` open circuit), with cache reads falling back to MySQL and invalidations (`evictMembership`, `SREM`, team cascade evictions) queued to `RedisRetryManager`.

---

## 5. Edge Cases & Error Handling

| Scenario | Trigger / Condition | Rule Ref | HTTP Status | Error Code | Exact Message & System Behavior |
| :--- | :--- | :--- | :---: | :--- | :--- |
| Non-member / `PENDING` / `DELETED` calls team endpoint | `GET /teams/{teamId}/memberships`, `/memberships/me`, or admin actions without `ACTIVE` membership | `BR-MBS-01` | `403 Forbidden` | `FORBIDDEN` | `"You are not a member of this team"`, `"Your membership is pending approval"`, or `"You are not an active member of this team"`. |
| Non-admin invokes admin endpoint | `LEADER`, `MEMBER`, or `READER` calls `/pending`, direct add, `/approve`, role update, kick, create invite, or revoke invite | `BR-MBS-03` | `403 Forbidden` | `FORBIDDEN` | `"Only team OWNER or ADMIN can perform this action"`. |
| Unassignable or invalid role | `role` is `"OWNER"`, blank, or unrecognized on `POST /memberships`, `PUT /{membershipId}`, or `POST /invites` | `BR-MBS-02`, `BR-MBS-11` | `400 Bad Request` | `VALIDATION_ERROR` | `"Role must be one of ADMIN, LEADER, MEMBER, READER"` (or `"Role must not be blank"` from Bean Validation). |
| Direct add of missing or blocked target user | `targetUserId` `<= 0`, missing in DB, or `UserStatus.isBlocked` | `BR-MBS-06` | `400` / `404` / `403` | `VALIDATION_ERROR` / `NOT_FOUND` / `FORBIDDEN` | `"Valid target user ID is required"`, `"Target user does not exist"`, or `"Target user account is blocked or deleted"`. |
| Duplicate active join / add / invite accept | User already holds an `ACTIVE` membership in the team | `BR-MBS-04`, `BR-MBS-06`, `BR-MBS-12` | `409 Conflict` | `CONFLICT` | `"You are already an active member of this team"` (self-join / invite accept; invite use NOT consumed) or `"User is already an active member of this team"` (admin direct add). |
| Duplicate self-join while `PENDING` | User calls `/join` again on a `PRIVATE` team while already `PENDING` | `BR-MBS-04` | `409 Conflict` | `CONFLICT` | `"Your join request is already pending approval"`. |
| Concurrent duplicate join race | Two simultaneous `/join` or `/accept` calls with distinct idempotency keys race on `uk_membership_user_team` | `BR-MBS-05` | `409 Conflict` | `CONFLICT` | `GlobalExceptionHandler` catches `DataIntegrityViolationException` -> `"Resource conflict or constraint violation"`. |
| Cross-team `membershipId` IDOR | `membershipId` belongs to Team B while URL specifies Team A on `/approve`, `PUT /{membershipId}`, or `DELETE /{membershipId}` | `BR-MBS-07`, `BR-MBS-08`, `BR-MBS-09` | `404 Not Found` | `NOT_FOUND` | `"Membership not found in this team"`. |
| Approve non-`PENDING` membership | Target membership is already `ACTIVE` or `DELETED` | `BR-MBS-07` | `409 Conflict` | `CONFLICT` | `"Only pending memberships can be approved"`. |
| Update role of non-`ACTIVE` or `OWNER` member | Target is `PENDING`/`DELETED` (`409`) or has `role == OWNER` (`403`) | `BR-MBS-08` | `409` / `403` | `CONFLICT` / `FORBIDDEN` | `"Only active memberships can have their role updated"` or `"Cannot modify team owner role"`. |
| Delete already-deleted membership | Target `membership.status == DELETED` | `BR-MBS-09` | `409 Conflict` | `CONFLICT` | `"Membership is already deleted"`. |
| Kick `OWNER` or last `OWNER` leaves | Admin kicks `ACTIVE` `OWNER` (`403`); sole `ACTIVE` `OWNER` tries to leave (`409`) | `BR-MBS-09` | `403` / `409` | `FORBIDDEN` / `CONFLICT` | `"Cannot remove team owner"` or `"Last team owner cannot leave; delete the team instead"`. |
| Out-of-range invite parameters | `expiresInMinutes < 5` or `> 10080`; `maxUses < 1` or `> 1000` | `BR-MBS-11` | `400 Bad Request` | `VALIDATION_ERROR` | Bean Validation / service message: `"Invite expiration must be at least 5 minutes"`, `"...must not exceed 7 days (10080 minutes)"`, `"maxUses must be at least 1"`, or `"maxUses must not exceed 1000"`. |
| Blank, invalid, expired, or exhausted invite code | Code is blank (`400`), missing in Redis, TTL elapsed, or `remainingUses` exhausted (`404`) | `BR-MBS-11`, `BR-MBS-13` | `400` / `404` | `VALIDATION_ERROR` / `NOT_FOUND` | `"Invite code is required"` or `"Invite link is invalid or expired"`. |
| Race on last remaining invite use (`remainingUses == 1`) | Two users pass pre-flight preview simultaneously on a 1-use ticket | `BR-MBS-13` | `201 Created` *(winner)* / `404 Not Found` *(loser)* | — / `NOT_FOUND` | Single-threaded Lua `CONSUME_INVITE_TICKET` atomically `DEL`s key for winner and returns `nil` to loser -> `"Invite link is invalid or expired"`. |
| Invite points to soft-deleted team | Team was deleted after invite was issued; user previews or accepts invite | `BR-MBS-12` | `404 Not Found` | `NOT_FOUND` | `AccessGuard.requireActiveTeam(ticket.teamId())` rejects with `"Team not found"` before consuming ticket. |
| Cross-team invite revocation IDOR | Team A admin attempts `DELETE /teams/{teamA}/invites/{teamBCode}` | `BR-MBS-14` | `404 Not Found` | `NOT_FOUND` | `"Invite link not found in this team"`. |
| Double-click / Replay on `@Idempotent` route | Same `(userId, method, url, X-Idempotency-Key)` on any of the 9 write routes | `BR-MBS-15` | `409 Conflict` *(in-flight)* / Cached `200`/`201`/`204` *(replay)* | *(raw text / empty body)* | In-flight returns `409` `"Request is already in progress"`; completed returns cached status code without double-adding or burning another invite use; errors (`>= 400`) delete `IK_LOG`. |
| Missing `X-Idempotency-Key` or `X-User-Id` on `@Idempotent` route | Required header omitted or blank | `BR-MBS-15` | `400 Bad Request` | *(raw text)* | `IdempotencyInterceptor` returns `"Missing X-Idempotency-Key header"` or `"Missing X-UserId header"`. |
| Redis outage / Circuit OPEN | Redis unavailable during reads vs. invite/idempotent writes | `BR-MBS-15` | `200 OK` *(reads)* / `500 Internal Server Error` *(invites & `@Idempotent`)* | — / `INTERNAL_ERROR` | `MembershipRedisStore` reads fall back to MySQL and invalidations queue to `RedisRetryManager`; `TicketRedisStore` (`TEAM_INVITE_TICKET`, `IK_LOG`) fails closed to protect security invariants. |
