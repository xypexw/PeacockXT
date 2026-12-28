# Module: Direct Message (`directmessage`)

> **Scope:** 1-on-1 direct messaging inside a `PrivateSession`, strict participant IDOR isolation, same-session reply validation and batch reply hydration, reverse-chronological cursor pagination (`limit = 50`, hot ZSet window `300`), Zero-Trust `DM_FILE` attachment ingestion, sender-only editing, and **visible Tombstone** deletion preserving timeline and reply continuity.

| Layer | Class | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/DirectMessageController.java` | Exposes `GET`, `@Idempotent` `POST`, `PUT`, and `DELETE` under `/api/v1/private-sessions/{sessionId}/messages` |
| Attachment Controllers | `controller/PrivateStorageController.java`, `controller/MinioWebhookController.java` | Zero-Trust `DM_FILE` upload policy (`sessions/{sessionId}/{uuid}_{fileName}`), webhook commit, and presigned download URLs |
| Write Services | `service/directmessage/CreateDirectMessageService.java`, `UpdateDirectMessageService.java`, `DeleteDirectMessageService.java` | Create (text & webhook files), sender-only edit (`EDITED`), and in-place Tombstone delete (`DELETED`) with `afterCommit()` hooks |
| Read Service | `service/directmessage/ReadDirectMessageService.java` | Cursor pagination (`limit = 50`, warm head `300`), Map-pool batch hydration, and deduplicated cross-session-safe reply hydration |
| Pure Provider | `service/provider/DirectMessageProvider.java` | Read-only cached `findById(messageId)` and `toCacheDirectMessage` mapper used for reply validation |
| Access Guard | `security/guard/AccessGuard.java` | Enforces `requireSessionParticipant(userId, sessionId)` (`404` missing/deleted session, `403` non-participant) |
| Redis Store | `infrastructure/cache/DirectMessageRedisStore.java` | Manages `SESSION_MSG_INDEX` ZSET (`MAX_INDEX_SIZE = 300`) and `DIRECT_MESSAGE_DATA` VALUE via `RedisLuaScripts`, `RedisBatch`, and `RedisOperationGuard` |
| Cache Model | `infrastructure/cache/models/CacheDirectMessage.java` | Java 21 `record` mirroring `direct_message` (`messageId`, `content`, `senderId`, `status`, `updatedAt`, `createAt`, `sendAt`, `replyToId`, `sessionId`) |
| Request / Response DTOs | `CreateDirectMessageRequest.java`, `UpdateDirectMessageRequest.java`, `DirectMessageResponse.java` | `@NotBlank` content validation and String-ID response DTO (protecting JS 53-bit integer precision) |
| Repository | `repository/implementation/DirectMessageRepository.java` | `findMessageIdsBySessionIdBeforeCursor` (intentionally includes `DELETED` tombstones) plus inherited `findById`, `findAllById`, `save` |
| Entity | `models/DirectMessage.java` | MySQL `direct_message` table with composite index `idx_session_message (session_id, message_id)` |
| Realtime & Events | `infrastructure/messagequeue/LocalEventDispatcher.java`, `dto/event/PrivateMessagePayload.java` | Publishes `CREATE_PRIVATE_MESSAGE`, `UPDATE_PRIVATE_MESSAGE`, and `DELETED_PRIVATE_MESSAGE` to `/topic/session.{sessionId}` |

---

## 1. Overview & Actors

The Direct Message module delivers persistent, ordered 1-on-1 messaging inside an active `PrivateSession`, supporting both text messages and Zero-Trust private file attachments (`DM_FILE`). Every operation enforces strict two-party participant isolation (`connectorId` or `receiverId`), enforces sender-only mutation rights for edits and deletions, and preserves deleted messages as **visible Tombstones** (`status = "DELETED"`, `content = "Message have been deleted"`) so paginated history and reply references never leave broken pointers.

**Allowed Actors:**
- **Session Participants (`userId == session.connectorId || userId == session.receiverId`):** May read paginated history, send new direct messages (with optional same-session reply target), upload/download `DM_FILE` attachments, and subscribe to `/topic/session.{sessionId}` over WebSocket.
- **Message Author (`userId == message.senderId` AND active session participant):** The **only** actor permitted to edit (`PUT`) or tombstone-delete (`DELETE`) an existing non-deleted message. The other participant cannot edit or delete messages sent by their partner.
- **Automated System Actors:**
  - **MinIO Event Notification Webhook (`MinioWebhookService`):** Invokes `CreateDirectMessageService.createDirectMessage` with structured JSON attachment content after validating a single-use `DM_FILE` upload ticket.
  - **`IdempotencyInterceptor`:** Deduplicates retried `POST`, `PUT`, and `DELETE` requests via `IK_LOG` (`24h` TTL).
  - **`LocalEventDispatcher` / RabbitMQ Backplane:** Dispatches realtime DM events strictly after MySQL commit (`afterCommit()`).

### REST & Attachment API Entry-Point Inventory

| Method / Protocol | Path | `@Idempotent` | Required Headers / Params | Allowed Actors | Request & Constraints | Success Response |
| :--- | :--- | :---: | :--- | :--- | :--- | :--- |
| `GET` (REST) | `/api/v1/private-sessions/{sessionId}/messages` | No | `X-User-Id` (`Long`), path `sessionId`, optional query `?cursorId={snowflakeId}` | Active Session Participant | Page size fixed at `50`; cursor is exclusive (`message_id < cursorId`) | `200 OK` -> `List<DirectMessageResponse>` (newest first, includes Tombstones) |
| `POST` (REST) | `/api/v1/private-sessions/{sessionId}/messages` | **Yes** | `X-Idempotency-Key`, `X-User-Id` (`Long`), path `sessionId` | Active Session Participant | JSON `CreateDirectMessageRequest(@NotBlank content, Long replyToId)` | `201 Created` (empty body) |
| `PUT` (REST) | `/api/v1/private-sessions/{sessionId}/messages/{messageId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` (`Long`), path `sessionId`, `messageId` | Active Session Participant AND Original Sender | JSON `UpdateDirectMessageRequest(@NotBlank content)`; message must not be `DELETED` | `200 OK` (empty body) |
| `DELETE` (REST) | `/api/v1/private-sessions/{sessionId}/messages/{messageId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` (`Long`), path `sessionId`, `messageId` | Active Session Participant AND Original Sender | Message must exist in `sessionId` and must not already be `DELETED` | `200 OK` (empty body) |
| `POST` (REST, Storage) | `/api/v1/private-storage/upload-policy` | No | `X-User-Id` (`Long`) | Active Session Participant | `type = "DM_FILE"`, `sessionId`, `fileName` (`<= 80` sanitized chars), non-blocked `contentType` (`<= 50 MB`), optional `replyToId`, `caption` | `200 OK` -> `UploadPolicyResponse` (10m S3 policy, 15m Redis ticket) |
| `GET` / `POST` (REST, Storage) | `/api/v1/private-storage/download-url` & `/batch-download-urls` | No | `X-User-Id` (`Long`) | Active Session Participant | `objectName` (`sessions/{sessionId}/...`) or batch list (`<= 100` unique keys) | `200 OK` -> 10m presigned GET URL(s) |

---

## 2. States, Roles & Glossary

### Direct Message Lifecycle Statuses & Roles

| Category | Value | Source Enum / Constant | Meaning & Allowed Operations |
| :--- | :--- | :--- | :--- |
| Message Status | `DEFAULT` | `EntityStatus.DEFAULT` | Newly created text or `DM_FILE` attachment message. Eligible for reading, replying, editing (`-> EDITED`), and tombstone deletion (`-> DELETED`). |
| Message Status | `EDITED` | `EntityStatus.EDITED` | Message modified by its original sender via `PUT`. Eligible for reading, replying, further edits (`EDITED -> EDITED`), and tombstone deletion (`-> DELETED`). |
| Message Status | `DELETED` | `EntityStatus.DELETED` | **Visible Tombstone** terminal state. Row remains in `direct_message` and `SESSION_MSG_INDEX` with `content = "Message have been deleted"`. Returned in timeline reads and hydrated as reply preview for existing child replies; **cannot** be edited, deleted again, or replied to (`409 CONFLICT`). |
| Actor Role | Session Participant | `session.connectorId` or `session.receiverId` | Authorized to read history, send messages, reply to non-deleted same-session messages, and upload/download `DM_FILE` attachments. |
| Actor Role | Message Sender | `message.senderId` | Exclusive authority to invoke `PUT` and `DELETE` on their own messages within the session. |

### Direct Message Tombstone Lifecycle State Machine

```mermaid
stateDiagram-v2
    [*] --> Active_DEFAULT: POST /messages OR MinIO DM_FILE Webhook Commit
    note right of Active_DEFAULT
        status = 'DEFAULT', content = text or JSON attachment
        afterCommit():
        1. SET DIRECT_MESSAGE_DATA [7d + jitter]
        2. Lua ZSET_ADD_IF_EXISTS on SESSION_MSG_INDEX [cap 300]
        3. Broadcast CREATE_PRIVATE_MESSAGE to /topic/session.:sessionId
    end note

    Active_DEFAULT --> Active_EDITED: PUT /:messageId by senderId
    Active_EDITED --> Active_EDITED: Subsequent PUT /:messageId by senderId
    note right of Active_EDITED
        status = 'EDITED', content = newContent, updatedAt = now
        afterCommit():
        1. DEL DIRECT_MESSAGE_DATA (ZSet untouched)
        2. Broadcast UPDATE_PRIVATE_MESSAGE
    end note

    Active_DEFAULT --> Tombstone_DELETED: DELETE /:messageId by senderId
    Active_EDITED --> Tombstone_DELETED: DELETE /:messageId by senderId
    note right of Tombstone_DELETED
        In-place mutation: status = 'DELETED', content = 'Message have been deleted'
        ID RETAINED in MySQL and SESSION_MSG_INDEX ZSET!
        afterCommit():
        1. DEL DIRECT_MESSAGE_DATA ONLY (rewarms tombstone on next GET)
        2. Broadcast DELETED_PRIVATE_MESSAGE
        Blocks edit, re-delete, and new replies (409 CONFLICT).
    end note
```

### Redis Keyspace, Cache Models, MySQL Schema & Realtime Glossary

| Artifact / Key | Exact Pattern / Name | Type / Structure | TTL / Capacity / Constraints | Owner / Class |
| :--- | :--- | :--- | :--- | :--- |
| `RedisKey.SESSION_MSG_INDEX` | `peacockxt:session:{sessionId}:msg_index` | Redis `ZSET` (`String` `%019d` zero-padded Snowflake ID, `score = 0.0`) | `3 days` + `0..1,799s` jitter; capped at `MAX_INDEX_SIZE = 300` (`trimStop = -301`) | `DirectMessageRedisStore` (`stringRedisTemplate`) |
| `RedisKey.DIRECT_MESSAGE_DATA` | `peacockxt:direct_message:{messageId}` | Redis `VALUE` (JSON `CacheDirectMessage`) | `7 days` + `0..1,799s` jitter | `DirectMessageRedisStore` (`dmRedisTemplate`) |
| `RedisKey.IK_LOG` | `peacockxt:ik:{userId}:{method}:{url}:{idempotencyKey}` | Redis `VALUE` (`"STARTED"` or HTTP status code) | `24 hours` | `TicketRedisStore` + `IdempotencyInterceptor` |
| `RedisLuaScripts.ZSET_ADD_IF_EXISTS` | Centralized Lua script | Atomic `EXISTS` -> `ZADD 0 %019d` -> `ZREMRANGEBYRANK 0 -301` -> `EXPIRE` | No-op (`0`) if index is cold; prevents cold-cache poisoning | `RedisLuaScripts`, called by `DirectMessageRedisStore.cacheDirectMessageAndIndex` |
| `CacheDirectMessage` | Java 21 `record` | `(Long messageId, String content, Long senderId, String status, LocalDateTime updatedAt, LocalDateTime createAt, LocalDateTime sendAt, Long replyToId, Long sessionId)` | 1:1 flat mirror of `direct_message` | `infrastructure/cache/models/CacheDirectMessage.java` |
| `DirectMessageResponse` | REST Response DTO | `(String messageId, String senderId, String content, LocalDateTime createAt, String status, String replyToId, String replyContent, String replierId)` | All 64-bit Snowflake IDs converted to `String` | `dto/response/DirectMessageResponse.java` |
| MySQL `direct_message` | Table `direct_message` | Columns: `message_id` (PK Snowflake), `content` (`TEXT`), `sender_id` (`NOT NULL`), `status`, `update_at`, `create_at`, `send_at`, `reply_to_id`, `session_id` (FK `NOT NULL`) | Composite index `idx_session_message (session_id, message_id)` for index-only cursor scans | `models/DirectMessage.java`, `DirectMessageRepository.java` |
| STOMP / MQ Destination | `/topic/session.{sessionId}` | `WebsocketDestination.PRIVATE_SESSION` | Routed via RabbitMQ `the.direct.exchange` | `LocalEventDispatcher` |
| Event `CREATE_PRIVATE_MESSAGE` | `RealtimeEvent.CREATE_PRIVATE_MESSAGE` | `PrivateMessagePayload` (`@JsonInclude(NON_NULL)`, `ToStringSerializer`): `messageId`, `senderId`, `content`, `status="DEFAULT"`, `createAt`, `sendAt`, `updatedAt`, `replyToId` *(note: `sessionId` unset/omitted)* | Published after DB commit | `CreateDirectMessageService` |
| Event `UPDATE_PRIVATE_MESSAGE` | `RealtimeEvent.UPDATE_PRIVATE_MESSAGE` | `PrivateMessagePayload`: `messageId`, `content`, `status="EDITED"`, `updatedAt` | Published after DB commit | `UpdateDirectMessageService` |
| Event `DELETED_PRIVATE_MESSAGE` | `RealtimeEvent.DELETED_PRIVATE_MESSAGE` | `PrivateMessagePayload`: `messageId`, `content="Message have been deleted"`, `updatedAt`, `status="DELETED"` | Note exact spelling `DELETED_PRIVATE_MESSAGE` | `DeleteDirectMessageService` |

---

## 3. Main Flows (Happy Paths)

### 3.1 Create Direct Message (Text REST & `DM_FILE` Webhook + Lua `ZSET_ADD_IF_EXISTS`)

```mermaid
sequenceDiagram
    participant C as Client (Participant)
    participant IDEM as IdempotencyInterceptor / Webhook
    participant SVC as CreateDirectMessageService
    participant AG as AccessGuard
    participant PROV as DirectMessageProvider
    participant DB as MySQL (direct_message)
    participant STORE as DirectMessageRedisStore (Redis)
    participant RMQ as LocalEventDispatcher / RabbitMQ

    alt Text DM via REST
        C->>IDEM: POST /api/v1/private-sessions/{sessionId}/messages (+ X-Idempotency-Key, X-User-Id, {content, replyToId})
        IDEM->>IDEM: SETNX IK_LOG = "STARTED" (24h) & @Valid (@NotBlank content)
        IDEM->>SVC: createDirectMessage(senderId, content, replyToId, sessionId) [@Transactional]
    else File Attachment DM via MinIO Webhook
        IDEM->>SVC: MinioWebhookService dispatches createDirectMessage(userId, contentJson, ticket.replyToId, ticket.sessionId)
    end

    SVC->>AG: requireSessionParticipant(senderId, sessionId)
    opt replyToId != null
        SVC->>PROV: findById(replyToId) [Cache-Aside DIRECT_MESSAGE_DATA -> MySQL]
        SVC->>SVC: Verify exists (404), same sessionId (404), status != DELETED (409)
    end
    SVC->>DB: save(DirectMessage: Snowflake ID, status="DEFAULT", createAt=sendAt=updatedAt=now)
    SVC->>RMQ: Queue CREATE_PRIVATE_MESSAGE to /topic/session.{sessionId} (afterCommit)
    SVC->>SVC: Register afterCommit() -> cacheDirectMessageAndIndex
    Note over DB,RMQ: MySQL transaction commits
    RMQ->>RMQ: Publish CREATE_PRIVATE_MESSAGE to the.direct.exchange
    SVC->>STORE: cacheDirectMessageAndIndex(sessionId, cacheDirectMessage)
    STORE->>STORE: SET DIRECT_MESSAGE_DATA (TTL 7d + jitter)
    STORE->>STORE: Lua ZSET_ADD_IF_EXISTS on SESSION_MSG_INDEX (cap 300, TTL 3d + jitter)
    SVC-->>C: 201 Created (REST) / 200 Received (Webhook)
```

1. Text DMs enter via `@Idempotent` `POST /api/v1/private-sessions/{sessionId}/messages` (`@Valid` rejects null/blank `content`); file attachments enter via `PrivateStorageService` (`DM_FILE` -> MinIO `sessions/{sessionId}/{uuid}_{safeFileName}`) and `MinioWebhookService` serializing `{type, contentPayload, fileKey, fileName, mimeType, fileSize}` into `content`.
2. Inside `@Transactional`, `CreateDirectMessageService` verifies active session participation via `AccessGuard.requireSessionParticipant(senderId, privateSessionId)`.
3. When `replyToId != null`, it resolves the parent message via `DirectMessageProvider.findById(replyToId)` and enforces existence (`404`), same-session ownership (`404`), and non-`DELETED` status (`409`).
4. A new `DirectMessage` with a Snowflake ID, `status = "DEFAULT"`, `createAt = sendAt = updatedAt = LocalDateTime.now()`, and a lazy `PrivateSession` reference proxy (`getReferenceById`) is persisted to MySQL.
5. On `afterCommit()`, `LocalEventDispatcher` publishes `CREATE_PRIVATE_MESSAGE` to `/topic/session.{sessionId}` and `DirectMessageRedisStore.cacheDirectMessageAndIndex` caches `DIRECT_MESSAGE_DATA` (`7d + jitter`) while executing `RedisLuaScripts.ZSET_ADD_IF_EXISTS` on `SESSION_MSG_INDEX` (appending `%019d` at `score = 0.0` and trimming beyond `300` only if the index is already warm).

### 3.2 Cursor-Paginated Read with Batch Entity & Reply Hydration

```mermaid
flowchart TD
    REQ["GET /api/v1/private-sessions/{sessionId}/messages?cursorId (Header: X-User-Id)"] --> GUARD["AccessGuard.requireSessionParticipant(userId, sessionId)"]
    GUARD --> ZQUERY["DirectMessageRedisStore.findDirectMessageIdsBefore(sessionId, cursorId, 50)"]
    ZQUERY -->|"cursorId == null -> ZREVRANGE 0 49; cursorId != null -> ZREVRANGEBYLEX (-inf, (%019d) LIMIT 0 50"| ZHIT{"Redis IDs non-empty?"}

    ZHIT -->|"Yes (Hit)"| HYDRATE["getDirectMessages(indexes)"]
    ZHIT -->|"No (Miss) & cursorId == null"| DBHEAD["MySQL findMessageIdsBySessionIdBeforeCursor(sessionId, Long.MAX_VALUE, Page 0..300)"]
    DBHEAD -->|"Empty"| EMPTY["200 OK: []"]
    DBHEAD -->|"Non-empty"| WARM["cacheSessionMessageIndex(sessionId, top 300) -> take subList(0, min(50, size))"]
    WARM --> HYDRATE

    ZHIT -->|"No (Miss) & cursorId != null"| DBHIST["MySQL findMessageIdsBySessionIdBeforeCursor(sessionId, cursorId, Page 0..50) [NO ZSET write]"]
    DBHIST -->|"Empty"| EMPTY
    DBHIST -->|"Non-empty"| HYDRATE

    HYDRATE --> MGET["MGET DIRECT_MESSAGE_DATA -> HashMap dmPool -> collect missingIds"]
    MGET --> MISS{"missingIds non-empty?"}
    MISS -->|"Yes"| DBENT["DirectMessageRepository.findAllById(missingIds) -> cacheDirectMessages (pipelined SETEX chunks of 250)"]
    MISS -->|"No"| ORDER["Preserve exact descending ID order"]
    DBENT --> ORDER

    ORDER --> REPLYDEDUP["Collect unique non-null replyToId into LinkedHashSet"]
    REPLYDEDUP --> HASREPLY{"Any replyToIds?"}
    HASREPLY -->|"Yes"| REPLYBATCH["getDirectMessages(replyIds) [1 MGET + <=1 SQL IN] -> replyMap"]
    HASREPLY -->|"No"| BUILD["directMessageResponseListBuilder(sessionId, dms, replyMap)"]
    REPLYBATCH --> BUILD

    BUILD --> FILTER["Defense-in-depth: attach replyToId/replyContent/replierId ONLY if sessionId.equals(reply.sessionId)"]
    FILTER --> RESP["200 OK: DirectMessageResponse list (includes DELETED tombstones, String IDs)"]
```

1. `ReadDirectMessageService.readDirectMessage` checks active participant access via `AccessGuard.requireSessionParticipant(userId, sessionId)`.
2. `getDirectMessageIndex` queries `SESSION_MSG_INDEX` for up to `DEFAULT_LIMIT = 50` IDs: `ZREVRANGE 0 49` for the latest page (`cursorId == null`) or exclusive reverse lexicographical scan `ZREVRANGEBYLEX (-∞, (%019d) LIMIT 0 50` when paginating older history.
3. On a Redis miss for the head page (`cursorId == null`), it loads the top `CACHE_LIMIT = 300` IDs from MySQL (`idx_session_message` index-only scan), warms `SESSION_MSG_INDEX` (`3d + jitter`), and returns the first `50`. On a historical cursor miss (`cursorId != null`), it reads `50` IDs directly from MySQL without touching the hot ZSet.
4. `getDirectMessages` hydrates payloads via batch `MGET` -> `HashMap` pool -> MySQL `findAllById(missingIds)` -> pipelined `SETEX` (`RedisBatch.multiSetWithTtl`), maintaining strict descending order.
5. `replyMessageMapBuilder` deduplicates all `replyToId`s via `LinkedHashSet<Long>` and hydrates every referenced parent in a single batch `getDirectMessages` call (avoiding N+1 lookups).
6. `directMessageResponseListBuilder` formats all IDs as `String`, preserves Tombstone rows (`status = "DELETED"`), and populates `replyToId`, `replyContent`, and `replierId` only when `sessionId.equals(replyMessage.sessionId())`.

### 3.3 Edit Direct Message (Sender-Only Mutation)

```mermaid
sequenceDiagram
    participant C as Client (Original Sender)
    participant IDEM as IdempotencyInterceptor
    participant SVC as UpdateDirectMessageService
    participant AG as AccessGuard
    participant DB as MySQL (direct_message)
    participant STORE as DirectMessageRedisStore (Redis)
    participant RMQ as LocalEventDispatcher / RabbitMQ

    C->>IDEM: PUT /api/v1/private-sessions/{sessionId}/messages/{messageId} (+ X-Idempotency-Key, X-User-Id, {content})
    IDEM->>IDEM: SETNX IK_LOG = "STARTED" (24h) & @Valid (@NotBlank content)
    IDEM->>SVC: updatedDirectMessage(messageId, sessionId, userId, content) [@Transactional]
    SVC->>AG: requireSessionParticipant(userId, sessionId)
    SVC->>DB: findById(messageId)
    SVC->>SVC: Verify exists & sessionId match (404), senderId == userId (403), status != DELETED (409)
    SVC->>DB: Mutate status="EDITED", content=newContent, updatedAt=now -> save(message)
    SVC->>RMQ: Queue UPDATE_PRIVATE_MESSAGE to /topic/session.{sessionId} (afterCommit)
    SVC->>SVC: Register afterCommit() -> evictDirectMessage(messageId)
    Note over DB,RMQ: MySQL transaction commits
    RMQ->>RMQ: Publish UPDATE_PRIVATE_MESSAGE (messageId, content, status="EDITED", updatedAt)
    SVC->>STORE: evictDirectMessage(messageId) -> DEL DIRECT_MESSAGE_DATA (via safeInvalidate)
    SVC-->>C: 200 OK
```

1. `IdempotencyInterceptor` acquires the `IK_LOG` lock and `@Valid` confirms `UpdateDirectMessageRequest.content` is non-blank.
2. `UpdateDirectMessageService` verifies participant rights, loads the managed `DirectMessage` from MySQL, and checks cross-session ownership (`404`), sender-only authorship (`403`), and non-`DELETED` state (`409`).
3. It sets `status = "EDITED"`, replaces `content`, updates `updatedAt = LocalDateTime.now()`, and persists the row.
4. On `afterCommit()`, `LocalEventDispatcher` broadcasts `UPDATE_PRIVATE_MESSAGE` to `/topic/session.{sessionId}`, and `DirectMessageRedisStore.evictDirectMessage(messageId)` deletes `DIRECT_MESSAGE_DATA` via `safeInvalidate` (leaving `SESSION_MSG_INDEX` intact).

### 3.4 Tombstone Delete Direct Message (In-Place Redaction)

```mermaid
sequenceDiagram
    participant C as Client (Original Sender)
    participant IDEM as IdempotencyInterceptor
    participant SVC as DeleteDirectMessageService
    participant AG as AccessGuard
    participant DB as MySQL (direct_message)
    participant STORE as DirectMessageRedisStore (Redis)
    participant RMQ as LocalEventDispatcher / RabbitMQ

    C->>IDEM: DELETE /api/v1/private-sessions/{sessionId}/messages/{messageId} (+ X-Idempotency-Key, X-User-Id)
    IDEM->>IDEM: SETNX IK_LOG = "STARTED" (24h)
    IDEM->>SVC: deletedDirectMessage(messageId, sessionId, userId) [@Transactional]
    SVC->>AG: requireSessionParticipant(userId, sessionId)
    SVC->>DB: findById(messageId)
    SVC->>SVC: Verify exists & sessionId match (404), senderId == userId (403), status != DELETED (409)
    SVC->>DB: Mutate in-place: status="DELETED", content="Message have been deleted", updatedAt=now -> save(message)
    SVC->>RMQ: Queue DELETED_PRIVATE_MESSAGE to /topic/session.{sessionId} (afterCommit)
    SVC->>SVC: Register afterCommit() -> evictDirectMessage(messageId) ONLY
    Note over DB,RMQ: MySQL transaction commits
    RMQ->>RMQ: Publish DELETED_PRIVATE_MESSAGE (messageId, content="Message have been deleted", status="DELETED", updatedAt)
    SVC->>STORE: evictDirectMessage(messageId) -> DEL DIRECT_MESSAGE_DATA (SESSION_MSG_INDEX retains messageId!)
    SVC-->>C: 200 OK
```

1. `DeleteDirectMessageService` validates active session participation, message existence inside `sessionId` (`404`), sender-only ownership (`403`), and that the message is not already `DELETED` (`409`).
2. Rather than physically deleting the row, it overwrites `status = "DELETED"`, `content = "Message have been deleted"`, and `updatedAt = LocalDateTime.now()` in MySQL.
3. On `afterCommit()`, `LocalEventDispatcher` publishes `DELETED_PRIVATE_MESSAGE` to `/topic/session.{sessionId}`.
4. `DirectMessageRedisStore.evictDirectMessage(messageId)` evicts **only** `DIRECT_MESSAGE_DATA` (`DEL`), intentionally keeping `messageId` inside `SESSION_MSG_INDEX` so timeline pagination and reply cards rewarm and display the Tombstone seamlessly.

---

## 4. Business Rules

| Rule ID | Category | Rule Specification (Verified Directly from Source) | Enforcing Class |
| :--- | :--- | :--- | :--- |
| `BR-DM-01` | Participant Isolation | Every read, create, update, delete, and `DM_FILE` storage operation MUST enforce `AccessGuard.requireSessionParticipant(userId, sessionId)`, requiring `userId > 0`, `sessionId > 0`, an existing non-`DELETED` `PrivateSession`, and `userId == connectorId \|\| userId == receiverId`. | `ReadDirectMessageService`, `CreateDirectMessageService`, `UpdateDirectMessageService`, `DeleteDirectMessageService`, `PrivateStorageService`, `AccessGuard` |
| `BR-DM-02` | Content Validation | `CreateDirectMessageRequest.content` and `UpdateDirectMessageRequest.content` MUST satisfy `@NotBlank(message = "Message content must not be blank")`. | `DirectMessageController`, `CreateDirectMessageRequest`, `UpdateDirectMessageRequest` |
| `BR-DM-03` | Reply Target Validation | When `replyToId != null` during text DM creation or `DM_FILE` upload policy creation, the target message MUST exist (`404`), MUST have `replyTarget.sessionId().equals(sessionId)` (`404`, preventing cross-session reply IDOR), and MUST NOT have `status == DELETED` (`409`). | `CreateDirectMessageService`, `PrivateStorageService`, `DirectMessageProvider` |
| `BR-DM-04` | Cross-Session Message Scoping | During `PUT` and `DELETE`, loading `messageId` via `DirectMessageRepository.findById` MUST verify both `message != null` AND `privateSessionId.equals(message.getSessionId())`, throwing `404 NOT_FOUND` (`"Message not found in this session"`) if mismatched. | `UpdateDirectMessageService`, `DeleteDirectMessageService` |
| `BR-DM-05` | Sender-Only Mutation | Only the original author (`currentUserId.equals(message.getSenderId())`) may edit or delete a direct message; the conversation partner receives `403 FORBIDDEN`. Ownership is checked **before** `DELETED` status. | `UpdateDirectMessageService`, `DeleteDirectMessageService` |
| `BR-DM-06` | Tombstone Terminal Invariant | A message with `status == "DELETED"` is immutable and terminal: editing throws `409 CONFLICT` (`"Cannot edit a deleted message"`), deleting again throws `409 CONFLICT` (`"Message is already deleted"`), and replying to it throws `409 CONFLICT` (`"Cannot reply to a deleted message"`). | `CreateDirectMessageService`, `UpdateDirectMessageService`, `DeleteDirectMessageService` |
| `BR-DM-07` | Visible Tombstone Mutation | Deleting a DM MUST mutate the row in-place to `status = "DELETED"` and exact plain-text string `content = "Message have been deleted"`, retain the row in MySQL and `messageId` in `SESSION_MSG_INDEX`, and evict only `DIRECT_MESSAGE_DATA`. Clients MUST inspect `status === "DELETED"` before JSON-parsing `content`. | `DeleteDirectMessageService`, `DirectMessageRepository`, `DirectMessageRedisStore` |
| `BR-DM-08` | Edit Status Transition | Editing a DM MUST transition `status` to `"EDITED"` (`EntityStatus.EDITED`), update `content` and `updatedAt`, and evict only `DIRECT_MESSAGE_DATA` after commit. | `UpdateDirectMessageService`, `DirectMessageRedisStore` |
| `BR-DM-09` | Anti-Poisoning Hot Index Write | On create commit (`afterCommit()`), `DirectMessageRedisStore.cacheDirectMessageAndIndex` writes `DIRECT_MESSAGE_DATA` (`7d + jitter`) and runs `RedisLuaScripts.ZSET_ADD_IF_EXISTS` on `SESSION_MSG_INDEX` (`score = 0.0`, `%019d`, cap `MAX_INDEX_SIZE = 300`, `trimStop = -301`, `3d + jitter`). If cold, the index stays cold until a head `GET` warms it from MySQL. | `CreateDirectMessageService`, `DirectMessageRedisStore`, `RedisLuaScripts` |
| `BR-DM-10` | Cursor Pagination & Historical Bypass | `ReadDirectMessageService` uses `DEFAULT_LIMIT = 50` and `CACHE_LIMIT = 300`. Head misses (`cursorId == null`) query top `300` IDs from MySQL, warm `SESSION_MSG_INDEX`, and return up to `50`. Deep history misses (`cursorId != null`) query `50` IDs (`dm.messageId < :cursorId ORDER BY dm.messageId DESC`) directly from MySQL and MUST NOT write back to `SESSION_MSG_INDEX`. | `ReadDirectMessageService`, `DirectMessageRedisStore`, `DirectMessageRepository` |
| `BR-DM-11` | Deduplicated Reply Hydration & Defense-in-Depth | `replyMessageMapBuilder` deduplicates `replyToId`s via `LinkedHashSet<Long>` and batch-hydrates them in one `getDirectMessages` call. `directMessageResponseListBuilder` attaches `replyToId`, `replyContent`, and `replierId` **only** when `sessionId.equals(replyMessage.sessionId())`. Replies pointing to a later-deleted parent transparently hydrate `replyContent = "Message have been deleted"`. | `ReadDirectMessageService` |
| `BR-DM-12` | JS-Safe String IDs | `DirectMessageResponse` serializes `messageId`, `senderId`, `replyToId`, and `replierId` as `String`, and `PrivateMessagePayload` uses `ToStringSerializer` on all `Long` fields to prevent JavaScript IEEE-754 53-bit truncation of 64-bit Snowflake IDs. | `DirectMessageResponse`, `PrivateMessagePayload` |
| `BR-DM-13` | `DM_FILE` Attachment Rules | Private DM attachments (`type = "DM_FILE"`) MUST pass `PrivateStorageService` filename sanitization (`<= 80` chars, `[A-Za-z0-9._-]`), MIME validation (blocking HTML/SVG/JS/XML/`+xml`), max size `50 MB`, object path `sessions/{sessionId}/{uuid}_{safeFileName}`, and webhook JSON serialization into `direct_message.content`. | `PrivateStorageService`, `PrivateStorageUploader`, `MinioWebhookService` |
| `BR-DM-14` | Realtime Event Contract | Create emits `CREATE_PRIVATE_MESSAGE`, update emits `UPDATE_PRIVATE_MESSAGE`, and delete emits `DELETED_PRIVATE_MESSAGE` (exact spelling) to `/topic/session.{sessionId}` strictly on `afterCommit()` via `LocalEventDispatcher`. | `CreateDirectMessageService`, `UpdateDirectMessageService`, `DeleteDirectMessageService`, `LocalEventDispatcher` |
| `BR-DM-15` | HTTP Idempotency & Redis Resilience | `POST`, `PUT`, and `DELETE` endpoints MUST carry `@Idempotent` (`IK_LOG` `24h` TTL). `DirectMessageRedisStore` executes reads (`safeRead`), writes (`safeWrite`), and invalidations (`safeInvalidate` -> `RedisRetryManager` on failure/open circuit) through `RedisOperationGuard`. | `DirectMessageController`, `IdempotencyInterceptor`, `DirectMessageRedisStore`, `RedisOperationGuard` |

### Decision Tree: Direct Message Authorization, Reply & Tombstone Guardrails

```mermaid
flowchart TD
    OP["DM Mutation Request (POST / PUT / DELETE)"] --> GUARD["AccessGuard.requireSessionParticipant(userId, sessionId)"]
    GUARD -->|"Invalid / missing / DELETED session"| E404A["400 / 401 / 404 Session Error"]
    GUARD -->|"Not connectorId or receiverId"| E403A["403 FORBIDDEN: You are not a participant of this private session"]
    GUARD -->|"Participant Verified"| KIND{"Operation Type?"}

    KIND -->|"POST (Create)"| HASREP{"replyToId != null?"}
    HASREP -->|"No"| SAVECRT["Insert DirectMessage (status='DEFAULT') -> CREATE_PRIVATE_MESSAGE -> 201"]
    HASREP -->|"Yes"| FINDREP["DirectMessageProvider.findById(replyToId)"]
    FINDREP -->|"Empty"| E404B["404 NOT_FOUND: Replied message not found"]
    FINDREP -->|"Wrong sessionId"| E404C["404 NOT_FOUND: Cannot reply to a message from another session"]
    FINDREP -->|"status == DELETED"| E409A["409 CONFLICT: Cannot reply to a deleted message"]
    FINDREP -->|"Valid same-session active target"| SAVECRT

    KIND -->|"PUT (Edit) / DELETE (Tombstone)"| FINDMSG["DirectMessageRepository.findById(messageId)"]
    FINDMSG -->|"Null or wrong sessionId"| E404D["404 NOT_FOUND: Message not found in this session"]
    FINDMSG -->|"senderId != userId"| E403B["403 FORBIDDEN: Only the sender can edit/delete this message"]
    FINDMSG -->|"status == DELETED"| E409B["409 CONFLICT: Cannot edit a deleted message / Message is already deleted"]
    FINDMSG -->|"Authorized & Active"| APPLY{"PUT or DELETE?"}
    APPLY -->|"PUT"| DOEDIT["status='EDITED', content=new -> UPDATE_PRIVATE_MESSAGE -> DEL DIRECT_MESSAGE_DATA -> 200"]
    APPLY -->|"DELETE"| DOTOMB["status='DELETED', content='Message have been deleted' -> DELETED_PRIVATE_MESSAGE -> DEL DIRECT_MESSAGE_DATA (keep ZSet) -> 200"]
```

---

## 5. Edge Cases & Error Handling

| Scenario | Trigger / Condition | Rule Ref | HTTP / WS Status | Error Code | Exact Message & System Behavior |
| :--- | :--- | :---: | :---: | :--- | :--- |
| Blank or null message `content` | `CreateDirectMessageRequest.content` or `UpdateDirectMessageRequest.content` is null/empty/whitespace | `BR-DM-02` | `400 Bad Request` | `VALIDATION_ERROR` | `"Message content must not be blank"` |
| Invalid `sessionId <= 0` | Path `sessionId <= 0` | `BR-DM-01` | `400 Bad Request` | `VALIDATION_ERROR` | `"Valid private session ID is required"` |
| Missing or non-positive `X-User-Id` | Missing header (MVC binding) or `userId <= 0` | `BR-DM-01` | `400` / `401` | `VALIDATION_ERROR` / `UNAUTHORIZED` | Missing header: `400`; `userId <= 0`: `401` `"User authentication is required"` |
| Session does not exist or is `DELETED` | `privateSessionProvider.findById(sessionId)` empty or `status == DELETED` | `BR-DM-01` | `404 Not Found` | `NOT_FOUND` | `"Private session not found"` |
| Non-participant accesses session (IDOR) | Caller is neither `session.connectorId` nor `session.receiverId` | `BR-DM-01` | `403 Forbidden` | `FORBIDDEN` | `"You are not a participant of this private session"` |
| Reply target message does not exist | `replyToId != null` and `directMessageProvider.findById(replyToId)` is empty | `BR-DM-03` | `404 Not Found` | `NOT_FOUND` | `"Replied message not found"` (or `"Cannot reply to a message from another session"` in `PrivateStorageService` `DM_FILE` pre-check) |
| Cross-session reply attempt (IDOR) | `replyTarget.sessionId()` does not equal `sessionId` | `BR-DM-03` | `404 Not Found` | `NOT_FOUND` | `"Cannot reply to a message from another session"` |
| Replying to a Tombstone-deleted DM | `replyTarget.status()` equals `"DELETED"` | `BR-DM-03`, `BR-DM-06` | `409 Conflict` | `CONFLICT` | `"Cannot reply to a deleted message"` |
| Parent DM deleted *after* a child replied to it | Child message's `replyToId` points to a now-`DELETED` Tombstone row | `BR-DM-07`, `BR-DM-11` | `200 OK` | — | Succeeds seamlessly: Tombstone row still exists in MySQL/cache, so `replyContent` hydrates as `"Message have been deleted"` |
| Edit or delete missing/cross-session message | `message == null \|\| !sessionId.equals(message.getSessionId())` | `BR-DM-04` | `404 Not Found` | `NOT_FOUND` | `"Message not found in this session"` |
| Partner attempts to edit sender's DM | Active participant calls `PUT`, but `currentUserId != message.senderId` | `BR-DM-05` | `403 Forbidden` | `FORBIDDEN` | `"Only the sender can edit this message"` |
| Partner attempts to delete sender's DM | Active participant calls `DELETE`, but `currentUserId != message.senderId` | `BR-DM-05` | `403 Forbidden` | `FORBIDDEN` | `"Only the sender can delete this message"` |
| Edit an already-deleted DM | Sender calls `PUT` on a message with `status == DELETED` | `BR-DM-06` | `409 Conflict` | `CONFLICT` | `"Cannot edit a deleted message"` |
| Delete an already-deleted DM | Sender calls `DELETE` on a message with `status == DELETED` | `BR-DM-06` | `409 Conflict` | `CONFLICT` | `"Message is already deleted"` |
| Non-sender attempts to edit/delete an already-deleted DM | Both non-sender AND `DELETED` apply | `BR-DM-05` | `403 Forbidden` | `FORBIDDEN` | Ownership check executes before status check -> returns `403` `"Only the sender can edit/delete this message"` |
| Missing `X-Idempotency-Key` on `POST`/`PUT`/`DELETE` | Header absent or blank on `@Idempotent` endpoint | `BR-DM-15` | `400 Bad Request` | Plain text | `"Missing X-Idempotency-Key header"` |
| Concurrent duplicate mutation with same key | `IK_LOG` holds `"STARTED"` | `BR-DM-15` | `409 Conflict` | Plain text | `"Request is already in progress"` |
| Replayed mutation after success | `IK_LOG` holds `"201"` or `"200"` | `BR-DM-15` | `201` / `200` | — | Short-circuited by `IdempotencyInterceptor` without re-writing MySQL or rebroadcasting events |
| Deep pagination beyond cached 300-message window | `cursorId` older than oldest member in `SESSION_MSG_INDEX` | `BR-DM-10` | `200 OK` | — | `ZREVRANGEBYLEX` returns empty -> falls through to MySQL `findMessageIdsBySessionIdBeforeCursor(sessionId, cursorId, 50)` without mutating `SESSION_MSG_INDEX` |
| Blocked MIME type or oversized `DM_FILE` upload | XSS-prone MIME (`text/html`, `image/svg+xml`, `*+xml`, JS) or file `> 50 MB` | `BR-DM-13` | `400 Bad Request` / `403` (MinIO) | `VALIDATION_ERROR` | Policy rejects blocked MIME with `400` `"Content-Type is invalid or blocked for security reasons: {contentType}"`; MinIO rejects `> 50 MB` at upload time |
| Redis unavailable / Circuit Breaker open | `5` consecutive failures trip `RedisOperationGuard` for `15,000 ms` | `BR-DM-15` | `200 OK` (`GET`) / `500` (`@Idempotent` writes) | `INTERNAL_ERROR` (on `IK_LOG` fail-closed) | `GET` degrades cleanly to MySQL (`safeRead`); `evictDirectMessage` queues into `RedisRetryManager` (`5,000` cap, `3` retries, `5s` cadence); `@Idempotent` REST writes fail closed at `IdempotencyInterceptor` (`TicketRedisStore`) while Redis is down |
