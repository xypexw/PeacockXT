# Module: Message (`message`)

> **Scope:** Channel chat messaging (text and webhook-committed file attachments), reply-thread validation and batch reply hydration, sender-only edit and delete controls, **Tombstone chat semantics** (preserving deleted messages in timeline indexes with placeholder text), lexicographical Redis ZSET indexing, and transactional realtime fan-out to `/topic/channel.{channelId}`.

| Layer | Class | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/MessageController.java` | Exposes `/api/v1/channels/{channelId}/messages` REST endpoints and nested Java 21 request records (`CreateMessageRequest`, `EditMessageRequest`) |
| Services | `service/message/CreateMessageService.java`, `ReadMessageService.java`, `EditMessageService.java`, `DeleteMessageService.java` | Implements `@Transactional` create/edit/tombstone-delete use cases, reply-target validation, cursor pagination, and single-batch reply hydration |
| Automated Actor | `service/storage/MinioWebhookService.java`, `service/storage/PrivateStorageService.java` | Issues upload tickets (`MESSAGE_FILE`) and invokes `CreateMessageService.createMessage` upon MinIO `s3:ObjectCreated:*` webhook delivery |
| Access Guard | `security/guard/AccessGuard.java` | Enforces `Channel -> Team -> ACTIVE Membership` hierarchy via `requireChannelAccess` (`requireWrite = true` or `false`) |
| Pure Provider | `service/provider/MessageProvider.java` | Read-only cached `findById(messageId)` and static `toCacheMessage(Message)` mapper used for reply-target verification |
| Cache Store | `infrastructure/cache/MessageRedisStore.java` | Manages `CHANNEL_MSG_INDEX` ZSET (cap `300`), `MESSAGE_DATA` values, Lua `ZSET_ADD_IF_EXISTS`, pipelined `RedisBatch`, and index/item eviction |
| Cache Infrastructure | `infrastructure/cache/RedisLuaScripts.java`, `RedisCacheUtils.java`, `RedisBatch.java`, `RedisOperationGuard.java`, `TicketRedisStore.java`, `service/RedisRetryManager.java` | Atomic Lua ZSET guard, `%019d` lex IDs, `[0..1799s]` TTL jitter, circuit breaker, async invalidation retries, and `IK_LOG` idempotency |
| Cache Model | `infrastructure/cache/models/CacheMessage.java` | Immutable Java 21 `record` mirroring `message` rows for Redis serialization |
| Repository | `repository/implementation/MessageRepository.java` | Provides `findById`, `findMessageIdsByChannelIdBeforeCursor`, and channel-scoped `findByChannelIdAndMessageIdInOrderByMessageIdDesc` |
| Entity & Constants | `models/Message.java`, `models/constant/EntityStatus.java` | MySQL `message` table (`idx_channel_message` on `(channel_id, message_id)`) and canonical `DEFAULT`/`EDITED`/`DELETED` statuses |
| DTOs & Events | `MessageResponse.java`, `MessagePayload.java`, `RealtimeEvent.java`, `WebsocketDestination.java`, `LocalEventDispatcher.java` | Timeline response DTO (with flattened reply metadata) and RabbitMQ/STOMP event dispatching |

---

## 1. Overview & Actors

The `message` module powers real-time group chat inside team channels, solving low-latency reverse-chronological pagination, contextual reply quoting, sender-owned editing/deletion, and zero-trust file attachment ingestion. Authorization traverses the full `Channel -> Team -> Membership` hierarchy via `AccessGuard.requireChannelAccess`, rejecting interactions against soft-deleted channels or teams.

- **Active Team Readers (`READER`):** Permitted to read channel message history (`GET`) and receive real-time channel events; blocked from sending or editing messages (`403 FORBIDDEN`). Notably, because `DeleteMessageService` calls `requireChannelAccess(..., requireWrite = false)`, a user later downgraded to `READER` can still tombstone-delete their own previously sent messages.
- **Active Team Writers (`MEMBER`, `LEADER`, `ADMIN`, `OWNER`):** Permitted to read and send messages (including replies) in any active channel of their team.
- **Message Sender (`message.senderId == userId`):** The **exclusive** actor permitted to edit (`PUT`, requires write permission) or tombstone-delete (`DELETE`) a message. Team Administrators (`OWNER`/`ADMIN`) **cannot** edit or delete another member's channel messages.
- **Automated System Actor (`MinioWebhookService`):** After a user uploads an attachment directly to MinIO using a pre-signed `MESSAGE_FILE` policy from `PrivateStorageService`, MinIO triggers `MinioWebhookService`, which atomically consumes the `UPLOAD_TICKET`, builds a structured JSON attachment payload (`type`, `contentPayload`, `fileKey`, `fileName`, `mimeType`, `fileSize`), and invokes `CreateMessageService.createMessage(userId, contentJson, ticket.replyToId(), ticket.channelId())`.

### REST API Inventory

Base Path: `/api/v1/channels/{channelId}/messages`

| Method | Path | `@Idempotent` | Required Headers | Allowed Actors | Request DTO & Constraints | Success Response |
| :--- | :--- | :---: | :--- | :--- | :--- | :--- |
| `GET` | `/api/v1/channels/{channelId}/messages` | No | `X-User-Id` *(bound `required = false`; `AccessGuard` enforces `401` if missing)*, optional `X-Membership-Id` ignored | Any `ACTIVE` member of the parent team (`OWNER`, `ADMIN`, `LEADER`, `MEMBER`, `READER`) | Query `?cursorId={snowflakeId}` *(optional `Long`; descending pagination, page size `30`)* | `200 OK` -> `List<MessageResponse>` (`messageId`, `senderId`, `content`, `createAt`, `status`, `replyToId`, `replyContent`, `replierId`) |
| `POST` | `/api/v1/channels/{channelId}/messages` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | `ACTIVE` team writer (`OWNER`, `ADMIN`, `LEADER`, `MEMBER`) + internal `MinioWebhookService` (`MESSAGE_FILE`) | `MessageController.CreateMessageRequest`: `content` (`@NotBlank`: `"Message content must not be null or blank"`), `replyId` (optional `Long`) | `201 Created` *(empty body)* |
| `PUT` | `/api/v1/channels/{channelId}/messages/{messageId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | `ACTIVE` team writer (`requireWrite = true`) who is **strictly the Message Sender** | `MessageController.EditMessageRequest`: `content` (`@NotBlank`: `"Message content must not be null or blank"`) | `200 OK` *(empty body)* |
| `DELETE` | `/api/v1/channels/{channelId}/messages/{messageId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | `ACTIVE` team member (`requireWrite = false`) who is **strictly the Message Sender** | None | `200 OK` *(empty body)* |

---

## 2. States, Roles & Glossary

### Message Lifecycle Semantics (Tombstone Chat Model)

Unlike soft-deleted catalog entities (`Channel`, `Post`, `Comment`, `Event`) which disappear from indexes and responses upon deletion, `Message` implements **Tombstone Chat Semantics**:
1. Deleting a message replaces `content` with `"Message has been deleted"` and sets `status = "DELETED"`.
2. `DeleteMessageService` **does NOT remove** the ID from `CHANNEL_MSG_INDEX` (`ZREM` is intentionally omitted); it only evicts `MESSAGE_DATA` (`DEL`) so subsequent reads re-hydrate the tombstone record from MySQL.
3. `MessageRepository.findMessageIdsByChannelIdBeforeCursor` has **no** `status <> 'DELETED'` predicate, and `ReadMessageService.responsesBuilder` **retains** `DELETED` rows so clients display the tombstone placeholder in chronological position and preserve reply thread integrity.

| Status (`EntityStatus`) | Description | Kept in `CHANNEL_MSG_INDEX`? | Returned by `GET /messages`? | Mutable? | Replyable? |
| :--- | :--- | :---: | :---: | :---: | :---: |
| `DEFAULT` | Initial status upon message creation (`CreateMessageService`) | Yes | Yes | Yes (`PUT` / `DELETE`) | Yes |
| `EDITED` | Updated content via `EditMessageService` | Yes | Yes | Yes (`PUT` / `DELETE`) | Yes |
| `DELETED` | Tombstone state (`content = "Message has been deleted"`) via `DeleteMessageService` | **Yes** (preserved) | **Yes** (rendered as tombstone) | **No** (`409 CONFLICT`) | Yes *(same-channel check only)* |

### Actor Capability Matrix

| Actor / Relationship | Read Messages (`GET`) | Send Message (`POST`) | Edit Own Message (`PUT`) | Edit Others' Message (`PUT`) | Delete Own Message (`DELETE`) | Delete Others' Message (`DELETE`) |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: |
| `OWNER` / `ADMIN` | Allow | Allow | Allow | Deny (`403`) | Allow | Deny (`403`) |
| `LEADER` / `MEMBER` | Allow | Allow | Allow | Deny (`403`) | Allow | Deny (`403`) |
| `READER` | Allow | Deny (`403`) | Deny (`403`) | Deny (`403`) | **Allow** *(if own historical message)* | Deny (`403`) |
| Non-member / `PENDING` / `DELETED` | Deny (`403`) | Deny (`403`) | Deny (`403`) | Deny (`403`) | Deny (`403`) | Deny (`403`) |

### Message Lifecycle State Machine

```mermaid
stateDiagram-v2
    [*] --> DEFAULT : POST /messages or MinIO MESSAGE_FILE webhook
    DEFAULT --> EDITED : PUT /messages/:messageId (Sender + Writer role)
    EDITED --> EDITED : PUT /messages/:messageId (Subsequent edit)
    DEFAULT --> DELETED : DELETE /messages/:messageId (Sender only, Tombstone text)
    EDITED --> DELETED : DELETE /messages/:messageId (Sender only, Tombstone text)
    DELETED --> [*] : Terminal Tombstone (Remains in CHANNEL_MSG_INDEX, evicts MESSAGE_DATA)
```

### Redis Keyspace & Domain Glossary

| Artifact / Concept | Exact Identifier / Pattern | Details & Configuration |
| :--- | :--- | :--- |
| `RedisKey.CHANNEL_MSG_INDEX` | `peacockxt:channel:%s:msg_index` | `ZSET` storing 19-digit zero-padded Snowflake IDs (`%019d`, `score = 0.0`). Base TTL `3 days` + `[0..1799s]` jitter. Capped at `MAX_INDEX_SIZE = 300` (`LIMIT_INDEX_CACHE_MISS = 300`, `LIMIT_PAGE_SIZE = 30`). Evicted in full by `DeleteChannelService`. |
| `RedisKey.MESSAGE_DATA` | `peacockxt:message:%s` | `VALUE` storing JSON-serialized `CacheMessage`. Base TTL `7 days` + `[0..1799s]` jitter. Batch-written via `RedisBatch.multiSetWithTtl` (chunks of `250`). |
| `RedisKey.IK_LOG` | `peacockxt:ik:%s:%s:%s:%s` | `VALUE` managed by `TicketRedisStore` (`24 hours` TTL, fail-closed) guarding `POST`, `PUT`, and `DELETE`. |
| `MessageRedisStore` | `infrastructure/cache/MessageRedisStore.java` | Methods: `cacheMessageAndIndex` (SET + Lua `ZSET_ADD_IF_EXISTS`, trim `-301`), `findMessage`, `findMessages` (`MGET`), `existsMessage`, `findMessageIdsBefore`, `evictMessage`, `evictChannelMessageIndex`, `cacheMessages`, `cacheChannelMessageIndex`. |
| `CacheMessage` | `infrastructure/cache/models/CacheMessage.java` | Java 21 `record(Long messageId, String content, Long senderId, LocalDateTime createAt, LocalDateTime updateAt, String status, Long replyToId, Long channelId)`. |
| `RedisLuaScripts.ZSET_ADD_IF_EXISTS` | Atomic Lua script | Appends `%019d` ID only if `CHANNEL_MSG_INDEX` already exists (`EXISTS == 1`), trims to `300` (`ZREMRANGEBYRANK 0 -301`), and refreshes TTL. Prevents partial-index poisoning on cold channels. |
| MySQL Table & Index | `message` / `idx_channel_message` | Composite index `(channel_id, message_id)` covers both cursor ID scans and channel-scoped `IN` hydrations (no `status` column required due to tombstone retention). |
| Realtime Routing | `WebsocketDestination.CHANNEL` (`/topic/channel.{channelId}`) | Dispatched via `LocalEventDispatcher` to RabbitMQ `the.direct.exchange` on `afterCommit()`. Events: `CREATE_MESSAGE`, `UPDATE_MESSAGE`, `DELETE_MESSAGE` carrying `MessagePayload` (`messageId`, `senderId`, `replyToId`, `channelId` serialized via `ToStringSerializer`, `@JsonInclude(NON_NULL)`). |

---

## 3. Main Flows (Happy Paths)

### 3.1 Send Channel Message & Attachment Webhook (`POST /api/v1/channels/{channelId}/messages`)

```mermaid
sequenceDiagram
    participant Client
    participant Webhook as MinioWebhookService
    participant Ctrl as MessageController
    participant Svc as CreateMessageService
    participant Guard as AccessGuard
    participant Prov as MessageProvider
    participant DB as MessageRepository
    participant Disp as LocalEventDispatcher
    participant Redis as MessageRedisStore

    alt Direct REST Text Message
        Client->>Ctrl: POST /api/v1/channels/{channelId}/messages (@Idempotent, @Valid)
        Ctrl->>Svc: createMessage(senderId, content, replyId, channelId)
    else MinIO File Attachment (TYPE_MESSAGE_FILE)
        Webhook->>Webhook: Consume UPLOAD_TICKET + markUploadCommitted + build JSON content
        Webhook->>Svc: createMessage(userId, contentJson, replyToId, channelId)
    end

    Svc->>Guard: requireChannelAccess(senderId, channelId, null, true)
    Guard-->>Svc: Verified ACTIVE Channel + non-READER Membership
    opt replyId != null
        Svc->>Prov: findById(replyId)
        Prov-->>Svc: CacheMessage (verify exists AND channelId matches)
    end
    Svc->>DB: save(Message{snowflakeId, content, replyToId, status="DEFAULT"})
    Svc->>Disp: dispatchToRabbitMQ(CREATE_MESSAGE -> /topic/channel.{channelId})
    Note over DB,Redis: MySQL Transaction Commits
    Disp-->>Disp: afterCommit -> publish CREATE_MESSAGE to RabbitMQ
    Svc-->>Redis: afterCommit -> cacheMessageAndIndex (SET MESSAGE_DATA + Lua ZSET_ADD_IF_EXISTS trim -301)
    opt Direct REST Request
        Ctrl-->>Client: 201 Created
    end
```

1. Entry occurs either through `MessageController.createMessage` (guarded by `@Idempotent` and `@Valid CreateMessageRequest`) or internally via `MinioWebhookService` for `TYPE_MESSAGE_FILE` uploads (where `content` is a serialized JSON descriptor containing `type`, `contentPayload`, `fileKey`, `fileName`, `mimeType`, and `fileSize`).
2. `CreateMessageService.createMessage` invokes `accessGuard.requireChannelAccess(senderId, channelId, null, true)`, verifying that the channel and parent team are not `DELETED` and that the caller is an `ACTIVE` non-`READER` team member.
3. When `replyId != null`, `messageProvider.findById(replyId)` checks that the reply target exists and belongs to the exact same `channelId` (`404 NOT_FOUND` otherwise).
4. The service mints a Snowflake `messageId`, sets `status = "DEFAULT"`, `createAt = updateAt = now`, attaches a lazy `Channel` reference, saves to MySQL, and registers `CREATE_MESSAGE` with `LocalEventDispatcher` for `/topic/channel.{channelId}`.
5. On `afterCommit()`, the RabbitMQ event is published and `messageRedisStore.cacheMessageAndIndex` writes `MESSAGE_DATA` (7d + jitter) and executes `RedisLuaScripts.ZSET_ADD_IF_EXISTS` on `CHANNEL_MSG_INDEX` (3d + jitter, max `300`).

### 3.2 Cursor-Paginated Read with Single-Batch Reply Hydration (`GET /api/v1/channels/{channelId}/messages`)

```mermaid
flowchart TD
    Start["GET /api/v1/channels/{channelId}/messages?cursorId=..."] --> Auth["AccessGuard.requireChannelAccess(userId, channelId, null, false)"]
    Auth --> ZSet["MessageRedisStore.findMessageIdsBefore(channelId, cursorId, 30)"]
    ZSet --> Hit{"Cached IDs non-empty?"}
    Hit -- "Yes" --> Hydrate["getMessages(channelId, messageIds): MGET MESSAGE_DATA"]
    Hit -- "No" --> FirstPage{"cursorId == null?"}
    FirstPage -- "Yes (Cold hot window)" --> DbWarm["MySQL: findMessageIdsByChannelIdBeforeCursor(channelId, Long.MAX_VALUE, 300)"]
    DbWarm --> EmptyWarm{"Empty?"}
    EmptyWarm -- "Yes" --> ReturnEmpty["Return 200 OK empty list"]
    EmptyWarm -- "No" --> WarmIdx["cacheChannelMessageIndex(channelId, 300 IDs) + slice top 30"]
    WarmIdx --> Hydrate
    FirstPage -- "No (Deep scroll)" --> DbDeep["MySQL: findMessageIdsByChannelIdBeforeCursor(channelId, cursorId, 30)"]
    DbDeep --> EmptyDeep{"Empty?"}
    EmptyDeep -- "Yes" --> ReturnEmpty
    EmptyDeep -- "No" --> Hydrate
    Hydrate --> FilterCh["Filter cached entries where m.channelId == channelId into Map pool"]
    FilterCh --> Missing{"missingIds non-empty?"}
    Missing -- "Yes" --> DbBatch["MySQL: findByChannelIdAndMessageIdInOrderByMessageIdDesc(channelId, missingIds)"]
    DbBatch --> CacheBatch["cacheMessages -> RedisBatch.multiSetWithTtl (chunks of 250)"]
    CacheBatch --> ExtractReplies["Collect unique non-null replyToId values into LinkedHashSet"]
    Missing -- "No" --> ExtractReplies
    ExtractReplies --> HasReplies{"Any replyToIds?"}
    HasReplies -- "Yes" --> HydrateReplies["Batch call getMessages(channelId, replyIds) -> replyMessageMap"]
    HasReplies -- "No" --> BuildResp["Build MessageResponse list (keep DELETED tombstones + inline reply snippet)"]
    HydrateReplies --> BuildResp
    BuildResp --> Done["Return 200 OK List of MessageResponse"]
```

1. `ReadMessageService.readMessages` calls `accessGuard.requireChannelAccess(userId, channelId, null, false)`, verifying active channel, active parent team, and `ACTIVE` membership (including `READER`).
2. `getMessageIndex` queries `CHANNEL_MSG_INDEX` (`ZREVRANGE 0 29` when `cursorId == null`, or `ZREVRANGEBYLEX` for `< cursorId`, limit `30`). On cold miss with `cursorId == null`, it fetches up to `300` IDs from MySQL (including tombstones), warms `CHANNEL_MSG_INDEX`, and slices `30`. On deep-scroll miss (`cursorId != null`), it queries `30` IDs from MySQL without modifying the ZSET.
3. `getMessages` performs a Redis `MGET` (`findMessages`), accepts only records whose `channelId` matches the requested channel, loads any cache misses via `findByChannelIdAndMessageIdInOrderByMessageIdDesc`, and pipelines them into Redis via `RedisBatch.multiSetWithTtl`.
4. `findReplyMessage` gathers all distinct `replyToId` values across the page into a `LinkedHashSet` and resolves them in **one single batch call** to `getMessages(channelId, replyIds)` — completely avoiding N+1 lookups and guaranteeing cross-channel reply isolation.
5. `responsesBuilder` preserves original descending ID order, retains `DELETED` tombstone messages in place, attaches `replyToId`, `replyContent`, and `replierId` when the referenced reply exists in the channel, and returns `200 OK`.

### 3.3 Edit Message (`PUT /api/v1/channels/{channelId}/messages/{messageId}`)

```mermaid
sequenceDiagram
    participant Client
    participant Ctrl as MessageController
    participant Svc as EditMessageService
    participant Guard as AccessGuard
    participant DB as MessageRepository
    participant Disp as LocalEventDispatcher
    participant Redis as MessageRedisStore

    Client->>Ctrl: PUT /api/v1/channels/{channelId}/messages/{messageId} (@Idempotent, @Valid)
    Ctrl->>Svc: editMessage(messageId, content, channelId, userId)
    Svc->>Guard: requireChannelAccess(userId, channelId, null, true)
    Guard-->>Svc: Active Channel + ACTIVE non-READER Membership
    Svc->>DB: findById(messageId)
    Svc->>Svc: Verify channelId match, senderId == userId, status != DELETED
    Svc->>DB: save(Message{content, status="EDITED", updateAt=now})
    Svc->>Disp: dispatchToRabbitMQ(UPDATE_MESSAGE -> /topic/channel.{channelId})
    Note over DB,Redis: MySQL Transaction Commits
    Disp-->>Disp: afterCommit -> publish UPDATE_MESSAGE to RabbitMQ
    Svc-->>Redis: afterCommit -> evictMessage(messageId) (safeInvalidate DEL MESSAGE_DATA)
    Ctrl-->>Client: 200 OK
```

1. `EditMessageService.editMessage` validates `accessGuard.requireChannelAccess(userId, channelId, null, true)` (blocking `READER`s and deleted channels/teams).
2. It fetches the message via `messageRepository.findById(messageId)` and enforces: channel membership (`channelId == message.channelId`), strict sender ownership (`userId == message.senderId`), and non-deleted status (`status != "DELETED"`).
3. It sets `status = "EDITED"`, updates `content` and `updateAt`, persists to MySQL, and stages `UPDATE_MESSAGE` (`MessagePayload` with `messageId`, `status`, `updateAt`, `content`, `channelId`) for `/topic/channel.{channelId}`.
4. On `afterCommit()`, `messageRedisStore.evictMessage(messageId)` deletes `MESSAGE_DATA` (`safeInvalidate`), leaving `CHANNEL_MSG_INDEX` untouched.

### 3.4 Tombstone-Delete Message (`DELETE /api/v1/channels/{channelId}/messages/{messageId}`)

```mermaid
sequenceDiagram
    participant Client
    participant Ctrl as MessageController
    participant Svc as DeleteMessageService
    participant Guard as AccessGuard
    participant DB as MessageRepository
    participant Disp as LocalEventDispatcher
    participant Redis as MessageRedisStore

    Client->>Ctrl: DELETE /api/v1/channels/{channelId}/messages/{messageId} (@Idempotent)
    Ctrl->>Svc: deleteMessage(channelId, messageId, userId)
    Svc->>Guard: requireChannelAccess(userId, channelId, null, false)
    Guard-->>Svc: Active Channel + ACTIVE Membership (READER allowed for own msg)
    Svc->>DB: findById(messageId)
    Svc->>Svc: Verify channelId match, senderId == userId, status != DELETED
    Svc->>DB: save(Message{status="DELETED", content="Message has been deleted", updateAt=now})
    Svc->>Disp: dispatchToRabbitMQ(DELETE_MESSAGE -> /topic/channel.{channelId})
    Note over DB,Redis: MySQL Transaction Commits
    Disp-->>Disp: afterCommit -> publish DELETE_MESSAGE to RabbitMQ
    Svc-->>Redis: afterCommit -> evictMessage(messageId) (DEL MESSAGE_DATA ONLY - Keep ZSET entry!)
    Ctrl-->>Client: 200 OK
```

1. `DeleteMessageService.deleteMessage` enforces `accessGuard.requireChannelAccess(userId, channelId, null, false)` — verifying the channel/team are active and caller is an `ACTIVE` member without blocking downgraded `READER`s from removing their own past messages.
2. It fetches the message via `findById(messageId)` and verifies channel scoping, strict sender ownership (`userId == message.senderId`), and non-deleted state.
3. It overwrites `content = "Message has been deleted"`, sets `status = "DELETED"` and `updateAt = now`, persists to MySQL, and dispatches `DELETE_MESSAGE` (`messageId`, `channelId`, `status`, `content`) to `/topic/channel.{channelId}`.
4. On `afterCommit()`, it calls **only** `messageRedisStore.evictMessage(messageId)` (`DEL MESSAGE_DATA`) — deliberately keeping `messageId` in `CHANNEL_MSG_INDEX` so timeline pagination continues to render the tombstone.

---

## 4. Business Rules

### Authorization, Reply & Tombstone Decision Flow

```mermaid
flowchart TD
    Req["Incoming Message Request"] --> Op{"Operation?"}
    Op -- "GET Read" --> GRead["requireChannelAccess(userId, channelId, null, false)"]
    GRead -- "Pass" --> DoRead["Paginate ZSET/MySQL + Batch Hydrate + Batch Replies"]

    Op -- "POST Create" --> GCreate["requireChannelAccess(senderId, channelId, null, true)"]
    GCreate -- "Pass" --> HasReply{"replyId != null?"}
    HasReply -- "No" --> DoCreate["Persist DEFAULT + afterCommit Cache & Lua Index"]
    HasReply -- "Yes" --> FindReply["messageProvider.findById(replyId)"]
    FindReply --> ReplyOk{"Exists AND reply.channelId == channelId?"}
    ReplyOk -- "No" --> ErrReply["404 NOT_FOUND: Reply target message does not exist in this channel"]
    ReplyOk -- "Yes (Active or Tombstone)" --> DoCreate

    Op -- "PUT Edit" --> GEdit["requireChannelAccess(userId, channelId, null, true)"]
    GEdit -- "Pass" --> LoadMsg["messageRepository.findById(messageId)"]

    Op -- "DELETE Tombstone" --> GDel["requireChannelAccess(userId, channelId, null, false)"]
    GDel -- "Pass" --> LoadMsg

    LoadMsg --> InCh{"Message exists AND channelId matches?"}
    InCh -- "No" --> Err404["404 NOT_FOUND: Message not found in this channel"]
    InCh -- "Yes" --> IsSender{"senderId == userId?"}
    IsSender -- "No" --> Err403["403 FORBIDDEN: Only the sender can edit/delete this message"]
    IsSender -- "Yes" --> IsDel{"status == DELETED?"}
    IsDel -- "Yes" --> Err409["409 CONFLICT: Cannot edit / already deleted"]
    IsDel -- "No" --> ExecMut["Persist EDITED or DELETED Tombstone + evictMessage only"]
```

### Rule Catalog

| Rule ID | Category | Specification |
| :--- | :--- | :--- |
| `BR-MSG-01` | Validation | Both `MessageController.CreateMessageRequest` and `EditMessageRequest` require `@NotBlank(message = "Message content must not be null or blank")` on `content`. `replyId` on create is optional (`Long`). |
| `BR-MSG-02` | Idempotency | `POST`, `PUT`, and `DELETE` are protected by `@Idempotent` via `IdempotencyInterceptor` + `TicketRedisStore` (`IK_LOG`, 24h TTL). `GET` is non-idempotent-logged and accepts `X-User-Id` as `required = false`, delegating missing/invalid ID checks to `AccessGuard` (`401 UNAUTHORIZED`). |
| `BR-MSG-03` | Hierarchy Guard | Every endpoint traverses `Channel -> Team -> Membership` via `AccessGuard.requireChannelAccess`. Soft-deleted channels (`404 "Channel not found"`), soft-deleted teams (`404 "Team not found"`), and non-`ACTIVE` memberships (`403`) are rejected before touching `MessageRepository`. |
| `BR-MSG-04` | Reader Role Asymmetry | `READER` members may read messages (`GET`) and delete **their own** historical messages (`DELETE` uses `requireWrite = false`), but are blocked (`403 "Readers do not have write permission"`) from creating (`POST`) or editing (`PUT`) messages. |
| `BR-MSG-05` | Strict Sender Ownership | Only the original sender (`Objects.equals(userId, message.getSenderId())`) may edit or delete a message. Team `OWNER`/`ADMIN` roles have **no** moderation override on channel messages (`403 FORBIDDEN`). |
| `BR-MSG-06` | Cross-Channel IDOR Guard | `EditMessageService`, `DeleteMessageService`, and `CreateMessageService` (for `replyId`) verify `Objects.equals(channelId, target.channelId())`. Cross-channel lookups return `404 NOT_FOUND`. `ReadMessageService.getMessages` additionally validates `Objects.equals(channelId, m.channelId())` on Redis `MGET` entries and uses channel-scoped SQL `findByChannelIdAndMessageIdInOrderByMessageIdDesc`. |
| `BR-MSG-07` | Reply Target Semantics | On `POST`, if `replyId != null`, the target must exist in the same channel (`404 "Reply target message does not exist in this channel"`). Replying to an existing `DELETED` tombstone message in the same channel is permitted to preserve chat continuity. |
| `BR-MSG-08` | Tombstone Immutability | Editing (`PUT`) or re-deleting (`DELETE`) a message whose `status == "DELETED"` fails with `409 CONFLICT` (`"Cannot edit a deleted message"` / `"Message is already deleted"`). |
| `BR-MSG-09` | Tombstone Retention | Deleting a message overwrites `content` with `"Message has been deleted"`, sets `status = "DELETED"`, evicts **only** `MESSAGE_DATA`, and retains the ID in `CHANNEL_MSG_INDEX` and MySQL cursor queries so clients render the placeholder in place. |
| `BR-MSG-10` | Cold-Cache Guard & Window | `MessageRedisStore.cacheMessageAndIndex` sets `MESSAGE_DATA` (7d + jitter) and executes `RedisLuaScripts.ZSET_ADD_IF_EXISTS` on `CHANNEL_MSG_INDEX` (3d + jitter, max `300`, trim `-301`). Cold channels return `0` (no-op) so the next first-page read warms up to `300` IDs from MySQL; page size is `30`. |
| `BR-MSG-11` | Single-Batch Reply Hydration | `ReadMessageService.findReplyMessage` deduplicates all `replyToId`s on a page via `LinkedHashSet` and resolves them in one batched `getMessages` call (`MGET` + single SQL `IN`), populating `replyToId`, `replyContent`, and `replierId`. |
| `BR-MSG-12` | Attachment Webhook Compensation | `MinioWebhookService` processes `TYPE_MESSAGE_FILE` by consuming `UPLOAD_TICKET` atomically, marking `UPLOAD_TICKET_COMMITTED` (24h TTL) to ignore duplicate webhook deliveries, and invoking `CreateMessageService.createMessage`. If DB persistence or `AccessGuard` fails (e.g., user became `READER` or channel was deleted mid-upload), it unmarks the committed key and deletes the uploaded MinIO object. |
| `BR-MSG-13` | Channel Delete Cascade | When a parent channel is soft-deleted, `DeleteChannelService` calls `messageRedisStore.evictChannelMessageIndex(channelId)` on `afterCommit()`. Individual `MESSAGE_DATA` keys expire via their 7-day TTL while `AccessGuard` blocks all reads/writes immediately. |

---

## 5. Edge Cases & Error Handling

| Scenario | Trigger / Condition | Rule Ref | HTTP Status | Error Code | Exact Message & System Behavior |
| :--- | :--- | :--- | :---: | :--- | :--- |
| Blank or null message content | `content` null, empty, or whitespace on `POST`/`PUT` | `BR-MSG-01` | `400` | `VALIDATION_ERROR` | `"Message content must not be null or blank"`. |
| Missing `X-User-Id` on `GET` | Header omitted or `<= 0` on `GET /messages` | `BR-MSG-02` | `401` | `UNAUTHORIZED` | `"User authentication is required"` (bound `required = false`, checked in `AccessGuard`). |
| Missing `X-Idempotency-Key` / `X-User-Id` on write | Absent/blank header on `POST`/`PUT`/`DELETE` | `BR-MSG-02` | `400` | *(plain text)* | `"Missing X-Idempotency-Key header"` or `"Missing X-UserId header"` from `IdempotencyInterceptor`. |
| Duplicate in-flight write | Same `IK_LOG` key while status is `"STARTED"` | `BR-MSG-02` | `409` | *(plain text)* | `"Request is already in progress"`. |
| Replayed completed write | Same `IK_LOG` key within 24h after commit | `BR-MSG-02` | `201` / `200` | *(none)* | Replays stored HTTP status without persisting a duplicate message or dispatching duplicate STOMP events. |
| Invalid `channelId` (`<= 0`) | Path variable `channelId <= 0` | `BR-MSG-03` | `400` | `VALIDATION_ERROR` | `"Valid channel ID is required"`. |
| Unknown or deleted channel | Channel missing or `channel.status == "DELETED"` | `BR-MSG-03` | `404` | `NOT_FOUND` | `"Channel not found"`. |
| Deleted parent team | Channel's team has `status == "DELETED"` | `BR-MSG-03` | `404` | `NOT_FOUND` | `"Team not found"`. |
| Non-member / `PENDING` / `DELETED` membership | Caller not `ACTIVE` in channel's team | `BR-MSG-03` | `403` | `FORBIDDEN` | `"You are not a member of this team"`, `"Your membership is pending approval"`, or `"You are not an active member of this team"`. |
| `READER` sends or edits message | `READER` calls `POST` or `PUT` | `BR-MSG-04` | `403` | `FORBIDDEN` | `"Readers do not have write permission"`. |
| Non-sender (including `OWNER`/`ADMIN`) edits message | `userId != message.senderId` on `PUT` | `BR-MSG-05` | `403` | `FORBIDDEN` | `"Only the sender can edit this message"`. |
| Non-sender (including `OWNER`/`ADMIN`) deletes message | `userId != message.senderId` on `DELETE` | `BR-MSG-05` | `403` | `FORBIDDEN` | `"Only the sender can delete this message"`. |
| Cross-channel message edit/delete | `message == null` or `message.channelId != channelId` | `BR-MSG-06` | `404` | `NOT_FOUND` | `"Message not found in this channel"`. |
| Missing or cross-channel `replyId` | `replyId` not found or belongs to another channel on `POST` | `BR-MSG-06`, `BR-MSG-07` | `404` | `NOT_FOUND` | `"Reply target message does not exist in this channel"`. |
| Edit deleted tombstone message | `PUT` on message with `status == "DELETED"` | `BR-MSG-08` | `409` | `CONFLICT` | `"Cannot edit a deleted message"`. |
| Double delete message | `DELETE` on message with `status == "DELETED"` | `BR-MSG-08` | `409` | `CONFLICT` | `"Message is already deleted"`. |
| Reading replies to deleted message | Page contains message whose `replyToId` was later deleted | `BR-MSG-09`, `BR-MSG-11` | `200` | *(none)* | Reply hydrates from cache/DB with `replyContent = "Message has been deleted"`, preserving thread context without leaking original text. |
| Empty channel or end of scroll | No messages exist or none `< cursorId` | `BR-MSG-10` | `200` | *(none)* | Returns `[]` cleanly; skips reply hydration query. |
| Cold `CHANNEL_MSG_INDEX` during `POST` | Message sent before any read warmed the channel ZSET | `BR-MSG-10` | `201` | *(none)* | `MESSAGE_DATA` is cached; Lua `ZSET_ADD_IF_EXISTS` returns `0` (no-op); next `GET` without cursor warms up to `300` IDs from MySQL. |
| MinIO webhook fires after channel deleted or user demoted | `CreateMessageService` throws `AppException` during `TYPE_MESSAGE_FILE` dispatch | `BR-MSG-12` | `200` *(webhook ack)* | *(logged & compensated)* | `MinioWebhookService` catches exception, calls `unmarkUploadCommitted(ticketId)`, and removes the orphaned MinIO object. |
| Redis circuit open (`RedisOperationGuard`) | 5 consecutive Redis errors open circuit for 15s | `BR-MSG-10` | `200` / `201` | *(none)* | `GET` falls back to MySQL (`findMessageIdsByChannelIdBeforeCursor` + `findByChannelIdAndMessageIdInOrderByMessageIdDesc`); `safeWrite` skips caching; `evictMessage` (`safeInvalidate`) retries via `RedisRetryManager`. `@Idempotent` writes fail closed (`500`) if `TicketRedisStore` cannot reach Redis. |
