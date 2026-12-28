# Module: Event (`event`)

> **Scope:** Immutable team-scoped scheduled events (create with `startTime`/`endTime` temporal validation, cursor-paginated feed listing, and creator/admin soft-deletion), soft-delete catalog semantics, lexicographical Redis ZSET indexing with cold-cache poisoning protection, and transactional realtime fan-out to `/topic/team.{teamId}`.

| Layer | Class | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/EventController.java` | Exposes `/api/v1/teams/{teamId}/events` REST endpoints (`GET`, `POST`, `DELETE` — no `PUT` update endpoint) |
| Services | `service/event/CreateEventService.java`, `ReadEventService.java`, `DeleteEventService.java` | Implements `@Transactional` create and soft-delete use cases, cursor-paginated reads (page size `20`), and internal `Event -> CacheEvent` mapping (no separate `EventProvider`) |
| Access Guard | `security/guard/AccessGuard.java` | Enforces `requireTeamMember` (reads) and `requireTeamWriter` (writes/deletes) against active teams and `ACTIVE` memberships |
| Cache Store | `infrastructure/cache/EventRedisStore.java` | Manages `TEAM_EVENT_INDEX` ZSET (cap `500`), `EVENT_DATA` values, Lua `ZSET_ADD_IF_EXISTS`, pipelined `RedisBatch`, and combined `evictEventAndIndex` invalidation |
| Cache Infrastructure | `infrastructure/cache/RedisLuaScripts.java`, `RedisCacheUtils.java`, `RedisBatch.java`, `RedisOperationGuard.java`, `TicketRedisStore.java`, `service/RedisRetryManager.java` | Atomic Lua ZSET guard, `%019d` lex IDs, `[0..1799s]` TTL jitter, circuit breaker, async invalidation retries, and `IK_LOG` idempotency |
| Cache Model | `infrastructure/cache/models/CacheEvent.java` | Immutable Java 21 `record` mirroring `event` rows for Redis serialization |
| Repository | `repository/implementation/EventRepository.java` | Provides `findById`, `findActiveEventIdsByTeamIdBeforeCursor`, and team-scoped `findByTeamIdAndEventIdInOrderByEventIdDesc` |
| Entity & Constants | `models/Event.java`, `models/constant/EntityStatus.java`, `models/constant/TeamRole.java` | MySQL `event` table (`idx_event_team_id_status`) and canonical `DEFAULT`/`DELETED` + team role enums |
| DTOs & Events | `CreateEventRequest.java`, `EventResponse.java`, `EventPayload.java`, `RealtimeEvent.java`, `WebsocketDestination.java`, `LocalEventDispatcher.java` | Java 21 request record with `@AssertTrue` time-range check, response DTO, and RabbitMQ/STOMP event dispatching |

---

## 1. Overview & Actors

The `event` module manages scheduled calendar events and announcements scoped to a parent `Team`, solving chronologically ordered event discovery, strict schedule-window validation (`endTime > startTime`), and clean soft-deletion. Events are intentionally **immutable after creation** (there is no `PUT` edit API, no `updateBy`/`updateAt` entity columns, and no `EventProvider` since no child module anchors to events).

- **Active Team Readers (`READER`):** Permitted to read paginated team events (`GET`) and receive team-level WebSocket notifications; strictly blocked from scheduling or deleting events (`403 FORBIDDEN`).
- **Active Team Writers (`MEMBER`, `LEADER`):** Permitted to list and schedule new events (`POST`), and to soft-delete (`DELETE`) only events they personally created (`event.createBy == userId`).
- **Team Administrators (`OWNER`, `ADMIN`):** Permitted to list, schedule, and soft-delete **any** active event inside their team regardless of creator.
- **Automated / Cross-Module System Actor (`DeleteTeamService`):** Invokes `eventRedisStore.evictTeamEventIndex(teamId)` inside `afterCommit()` whenever the parent team is soft-deleted.

### REST API Inventory

Base Path: `/api/v1/teams/{teamId}/events`

| Method | Path | `@Idempotent` | Required Headers | Allowed Actors | Request DTO & Constraints | Success Response |
| :--- | :--- | :---: | :--- | :--- | :--- | :--- |
| `GET` | `/api/v1/teams/{teamId}/events` | No | `X-User-Id` *(bound `required = false`; `AccessGuard` enforces `401` if missing)*, optional `X-Membership-Id` ignored | Any `ACTIVE` team member (`OWNER`, `ADMIN`, `LEADER`, `MEMBER`, `READER`) | Query `?cursorId={snowflakeId}` *(optional `Long`; descending pagination, page size `20`)* | `200 OK` -> `List<EventResponse>` (`eventId` Long, `title`, `content`, `status`, `startTime`, `endTime`, `createAt`, `createBy` Long) |
| `POST` | `/api/v1/teams/{teamId}/events` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(enforced by `IdempotencyInterceptor` before controller)*, optional `X-Membership-Id` ignored | `ACTIVE` team writer (`OWNER`, `ADMIN`, `LEADER`, `MEMBER`) | `CreateEventRequest` (`record`): `title` (`@NotBlank`: `"Event title must not be blank"`), `content` (optional), `startTime` (`@NotNull`), `endTime` (`@NotNull`), `@AssertTrue` `endTime.isAfter(startTime)` (`"Event endTime must be after startTime"`) | `201 Created` *(empty body)* |
| `DELETE` | `/api/v1/teams/{teamId}/events/{eventId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(enforced by `IdempotencyInterceptor` before controller)*, optional `X-Membership-Id` ignored | `ACTIVE` team writer who is **Event Creator** OR **Team Admin** (`OWNER`/`ADMIN`) | None | `200 OK` *(empty body)* |

> **Serialization Note:** Unlike `ChannelResponse`, `MessageResponse`, `PostResponse`, and `CommentResponse` (which serialize Snowflake IDs as JSON `String`s), `EventResponse` and `EventPayload` expose `eventId` and `createBy` as `Long` fields without `ToStringSerializer`, and `EventPayload` does not declare `@JsonInclude(NON_NULL)`.

---

## 2. States, Roles & Glossary

### Event Lifecycle Semantics (Soft-Delete Immutable Catalog Model)

`Event` uses a two-state **Soft-Delete Immutable Catalog Model** (`DEFAULT` -> `DELETED`). Unlike `Message` tombstones, soft-deleted events are evicted from both `EVENT_DATA` and `TEAM_EVENT_INDEX` (`evictEventAndIndex`), excluded from MySQL index queries (`e.status <> 'DELETED'`), and double-filtered out inside `ReadEventService.getEvents` and `ReadEventService.readEvent`.

| Status (`EntityStatus`) | Description | Indexed in `TEAM_EVENT_INDEX`? | Returned by `GET /events`? | Mutable? |
| :--- | :--- | :---: | :---: | :---: |
| `DEFAULT` | Initial and sole active status upon event creation (`CreateEventService`) | Yes | Yes | Delete only (`DELETE`) |
| `DELETED` | Terminal soft-delete state (`DeleteEventService`); removed from `TEAM_EVENT_INDEX` and `EVENT_DATA` | **No** (`ZREM`) | **No** (excluded) | **No** (`409 CONFLICT`) |

### Team Role Capability Matrix

| Team Role (`TeamRole`) | List Events (`GET`) | Create Event (`POST`) | Delete Own Event (`DELETE`) | Delete Others' Event (`DELETE`) |
| :--- | :---: | :---: | :---: | :---: |
| `OWNER` | Allow | Allow | Allow | Allow |
| `ADMIN` | Allow | Allow | Allow | Allow |
| `LEADER` | Allow | Allow | Allow | Deny (`403`) |
| `MEMBER` | Allow | Allow | Allow | Deny (`403`) |
| `READER` | Allow | Deny (`403`) | Deny (`403`) | Deny (`403`) |
| Non-member / `PENDING` / `DELETED` | Deny (`403`) | Deny (`403`) | Deny (`403`) | Deny (`403`) |

### Event Lifecycle State Machine

```mermaid
stateDiagram-v2
    [*] --> DEFAULT : POST /events (CreateEventService, endTime after startTime)
    DEFAULT --> DELETED : DELETE /events/:eventId (Creator or Team Admin)
    DELETED --> [*] : Terminal Soft-Delete (DEL EVENT_DATA + ZREM TEAM_EVENT_INDEX)
```

### Redis Keyspace & Domain Glossary

| Artifact / Concept | Exact Identifier / Pattern | Details & Configuration |
| :--- | :--- | :--- |
| `RedisKey.TEAM_EVENT_INDEX` | `peacockxt:team:%s:event_index` | `ZSET` storing 19-digit zero-padded Snowflake IDs (`%019d`, `score = 0.0`). Base TTL `3 days` + `[0..1799s]` jitter. Capped at `MAX_INDEX_SIZE = 500` (`ReadEventService.DEFAULT_LIMIT = 500`, `PAGE_SIZE = 20`). Evicted in full by `DeleteTeamService`. |
| `RedisKey.EVENT_DATA` | `peacockxt:event:%s` | `VALUE` storing JSON-serialized `CacheEvent`. Base TTL `7 days` + `[0..1799s]` jitter. Batch-written via `RedisBatch.multiSetWithTtl` (chunks of `250`). |
| `RedisKey.IK_LOG` | `peacockxt:ik:%s:%s:%s:%s` | `VALUE` managed by `TicketRedisStore` (`24 hours` TTL, fail-closed) guarding `POST` and `DELETE`. |
| `EventRedisStore` | `infrastructure/cache/EventRedisStore.java` | Methods: `cacheEventAndIndex` (SET + Lua `ZSET_ADD_IF_EXISTS`, trim `-501`), `cacheEvents`, `cacheTeamEventIndex`, `findEvent`, `findEvents` (`MGET`), `findEventIdsBefore`, `evictEventAndIndex` (single `safeInvalidate` executing `DEL EVENT_DATA` + `ZREM TEAM_EVENT_INDEX`), `evictTeamEventIndex`. |
| `CacheEvent` | `infrastructure/cache/models/CacheEvent.java` | Java 21 `record(Long eventId, String title, String content, String status, Long createBy, LocalDateTime createAt, LocalDateTime startTime, LocalDateTime endTime, Long teamId)`. |
| `RedisLuaScripts.ZSET_ADD_IF_EXISTS` | Atomic Lua script | Appends `%019d` ID only if `TEAM_EVENT_INDEX` already exists (`EXISTS == 1`), trims to `500` (`ZREMRANGEBYRANK 0 -501`), and refreshes TTL. Prevents partial-index poisoning on cold teams. |
| MySQL Table & Index | `event` / `idx_event_team_id_status` | Composite index `(team_id, event_id, status)` serves `EventRepository.findActiveEventIdsByTeamIdBeforeCursor`. |
| Realtime Routing | `WebsocketDestination.TEAM` (`/topic/team.{teamId}`) | Dispatched via `LocalEventDispatcher` to RabbitMQ `the.direct.exchange` on `afterCommit()`. Events: `CREATE_EVENT` (`eventId`, `title`, `content`, `createAt`, `startTime`, `endTime`, `status="DEFAULT"`) and `DELETE_EVENT` (`eventId`, `status="DELETED"`). |

---

## 3. Main Flows (Happy Paths)

### 3.1 Create Event (`POST /api/v1/teams/{teamId}/events`)

```mermaid
sequenceDiagram
    participant Client
    participant Idemp as IdempotencyInterceptor
    participant Ctrl as EventController
    participant Svc as CreateEventService
    participant Guard as AccessGuard
    participant DB as EventRepository
    participant Disp as LocalEventDispatcher
    participant Redis as EventRedisStore

    Client->>Idemp: POST /api/v1/teams/{teamId}/events (X-Idempotency-Key, X-User-Id)
    Idemp->>Idemp: TicketRedisStore.acquireIdempotencyLock(IK_LOG, "STARTED")
    Idemp->>Ctrl: Forward @Valid CreateEventRequest (title, startTime, endTime > startTime)
    Ctrl->>Svc: createEvent(title, content, creatorId, startTime, endTime, teamId)
    Svc->>Guard: requireTeamWriter(creatorId, teamId)
    Guard-->>Svc: Verified ACTIVE non-READER CacheMembership
    Svc->>DB: save(Event{snowflakeId, title, content, startTime, endTime, status="DEFAULT"})
    Svc->>Disp: dispatchToRabbitMQ(CREATE_EVENT -> /topic/team.{teamId})
    Note over DB,Redis: MySQL Transaction Commits
    Disp-->>Disp: afterCommit -> publish CREATE_EVENT to RabbitMQ
    Svc-->>Redis: afterCommit -> cacheEventAndIndex (SET EVENT_DATA + Lua ZSET_ADD_IF_EXISTS trim -501)
    Ctrl-->>Idemp: 201 Created
    Idemp->>Idemp: saveIdempotencyStatus(IK_LOG, "201")
    Idemp-->>Client: 201 Created
```

1. `IdempotencyInterceptor` acquires `IK_LOG = "STARTED"` (requiring both `X-Idempotency-Key` and `X-User-Id`), and Bean Validation verifies `CreateEventRequest`: non-blank `title`, non-null `startTime`/`endTime`, and `@AssertTrue` `endTime.isAfter(startTime)`.
2. `CreateEventService.createEvent` calls `accessGuard.requireTeamWriter(creatorId, teamId)` to verify an active parent team and `ACTIVE` non-`READER` membership.
3. The service generates a 64-bit Snowflake `eventId`, attaches a lazy `Team` proxy via `teamRepository.getReferenceById(teamId)`, initializes `status = "DEFAULT"` and `createAt = LocalDateTime.now()`, and persists the `Event` to MySQL.
4. `LocalEventDispatcher` stages `CREATE_EVENT` (`EventPayload` with `eventId`, `title`, `content`, `createAt`, `startTime`, `endTime`, `status = "DEFAULT"`) routed to `/topic/team.{teamId}`.
5. On `afterCommit()`, RabbitMQ receives `CREATE_EVENT` and `eventRedisStore.cacheEventAndIndex` writes `EVENT_DATA` (7d + jitter) and runs Lua `ZSET_ADD_IF_EXISTS` on `TEAM_EVENT_INDEX` (3d + jitter, max `500`, no-op when cold).

### 3.2 Cursor-Paginated Read Events (`GET /api/v1/teams/{teamId}/events`)

```mermaid
flowchart TD
    Start["GET /api/v1/teams/{teamId}/events?cursorId=..."] --> Auth["AccessGuard.requireTeamMember(userId, teamId)"]
    Auth --> ZSet["EventRedisStore.findEventIdsBefore(teamId, cursorId, 20)"]
    ZSet --> Hit{"Cached IDs non-empty?"}
    Hit -- "Yes" --> Hydrate["getEvents(teamId, indexes): MGET EVENT_DATA"]
    Hit -- "No" --> First{"cursorId == null?"}
    First -- "Yes (First page)" --> DbWarm["MySQL: findActiveEventIdsByTeamIdBeforeCursor(teamId, Long.MAX_VALUE, 500)"]
    DbWarm --> EmptyWarm{"Empty?"}
    EmptyWarm -- "Yes" --> RetEmpty["Return 200 OK empty list"]
    EmptyWarm -- "No" --> WarmIdx["cacheTeamEventIndex(teamId, indexes) + slice top 20"]
    WarmIdx --> Hydrate
    First -- "No (Deep scroll)" --> DbDeep["MySQL: findActiveEventIdsByTeamIdBeforeCursor(teamId, cursorId, 20)"]
    DbDeep --> EmptyDeep{"Empty?"}
    EmptyDeep -- "Yes" --> RetEmpty
    EmptyDeep -- "No" --> Hydrate
    Hydrate --> Pool["Build Map pool + compute missingIds"]
    Pool --> HasMiss{"missingIds non-empty?"}
    HasMiss -- "Yes" --> DbEntities["MySQL: findByTeamIdAndEventIdInOrderByEventIdDesc(teamId, missingIds)"]
    DbEntities --> CacheBatch["cacheEvents -> RedisBatch.multiSetWithTtl (chunks of 250)"]
    CacheBatch --> Filter["Preserve order + skip null or status == DELETED"]
    HasMiss -- "No" --> Filter
    Filter --> Resp["Map CacheEvent -> 200 OK List of EventResponse"]
```

1. `ReadEventService.readEvent` calls `accessGuard.requireTeamMember(userId, teamId)`, authenticating `X-User-Id` (bound `required = false`, returning `401` if absent or `<= 0`) and allowing all `ACTIVE` team roles including `READER`.
2. `getEventIds` queries `TEAM_EVENT_INDEX` (`ZREVRANGE 0 19` when `cursorId == null`, or `ZREVRANGEBYLEX` `< cursorId`, limit `20`).
3. On cold first-page miss (`cursorId == null`), MySQL fetches up to `DEFAULT_LIMIT = 500` active event IDs (`e.status <> 'DELETED'`) via `idx_event_team_id_status`, warms `TEAM_EVENT_INDEX`, and slices the top `20`. Deep-scroll misses (`cursorId != null`) fetch `20` IDs directly from MySQL without modifying the ZSET.
4. `getEvents` hydrates `EVENT_DATA` via Redis `MGET`, queries missing IDs via team-scoped `eventRepository.findByTeamIdAndEventIdInOrderByEventIdDesc(teamId, missingIds)`, converts them via internal `toCacheEvent`, and backfills Redis via `RedisBatch.multiSetWithTtl`.
5. Active events are assembled in exact descending Snowflake order, skipping any `DELETED` records, and returned as `List<EventResponse>`.

### 3.3 Soft-Delete Event (`DELETE /api/v1/teams/{teamId}/events/{eventId}`)

```mermaid
sequenceDiagram
    participant Client
    participant Ctrl as EventController
    participant Svc as DeleteEventService
    participant Guard as AccessGuard
    participant DB as EventRepository
    participant Disp as LocalEventDispatcher
    participant Redis as EventRedisStore

    Client->>Ctrl: DELETE /api/v1/teams/{teamId}/events/{eventId} (@Idempotent)
    Ctrl->>Svc: deleteEvent(teamId, eventId, userId)
    Svc->>Guard: requireTeamWriter(userId, teamId)
    Guard-->>Svc: CacheMembership (ACTIVE, non-READER)
    Svc->>DB: findById(eventId)
    Svc->>Svc: Verify teamId match, status != DELETED, Creator OR Team Admin
    Svc->>DB: save(Event{status="DELETED"})
    Svc->>Disp: dispatchToRabbitMQ(DELETE_EVENT -> /topic/team.{teamId})
    Note over DB,Redis: MySQL Transaction Commits
    Disp-->>Disp: afterCommit -> publish DELETE_EVENT to RabbitMQ
    Svc-->>Redis: afterCommit -> evictEventAndIndex(teamId, eventId) (DEL EVENT_DATA + ZREM TEAM_EVENT_INDEX)
    Ctrl-->>Client: 200 OK
```

1. `DeleteEventService.deleteEvent` enforces `accessGuard.requireTeamWriter(userId, teamId)`.
2. It fetches the event via `eventRepository.findById(eventId)` and verifies three invariants: existence & team ownership (`teamId.equals(event.getTeamId())`), non-deleted status (`status != "DELETED"`), and permission (`userId == createBy || TeamRole.isTeamAdmin(membership.role())`).
3. It sets `status = "DELETED"`, saves to MySQL, and stages `DELETE_EVENT` (`EventPayload(eventId, status = "DELETED")`) to `/topic/team.{teamId}`.
4. On `afterCommit()`, `eventRedisStore.evictEventAndIndex(teamId, eventId)` executes both `DEL EVENT_DATA` and `ZREM TEAM_EVENT_INDEX` inside a single `safeInvalidate` block (delegating to `RedisRetryManager` on failure).

---

## 4. Business Rules

### Authorization, Temporal Validation & Lifecycle Decision Flow

```mermaid
flowchart TD
    Req["Incoming Event Request"] --> Op{"Operation?"}
    Op -- "GET Read" --> GRead["AccessGuard.requireTeamMember(userId, teamId)"]
    GRead -- "Pass" --> DoRead["Paginate TEAM_EVENT_INDEX / MySQL (page 20) + MGET Hydrate"]

    Op -- "POST Create" --> Validate["@Valid CreateEventRequest: title not blank, startTime/endTime not null, endTime after startTime"]
    Validate -- "Fail" --> Err400["400 VALIDATION_ERROR"]
    Validate -- "Pass" --> GCreate["AccessGuard.requireTeamWriter(creatorId, teamId)"]
    GCreate -- "Pass" --> DoCreate["Persist DEFAULT Event + afterCommit Cache & Lua Index"]

    Op -- "DELETE Soft-Delete" --> GDel["AccessGuard.requireTeamWriter(userId, teamId)"]
    GDel -- "Pass" --> LoadEvt["eventRepository.findById(eventId)"]
    LoadEvt --> InTeam{"Event exists AND teamId matches?"}
    InTeam -- "No" --> Err404["404 NOT_FOUND: Event not found in this team"]
    InTeam -- "Yes" --> IsDel{"status == DELETED?"}
    IsDel -- "Yes" --> Err409["409 CONFLICT: Event is already deleted"]
    IsDel -- "No" --> Perm{"userId == createBy OR OWNER / ADMIN?"}
    Perm -- "No" --> Err403["403 FORBIDDEN: User must be Creator or Team Admin to delete this event"]
    Perm -- "Yes" --> DoDel["Persist DELETED + evictEventAndIndex"]
```

### Rule Catalog

| Rule ID | Category | Specification |
| :--- | :--- | :--- |
| `BR-EVT-01` | Title & Required Time Validation | `CreateEventRequest` enforces `@NotBlank(message = "Event title must not be blank")` on `title` and `@NotNull(message = "Event startTime and endTime are required")` on both `startTime` and `endTime`; `content` is optional (`TEXT`). |
| `BR-EVT-02` | Temporal Window Invariant | `CreateEventRequest.isEndTimeAfterStartTime()` (`@AssertTrue`, `@JsonIgnore`) enforces strictly `endTime.isAfter(startTime)` (`400 VALIDATION_ERROR`: `"Event endTime must be after startTime"`). Equal timestamps (`endTime.equals(startTime)`) and inverted ranges are rejected; null fields defer to `@NotNull`. |
| `BR-EVT-03` | Idempotency | `POST` and `DELETE` are protected by `@Idempotent` via `IdempotencyInterceptor` + `TicketRedisStore` (`IK_LOG`, 24h TTL). Although `EventController` declares `X-User-Id` as `required = false`, `IdempotencyInterceptor` runs first on `POST`/`DELETE` and rejects missing `X-Idempotency-Key` or `X-User-Id` with `400`. |
| `BR-EVT-04` | Read Authorization | `GET /events` requires `AccessGuard.requireTeamMember(userId, teamId)`: missing or `<= 0` `X-User-Id` returns `401 UNAUTHORIZED`; missing/deleted team returns `404`; non-`ACTIVE` membership returns `403`. All active roles including `READER` may read. |
| `BR-EVT-05` | Write Authorization | `POST` and `DELETE` require `AccessGuard.requireTeamWriter(userId, teamId)`, blocking `READER` members with `403 FORBIDDEN` (`"Readers do not have write permission"`). |
| `BR-EVT-06` | Cross-Team IDOR Prevention | `DeleteEventService` verifies `teamId.equals(event.getTeamId())` (`404 "Event not found in this team"`). `ReadEventService.getEvents` hydrates DB cache misses via team-scoped `EventRepository.findByTeamIdAndEventIdInOrderByEventIdDesc(teamId, missingIds)`. |
| `BR-EVT-07` | Immutable Event Design | Events have no `PUT` update endpoint and never transition to `EDITED` or `UPDATED`; legal lifecycle transitions are strictly `[*] -> DEFAULT -> DELETED`. |
| `BR-EVT-08` | Soft-Delete Immutability | Re-deleting an event whose `status == "DELETED"` fails with `409 CONFLICT` (`"Event is already deleted"`). |
| `BR-EVT-09` | Creator vs. Admin ABAC | Deleting an event requires either `userId.equals(event.getCreateBy())` OR `TeamRole.isTeamAdmin(membership.role())` (`OWNER`/`ADMIN`). Non-creator `LEADER`/`MEMBER` callers receive `403 FORBIDDEN` (`"User must be Creator or Team Admin to delete this event"`). |
| `BR-EVT-10` | Cold-Cache Guard & Window | `EventRedisStore.cacheEventAndIndex` sets `EVENT_DATA` (7d + jitter) and executes `RedisLuaScripts.ZSET_ADD_IF_EXISTS` on `TEAM_EVENT_INDEX` (3d + jitter, max `500`, trim `-501`). Page size is `20` (smaller than Channel/Post `40` and Comment `50`). |
| `BR-EVT-11` | Combined Delete Invalidation | `DeleteEventService` invokes `eventRedisStore.evictEventAndIndex(teamId, eventId)` on `afterCommit()`, performing both `DEL EVENT_DATA` and `ZREM TEAM_EVENT_INDEX` inside a single `safeInvalidate` wrapper backed by `RedisRetryManager`. |
| `BR-EVT-12` | Team Delete Cascade | When a team is soft-deleted, `DeleteTeamService` calls `eventRedisStore.evictTeamEventIndex(teamId)` on `afterCommit()`. |
| `BR-EVT-13` | Transactional Dispatch & Resilience | RabbitMQ `LocalEventDispatcher` publications and Redis updates execute strictly on `afterCommit()`. `RedisOperationGuard` opens for 15s after 5 consecutive failures; reads fall back transparently to MySQL, writes skip retry, and invalidations enqueue in `RedisRetryManager` (max 5,000 tasks, 3 retries every 5s). |

---

## 5. Edge Cases & Error Handling

| Scenario | Trigger / Condition | Rule Ref | HTTP Status | Error Code | Exact Message & System Behavior |
| :--- | :--- | :--- | :---: | :--- | :--- |
| Blank or null event title | `title` null, empty, or whitespace on `POST` | `BR-EVT-01` | `400` | `VALIDATION_ERROR` | `"Event title must not be blank"`. |
| Null `startTime` or `endTime` | Either timestamp omitted or null on `POST` | `BR-EVT-01` | `400` | `VALIDATION_ERROR` | `"Event startTime and endTime are required"`. |
| Invalid time range (`endTime <= startTime`) | `endTime` equals or precedes `startTime` on `POST` | `BR-EVT-02` | `400` | `VALIDATION_ERROR` | `"Event endTime must be after startTime"` (from `@AssertTrue` Bean Validation). |
| Malformed ISO-8601 timestamp | Unparseable `LocalDateTime` string in JSON body | `BR-EVT-01` | `400` | `VALIDATION_ERROR` | `HttpMessageNotReadableException` handled by `GlobalExceptionHandler.handleBadRequestBinding`. |
| Missing `X-Idempotency-Key` / `X-User-Id` on write | Absent/blank header on `POST` or `DELETE` | `BR-EVT-03` | `400` | *(plain text)* | `"Missing X-Idempotency-Key header"` or `"Missing X-UserId header"` from `IdempotencyInterceptor`. |
| Missing or `<= 0` `X-User-Id` on `GET` | Header absent or non-positive on `GET /events` | `BR-EVT-04` | `401` | `UNAUTHORIZED` | `"User authentication is required"` (bound `required = false`, checked in `AccessGuard`). |
| Invalid `teamId` (`<= 0`) | Path variable `teamId <= 0` | `BR-EVT-04` | `400` | `VALIDATION_ERROR` | `"Valid team ID is required"`. |
| Concurrent duplicate mutation | Same `IK_LOG` key while `"STARTED"` | `BR-EVT-03` | `409` | *(plain text)* | `"Request is already in progress"`. |
| Replayed completed mutation | Same `IK_LOG` key within 24h after commit | `BR-EVT-03` | `201` / `200` | *(none)* | Replays stored HTTP status without persisting a duplicate event or re-broadcasting `CREATE_EVENT`/`DELETE_EVENT`. |
| Missing or deleted team | Parent team absent or `team.status == "DELETED"` | `BR-EVT-04` | `404` | `NOT_FOUND` | `"Team not found"`. |
| Non-member / `PENDING` / `DELETED` membership | Caller not `ACTIVE` in `teamId` | `BR-EVT-04` | `403` | `FORBIDDEN` | `"You are not a member of this team"`, `"Your membership is pending approval"`, or `"You are not an active member of this team"`. |
| `READER` schedules or deletes event | `READER` calls `POST` or `DELETE` | `BR-EVT-05` | `403` | `FORBIDDEN` | `"Readers do not have write permission"`. |
| Cross-team IDOR or missing event on `DELETE` | `event == null` or `!teamId.equals(event.getTeamId())` | `BR-EVT-06` | `404` | `NOT_FOUND` | `"Event not found in this team"`. |
| Double delete event | `DELETE` targeting event with `status == "DELETED"` | `BR-EVT-08` | `409` | `CONFLICT` | `"Event is already deleted"`. |
| Non-creator `MEMBER`/`LEADER` deletes event | `userId != event.createBy` and not `OWNER`/`ADMIN` | `BR-EVT-09` | `403` | `FORBIDDEN` | `"User must be Creator or Team Admin to delete this event"`. |
| Empty team events or end of cursor | No active events or none `< cursorId` | `BR-EVT-10` | `200` | *(none)* | Returns `[]` cleanly without caching an empty ZSET. |
| Cold `TEAM_EVENT_INDEX` during `POST` | Event created before any read warmed the ZSET | `BR-EVT-10` | `201` | *(none)* | `EVENT_DATA` cached; Lua `ZSET_ADD_IF_EXISTS` returns `0` (no-op); next first-page read warms up to `500` active IDs from MySQL. |
| Redis outage / circuit open | `RedisOperationGuard` opens for 15s after 5 failures | `BR-EVT-13` | `200` / `201` | *(none)* | `GET` reads fall back transparently to MySQL; `safeWrite` skips caching; `evictEventAndIndex` (`safeInvalidate`) retries via `RedisRetryManager`. `@Idempotent` writes fail closed (`500`) if `TicketRedisStore` cannot reach Redis. |
| Database rollback on write failure | Exception thrown inside `@Transactional` before commit | `BR-EVT-13` | `500` / `409` | `INTERNAL_ERROR` / `CONFLICT` | `afterCommit()` hooks never execute (no phantom Redis cache or RabbitMQ event); `IdempotencyInterceptor` deletes `IK_LOG`. |
