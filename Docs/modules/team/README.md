# Module: Team (`team`)

> **Scope:** Team creation (auto-bootstrapping creator `OWNER` membership), bulk team reads, team metadata updates, and soft-deletion with cross-module cache cascade cleanup.

---

## 1. Component Map

| Layer | Class / File | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/TeamController.java` | `/api/v1/teams` CRUD & bulk read |
| Services | `service/team/CreateTeamService.java`, `ReadTeamService.java`, `UpdateTeamService.java`, `DeleteTeamService.java` | Use-case logic & `@Transactional` boundaries |
| Provider | `service/provider/TeamProvider.java` | Read-through `getTeam(teamId)` and `hasTeam(teamId)` |
| Cache DAO | `infrastructure/cache/TeamChannelRedisDao.java` | `TEAM_INFO` single/batch ops + team channel index cleanup |
| Cascade DAOs | `PostRedisDao`, `EventRedisDao`, `EmojiRedisDao`, `MembershipProvider` | Invoked by `DeleteTeamService` to purge child indexes |
| Cache Model | `infrastructure/cache/models/CacheTeam.java` | 1:1 flat mirror of `team` table |
| Repository | `repository/implementation/TeamRepository.java` | `getTeamByTeamId`, `getTeamsByTeamIds` |
| Entity | `models/Team.java` | MySQL `team` table (`idx_team_name` on `name`) |

---

## 2. REST API Contract

Base path: `/api/v1/teams`

| Method | Path | `@Idempotent` | Required Headers | Request / Query | Response |
| :--- | :--- | :---: | :--- | :--- | :--- |
| `GET` | `/api/v1/teams` | No | — | `?teamIds=1,2,3` (max `100`) | `200 OK` -> `List<TeamResponse>` |
| `POST` | `/api/v1/teams` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | `CreateTeamRequest(name, description, type)` | `201 Created` |
| `PUT` | `/api/v1/teams/{teamId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | `UpdateTeamRequest(description, type)` | `200 OK` |
| `DELETE` | `/api/v1/teams/{teamId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id`, `X-User-Role` | — | `200 OK` |

---

## 3. Redis Keys & Cache Strategy

| `RedisKey` | Pattern | Type | Base TTL | Operations |
| :--- | :--- | :--- | :--- | :--- |
| `TEAM_INFO` | `peacockxt:team:{teamId}:info` | `VALUE` (`CacheTeam`) | `3 days` (+ jitter) | Single get/set/delete + `multiGet` / `RedisBatch.multiSetWithTtl` |

---

## 4. Authorization & Validation Rules

- **Bulk Read (`ReadTeamService`):** Rejects `teamIds.size() > 100` (`MAX_BULK_TEAMS`) with `BusinessLogicException`. Deduplicates input IDs via `LinkedHashSet` and filters out `status == "DELETED"`.
- **Create (`CreateTeamService`):** Validates `userProvider.hasUser(userId)`.
- **Update (`UpdateTeamService`):** Validates `userProvider.hasUser(userId)` and team existence. *(Role enforcement is delegated to BFF.)*
- **Delete (`DeleteTeamService`):** Validates `userProvider.hasUser(userId)` and requires `X-User-Role` to be `"OWNER"` or `"ADMIN"`.

---

## 5. Internal Execution Flows

### 5.1 Bulk Read (`ReadTeamService.getTeamForBulkAPI`)
1. Rejects empty list (`[]`) or `> 100` IDs. Deduplicates IDs preserving order.
2. Calls `teamChannelRedisDao.getAllTeamInfo(uniqueIds)` (`MGET`) into `Map<Long, CacheTeam> teamMap`.
3. Collects `missingIds` not present in `teamMap`.
4. Queries `teamRepository.getTeamsByTeamIds(missingIds)`, populates `teamMap`, and batch-caches missing entries via `teamChannelRedisDao.saveTeamInfoBatch(toCache)`.
5. Iterates `uniqueIds` in original order and emits `TeamResponse` skipping any entry where `"DELETED".equals(team.getStatus())`.

### 5.2 Create Team (`CreateTeamService.createTeam`)

```mermaid
sequenceDiagram
    participant Ctrl as TeamController
    participant Svc as CreateTeamService
    participant DB as TeamRepository
    participant MBS as CreateMembershipService
    participant Disp as LocalEventDispatcher
    participant Redis as TeamChannelRedisDao

    Ctrl->>Svc: createTeam(userId, description, name, type)
    Svc->>Svc: Validate userProvider.hasUser(userId)
    Svc->>DB: save(Team{snowflakeId, status="DEFAULT"})
    Svc->>MBS: createMembership(userId, teamId, "OWNER")
    Svc->>Disp: dispatchToRabbitMQ(CREATE_TEAM -> /topic/team.{teamId})
    Note over DB,Redis: Transaction commits
    Disp-->>Disp: afterCommit -> publish CREATE_TEAM to RabbitMQ
    Svc-->>Redis: afterCommit -> saveTeamInfo(CacheTeam)
    MBS-->>MBS: afterCommit -> cache OWNER membership
```

### 5.3 Update Team (`UpdateTeamService.updateTeamService`)
1. Loads managed `Team`, updates `description`, `type`, `status = "UPDATED"`, `updateBy`, `updateAt`, and persists to MySQL.
2. On `afterCommit()`, overwrites `TEAM_INFO` via `teamChannelRedisDao.saveTeamInfo(cacheTeam)`.

### 5.4 Delete Team & Cascade Purge (`DeleteTeamService.deleteTeam`)
1. Inside `@Transactional`: sets `team.status = "DELETED"`, saves `Team`.
2. Calls `membershipProvider.getMembershipIdsFromTeam(teamId)` and `membershipProvider.deleteBulkMembership(membershipIds, teamId)` (hard-deletes all team memberships in MySQL and registers `afterCommit` removal of `MBS_INFO`, per-user `USER_MBS` entries, and `MBS_IN_TEAMS`).
3. Registers `afterCommit()` cascade cleanup on Redis:
   - `teamChannelRedisDao.deleteTeamInfo(teamId)` (`TEAM_INFO`)
   - `teamChannelRedisDao.removeAllChannelIndexesInTeam(teamId)` (`TEAM_CHANNELS`)
   - `postRedisDao.deleteTeamPostIndex(teamId)` (`TEAM_POST_INDEX`)
   - `eventRedisDao.deleteTeamEventIndex(teamId)` (`TEAM_EVENT_INDEX`)
   - `emojiRedisDao.deleteAllTeamEmojis(teamId)` (`TEAM_EMOJIS`)

---

## 6. Realtime Event Contract (RabbitMQ / WebSocket)

| Service | Event Type | Destination (`WebsocketDestination`) | Currently Dispatched? |
| :--- | :--- | :--- | :---: |
| `CreateTeamService` | `CREATE_TEAM` | `/topic/team.{teamId}` | **Yes** |
| `UpdateTeamService` | `UPDATE_TEAM` | `/topic/team.{teamId}` | **No** *(builder method exists, not currently dispatched)* |
| `DeleteTeamService` | `DELETE_TEAM` | `/topic/team.{teamId}` | **No** *(builder method exists, not currently dispatched)* |

---

## 7. Known Caveats & Invariants

- `TeamProvider.hasTeam(teamId)` returns `true` if a row exists in DB/cache regardless of `status == "DELETED"`. Downstream services/policies requiring active-only checks should inspect `team.getStatus()`.
- Child channels' message indexes (`CHANNEL_MSG_INDEX`) and posts' comment indexes (`POST_COMMENT_INDEX`) are not individually enumerated on team deletion; they expire naturally via their 3-day TTL.
