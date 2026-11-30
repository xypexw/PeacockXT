# Module: Event (`event`)

> **Scope:** Team events listing (`limit = 20`), creation, soft-deletion, Redis write-behind registration counter (`EVENT_REGISTRATION_COUNT`), and scheduled flush back to MySQL (`ScheduleService`).
> *(Note: `EventRegistrationService` is currently planned for future redesign/rewrite; this document reflects the exact current implementation.)*

---

## 1. Component Map

| Layer | Class / File | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/EventController.java` | `/api/v1/teams/{teamId}/events` endpoints (`GET`, `POST`, `DELETE`) |
| Services | `service/event/CreateEventService.java`, `ReadEventService.java`, `DeleteEventService.java`, `EventRegistrationService.java` | CRUD + write-behind attendee counter registration |
| Scheduler | `service/ScheduleService.java` | `@Scheduled(fixedDelay = 60_000)` atomic `GETDEL` flush from Redis to MySQL |
| Cache DAO | `infrastructure/cache/EventRedisDao.java` | `TEAM_EVENT_INDEX`, `EVENT_DATA`, `EVENT_REGISTRATION_COUNT` (`INCR`, `SCAN`, `GETDEL`, `MGET`) |
| Cache Model | `infrastructure/cache/models/CacheEvent.java` | 1:1 flat mirror of `event` table |
| Repository | `repository/implementation/EventRepository.java` | `getIndexByTeamIdAndCursorId`, `fetchEventBatchByEventId`, `increasingAttended` |
| Entity | `models/Event.java` | MySQL `event` table: `KEY idx_event_team_id_status (team_id, event_id, status)` |

---

## 2. REST API Contract

Base path: `/api/v1/teams/{teamId}/events`

| Method | Path | `@Idempotent` | Required Headers | Request / Query | Response |
| :--- | :--- | :---: | :--- | :--- | :--- |
| `GET` | `/api/v1/teams/{teamId}/events` | No | — | `?cursorId={snowflakeId}` (optional) | `200 OK` -> `List<EventResponse>` (page size `20`) |
| `POST` | `/api/v1/teams/{teamId}/events` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | `CreateEventRequest(title, content, startTime, endTime)` | `201 Created` |
| `DELETE` | `/api/v1/teams/{teamId}/events/{eventId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | — | `200 OK` |

*(Note: `EventRegistrationService.registerForEvent(eventId, teamId)` exists in the service layer and is not currently mapped to an HTTP route in `EventController`.)*

---

## 3. Redis Keys & Cache Strategy (`EventRedisDao`)

| `RedisKey` | Pattern | Type | Base TTL | Cap (`MAX_INDEX_SIZE`) |
| :--- | :--- | :--- | :--- | :---: |
| `TEAM_EVENT_INDEX` | `peacockxt:team:{teamId}:event_index` | `ZSET` (`String` `%019d`, `score=0.0`) | `3 days` (+ jitter) | `500` |
| `EVENT_DATA` | `peacockxt:event:{eventId}` | `VALUE` (`CacheEvent`) | `7 days` (+ jitter) | — |
| `EVENT_REGISTRATION_COUNT` | `peacockxt:event:{eventId}:reg_count` | `VALUE` (`String` delta count) | `7 days` (+ jitter) | — |

---

## 4. Internal Execution Flows

### 4.1 Read Events With Live Counter Merge (`ReadEventService.readEvent`)
- Constants: `PAGE_SIZE = 20`, `DEFAULT_LIMIT = 500`.
1. Verifies `teamProvider.hasTeam(teamId)`.
2. **Index lookup (`getEventIds`):**
   - `eventRedisDao.getEventIdsBeforeCursor(teamId, cursorId, 20)`.
   - Miss & `cursorId == null`: queries MySQL top `500` non-deleted event IDs (using `idx_event_team_id_status`), warms `TEAM_EVENT_INDEX`, returns top `20`.
   - Miss & `cursorId != null`: queries MySQL `20` non-deleted IDs `< cursorId` without mutating ZSET.
3. **Batch hydration (`getEvents`):** `getEventsBatch` -> Map pool -> MySQL `fetchEventBatchByEventId(teamId, missingIds)` -> `saveEventBatch`, filtering out `DELETED`.
4. **Live Counter Merge:** Batch-reads pending deltas via `eventRedisDao.getRegistrationCountsBatch(indexes)` (`MGET` on `EVENT_REGISTRATION_COUNT`) and sets `response.numberAttend = baseAttend + delta`.

### 4.2 Create & Delete Event
- **Create (`CreateEventService`):** Validates `teamProvider.hasTeam(teamId)` -> saves `Event(status="DEFAULT", numberAttend=0)` -> dispatches `CREATE_EVENT` to `/topic/team.{teamId}` -> `afterCommit()` calls `eventRedisDao.saveEvent(teamId, cacheEvent)` (`EVENT_DATA` + Lua `ADD_IF_EXISTS_SCRIPT`).
- **Delete (`DeleteEventService`):** Validates team & `teamId.equals(event.getTeamId())` -> sets `status="DELETED"` -> dispatches `DELETE_EVENT` to `/topic/team.{teamId}` -> `afterCommit()` calls `eventRedisDao.deleteEvent(teamId, eventId)` which removes `EVENT_DATA`, `ZREM`s from `TEAM_EVENT_INDEX`, and `DEL`s `EVENT_REGISTRATION_COUNT`.

### 4.3 Write-Behind Registration & Scheduled Flush (`EventRegistrationService` + `ScheduleService`)

```mermaid
sequenceDiagram
    participant Reg as EventRegistrationService
    participant Redis as EventRedisDao (Redis)
    participant Sched as ScheduleService (every 60s)
    participant DB as EventRepository (MySQL)

    Reg->>Redis: INCR peacockxt:event:{id}:reg_count (+ EXPIRE 7d)
    Note over Reg,DB: If Redis throws -> fallback DB increasingAttended(id, 1)
    loop @Scheduled(fixedDelay = 60_000)
        Sched->>Redis: SCAN peacockxt:event:*:reg_count (count=200)
        Sched->>Redis: GETDEL key (atomic consume delta)
        Sched->>DB: UPDATE Event SET numberAttend = COALESCE(numberAttend, 0) + :batch
        alt DB update succeeds
            Sched->>Redis: DEL peacockxt:event:{id} (evict stale EVENT_DATA)
        else DB update fails
            Sched->>Redis: INCRBY key delta (+ EXPIRE 7d) (compensation restore)
        end
    end
```

- Using `GETDEL` (`consumeRegistrationCount`) guarantees concurrent registrations arriving during a flush start a fresh counter rather than being lost.
- Each event commits independently via `EventRepository.increasingAttended`'s `@Transactional`, so one failing event does not roll back others.

---

## 5. Realtime Event Contract (RabbitMQ / WebSocket)

| Service | Event Type | Destination | Payload (`EventPayload`) |
| :--- | :--- | :--- | :--- |
| `CreateEventService` | `CREATE_EVENT` | `/topic/team.{teamId}` | `eventId`, `title`, `content`, `createAt`, `numberAttend=0`, `startTime`, `endTime`, `status="DEFAULT"` |
| `DeleteEventService` | `DELETE_EVENT` | `/topic/team.{teamId}` | `eventId`, `status="DELETED"` |
| `EventRegistrationService` | `REGISTRATION_EVENT` | `/topic/team.{teamId}` | `eventId`, `numberAttend` |

---

## 6. Known Caveats & Invariants

- `EventRedisDao.incrementRegistrationCount` intentionally bypasses `RedisOperationGuard` so exceptions propagate to `EventRegistrationService`'s `try/catch` DB fallback.
- `EventRegistrationService` does not currently check `"DELETED".equals(event.getStatus())` or add pending Redis delta into the broadcast `EventPayload.numberAttend` (tracked as known debt ahead of planned rewrite).
