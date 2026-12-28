# Module: Team (`team`)

> **Scope:** Team creation (atomically bootstrapping the creator's `ACTIVE` `OWNER` membership), `PUBLIC`/`PRIVATE` visibility control, exact-name public team discovery with cache-aside search indexing, single and scoped bulk team reads, admin-only metadata updates, and soft-deletion with cross-module membership/cache/realtime cascade.

| Layer | Class | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/TeamController.java` | `/api/v1/teams` bulk read, public exact-name search, single read, `@Idempotent` create, update, and delete |
| Write Services | `service/team/CreateTeamService.java`, `UpdateTeamService.java`, `DeleteTeamService.java` | `@Transactional` team mutations, owner bootstrap, `afterCommit()` Redis sync/eviction, and RabbitMQ event dispatch |
| Read Service | `service/team/ReadTeamService.java` | Single team read, membership-scoped bulk team read (max 100), and cache-aside `PUBLIC` team search (max 20) |
| Access Guard | `security/guard/AccessGuard.java` | Centralized `requireActiveCaller`, `requireActiveTeam`, `requireTeamAccess` (`ACTIVE` member), and `requireTeamAdmin` (`OWNER`/`ADMIN`) |
| Pure Providers | `service/provider/TeamProvider.java`, `MembershipProvider.java` | Read-only cached `findById`/`findByIds` for teams, `toCacheTeam` mapper, and `getActiveTeamIdsOfUser` scope resolver |
| Cascade Collaborators | `service/membership/CreateMembershipService.java`, `DeleteMembershipService.java` | Initial `OWNER` membership creation and bulk `ACTIVE`/`PENDING -> DELETED` membership cascade on team deletion |
| Cache Stores | `infrastructure/cache/TeamChannelRedisStore.java`, `PostRedisStore.java`, `EventRedisStore.java`, `EmojiRedisStore.java`, `TicketRedisStore.java` | `TEAM_INFO` and `TEAM_SEARCH_NAME` cache operations, cross-module index purge on delete, and fail-closed `IK_LOG` |
| Cache Models | `infrastructure/cache/models/CacheTeam.java`, `CacheTeamSearchResult.java` | Java 21 `record` cache representations for team metadata and search ID lists |
| Realtime Messaging | `infrastructure/messagequeue/LocalEventDispatcher.java`, `dto/event/TeamPayload.java`, `infrastructure/constants/RealtimeEvent.java`, `WebsocketDestination.java` | Post-commit RabbitMQ publishing of `CREATE_TEAM`, `UPDATE_TEAM`, and `DELETE_TEAM` to `/topic/team.{teamId}` |
| Repository & Entity | `repository/implementation/TeamRepository.java`, `models/Team.java` | MySQL `team` table (`idx_team_name`) and JPQL `findPublicTeamsByExactName` |
| Constants & DTOs | `TeamType`, `EntityStatus`, `CreateTeamRequest`, `UpdateTeamRequest`, `TeamResponse` | Canonical team types/statuses and API contracts |

---

## 1. Overview & Actors

The `team` module manages collaborative workspaces (teams) that act as the top-level tenant boundary for channels, memberships, posts, events, custom emojis, and private team attachments. It guarantees that every newly created team starts with an active `OWNER`, prevents non-members and `PENDING` applicants from reading team details, exposes safe discovery exclusively for `PUBLIC` teams, and cleanly cascades soft-deletes across all dependent caches and memberships.

**Authorized Actors:**
- **Active Authenticated Users (`AccessGuard.requireActiveCaller`):** Allowed to create a new team (`POST /api/v1/teams`), search `PUBLIC` teams by exact name (`GET /api/v1/teams/search`), and bulk-fetch teams they actively belong to (`GET /api/v1/teams?teamIds=...`).
- **Active Team Members (`OWNER`, `ADMIN`, `LEADER`, `MEMBER`, `READER` via `AccessGuard.requireTeamAccess`):** Allowed to read single team details (`GET /api/v1/teams/{teamId}`) and subscribe to `/topic/team.{teamId}` WebSocket updates. `PENDING`, `DELETED`, and non-members are strictly rejected.
- **Team Administrators (`OWNER` or `ADMIN` with `ACTIVE` membership via `AccessGuard.requireTeamAdmin`):** Exclusively allowed to update team metadata (`PUT /api/v1/teams/{teamId}`) or soft-delete the team (`DELETE /api/v1/teams/{teamId}`).
- **Automated System Actors:** `LocalEventDispatcher` (publishes post-commit RabbitMQ events fanned out by `DirectMessageListener` to STOMP WebSocket subscribers) and `RedisRetryManager` (`@Scheduled(fixedDelay = 5_000)` draining failed cache invalidations).

### REST API Inventory

Base path: `/api/v1/teams`

| Method | Path | `@Idempotent` | Required Headers | Allowed Actors | Request DTO / Query & Constraints | Success Response |
| :--- | :--- | :---: | :--- | :--- | :--- | :--- |
| `GET` | `/api/v1/teams` | No | `X-User-Id` *(Spring `required=false`; `AccessGuard` enforces `401`/`403`)* | Active authenticated user | Query `@RequestParam List<Long> teamIds` (max `100` IDs) | `200 OK` -> `List<TeamResponse>` *(only caller's `ACTIVE` memberships & non-`DELETED` teams, deduplicated, ordered)* |
| `GET` | `/api/v1/teams/search` | No | `X-User-Id` *(Spring `required=false`; `AccessGuard` enforces `401`/`403`)* | Active authenticated user | Query `@RequestParam String name` (non-blank; trimmed length `<= 255`) | `200 OK` -> `List<TeamResponse>` *(exact-name `PUBLIC`, non-`DELETED` teams, ordered `teamId DESC`, max `20`)* |
| `GET` | `/api/v1/teams/{teamId}` | No | `X-User-Id` *(Spring `required=false`; `AccessGuard` enforces `401`/`403`)* | Active team member (any role) | Path `teamId` (`Long`, `> 0`) | `200 OK` -> `TeamResponse` |
| `POST` | `/api/v1/teams` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | Active authenticated user | `@Valid CreateTeamRequest`: `name` (`@NotBlank`), `description` (optional), `type` (optional; `PUBLIC` or `PRIVATE`, defaults to **`PRIVATE`**) | `201 Created` (empty body) |
| `PUT` | `/api/v1/teams/{teamId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | Active `OWNER` or `ADMIN` | Path `teamId`; `@Valid UpdateTeamRequest`: `name` (`@Size(max=255)`), `description`, `type`; at least 1 field non-null; non-null fields must not be blank | `200 OK` (empty body) |
| `DELETE` | `/api/v1/teams/{teamId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-User-Role` accepted but ignored)* | Active `OWNER` or `ADMIN` | Path `teamId` | `200 OK` (empty body) |

---

## 2. States, Roles & Glossary

### Team Lifecycle Statuses & Visibility Types

| Dimension | Canonical Values | Code Enum | Runtime Semantics |
| :--- | :--- | :--- | :--- |
| **Lifecycle Status** | `DEFAULT` | `EntityStatus.DEFAULT` | Assigned on creation (`CreateTeamService`). Active, readable, and discoverable (if `PUBLIC`). |
| **Lifecycle Status** | `UPDATED` | `EntityStatus.UPDATED` | Assigned on every metadata edit (`UpdateTeamService`). Active, readable, and discoverable (if `PUBLIC`). |
| **Lifecycle Status** | `DELETED` | `EntityStatus.DELETED` | Terminal soft-delete state (`DeleteTeamService`). Treated as `404 NOT_FOUND` by `AccessGuard.requireActiveTeam`, excluded from search and bulk reads, and cascades `DELETED` to all team memberships. |
| **Visibility Type** | `PRIVATE` *(default on create)* | `TeamType.PRIVATE` | Excluded from `GET /api/v1/teams/search`. Self-service join requests enter `PENDING` awaiting `ADMIN`/`OWNER` approval; invite links bypass `PENDING`. |
| **Visibility Type** | `PUBLIC` | `TeamType.PUBLIC` | Discoverable via exact-name `GET /api/v1/teams/search`. Self-service join immediately grants `ACTIVE` membership. |
| **Admin Roles** | `OWNER`, `ADMIN` | `TeamRole.isTeamAdmin` | Required (`status == ACTIVE`) for `PUT /api/v1/teams/{teamId}` and `DELETE /api/v1/teams/{teamId}`. |

### Team Lifecycle & Visibility State Diagram

```mermaid
stateDiagram-v2
    [*] --> DEFAULT : POST /api/v1/teams (default type PRIVATE or explicit PUBLIC)
    DEFAULT --> UPDATED : PUT /api/v1/teams/:teamId (OWNER or ADMIN)
    UPDATED --> UPDATED : PUT /api/v1/teams/:teamId (name, description, or PUBLIC/PRIVATE toggle)
    DEFAULT --> DELETED : DELETE /api/v1/teams/:teamId (OWNER or ADMIN)
    UPDATED --> DELETED : DELETE /api/v1/teams/:teamId (OWNER or ADMIN)
    DELETED --> [*] : Terminal Soft-Delete (Memberships & Child Indexes Purged)
```

### Redis Keyspace & Domain Glossary

| Term / `RedisKey` | Redis Pattern / MySQL Table | Type / Storage | Base TTL + Jitter | Store / Component | Details & Fields |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `RedisKey.TEAM_INFO` | `peacockxt:team:{teamId}:info` | `VALUE` (JSON) | `3 days` + `0..1799s` | `TeamChannelRedisStore` (`teamRedisTemplate`) | Stores `CacheTeam` record: `(teamId, name, description, status, type, createAt, updateAt, createBy, updateBy)`. Supports single `GET`/`SET`/`DEL`, `multiGet`, and `RedisBatch.multiSetWithTtl`. |
| `RedisKey.TEAM_SEARCH_NAME` | `peacockxt:team:search:name:{normalizedName}` | `VALUE` (JSON) | `5 min` (no jitter) | `TeamChannelRedisStore` (`teamSearchRedisTemplate`) | Stores `CacheTeamSearchResult(List<Long> teamIds)` keyed by `name.trim().toLowerCase(Locale.ROOT)`. Never caches empty search misses. |
| `RedisKey.TEAM_CHANNELS` | `peacockxt:team:{teamId}:channels` | `ZSET` | `7 days` + `0..1799s` | `TeamChannelRedisStore` | Evicted on team delete (`evictTeamChannelIndex`). |
| `RedisKey.TEAM_POST_INDEX` | `peacockxt:team:{teamId}:post_index` | `ZSET` | `3 days` + `0..1799s` | `PostRedisStore` | Evicted on team delete (`evictTeamPostIndex`). |
| `RedisKey.TEAM_EVENT_INDEX` | `peacockxt:team:{teamId}:event_index` | `ZSET` | `3 days` + `0..1799s` | `EventRedisStore` | Evicted on team delete (`evictTeamEventIndex`). |
| `RedisKey.TEAM_EMOJIS` | `peacockxt:team:{teamId}:emojis` | `HASH` | `7 days` + `0..1799s` | `EmojiRedisStore` | Evicted on team delete (`evictTeamEmojis`). |
| `RedisKey.IK_LOG` | `peacockxt:ik:{userId}:{method}:{url}:{ik}` | `VALUE` (`String`) | `24 hours` (no jitter) | `TicketRedisStore` | Fail-closed idempotency log enforcing deduplication on `POST`, `PUT`, and `DELETE` team endpoints. |
| Table `team` | MySQL `team` | Relational | Persistent | `TeamRepository` / `Team.java` | PK `team_id` (Snowflake ID); `name NOT NULL`; `description TEXT`; `status`, `type`, `create_at`, `update_at`, `create_by`, `update_by`; `INDEX idx_team_name (name)`. |
| Realtime Events | `/topic/team.{teamId}` | RabbitMQ Direct -> STOMP WS | Ephemeral | `LocalEventDispatcher` / `TeamPayload` | Events: `CREATE_TEAM`, `UPDATE_TEAM`, `DELETE_TEAM`. `TeamPayload.teamId` serialized as JSON string (`ToStringSerializer`) to prevent JS 53-bit precision loss. |

---

## 3. Main Flows (Happy Paths)

### 3.1 Create Team & Atomic Owner Bootstrap (`POST /api/v1/teams`)

```mermaid
sequenceDiagram
    participant Client as Client / BFF
    participant IK as IdempotencyInterceptor
    participant Ctrl as TeamController
    participant Svc as CreateTeamService
    participant Guard as AccessGuard
    participant DB as MySQL (team + membership)
    participant MBS as CreateMembershipService
    participant MQ as LocalEventDispatcher
    participant Redis as TeamChannelRedisStore / MembershipRedisStore

    Client->>IK: POST /api/v1/teams (+ X-Idempotency-Key, X-User-Id)
    IK->>IK: SETNX IK_LOG = STARTED (24h)
    IK->>Ctrl: Proceed -> @Valid CreateTeamRequest
    Ctrl->>Svc: createTeam(userId, description, name, type)
    Svc->>Guard: requireActiveCaller(userId)
    Svc->>Svc: Resolve TeamType (blank/null -> PRIVATE) and trim name
    Svc->>DB: teamRepository.save(Team with Snowflake ID, status=DEFAULT)
    Svc->>MBS: createOwnerMembership(userId, teamId) [same TX]
    MBS->>DB: membershipRepository.save(OWNER, ACTIVE)
    Svc->>MQ: dispatchToRabbitMQ(CREATE_TEAM -> /topic/team.{teamId}) [deferred]
    Svc->>Svc: Register afterCommit() cache sync
    DB-->>Svc: Transaction COMMIT
    par Post-Commit Side Effects
        Svc->>Redis: cacheTeam(CacheTeam) [3d + jitter]
        Svc->>Redis: If PUBLIC -> evictTeamSearchResult(normalizedName)
        MBS->>Redis: cacheMembership + Lua SET_ADD_IF_EXISTS (MBS_IN_TEAMS, USER_MBS)
        MQ->>MQ: Publish CREATE_TEAM to RabbitMQ DIRECT_EXCHANGE_NAME
    end
    Ctrl-->>IK: 201 Created
    IK->>IK: Persist IK_LOG = "201"
    IK-->>Client: 201 Created
```

1. `IdempotencyInterceptor` acquires the fail-closed `IK_LOG` lock (`STARTED`), and `@Valid` verifies `CreateTeamRequest.name` is not blank.
2. `CreateTeamService.createTeam` authenticates the caller via `AccessGuard.requireActiveCaller(userId)`, resolves `TeamType` (defaulting null/blank to `PRIVATE`), trims `name`, and persists the `Team` row (`status = DEFAULT`) with a Snowflake `teamId`.
3. Within the same `@Transactional` boundary, `createMembershipService.createOwnerMembership(userId, teamId)` creates the creator's `ACTIVE` `OWNER` membership row so a team can never be orphaned without an owner.
4. `LocalEventDispatcher` defers `CREATE_TEAM` (`TeamPayload`) to `afterCommit()`, and both services register `afterCommit()` Redis callbacks.
5. After MySQL commits, `TEAM_INFO` is cached, `TEAM_SEARCH_NAME(normalizedName)` is evicted **if the team is `PUBLIC`**, the owner's membership caches are synced, and `CREATE_TEAM` is published to `/topic/team.{teamId}`.

### 3.2 Update Team & Dual Search-Key Cache Sync (`PUT /api/v1/teams/{teamId}`)

```mermaid
sequenceDiagram
    participant Client as Client / BFF
    participant Ctrl as TeamController
    participant Svc as UpdateTeamService
    participant Guard as AccessGuard
    participant DB as TeamRepository (MySQL)
    participant MQ as LocalEventDispatcher
    participant Redis as TeamChannelRedisStore

    Client->>Ctrl: PUT /api/v1/teams/{teamId} (+ X-Idempotency-Key, X-User-Id, UpdateTeamRequest)
    Ctrl->>Svc: updateTeamService(teamId, userId, name, description, type)
    Svc->>Guard: requireTeamAdmin(userId, teamId)
    Svc->>Svc: Validate >= 1 field, no blank non-null fields, parse TeamType
    Svc->>DB: findById(teamId) -> check exists & status != DELETED
    Svc->>Svc: Capture oldNormalizedName, apply trimmed updates, set status=UPDATED
    Svc->>DB: save(team)
    Svc->>MQ: dispatchToRabbitMQ(UPDATE_TEAM -> /topic/team.{teamId}) [deferred]
    DB-->>Svc: Transaction COMMIT
    par Post-Commit Sync
        Svc->>Redis: cacheTeam(updated CacheTeam)
        Svc->>Redis: evictTeamSearchResult(oldNormalizedName)
        Svc->>Redis: If newNormalizedName != oldNormalizedName -> evictTeamSearchResult(newNormalizedName)
        MQ->>MQ: Publish UPDATE_TEAM to RabbitMQ
    end
    Ctrl-->>Client: 200 OK
```

1. `AccessGuard.requireTeamAdmin(userId, teamId)` confirms the team is active and the caller holds an `ACTIVE` `OWNER` or `ADMIN` membership.
2. Input rules ensure at least one of `name`, `description`, or `type` is non-null, none of the provided fields are blank, and `type` (when supplied) parses cleanly as `PUBLIC` or `PRIVATE`.
3. The authoritative MySQL entity is loaded, `oldNormalizedName` is captured before mutation, provided fields are trimmed and applied, and `status` transitions to `UPDATED`.
4. After commit, `TEAM_INFO` is refreshed with the updated `CacheTeam`, **both** `oldNormalizedName` and (if renamed) `newNormalizedName` are evicted from `TEAM_SEARCH_NAME` (handling renames and `PUBLIC <-> PRIVATE` flips cleanly), and `UPDATE_TEAM` broadcasts to `/topic/team.{teamId}`.

### 3.3 Soft-Delete Team & Cross-Module Cascade (`DELETE /api/v1/teams/{teamId}`)

```mermaid
sequenceDiagram
    participant Client as Client / BFF
    participant Ctrl as TeamController
    participant Svc as DeleteTeamService
    participant Guard as AccessGuard
    participant DB as MySQL (team + membership)
    participant DelMbs as DeleteMembershipService
    participant MQ as LocalEventDispatcher
    participant Stores as Redis Stores (Team/Mbs/Post/Event/Emoji)

    Client->>Ctrl: DELETE /api/v1/teams/{teamId} (+ X-Idempotency-Key, X-User-Id)
    Note over Ctrl: Optional X-User-Role header is ignored
    Ctrl->>Svc: deleteTeam(userId, teamId)
    Svc->>Guard: requireTeamAdmin(userId, teamId)
    Svc->>DB: findById(teamId) -> check exists & status != DELETED
    Svc->>DB: save(team with status=DELETED, updateBy=userId)
    Svc->>DelMbs: softDeleteTeamMemberships(teamId) [same TX]
    DelMbs->>DB: findNonDeletedByTeamId(teamId) -> softDeleteAllByTeamId(teamId, now)
    Svc->>MQ: dispatchToRabbitMQ(DELETE_TEAM -> /topic/team.{teamId}) [deferred]
    DB-->>Svc: Transaction COMMIT
    par Post-Commit Cross-Module Eviction & Event
        Svc->>Stores: evictTeam + evictTeamSearchResult + evictTeamChannelIndex
        Svc->>Stores: evictTeamPostIndex + evictTeamEventIndex + evictTeamEmojis
        DelMbs->>Stores: evictMembershipsByTeam + removeTeamFromUserIndexes (pipelined SREM) + evictTeamMemberIndex
        MQ->>MQ: Publish DELETE_TEAM (teamId, status=DELETED) to RabbitMQ
    end
    Ctrl-->>Client: 200 OK
```

1. `TeamController.deleteTeam` ignores any client-provided `X-User-Role` header; `DeleteTeamService` enforces `AccessGuard.requireTeamAdmin(userId, teamId)`.
2. The team row is marked `status = DELETED` and persisted in MySQL.
3. Within the same transaction, `DeleteMembershipService.softDeleteTeamMemberships(teamId)` collects all non-deleted member `userId`s and executes bulk JPQL `softDeleteAllByTeamId` (`ACTIVE`/`PENDING -> DELETED`).
4. On `afterCommit()`, `DeleteTeamService` evicts 6 team-scoped Redis keys (`TEAM_INFO`, `TEAM_SEARCH_NAME`, `TEAM_CHANNELS`, `TEAM_POST_INDEX`, `TEAM_EVENT_INDEX`, `TEAM_EMOJIS`), `DeleteMembershipService` evicts all `USER_TEAM_MBS` keys, removes `teamId` from every member's `USER_MBS` set via pipelined `RedisBatch.multiSetRemove`, and deletes `MBS_IN_TEAMS`.
5. `LocalEventDispatcher` emits `DELETE_TEAM` (`TeamPayload(teamId, status="DELETED")`) to `/topic/team.{teamId}`.

### 3.4 Membership-Scoped Bulk Team Read (`GET /api/v1/teams?teamIds=...`)

```mermaid
flowchart TD
    Req["GET /api/v1/teams?teamIds=..."] --> Caller["AccessGuard.requireActiveCaller(userId)"]
    Caller --> Empty{"teamIds null or empty?"}
    Empty -->|"Yes"| RetEmpty["200 OK (empty list)"]
    Empty -->|"No"| Cap{"teamIds.size() > 100?"}
    Cap -->|"Yes"| E400["400 VALIDATION_ERROR: Maximum 100 teamIds per request"]
    Cap -->|"No"| Scope["MembershipProvider.getActiveTeamIdsOfUser(userId) (USER_MBS or MySQL)"]
    Scope --> Filter["LinkedHashSet dedup + retain ONLY IDs in activeTeamIds"]
    Filter --> AnyLeft{"uniqueIds empty?"}
    AnyLeft -->|"Yes"| RetEmpty
    AnyLeft -->|"No"| MGet["TeamChannelRedisStore.findTeams(uniqueIds) (MGET TEAM_INFO)"]
    MGet --> Miss{"Any missingIds?"}
    Miss -->|"Yes"| DbLoad["MySQL teamRepository.findAllById(missingIds)"]
    DbLoad --> SkipDel["Skip status == DELETED rows (never cache DELETED)"]
    SkipDel --> Warm["TeamChannelRedisStore.cacheTeams -> RedisBatch.multiSetWithTtl(3d + jitter)"]
    Warm --> Reorder["Assemble in uniqueIds order, skip any DELETED"]
    Miss -->|"No"| Reorder
    Reorder --> Out["200 OK List of TeamResponse"]
```

1. `ReadTeamService.getTeamForBulkAPI` verifies the active caller, returns `[]` on empty lists, and rejects requests exceeding `100` IDs.
2. Instead of querying memberships per team ID (N+1), it loads the caller's complete set of `ACTIVE` team IDs once via `membershipProvider.getActiveTeamIdsOfUser(userId)`, automatically stripping foreign, `PENDING`, and `DELETED` team IDs while preserving request order via `LinkedHashSet`.
3. `TeamChannelRedisStore.findTeams` issues a single Redis `MGET` on `TEAM_INFO`; cache misses are batch-fetched via `teamRepository.findAllById(missingIds)`.
4. Soft-deleted teams are excluded from both the response and the `RedisBatch.multiSetWithTtl` cache backfill, preventing deleted-team cache pollution.

---

## 4. Business Rules

### Public Team Discovery Search & Stale-Cache Defense (`GET /api/v1/teams/search`)

```mermaid
flowchart TD
    In["GET /api/v1/teams/search?name=..."] --> Caller["AccessGuard.requireActiveCaller(userId)"]
    Caller --> Blank{"name null or blank?"}
    Blank -->|"Yes"| E400a["400 VALIDATION_ERROR: Team name is required"]
    Blank -->|"No"| Trim["trimmed = name.trim()"]
    Trim --> MaxLen{"trimmed.length() > 255?"}
    MaxLen -->|"Yes"| E400b["400 VALIDATION_ERROR: Team name must not exceed 255 characters"]
    MaxLen -->|"No"| Norm["normalized = trimmed.toLowerCase(ROOT)"]
    Norm --> SGet["Redis GET TEAM_SEARCH_NAME(normalized)"]

    SGet -->|"Cache HIT"| EmptyIds{"cached.teamIds empty?"}
    EmptyIds -->|"Yes"| RetEmpty["200 OK (empty list)"]
    EmptyIds -->|"No"| Hydrate["TeamProvider.findByIds(cachedIds) (MGET TEAM_INFO + MySQL fallback)"]
    Hydrate --> Reverify["Filter each team: !DELETED && type==PUBLIC && name.trim().toLowerCase() == normalized"]
    Reverify --> RetHit["200 OK List of TeamResponse"]

    SGet -->|"Cache MISS"| DbSearch["MySQL findPublicTeamsByExactName(trimmed, PUBLIC, DELETED, PageRequest(0, 20))"]
    DbSearch --> DbEmpty{"matched.isEmpty()?"}
    DbEmpty -->|"Yes"| NoNeg["Do NOT cache negative miss -> 200 OK (empty list)"]
    DbEmpty -->|"No"| CacheBoth["cacheTeams(TEAM_INFO, 3d+jitter) & cacheTeamSearchResult(TEAM_SEARCH_NAME, 5m)"]
    CacheBoth --> RetMiss["200 OK List of TeamResponse (ordered teamId DESC)"]
```

### Numbered Business Rules (`BR-TEAM-*`)

- **BR-TEAM-01 (Team Name & Type Validation on Create):** `CreateTeamRequest` requires `@NotBlank` `name` (`"Team name must not be blank"`). `CreateTeamService` trims `name` and resolves `type`: if `null` or blank, it defaults to **`PRIVATE`** (`TeamType.PRIVATE`); otherwise `TeamType.parse(type)` matches `PUBLIC`/`PRIVATE` case-insensitively or throws `400 VALIDATION_ERROR` (`"Team type must be PUBLIC or PRIVATE"`).
- **BR-TEAM-02 (Atomic Owner Membership Bootstrap):** Every `POST /api/v1/teams` creates the `Team` (`status = DEFAULT`) and the creator's `ACTIVE` `OWNER` `Membership` inside the same database transaction (`createMembershipService.createOwnerMembership`).
- **BR-TEAM-03 (Single Team Read Strict Membership Gate):** `GET /api/v1/teams/{teamId}` delegates to `AccessGuard.requireTeamAccess(userId, teamId)`. Missing or `DELETED` teams return `404 NOT_FOUND`; non-members, `PENDING` applicants, and `DELETED` members return `403 FORBIDDEN`.
- **BR-TEAM-04 (Bulk Team Read Cap & Silent Scope Filtering):** `GET /api/v1/teams?teamIds=...` enforces `teamIds.size() <= 100` (`400 VALIDATION_ERROR` if exceeded), deduplicates non-null IDs preserving input order, and silently restricts results to `teamId`s inside `membershipProvider.getActiveTeamIdsOfUser(userId)` (never leaking existence of foreign, `PENDING`, or `DELETED` teams).
- **BR-TEAM-05 (Exact-Name Public Search Constraints):** `GET /api/v1/teams/search?name=...` requires an active caller, non-blank `name` (`400`: `"Team name is required"`), trimmed length `<= 255` (`400`: `"Team name must not exceed 255 characters"`), and returns at most `20` (`MAX_SEARCH_RESULTS`) `PUBLIC` non-`DELETED` teams ordered by `teamId DESC`.
- **BR-TEAM-06 (Search Cache-Aside & Stale-Entry Guard):** `TEAM_SEARCH_NAME` caches only non-empty `CacheTeamSearchResult(teamIds)` for `5 minutes` (no jitter; empty searches are never cached to prevent negative-cache churn). On cache hit, `ReadTeamService` hydrates every ID via `TeamProvider.findByIds` and re-verifies `!DELETED`, `type == PUBLIC`, and exact lowercased trimmed name match, shielding callers from transiently stale search index entries.
- **BR-TEAM-07 (Search Cache Eviction on Mutations):** `CreateTeamService` evicts `TEAM_SEARCH_NAME(normalizedName)` after commit when the new team is `PUBLIC`. `UpdateTeamService` unconditionally evicts `oldNormalizedName` and also `newNormalizedName` if changed (handling renames and `PUBLIC`/`PRIVATE` visibility transitions). `DeleteTeamService` unconditionally evicts `normalizedName`.
- **BR-TEAM-08 (Update Validation & Admin RBAC):** `PUT /api/v1/teams/{teamId}` enforces `AccessGuard.requireTeamAdmin` (`OWNER`/`ADMIN`). `UpdateTeamRequest.name` is constrained to `@Size(max = 255)`. At least one of `name`, `description`, `type` must be non-null (`400`: `"At least one team field must be provided"`), no provided field may be blank (`400`), and any provided `type` must parse as `PUBLIC` or `PRIVATE`. Provided `name` and `description` are trimmed, and `status` is set to `UPDATED`.
- **BR-TEAM-09 (Zero-Trust Header Spoofing Protection):** `TeamController.deleteTeam` accepts an optional `X-User-Role` header for backward compatibility but never passes it to `DeleteTeamService`. All authorization relies solely on server-side `AccessGuard` lookups.
- **BR-TEAM-10 (Soft-Delete Cross-Module Cascade):** `DELETE /api/v1/teams/{teamId}` transitions `team.status` to `DELETED`, invokes `DeleteMembershipService.softDeleteTeamMemberships(teamId)` in the same transaction, and in `afterCommit()` evicts `TEAM_INFO`, `TEAM_SEARCH_NAME`, `TEAM_CHANNELS`, `TEAM_POST_INDEX`, `TEAM_EVENT_INDEX`, `TEAM_EMOJIS`, plus all member-side `USER_TEAM_MBS`, `USER_MBS`, and `MBS_IN_TEAMS` cache entries.
- **BR-TEAM-11 (Post-Commit Realtime Events):** `CREATE_TEAM`, `UPDATE_TEAM`, and `DELETE_TEAM` are dispatched via `LocalEventDispatcher` inside `TransactionSynchronization.afterCommit()` to `/topic/team.{teamId}`, ensuring rolled-back database transactions never leak phantom WebSocket events.
- **BR-TEAM-12 (Cache Cold-Safety & Deleted-Row Non-Caching):** `ReadTeamService.getTeamForBulkAPI` and `TeamProvider.findByIds` never write `EntityStatus.DELETED` team rows into `TEAM_INFO` during batch DB backfill. (Single-ID `TeamProvider.findById` caches loaded rows and `AccessGuard.requireActiveTeam` filters out `DELETED`.)
- **BR-TEAM-13 (Idempotency & Redis Resilience):** `POST`, `PUT`, and `DELETE` endpoints are guarded by `@Idempotent` (`IK_LOG` in fail-closed `TicketRedisStore`, 24h TTL). All `TeamChannelRedisStore` operations run through `RedisOperationGuard` (`5` consecutive failures -> `15s` open window); evictions (`evictTeam`, `evictTeamSearchResult`, child index evictions) delegate to `RedisRetryManager` on failure or open circuit.

---

## 5. Edge Cases & Error Handling

| Scenario | Trigger / Condition | Rule Ref | HTTP Status | Error Code | Exact Message & System Behavior |
| :--- | :--- | :--- | :---: | :--- | :--- |
| Unauthenticated caller | Missing `X-User-Id` or `<= 0` on `GET` routes | `BR-TEAM-03`, `BR-TEAM-04`, `BR-TEAM-05` | `401 Unauthorized` | `UNAUTHORIZED` | `"User authentication is required"` (or `"User does not exist"` if ID absent in DB). On `@Idempotent` write routes, `IdempotencyInterceptor` rejects missing `X-User-Id` earlier with `400` `"Missing X-UserId header"`. |
| Blocked user accesses team endpoints | Caller `user.status` in `{INACTIVE, SUSPENDED, BANNED, DELETED}` on create/bulk/search | `BR-TEAM-01`, `BR-TEAM-04`, `BR-TEAM-05` | `403 Forbidden` | `FORBIDDEN` | `"User account is blocked or deleted"`. |
| Invalid `teamId` path param | `teamId <= 0` (or non-numeric path segment) | `BR-TEAM-03` | `400 Bad Request` | `VALIDATION_ERROR` | `"Valid team ID is required"` (for `<= 0`) or `MethodArgumentTypeMismatchException` message. |
| Missing or soft-deleted team | `teamId` not found or `status == DELETED` on single GET, PUT, or DELETE | `BR-TEAM-03`, `BR-TEAM-08`, `BR-TEAM-10` | `404 Not Found` | `NOT_FOUND` | `"Team not found"`. |
| Non-member / `PENDING` / `DELETED` member reads single team | `GET /api/v1/teams/{teamId}` without `ACTIVE` membership | `BR-TEAM-03` | `403 Forbidden` | `FORBIDDEN` | `"You are not a member of this team"`, `"Your membership is pending approval"`, or `"You are not an active member of this team"`. |
| Non-admin updates or deletes team | `LEADER`, `MEMBER`, or `READER` calls `PUT` or `DELETE /api/v1/teams/{teamId}` (even with forged `X-User-Role: OWNER`) | `BR-TEAM-08`, `BR-TEAM-09` | `403 Forbidden` | `FORBIDDEN` | `"Only team OWNER or ADMIN can perform this action"`. |
| Blank team name on create | `CreateTeamRequest.name` is null or whitespace | `BR-TEAM-01` | `400 Bad Request` | `VALIDATION_ERROR` | `"Team name must not be blank"`. |
| Invalid `TeamType` on create or update | `type` is not `PUBLIC`/`PRIVATE` (or blank string on `PUT`) | `BR-TEAM-01`, `BR-TEAM-08` | `400 Bad Request` | `VALIDATION_ERROR` | `"Team type must be PUBLIC or PRIVATE"`. |
| Empty or blank update payload | All 3 fields null, or any non-null field is blank, or `name.length() > 255` | `BR-TEAM-08` | `400 Bad Request` | `VALIDATION_ERROR` | `"At least one team field must be provided"`, `"Team name must not be blank"`, `"Team description must not be blank"`, or `"Team name must not exceed 255 characters"`. |
| Bulk team read exceeds 100 IDs | `GET /api/v1/teams?teamIds=...` with `> 100` items | `BR-TEAM-04` | `400 Bad Request` | `VALIDATION_ERROR` | `"Maximum 100 teamIds per request"`. |
| Bulk read contains foreign or `PENDING` teams | Caller passes unauthorized `teamId`s mixed with authorized ones | `BR-TEAM-04` | `200 OK` | — | Unauthorized, `PENDING`, `DELETED`-membership, and `DELETED` team IDs are silently filtered out; returns only accessible active teams. |
| Invalid search `name` | Blank query param or trimmed length `> 255` on `GET /api/v1/teams/search` | `BR-TEAM-05` | `400 Bad Request` | `VALIDATION_ERROR` | `"Team name is required"` or `"Team name must not exceed 255 characters"`. |
| Stale `TEAM_SEARCH_NAME` cache entry | Cached search list references a team just renamed, switched to `PRIVATE`, or `DELETED` before eviction completed | `BR-TEAM-06` | `200 OK` | — | Re-verification against hydrated `TEAM_INFO` drops the stale ID from the response; no private or deleted team leaks. |
| Duplicate `@Idempotent` request (double-click / retry) | Same `(userId, method, url, X-Idempotency-Key)` on `POST`/`PUT`/`DELETE` | `BR-TEAM-13` | `409 Conflict` *(in-flight)* / Cached `201`/`200` *(replay)* | *(raw text / empty body)* | In-flight returns `409` `"Request is already in progress"`; completed returns cached HTTP status without duplicating team creation or events. Failed requests (`>= 400`) delete `IK_LOG` to allow retry. |
| Missing `X-Idempotency-Key` header | Header omitted or blank on `POST`/`PUT`/`DELETE` | `BR-TEAM-13` | `400 Bad Request` | *(raw text)* | `IdempotencyInterceptor` returns `"Missing X-Idempotency-Key header"`. |
| Redis circuit OPEN during team read or delete | `>= 5` consecutive Redis failures open `RedisOperationGuard` for `15s` | `BR-TEAM-13` | `200 OK` *(reads)* / `500` *(`@Idempotent` writes)* | — / `INTERNAL_ERROR` | Reads fall back transparently to MySQL; post-commit invalidations (including delete cascade) enqueue onto `RedisRetryManager` (`@Scheduled` 5s); `@Idempotent` writes fail closed at `TicketRedisStore`. |
