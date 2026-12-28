# Module: Custom Emoji (`emoji`)

> **Scope:** Team-scoped custom WebP emoji lifecycle, Zero-Trust three-hop upload orchestration (Signed S3 `PostPolicy` -> MinIO -> Authenticated Webhook), soft-delete with clean name reuse via hard-delete-on-recreate, per-team Redis Hash caching with cold-cache poisoning prevention, MinIO object cleanup, and realtime team broadcasts.

| Layer | Class | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/EmojiController.java` | Exposes `GET /api/v1/teams/{teamId}/emojis` and `@Idempotent` `DELETE /api/v1/teams/{teamId}/emojis/{emojiName}` |
| Storage Controller | `controller/PublicStorageController.java` | Exposes `POST /api/v1/public-storage/upload-policy` (`SERVER_EMOJI`) and `GET /api/v1/public-storage/download-url` |
| Webhook Controller | `controller/MinioWebhookController.java` | Authenticates MinIO S3 event callbacks (`POST /api/minio/webhook`) via constant-time `Bearer` secret comparison |
| Domain Service | `service/storage/EmojiService.java` | Implements `createEmoji`, `deleteEmoji`, and `getAllCustomEmojisOfTeam` with `TransactionSynchronization.afterCommit()` hooks |
| Upload Orchestrator | `service/storage/PublicStorageService.java` | Validates `SERVER_EMOJI` policy requests, checks upfront name collisions, mints `CacheUploadTicket` in Redis |
| Webhook Processor | `service/storage/MinioWebhookService.java` | Consumes single-use upload tickets (`GETDEL`), guards duplicate deliveries, dispatches `EmojiService.createEmoji`, compensates on failure |
| Storage Client | `infrastructure/storage/PublicStorageUploader.java` | Generates locked `image/webp` (`<= 1 MB`) MinIO `PostPolicy`, builds stable APISIX public URLs, deletes MinIO objects |
| Access Guard | `security/guard/AccessGuard.java` | Enforces `requireActiveCaller`, `requireTeamMember` (reads), and `requireTeamWriter` (policy issue, webhook create, delete) |
| Redis Store | `infrastructure/cache/EmojiRedisStore.java` | Manages `TEAM_EMOJIS` Redis `HASH` (`findTeamEmojis`, `cacheTeamEmojis`, `evictEmoji`, `evictTeamEmojis`) via `RedisOperationGuard` |
| Ticket Store | `infrastructure/cache/TicketRedisStore.java` | Fail-closed store for `UPLOAD_TICKET`, `UPLOAD_TICKET_COMMITTED`, and `IK_LOG` |
| Cache Models | `infrastructure/cache/models/CacheCustomEmoji.java`, `CacheUploadTicket.java` | Java 21 `record` cache representations decoupled from Hibernate entities |
| Repository | `repository/implementation/CustomEmojiRepository.java` | JPA queries `findActiveByTeamIdAndEmojiName`, `findDeletedByTeamIdAndEmojiName`, `findByTeamIdAndStatus` |
| Entity | `models/CustomEmoji.java` | MySQL `custom_emoji` table with `UNIQUE uk_team_emoji_name (team_id, emoji_name)` and `KEY idx_team_emoji (team_id, emoji_name)` |
| Realtime & Events | `infrastructure/messagequeue/LocalEventDispatcher.java`, `dto/event/EmojiPayload.java` | Dispatches `CREATE_EMOJI` and `DELETE_EMOJI` to `/topic/team.{teamId}` after DB commit |
| Cross-Module Caller | `service/team/DeleteTeamService.java` | Calls `emojiRedisStore.evictTeamEmojis(teamId)` when an entire team is soft-deleted |

---

## 1. Overview & Actors

The Custom Emoji module enables teams to upload, list, resolve, and delete custom WebP reaction assets scoped to a single team without ever proxying binary image payloads through the Spring Boot application tier. Creation follows a Zero-Trust three-hop pipeline in which the backend mints a strictly constrained MinIO `PostPolicy` and single-use Redis upload ticket, the client uploads directly to MinIO, and an authenticated MinIO webhook triggers database persistence and team-wide realtime notification.

**Allowed Actors:**
- **Active Team Writers (`OWNER`, `ADMIN`, `LEADER`, `MEMBER` with `ACTIVE` membership):** May request `SERVER_EMOJI` upload policies, trigger emoji creation via upload, and delete active team emojis.
- **Active Team Readers (`READER` with `ACTIVE` membership):** May list team emojis (`GET`) and receive realtime `CREATE_EMOJI` / `DELETE_EMOJI` events, but are strictly blocked (`403 FORBIDDEN`) from creating or deleting emojis.
- **Public / Authenticated Clients:** May resolve stable APISIX public asset URLs via `GET /api/v1/public-storage/download-url`.
- **Automated System Actors:**
  - **MinIO Event Notification Webhook:** Calls `POST /api/minio/webhook` with `Authorization: Bearer {minio.webhook-secret}` to finalize emoji persistence.
  - **Spring `RedisRetryManager` Scheduler:** Runs every `5,000 ms` to replay failed Redis invalidations or post-commit cleanup tasks (up to `3` retries).
  - **`DeleteTeamService`:** Automatically evicts the team's entire emoji hash (`TEAM_EMOJIS`) upon team deletion.

### REST & Webhook API Entry-Point Inventory

| Method / Protocol | Path | `@Idempotent` | Required Headers / Params | Allowed Actors | Request & Constraints | Success Response |
| :--- | :--- | :---: | :--- | :--- | :--- | :--- |
| `POST` (REST) | `/api/v1/public-storage/upload-policy` | No | `X-User-Id` (`Long`) | Active Caller + Active Team Writer (`OWNER`/`ADMIN`/`LEADER`/`MEMBER`) | JSON `PublicUploadPolicyRequest`: `type` (`@NotBlank`, `"SERVER_EMOJI"` case-insensitive), `teamId` (non-null active team), `emojiName` (trimmed, regex `^[A-Za-z0-9_-]{1,64}$`, no active collision) | `200 OK` -> `UploadPolicyResponse(uploadUrl, fields)` (`image/webp`, `1 B`..`1 MB`, 30m S3 policy) |
| `POST` (S3 Direct) | `{minio.public-base-url}/peacock-bucket-public` | No | Signed `multipart/form-data` from `fields` | Client holding valid `UploadPolicyResponse` | Exact `key` (`emojis/{teamId}/{uuid}.webp`), `Content-Type: image/webp`, `x-amz-meta-type: SERVER_EMOJI`, `x-amz-meta-ticket: {ticketId}`, file size `1..1,048,576` bytes | `204 No Content` (MinIO S3) |
| `POST` (Webhook) | `/api/minio/webhook` | No *(Redis `GETDEL` + committed marker)* | `Authorization: Bearer {minio.webhook-secret}` | MinIO Server (Automated) | MinIO S3 Event `JsonNode` (`Records[]` with `eventName` starting with `s3:ObjectCreated:`) | `200 OK` -> `"Received"` |
| `GET` (REST) | `/api/v1/teams/{teamId}/emojis` | No | `X-User-Id` (`Long`), path `teamId` | Active Team Member (`OWNER`/`ADMIN`/`LEADER`/`MEMBER`/`READER`) | None | `200 OK` -> `List<EmojiResponse>` (`emojiName`, `objectName`) |
| `DELETE` (REST) | `/api/v1/teams/{teamId}/emojis/{emojiName}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` (`Long`), path `teamId`, `emojiName` | Active Team Writer (`OWNER`/`ADMIN`/`LEADER`/`MEMBER`) | None | `204 No Content` |
| `GET` (REST) | `/api/v1/public-storage/download-url` | No | Query `objectName` (`String`) | Any Client | Non-blank, no `..`, no `\`, no `//`, not slash-only | `200 OK` -> `{ "url": "{publicBaseUrl}/peacock-bucket-public/{cleanKey}" }` |

> **Note:** Direct `POST /api/v1/teams/{teamId}/emojis` does **not** exist in the codebase. All custom emoji records are committed exclusively through the Zero-Trust `PublicStorageController` -> MinIO -> `MinioWebhookController` -> `EmojiService.createEmoji` pipeline.

---

## 2. States, Roles & Glossary

### Entity Statuses, Upload States & Team Role Matrix

| Category | Value | Source Enum / Constant | Meaning & Allowed Operations |
| :--- | :--- | :--- | :--- |
| Emoji Status | `DEFAULT` | `EntityStatus.DEFAULT` | Active custom emoji visible in `GET /api/v1/teams/{teamId}/emojis`, cached in `TEAM_EMOJIS`, and eligible for deletion. Blocks new upload policies with the same `(teamId, emojiName)`. |
| Emoji Status | `DELETED` | `EntityStatus.DELETED` | Soft-deleted emoji row retained in `custom_emoji`. Excluded from `GET` and `findActiveByTeamIdAndEmojiName`, deleted from `TEAM_EMOJIS` hash and MinIO bucket, and **hard-deleted + flushed** immediately if a user later recreates the same `emojiName`. |
| Upload Type | `SERVER_EMOJI` | `PublicStorageService.TYPE_SERVER_EMOJI` | Public bucket upload category (`peacock-bucket-public`, key `emojis/{teamId}/{fileUuid}.webp`, max `1 MB`, `image/webp` only). |
| Team Role | `OWNER`, `ADMIN`, `LEADER`, `MEMBER` | `TeamRole` | Full read and write permissions for team custom emojis (when `MembershipStatus == ACTIVE`). |
| Team Role | `READER` | `TeamRole.READER` | Read-only team member (`GET` allowed; upload policy issuance, webhook create, and `DELETE` rejected with `403 FORBIDDEN`). |
| Membership Status | `ACTIVE` | `MembershipStatus.ACTIVE` | Required for all emoji read/write operations. |
| Membership Status | `PENDING`, `DELETED` | `MembershipStatus` | Denied all team emoji access (`403 FORBIDDEN`). |

### Custom Emoji Lifecycle State Machine

```mermaid
stateDiagram-v2
    [*] --> TicketIssued: POST /api/v1/public-storage/upload-policy (SERVER_EMOJI)
    TicketIssued --> ExpiredOrAbandoned: 30m S3 policy / 35m Redis TTL expires
    ExpiredOrAbandoned --> [*]

    TicketIssued --> UploadedToMinIO: Client S3 POST image/webp <= 1 MB
    UploadedToMinIO --> CompensatedAndRemoved: Ticket invalid, mismatched, or DB/RBAC fails
    CompensatedAndRemoved --> [*]

    UploadedToMinIO --> Active_DEFAULT: Webhook consumes ticket -> createEmoji() commits
    note right of Active_DEFAULT
        1. Hard-deletes + flushes any prior DELETED row with same name
        2. Saves CustomEmoji(status='DEFAULT')
        3. afterCommit: DEL TEAM_EMOJIS + broadcast CREATE_EMOJI
    end note

    Active_DEFAULT --> SoftDeleted_DELETED: DELETE /api/v1/teams/:teamId/emojis/:emojiName
    note right of SoftDeleted_DELETED
        1. Updates row status='DELETED'
        2. afterCommit: HDEL emojiName from TEAM_EMOJIS
        3. Deletes MinIO object (if key starts with 'emojis/')
        4. Broadcasts DELETE_EMOJI
    end note

    SoftDeleted_DELETED --> HardDeletedForReuse: New upload with same emojiName triggers createEmoji()
    HardDeletedForReuse --> Active_DEFAULT: Old row deleted & flushed -> new Snowflake row inserted
```

### Redis Keyspace, Cache Models, MySQL Schema & Realtime Glossary

| Artifact / Key | Exact Pattern / Name | Type / Structure | TTL / Capacity / Constraints | Owner / Class |
| :--- | :--- | :--- | :--- | :--- |
| `RedisKey.TEAM_EMOJIS` | `peacockxt:team:{teamId}:emojis` | Redis `HASH` (`emojiName` -> JSON `CacheCustomEmoji`) | `7 days` + `0..1,799s` jitter (`RedisCacheUtils.addJitter`) | `EmojiRedisStore` (`customEmojiRedisTemplate`) |
| `RedisKey.UPLOAD_TICKET` | `peacockxt:upload:ticket:{ticketId}` | Redis `VALUE` (JSON `CacheUploadTicket`) | `35 minutes` (no jitter; 5m buffer over 30m S3 policy) | `TicketRedisStore` (`stringRedisTemplate`, fail-closed) |
| `RedisKey.UPLOAD_TICKET_COMMITTED` | `peacockxt:upload:ticket:{ticketId}:committed` | Redis `VALUE` (`"{bucket}/{objectKey}"`) | `24 hours` (webhook retry idempotency marker) | `TicketRedisStore` (`stringRedisTemplate`, fail-closed) |
| `RedisKey.IK_LOG` | `peacockxt:ik:{userId}:{method}:{url}:{idempotencyKey}` | Redis `VALUE` (`"STARTED"` or HTTP status code) | `24 hours` (deleted on 4xx/5xx or exception) | `TicketRedisStore` + `IdempotencyInterceptor` |
| `CacheCustomEmoji` | Java 21 `record` | `(Long emojiId, String emojiName, String imageUrl, Long createBy, Long teamId, String status)` | 1:1 decoupled mirror of `custom_emoji` | `infrastructure/cache/models/CacheCustomEmoji.java` |
| `CacheUploadTicket` | Java 21 `record` | `(ticketId, bucket, objectKey, type, userId, membershipId, teamId, emojiName, channelId, sessionId, postId, replyToId, fileName, caption, contentType)` | Carries trusted server-signed upload context | `infrastructure/cache/models/CacheUploadTicket.java` |
| `EmojiResponse` | REST Response DTO | `(String emojiName, String objectName)` | `objectName` stores the relative MinIO `imageUrl` key | `dto/response/EmojiResponse.java` |
| MySQL `custom_emoji` | Table `custom_emoji` | Columns: `emoji_id` (PK Snowflake), `emoji_name` (`NOT NULL`), `image_url` (`NOT NULL`), `create_by`, `team_id` (FK `NOT NULL`), `status` (`VARCHAR(50) DEFAULT 'DEFAULT'`) | `UNIQUE uk_team_emoji_name (team_id, emoji_name)`, `INDEX idx_team_emoji (team_id, emoji_name)` | `models/CustomEmoji.java`, `CustomEmojiRepository.java` |
| STOMP / MQ Destination | `/topic/team.{teamId}` | `WebsocketDestination.TEAM` | Routed via RabbitMQ `the.direct.exchange` | `LocalEventDispatcher` |
| Event `CREATE_EMOJI` | `RealtimeEvent.CREATE_EMOJI` | `EmojiPayload` (`@JsonInclude(NON_NULL)`, `ToStringSerializer` on `Long`): emits `emojiId`, `imageUrl`, `status="DEFAULT"` | Note: `emojiName`, `createBy`, `teamId` are unset and omitted on wire | `EmojiService.createEmoji` |
| Event `DELETE_EMOJI` | `RealtimeEvent.DELETE_EMOJI` | `EmojiPayload` (`@JsonInclude(NON_NULL)`): emits `emojiId`, `status="DELETED"` | Emitted after DB transaction commits | `EmojiService.deleteEmoji` |

---

## 3. Main Flows (Happy Paths)

### 3.1 Zero-Trust Custom Emoji Creation (Three-Hop Upload + Webhook Commit)

```mermaid
sequenceDiagram
    participant C as Client (Team Writer)
    participant PS as PublicStorageController / Service
    participant AG as AccessGuard
    participant DB as MySQL (custom_emoji)
    participant TR as TicketRedisStore (Redis)
    participant M as MinIO (peacock-bucket-public)
    participant WH as MinioWebhookController / Service
    participant ES as EmojiService
    participant ER as EmojiRedisStore (Redis)
    participant RMQ as LocalEventDispatcher / RabbitMQ

    C->>PS: 1. POST /api/v1/public-storage/upload-policy (type=SERVER_EMOJI, teamId, emojiName)
    PS->>AG: requireActiveCaller(userId) & requireTeamWriter(userId, teamId)
    PS->>DB: findActiveByTeamIdAndEmojiName(teamId, emojiName)
    Note over PS,DB: Must be empty (409 if active emoji exists; DELETED row allowed)
    PS->>TR: saveUploadTicket(CacheUploadTicket, TTL 35m)
    PS-->>C: 200 OK UploadPolicyResponse(uploadUrl, signed fields)

    C->>M: 2. POST /peacock-bucket-public (multipart/form-data: image/webp <= 1 MB)
    M-->>C: 204 No Content

    M->>WH: 3. POST /api/minio/webhook (Authorization: Bearer webhook-secret)
    WH->>WH: Constant-time MessageDigest.isEqual check
    WH->>TR: consumeUploadTicket(ticketId) [Atomic GETDEL]
    WH->>WH: Verify bucket, objectKey, and x-amz-meta-type match ticket
    WH->>TR: markUploadCommitted(ticketId, "peacock-bucket-public/emojis/...") [TTL 24h]
    WH->>ES: createEmoji(teamId, userId, emojiName, objectKey) [@Transactional]
    ES->>AG: Re-verify requireTeamWriter(userId, teamId)
    ES->>DB: findDeletedByTeamIdAndEmojiName(teamId, emojiName)
    opt Prior soft-deleted row exists
        ES->>DB: delete(deleted) + flush() [frees uk_team_emoji_name]
    end
    ES->>DB: save(CustomEmoji: Snowflake ID, status="DEFAULT")
    ES->>RMQ: Queue CREATE_EMOJI to /topic/team.{teamId} (afterCommit)
    ES->>ES: Register afterCommit() -> evictTeamEmojis(teamId)
    Note over DB,RMQ: Transaction commits in MySQL
    RMQ->>RMQ: Publish CREATE_EMOJI to the.direct.exchange
    ES->>ER: evictTeamEmojis(teamId) -> DEL peacockxt:team:{teamId}:emojis
    WH-->>M: 200 OK "Received"
```

1. The client calls `POST /api/v1/public-storage/upload-policy` with `type="SERVER_EMOJI"`, `teamId`, and `emojiName`. `PublicStorageService` verifies the caller (`requireActiveCaller`), validates the regex `^[A-Za-z0-9_-]{1,64}$`, checks write permission (`requireTeamWriter`), and confirms no **active** emoji holds that name (`findActiveByTeamIdAndEmojiName`).
2. `PublicStorageUploader` signs an S3 `PostPolicy` locked to `emojis/{teamId}/{fileUuid}.webp`, `image/webp`, `1..1,048,576` bytes, and `30` minutes expiration, while `TicketRedisStore` stores `CacheUploadTicket` in `UPLOAD_TICKET` (`35` minutes TTL).
3. The client uploads the WebP binary directly to MinIO (`peacock-bucket-public`) using the exact returned `fields`.
4. MinIO invokes `POST /api/minio/webhook` with `Authorization: Bearer {minio.webhook-secret}`. `MinioWebhookService` atomically consumes the ticket via `GETDEL`, verifies `bucket`, `objectKey`, and `metaType`, records `UPLOAD_TICKET_COMMITTED` (`24h` TTL), and calls `EmojiService.createEmoji`.
5. Inside `@Transactional`, `EmojiService.createEmoji` re-verifies `requireTeamWriter`, hard-deletes and flushes any prior `DELETED` row sharing `(teamId, emojiName)` so `uk_team_emoji_name` allows reuse, and inserts the new `CustomEmoji` row with a fresh Snowflake ID.
6. Strictly on `TransactionSynchronization.afterCommit()`, `LocalEventDispatcher` publishes `CREATE_EMOJI` to `/topic/team.{teamId}` and `EmojiRedisStore.evictTeamEmojis(teamId)` executes `DEL` on the entire `TEAM_EMOJIS` hash (preventing cold-cache partial hash poisoning; the next `GET` rewarms the full map cleanly).

### 3.2 List All Custom Emojis of a Team (Cache-Aside Redis Hash)

```mermaid
flowchart TD
    REQ["GET /api/v1/teams/{teamId}/emojis (Header: X-User-Id)"] --> GUARD["AccessGuard.requireTeamMember(userId, teamId)"]
    GUARD -->|"Valid ACTIVE Member (incl. READER)"| HGET["EmojiRedisStore.findTeamEmojis(teamId) [HGETALL via safeRead]"]
    HGET -->|"Cache Hit (non-empty map)"| BUILD["emojiResponsesBuilder: skip null or DELETED entries"]
    HGET -->|"Cache Miss or Circuit Open (empty map)"| DB["CustomEmojiRepository.findByTeamIdAndStatus(teamId, 'DEFAULT')"]
    DB --> MAP["Map CustomEmoji list -> CacheCustomEmoji list"]
    MAP --> NONEMPTY{"List non-empty?"}
    NONEMPTY -->|"Yes"| HSET["EmojiRedisStore.cacheTeamEmojis(teamId, cacheEmojis) [HMSET + EXPIRE 7d + jitter via safeWrite]"]
    NONEMPTY -->|"No"| BUILD
    HSET --> BUILD
    BUILD --> RESP["200 OK: EmojiResponse list (emojiName, objectName)"]
```

1. `EmojiService.getAllCustomEmojisOfTeam` authenticates the caller and verifies `ACTIVE` team membership via `AccessGuard.requireTeamMember(userId, teamId)` (allowing all active roles including `READER`).
2. `EmojiRedisStore.findTeamEmojis(teamId)` executes `HGETALL peacockxt:team:{teamId}:emojis` guarded by `RedisOperationGuard.safeRead`.
3. On a cache hit (non-empty map), the service maps all values directly through `emojiResponsesBuilder`, skipping any null or `DELETED` entry as defense-in-depth.
4. On a cache miss (or open Redis circuit), the service queries MySQL via `CustomEmojiRepository.findByTeamIdAndStatus(teamId, "DEFAULT")`.
5. If MySQL returns at least one active emoji, `EmojiRedisStore.cacheTeamEmojis` writes the full `emojiName -> CacheCustomEmoji` map with `putAll` (`HMSET`) and sets `EXPIRE` to `7 days + 0..1,799s` jitter; empty teams intentionally skip caching an empty hash.
6. The endpoint returns `200 OK` with `List<EmojiResponse>` containing `emojiName` and `objectName` (the MinIO object key).

### 3.3 Delete Custom Emoji (Soft-Delete + Hash Eviction + MinIO Cleanup)

```mermaid
sequenceDiagram
    participant C as Client (Team Writer)
    participant IDEM as IdempotencyInterceptor
    participant EC as EmojiController
    participant ES as EmojiService
    participant AG as AccessGuard
    participant DB as MySQL (custom_emoji)
    participant ER as EmojiRedisStore (Redis)
    participant M as PublicStorageUploader (MinIO)
    participant RMQ as LocalEventDispatcher / RabbitMQ

    C->>IDEM: DELETE /api/v1/teams/{teamId}/emojis/{emojiName} (+ X-Idempotency-Key, X-User-Id)
    IDEM->>IDEM: SETNX IK_LOG = "STARTED" (TTL 24h)
    IDEM->>EC: Forward request
    EC->>ES: deleteEmoji(teamId, userId, emojiName) [@Transactional]
    ES->>AG: requireTeamWriter(userId, teamId)
    ES->>DB: findActiveByTeamIdAndEmojiName(teamId, emojiName)
    Note over ES,DB: Excludes status='DELETED'; throws 404 "Emoji not found" on miss
    ES->>ES: Capture oldImageUrl & mutate status = "DELETED"
    ES->>DB: save(customEmoji)
    ES->>RMQ: Queue DELETE_EMOJI to /topic/team.{teamId} (afterCommit)
    ES->>ES: Register afterCommit() -> evictEmoji + deleteObject
    Note over DB,RMQ: Transaction commits in MySQL
    RMQ->>RMQ: Publish DELETE_EMOJI (emojiId, status="DELETED")
    ES->>ER: evictEmoji(teamId, emojiName) -> HDEL via safeInvalidate
    opt oldImageUrl != null && oldImageUrl.startsWith("emojis/")
        ES->>M: removeObject(peacock-bucket-public, oldImageUrl)
    end
    EC-->>IDEM: 204 No Content
    IDEM->>IDEM: Persist IK_LOG = "204" (TTL 24h)
    IDEM-->>C: 204 No Content
```

1. `IdempotencyInterceptor` acquires an atomic `SETNX` lock on `IK_LOG` (`24h` TTL) for `(userId, DELETE, URI, X-Idempotency-Key)` before invoking `EmojiController.deleteEmoji`.
2. Inside `@Transactional`, `EmojiService.deleteEmoji` verifies write permission via `AccessGuard.requireTeamWriter(userId, teamId)` and loads the active record via `findActiveByTeamIdAndEmojiName(teamId, emojiName)`.
3. The service captures `oldImageUrl`, transitions `status` in-place to `"DELETED"`, and saves the entity to MySQL.
4. `LocalEventDispatcher` stages a `DELETE_EMOJI` broadcast (`emojiId`, `status="DELETED"`) to `/topic/team.{teamId}`, while `executeAfterCommit` stages cache eviction and storage cleanup.
5. Upon MySQL commit, `EmojiRedisStore.evictEmoji` executes `HDEL` for `emojiName` on `TEAM_EMOJIS` via `safeInvalidate`, and `PublicStorageUploader.deleteObject` deletes the backing WebP file from `peacock-bucket-public` if `oldImageUrl` begins with `"emojis/"`.
6. The controller returns `204 No Content`, and `IdempotencyInterceptor.afterCompletion` records `"204"` in `IK_LOG`.

### 3.4 Stable Public Emoji URL Resolution

```mermaid
flowchart LR
    REQ["GET /api/v1/public-storage/download-url?objectName=emojis/765.../uuid.webp"] --> HYG["PublicStorageUploader.getDownloadUrl: reject blank, '..', backslash"]
    HYG --> STRIP["Trim & strip leading slashes; reject blank or '//'"]
    STRIP --> BUILD["Concatenate normalizeBaseUrl(publicBaseUrl) + '/peacock-bucket-public/' + cleanKey"]
    BUILD --> RESP["200 OK { 'url': '.../peacock-bucket-public/emojis/765.../uuid.webp' }"]
```

1. Clients obtain `objectName` from `EmojiResponse` (or `imageUrl` from `CREATE_EMOJI` realtime events).
2. `PublicStorageController.getDownloadUrl` delegates to `PublicStorageUploader.getDownloadUrl(objectName)`.
3. The uploader rejects traversal patterns (`..`, `\`), slash-only inputs, and consecutive internal slashes (`//`) with `400 VALIDATION_ERROR`.
4. It strips leading slashes and returns a stable, non-expiring APISIX-routed public URL (`{publicBaseUrl}/peacock-bucket-public/{cleanKey}`).

---

## 4. Business Rules

| Rule ID | Category | Rule Specification (Verified Directly from Source) | Enforcing Class |
| :--- | :--- | :--- | :--- |
| `BR-EMJ-01` | Architecture | Custom emojis MUST be created exclusively via the Zero-Trust upload pipeline (`PublicStorageController` -> MinIO -> `MinioWebhookController` -> `EmojiService.createEmoji`). Direct REST creation is prohibited. | `PublicStorageController`, `MinioWebhookService`, `EmojiService` |
| `BR-EMJ-02` | Validation | `PublicUploadPolicyRequest.type` MUST be non-blank (`@NotBlank`) and match `"SERVER_EMOJI"` (case-insensitive after `.trim()`); `teamId` MUST be non-null; `emojiName` (trimmed) MUST match `^[A-Za-z0-9_-]{1,64}$`. | `PublicStorageController`, `PublicStorageService` |
| `BR-EMJ-03` | Upload Policy | Every `SERVER_EMOJI` S3 `PostPolicy` MUST enforce exact `key = emojis/{teamId}/{fileUuid}.webp`, exact `Content-Type = image/webp`, `1 <= content-length <= 1,048,576` bytes (`1 MB`), `x-amz-meta-type = SERVER_EMOJI`, `x-amz-meta-ticket = {ticketId}`, S3 policy expiry `30m`, and Redis `UPLOAD_TICKET` TTL `35m`. | `PublicStorageService`, `PublicStorageUploader`, `TicketRedisStore` |
| `BR-EMJ-04` | Authorization | Policy issuance requires `AccessGuard.requireActiveCaller(userId)` AND `AccessGuard.requireTeamWriter(userId, teamId)`. Both `EmojiService.createEmoji` (webhook commit time) and `EmojiService.deleteEmoji` enforce `requireTeamWriter` (blocking `READER`, `PENDING`, `DELETED`, non-members). `getAllCustomEmojisOfTeam` enforces `requireTeamMember` (allowing `READER`). | `PublicStorageService`, `EmojiService`, `AccessGuard` |
| `BR-EMJ-05` | Uniqueness | Before issuing an upload policy, `PublicStorageService` MUST verify `customEmojiRepository.findActiveByTeamIdAndEmojiName(teamId, emojiName)` is empty; an existing non-`DELETED` emoji rejects with `409 CONFLICT`. | `PublicStorageService`, `CustomEmojiRepository` |
| `BR-EMJ-06` | Webhook Security | `MinioWebhookController` MUST validate `Authorization` equals `"Bearer " + minio.webhook-secret` using constant-time `MessageDigest.isEqual`. `MinioWebhookService` MUST process only `s3:ObjectCreated:*` events from `peacock-bucket-public` or `peacock-bucket-private` and skip malformed URL percent-encodings safely without `500`. | `MinioWebhookController`, `MinioWebhookService` |
| `BR-EMJ-07` | Ticket Replay & Idempotency | `MinioWebhookService` MUST atomically consume `UPLOAD_TICKET` via Redis `GETDEL` (`consumeUploadTicket`). If null, it checks `UPLOAD_TICKET_COMMITTED` (`24h` TTL): an exact `"{bucket}/{objectKey}"` match is treated as an idempotent duplicate webhook delivery (ignored without deleting MinIO data); otherwise, the uploaded object is deleted immediately. Root-level public assets without `/` and without a ticket are preserved as seeded assets. | `MinioWebhookService`, `TicketRedisStore` |
| `BR-EMJ-08` | Metadata Integrity | The webhook MUST assert `actualBucket.equals(ticket.bucket())`, `objectKey.equals(ticket.objectKey())`, and `ticket.type().equalsIgnoreCase(metaType)` (extracted case-insensitively from `x-amz-meta-ticket`/`ticket` and `x-amz-meta-type`/`type`). Any mismatch deletes the MinIO object without persisting. | `MinioWebhookService` |
| `BR-EMJ-09` | Soft-Delete Reuse | Before saving a new `CustomEmoji`, `EmojiService.createEmoji` MUST check `findDeletedByTeamIdAndEmojiName(teamId, name)` and, if present, call `delete(deleted)` followed by `flush()` so MySQL clears `uk_team_emoji_name (team_id, emoji_name)` prior to `INSERT`. | `EmojiService`, `CustomEmojiRepository` |
| `BR-EMJ-10` | Compensation | `MinioWebhookService` writes `markUploadCommitted` before domain dispatch; if `EmojiService.createEmoji` throws any exception (e.g., revoked permissions or concurrent `uk_team_emoji_name` race), the webhook MUST call `unmarkUploadCommitted(ticketId)` and delete the uploaded object from MinIO. | `MinioWebhookService` |
| `BR-EMJ-11` | Cache Consistency | On `createEmoji` commit, `EmojiService` MUST evict the entire `TEAM_EMOJIS` hash via `emojiRedisStore.evictTeamEmojis(teamId)` (`DEL` via `safeInvalidate`) rather than single-field `HSET`, eliminating cold-cache partial hash poisoning. On `deleteEmoji` commit, it MUST evict only the deleted field via `emojiRedisStore.evictEmoji(teamId, emojiName)` (`HDEL`). | `EmojiService`, `EmojiRedisStore` |
| `BR-EMJ-12` | Asset Cleanup | `EmojiService.deleteEmoji` MUST perform a soft-delete (`status = "DELETED"`) in MySQL and, only after transaction commit, delete the MinIO file via `publicStorageUploader.deleteObject(oldImageUrl)` strictly when `oldImageUrl != null && oldImageUrl.startsWith("emojis/")`. | `EmojiService`, `PublicStorageUploader` |
| `BR-EMJ-13` | Read Filtering & Caching | `getAllCustomEmojisOfTeam` MUST only populate `TEAM_EMOJIS` on DB miss when at least one `DEFAULT` emoji exists (`7 days + 0..1,799s` jitter). `emojiResponsesBuilder` MUST defensively skip any `null` or `DELETED` `CacheCustomEmoji`. | `EmojiService`, `EmojiRedisStore` |
| `BR-EMJ-14` | Realtime Events | `createEmoji` MUST publish `CREATE_EMOJI` (`emojiId`, `imageUrl`, `status="DEFAULT"`) and `deleteEmoji` MUST publish `DELETE_EMOJI` (`emojiId`, `status="DELETED"`) to `/topic/team.{teamId}` after DB commit via `LocalEventDispatcher`. | `EmojiService`, `LocalEventDispatcher`, `EmojiPayload` |
| `BR-EMJ-15` | Download Hygiene | `PublicStorageUploader.getDownloadUrl` MUST reject null/blank `objectName`, `..`, `\`, slash-only strings, and `//` with `400 VALIDATION_ERROR`. | `PublicStorageUploader` |
| `BR-EMJ-16` | Idempotency & Resilience | `DELETE /api/v1/teams/{teamId}/emojis/{emojiName}` MUST carry `@Idempotent` (`IK_LOG` `24h` TTL). `EmojiRedisStore` reads/writes/invalidations MUST execute through `RedisOperationGuard` (5 consecutive failures -> `15,000 ms` open circuit; invalidations queued to `RedisRetryManager`). `EmojiService.executeAfterCommit` falls back to `redisRetryManager.execute(task)` if post-commit execution throws or runs outside an active transaction. `DeleteTeamService` MUST evict `TEAM_EMOJIS` when a team is deleted. | `EmojiController`, `IdempotencyInterceptor`, `EmojiRedisStore`, `EmojiService`, `DeleteTeamService` |

### Decision Tree: Webhook Commit & Name-Reuse Logic

```mermaid
flowchart TD
    START["MinIO Webhook: s3:ObjectCreated:* (SERVER_EMOJI)"] --> AUTH{"Bearer secret matches (constant-time)?"}
    AUTH -->|"No"| R401["401 Unauthorized"]
    AUTH -->|"Yes"| DECODE{"URLDecoder.decode(rawKey) valid?"}
    DECODE -->|"IllegalArgumentException"| SKIP1["Log warning & skip record (200 Received)"]
    DECODE -->|"Valid"| TKT{"ticketId present in metadata?"}
    TKT -->|"Blank & root public key"| SKIP2["Preserve seeded asset (200 Received)"]
    TKT -->|"Blank & nested key"| DEL1["Delete junk object from MinIO"]
    TKT -->|"Present"| GETDEL{"TicketRedisStore.consumeUploadTicket (GETDEL)"}
    GETDEL -->|"Null (miss)"| COMMITTED{"UPLOAD_TICKET_COMMITTED == bucket/key?"}
    COMMITTED -->|"Yes"| IDEM["Ignore duplicate webhook delivery (keep MinIO object)"]
    COMMITTED -->|"No"| DEL2["Delete expired/replayed object from MinIO"]
    GETDEL -->|"Hit"| MATCH{"bucket, objectKey, metaType match ticket?"}
    MATCH -->|"No"| DEL3["Delete tampered object from MinIO"]
    MATCH -->|"Yes"| MARK["markUploadCommitted(ticketId, bucket/key) [24h]"]
    MARK --> WRITER{"AccessGuard.requireTeamWriter(userId, teamId)"}
    WRITER -->|"Throws 403/404"| COMP["unmarkUploadCommitted + Delete MinIO object"]
    WRITER -->|"Pass"| PRIOR{"findDeletedByTeamIdAndEmojiName present?"}
    PRIOR -->|"Yes"| HARDDEL["Hard-delete old DELETED row + flush()"]
    PRIOR -->|"No"| INSERT["Insert new CustomEmoji(status='DEFAULT')"]
    HARDDEL --> INSERT
    INSERT -->|"DataIntegrityViolationException (active race)"| COMP
    INSERT -->|"DB Commit OK"| AFTER["afterCommit: DEL TEAM_EMOJIS + Broadcast CREATE_EMOJI"]
```

---

## 5. Edge Cases & Error Handling

| Scenario | Trigger / Condition | Rule Ref | HTTP / WS Status | Error Code | Exact Message & System Behavior |
| :--- | :--- | :---: | :---: | :--- | :--- |
| Missing/blank `type` in upload policy | `PublicUploadPolicyRequest.type` is null or whitespace | `BR-EMJ-02` | `400 Bad Request` | `VALIDATION_ERROR` | `"Upload type is required"` (via `@Valid` / `GlobalExceptionHandler`) |
| Unsupported public upload `type` | `type` != `USER_AVATAR` and != `SERVER_EMOJI` | `BR-EMJ-02` | `400 Bad Request` | `VALIDATION_ERROR` | `"Unsupported public upload type: {type}"` |
| Missing `teamId` or invalid `emojiName` | `teamId == null`, `emojiName == null`, or fails `^[A-Za-z0-9_-]{1,64}$` | `BR-EMJ-02` | `400 Bad Request` | `VALIDATION_ERROR` | `"Valid teamId and emojiName (1-64 chars: A-Z, a-z, 0-9, _, -) are required"` |
| Invalid `teamId <= 0` on REST endpoint | `teamId <= 0` in `GET`/`DELETE` or upload policy | `BR-EMJ-04` | `400 Bad Request` | `VALIDATION_ERROR` | `"Valid team ID is required"` |
| Missing/invalid `X-User-Id` | `X-User-Id` header missing (MVC binding) or `<= 0` / unknown user | `BR-EMJ-04` | `400` / `401` | `VALIDATION_ERROR` / `UNAUTHORIZED` | Missing header: `400`; `userId <= 0`: `401` `"User authentication is required"`; unknown user on policy issue: `401` `"User does not exist"` |
| Blocked caller account on policy issue | User status in `{BANNED, DELETED, SUSPENDED, INACTIVE}` | `BR-EMJ-04` | `403 Forbidden` | `FORBIDDEN` | `"User account is blocked or deleted"` |
| Non-member / `PENDING` / `DELETED` member | Caller has no `ACTIVE` membership in `teamId` | `BR-EMJ-04` | `403 Forbidden` | `FORBIDDEN` | `"You are not a member of this team"` / `"Your membership is pending approval"` / `"You are not an active member of this team"` |
| `READER` attempts create or delete | Active member with `TeamRole.READER` calls upload policy, webhook commit, or `DELETE` | `BR-EMJ-04` | `403 Forbidden` | `FORBIDDEN` | `"Readers do not have write permission"` |
| Team missing or soft-deleted | `teamId` does not exist or `team.status == DELETED` | `BR-EMJ-04` | `404 Not Found` | `NOT_FOUND` | `"Team not found"` |
| Active emoji name already exists (upfront) | Active (`status <> 'DELETED'`) emoji with same `(teamId, emojiName)` exists during policy request | `BR-EMJ-05` | `409 Conflict` | `CONFLICT` | `"Emoji name already exists in this team"` (no S3 policy or ticket minted) |
| Reuse of a previously soft-deleted emoji name | Prior row exists with `status == 'DELETED'` for `(teamId, emojiName)` | `BR-EMJ-09` | `200 OK` (policy & webhook) | — | Upfront check allows policy; `EmojiService.createEmoji` hard-deletes + flushes old row before inserting new Snowflake row |
| Concurrent race creating same active emoji name | Two valid upload tickets race for the same `emojiName` | `BR-EMJ-10` | `200 OK` (webhook) | — | Second `save()` hits `uk_team_emoji_name` (`DataIntegrityViolationException`); `MinioWebhookService` catches, calls `unmarkUploadCommitted(ticketId)`, and deletes losing MinIO object |
| User demoted/kicked between policy issue & upload | Membership revoked or downgraded to `READER` before MinIO upload completes | `BR-EMJ-04`, `BR-EMJ-10` | `200 OK` (webhook) | — | `EmojiService.createEmoji` throws `AppException(FORBIDDEN)`; `MinioWebhookService` rolls back committed marker and deletes MinIO object |
| Delete non-existent or already-deleted emoji | `findActiveByTeamIdAndEmojiName` returns empty | `BR-EMJ-12` | `404 Not Found` | `NOT_FOUND` | `"Emoji not found"` (`IdempotencyInterceptor` deletes `IK_LOG` on `>= 400`) |
| Missing `X-Idempotency-Key` on `DELETE` | Header absent or blank on `@Idempotent` endpoint | `BR-EMJ-16` | `400 Bad Request` | Plain text | `"Missing X-Idempotency-Key header"` (written directly by `IdempotencyInterceptor`) |
| Concurrent duplicate `DELETE` with same key | `IK_LOG` currently holds `"STARTED"` | `BR-EMJ-16` | `409 Conflict` | Plain text | `"Request is already in progress"` |
| Replayed `DELETE` after success | `IK_LOG` holds `"204"` | `BR-EMJ-16` | `204 No Content` | — | Short-circuited by `IdempotencyInterceptor` without re-executing `EmojiService` |
| Unauthorized MinIO webhook | Missing or wrong `Authorization: Bearer ...` header | `BR-EMJ-06` | `401 Unauthorized` | Plain text | `"Unauthorized"` (checked via constant-time `MessageDigest.isEqual`) |
| Duplicate MinIO webhook retry | MinIO retries delivery after `UPLOAD_TICKET` was consumed on attempt #1 | `BR-EMJ-07` | `200 OK` | — | `UPLOAD_TICKET_COMMITTED` matches `bucket/key`; logged and ignored without deleting MinIO file |
| Expired, missing, or tampered upload ticket | `GETDEL` misses (not committed) or `bucket`/`objectKey`/`metaType` differs from ticket | `BR-EMJ-07`, `BR-EMJ-08` | `200 OK` (webhook) | — | Logged as warning and unauthorized object immediately removed from MinIO |
| Malformed percent-encoding in MinIO object key | E.g. `100%ZZ.webp` throws `IllegalArgumentException` in `URLDecoder.decode` | `BR-EMJ-06` | `200 OK` (webhook) | — | Record safely skipped with warning log instead of causing webhook HTTP 500 retry storms |
| Path traversal or malformed `objectName` on download URL | `objectName` blank, contains `..`, `\`, `//`, or only `/` | `BR-EMJ-15` | `400 Bad Request` | `VALIDATION_ERROR` | `"Invalid objectName"` |
| Redis unavailable / Circuit Breaker open | `RedisOperationGuard` trips after `5` consecutive Redis failures (`15,000 ms` open window) | `BR-EMJ-16` | `200 OK` / `204 No Content` | — | Reads (`findTeamEmojis`) fail open to MySQL; cache population (`cacheTeamEmojis`) skips write; invalidations (`evictTeamEmojis`, `evictEmoji`) are queued into `RedisRetryManager` (`5,000` capacity, `3` retries every `5s`). Note: `TicketRedisStore` (`UPLOAD_TICKET`, `IK_LOG`) is intentionally **fail-closed** (`500 INTERNAL_ERROR` if Redis is down). |
| MinIO deletion failure after emoji soft-delete | MinIO network error during `publicStorageUploader.deleteObject` | `BR-EMJ-12` | `204 No Content` | — | `deleteObject` logs a warning and swallows the exception so the already-committed DB soft-delete and Redis eviction remain unaffected |
