# Module: Membership & RBAC (`membership`)

> **Scope:** Team-user association management, RBAC role enforcement (`OWNER`, `ADMIN`, `LEADER`, `MEMBER`, `READER`), bidirectional membership indexing (by team and by user), and O(1) `(userId, teamId)` lookup.

---

## 1. Component Map

| Layer | Class / File | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/MembershipController.java` | Team & user membership endpoints under `/api/v1` |
| Services | `service/membership/CreateMembershipService.java`, `ReadMembershipService.java`, `UpdateMembershipService.java`, `DeleteMembershipService.java` | CRUD use-cases |
| Providers | `service/provider/MembershipProvider.java`, `service/provider/TeamPermission.java` | Cached `getMembership`, `getMembershipByUserAndTeam`, `deleteBulkMembership`, role helpers |
| Cache DAO | `infrastructure/cache/MembershipRedisDao.java` | `MBS_INFO`, `MBS_IN_TEAMS` (Set), `USER_MBS` (Set) |
| Cache Model | `infrastructure/cache/models/CacheMembership.java` | 1:1 flat mirror of `membership` table |
| Repository | `repository/implementation/MembershipRepository.java` | `findMembershipIdsByUserId`, `findMembershipIdsByTeamId`, `findByUserIdAndTeamId`, batch fetch/delete |
| Entity | `models/Membership.java` | MySQL `membership` table: `UNIQUE uk_membership_user_team (user_id, team_id)`, `KEY idx_membership_team_user (team_id, user_id)` |

---

## 2. REST API Contract

Base path: `/api/v1`

| Method | Path | `@Idempotent` | Required Headers | Request | Response |
| :--- | :--- | :---: | :--- | :--- | :--- |
| `GET` | `/api/v1/teams/{teamId}/memberships` | No | — | — | `200 OK` -> `List<MembershipResponse>` |
| `GET` | `/api/v1/users/me/memberships` | No | `X-User-Id` | — | `200 OK` -> `List<MembershipResponse>` |
| `GET` | `/api/v1/teams/{teamId}/memberships/me` | No | `X-User-Id` | — | `200 OK` -> `MembershipResponse` |
| `POST` | `/api/v1/teams/{teamId}/memberships` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | `CreateMembershipRequest(targetUserId, role)` | `201 Created` |
| `PUT` | `/api/v1/teams/{teamId}/memberships/{membershipId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id`, `X-Membership-Id` | `UpdateMembershipRequest(role)` | `200 OK` |
| `DELETE` | `/api/v1/teams/{teamId}/memberships/{membershipId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id`, `X-Membership-Id` | — | `200 OK` |

---

## 3. Redis Keys & Cache Strategy (`MembershipRedisDao`)

| `RedisKey` | Pattern | Type | Template | Base TTL |
| :--- | :--- | :--- | :--- | :--- |
| `MBS_INFO` | `peacockxt:mbs:{membershipId}:info` | `VALUE` (`CacheMembership`) | `membershipRedisTemplate` | `30 days` (+ jitter) |
| `MBS_IN_TEAMS` | `peacockxt:teams:{teamId}:mbs` | `SET` (`Long` membershipId) | `longRedisTemplate` | `7 days` (+ jitter) |
| `USER_MBS` | `peacockxt:user:{userId}:mbs` | `SET` (`Long` membershipId) | `longRedisTemplate` | `7 days` (+ jitter) |

---

## 4. RBAC Roles & `TeamPermission`

Canonical roles across the domain: `OWNER`, `ADMIN`, `LEADER`, `MEMBER`, `READER`.

`TeamPermission` resolves `CacheMembership` via `MembershipProvider.getMembership(membershipId)` and verifies `userId.equals(membership.getUserId())`:
- `isOwner` / `isAdmin` / `isMember` / `isReader`: Exact role match + `userId` ownership check.
- `isTeamAdmin`: `true` if `userId` matches and role is `"OWNER"` or `"ADMIN"`.

---

## 5. Internal Execution Flows

### 5.1 Single Lookup (`ReadMembershipService.getSingleMembership`)
1. Validates `userProvider.hasUser(userId)` and `teamProvider.hasTeam(teamId)`.
2. Calls `membershipProvider.getMembershipByUserAndTeam(userId, teamId)`, which performs an **O(1) indexed query** `findByUserIdAndTeamId(userId, teamId)` (backed by `uk_membership_user_team`) and caches `MBS_INFO`.
3. Throws `BusinessLogicException` if `null`; otherwise returns `MembershipResponse`.

### 5.2 List Memberships (`getTeamMemberships` / `getMemberMemberships`)
1. Checks `MBS_IN_TEAMS` (or `USER_MBS`) Redis Set via `SMEMBERS`.
2. On miss/empty, queries `findMembershipIdsByTeamId` (or `findMembershipIdsByUserId`) from MySQL and warms the Redis Set via `saveAllMembershipIdsToTeam` / `saveAllMembershipIdsToUser`.
3. Hydrates `CacheMembership` objects via Map-based batch loader (`getMembershipBatch` -> MySQL `findMembershipsByMembershipIds` for misses -> `saveMembershipInfoBatch`).

### 5.3 Create Membership (`CreateMembershipService.createMembership`)
1. Validates `teamProvider.hasTeam(teamId)` and `userProvider.hasUser(userId)`.
2. Persists new `Membership` with Snowflake ID inside `@Transactional`.
3. On `afterCommit()`:
   - Writes `MBS_INFO` via `saveMembershipInfo`.
   - Conditionally adds `membershipId` to `MBS_IN_TEAMS` **only if** `hasMembershipIndexTeamKey(teamId)` is true.
   - Conditionally adds `membershipId` to `USER_MBS` **only if** `hasMembershipIndexUserKey(userId)` is true.

### 5.4 Update Role (`UpdateMembershipService.updateMembership`)
1. Verifies updater membership exists, target membership exists, and `teamPermission.isTeamAdmin(updaterMembershipId, updaterId)`.
2. Updates `membership.role` in MySQL.
3. On `afterCommit()`: invalidates `MBS_INFO` via `removeMembershipInfo(membershipId)`. (Index Sets do not change.)

### 5.5 Delete Membership (`DeleteMembershipService.deleteMembership`)
1. Verifies updater membership, target membership, updater user exist, and caller is either `isTeamAdmin` or self (`updatedMembershipId.equals(updaterMembershipId)`).
2. **Hard-deletes** the row from MySQL (`membershipRepository.delete(membership)`).
3. On `afterCommit()`: deletes `MBS_INFO`, removes `membershipId` from `MBS_IN_TEAMS` (if key exists), and removes `membershipId` from `USER_MBS` (if key exists).

---

## 6. Realtime Event Contract (RabbitMQ / WebSocket)

- **Published Events:** None currently dispatched by Membership services.

---

## 7. Known Caveats & Invariants

- **Unpaginated Lists:** `getTeamMemberships` and `getMemberMemberships` return full sets (no cursor pagination).
- **TOCTOU Window on Cold-Cache Check:** `CreateMembershipService` checks `hasMembershipIndex*Key` before calling `addMembershipToTeam`/`addMembershipToUser` as two separate Redis round-trips rather than an atomic Lua script inside `MembershipRedisDao`. Callers must **not** call `addMembershipToTeam`/`addMembershipToUser` without ensuring the Set already exists.
- `CreateMembershipService.createMembership` does not currently verify that the HTTP requester (`adminUserId`) is a team admin; `MembershipController` delegates requester RBAC to BFF.
