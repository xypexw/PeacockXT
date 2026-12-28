# Module: Object Storage & MinIO Webhook (`Storage`)

> **Scope:** Zero-Trust direct client-to-MinIO uploads via HMAC-signed S3 `PostPolicy` forms, single-use fail-closed Redis upload tickets (`UPLOAD_TICKET`), constant-time-authenticated MinIO `s3:ObjectCreated:*` webhook verification with 24-hour idempotent retry protection (`UPLOAD_TICKET_COMMITTED`) and compensating object deletion, public asset lifecycle (`USER_AVATAR`, `SERVER_EMOJI`), and anti-N+1 IDOR-protected private presigned downloads (`MESSAGE_FILE`, `DM_FILE`, `COMMENT_FILE`).

| Layer | Class | Responsibility |
| :--- | :--- | :--- |
| Public Controller | `controller/PublicStorageController.java` | `/api/v1/public-storage` upload policy (`PublicUploadPolicyRequest`) and anonymous public download URL |
| Private Controller | `controller/PrivateStorageController.java` | `/api/v1/private-storage` upload policy (`PrivateUploadPolicyRequest`), single download URL, and batch download URLs (`BatchDownloadRequest`) |
| Webhook Controller | `controller/MinioWebhookController.java` | Internal `POST /api/minio/webhook` with constant-time `Bearer` secret check (`MessageDigest.isEqual`) |
| Storage Services | `service/storage/PublicStorageService.java`, `PrivateStorageService.java` | Authz via `AccessGuard`, reply-target validation, filename sanitization, scoped object key minting, `CacheUploadTicket` persistence, and private object path parsing |
| Webhook Service | `service/storage/MinioWebhookService.java` | Event filtering, safe `URLDecoder`, atomic `GETDEL` ticket consumption, `UPLOAD_TICKET_COMMITTED` retry guard, triple-binding validation, domain dispatch, and compensating MinIO `removeObject` |
| Domain Commit & Cleanup | `service/storage/AvatarService.java`, `EmojiService.java`, `CreateMessageService`, `CreateDirectMessageService`, `CreateCommentService` | Transactional DB persistence, cache eviction/indexing, RabbitMQ/WS broadcasts, and old public asset deletion |
| S3 Uploaders | `infrastructure/storage/PublicStorageUploader.java`, `PrivateStorageUploader.java` | Local HMAC-SHA256 `PostPolicy` builder, MIME validation & XSS/XML blocklist, public/presigned GET URL builder & base-URL rewriter, internal `deleteObject` |
| Ticket Store | `infrastructure/cache/TicketRedisStore.java`, `infrastructure/cache/models/CacheUploadTicket.java`, `infrastructure/constants/RedisKey.java` | Fail-closed Redis lifecycle for `UPLOAD_TICKET` (`GETDEL`) and `UPLOAD_TICKET_COMMITTED` (`24h`) |
| Configuration & DTOs | `configuration/MinioConfig.java`, `UploadPolicyResponse.java`, `BatchDownloadRequest.java` | `MinioClient` bean pinned to `minio.region` (`us-east-1`), separated `{ uploadUrl, fields }` policy contract, and batch request DTO |

---

## 1. Overview & Actors

The `Storage` module decouples binary file transfer from the Spring Boot application JVM by orchestrating a Zero-Trust three-step upload flow: (1) backend authorization + locked S3 `PostPolicy` & Redis ticket issuance, (2) direct `multipart/form-data` upload from the client to MinIO (proxied via APISIX), and (3) asynchronous MinIO webhook notification back to the backend to commit domain metadata in MySQL, update caches, and broadcast realtime events. Every unauthorized, tampered, expired, or persistence-failed object is automatically purged from MinIO.

**Authorized Actors:**
- **Anonymous Clients:** Allowed to request stable public download URLs (`GET /api/v1/public-storage/download-url`) for assets in `peacock-bucket-public`.
- **Active Authenticated Users (`AccessGuard.requireActiveCaller`):** Allowed to request `USER_AVATAR` upload policies.
- **Active Team Writers (non-`READER` via `requireTeamWriter` / `requireChannelAccess(..., true)` / `requirePostAccess(..., true)`):** Allowed to request upload policies for `SERVER_EMOJI`, `MESSAGE_FILE`, and `COMMENT_FILE`.
- **Active Team Members & Private Session Participants (`requireBatchResourceAccess` / `requireSessionParticipant`):** Allowed to request `DM_FILE` upload policies (session participants only) and download private objects (`GET /download-url`, `POST /batch-download-urls`) strictly within their authorized channels, posts, or 1-on-1 sessions.
- **Automated System Actors:** **MinIO Notification Service** calls `POST /api/minio/webhook` internally with `Authorization: Bearer ${minio.webhook-secret}` (blocked externally at APISIX); **`RedisRetryManager`** (`@Scheduled(fixedDelay = 5_000)`) retries failed post-commit cache evictions and superseded avatar/emoji deletions triggered by `AvatarService` and `EmojiService`.

### REST API Inventory

| Method | Path | `@Idempotent` | Required Headers | Allowed Actors | Request DTO / Query & Constraints | Success Response |
| :--- | :--- | :---: | :--- | :--- | :--- | :--- |
| `POST` | `/api/v1/public-storage/upload-policy` | No *(ticket-scoped)* | `X-User-Id` | Active user (`USER_AVATAR`) or Active team writer (`SERVER_EMOJI`) | `@Valid PublicUploadPolicyRequest`: `type` (`@NotBlank`: `USER_AVATAR` \| `SERVER_EMOJI`), `teamId` (required for emoji), `emojiName` (`^[A-Za-z0-9_-]{1,64}$` for emoji) | `200 OK` -> `UploadPolicyResponse(uploadUrl, fields)` |
| `GET` | `/api/v1/public-storage/download-url` | No | None | Anonymous / Public | Query `@RequestParam String objectName` (no `..`, `\`, blank, or `//`) | `200 OK` -> `{"url": "<publicBaseUrl>/<publicBucket>/<cleanKey>"}` |
| `POST` | `/api/v1/private-storage/upload-policy` | No *(ticket-scoped)* | `X-User-Id` *(optional `X-Membership-Id` stored on ticket, not used for authz)* | Active channel writer (`MESSAGE_FILE`), session participant (`DM_FILE`), or post writer (`COMMENT_FILE`) | `@Valid PrivateUploadPolicyRequest`: `type` (`@NotBlank`), `fileName` (`@NotBlank`), `contentType` (`@NotBlank`), `channelId`?, `sessionId`?, `postId`?, `replyToId`?, `caption`? | `200 OK` -> `UploadPolicyResponse(uploadUrl, fields)` |
| `GET` | `/api/v1/private-storage/download-url` | No | `X-User-Id` *(optional `X-Membership-Id` ignored)* | Authorized channel/post team member or session participant | Query `@RequestParam String objectName` (`channels\|posts\|sessions/{id}/{file}`) | `200 OK` -> `{"url": "<presignedGetUrl>"}` *(expires in 10 min)* |
| `POST` | `/api/v1/private-storage/batch-download-urls` | No | `X-User-Id` *(optional `X-Membership-Id` ignored)* | Authorized members/participants across all requested object scopes | `@Valid BatchDownloadRequest`: `objectNames` (`@NotEmpty`; max `100` unique keys -> `> 100` returns `413 PAYLOAD_TOO_LARGE`) | `200 OK` -> `Map<String, String>` (`objectName -> presignedUrl`, or `""` on per-key signing error) |
| `POST` | `/api/minio/webhook` | No *(uses `UPLOAD_TICKET` + `UPLOAD_TICKET_COMMITTED`)* | `Authorization: Bearer <webhookSecret>` | MinIO Notification Service (internal network only) | Raw S3 Event `JsonNode` (`Records[]`) | `200 OK` plain text `"Received"` *(or `401` `"Unauthorized"`)* |

---

## 2. States, Roles & Glossary

### Bucket Isolation, Upload Types & Policy Constraints

| Upload Type | Bucket | Object Key Pattern | Allowed MIME | Size Range | `PostPolicy` Exp | `UPLOAD_TICKET` TTL | Domain Commit Target & Realtime Event |
| :--- | :--- | :--- | :--- | :---: | :---: | :---: | :--- |
| `USER_AVATAR` | `peacock-bucket-public` | `avatars/{userId}/{fileUuid}.webp` | Strictly `image/webp` | `1 B .. 5 MB` | `30 min` | `35 min` | `AvatarService.updateAvatarLink` (updates `user.avatar_url`, evicts `USER_PROFILE`, deletes old `avatars/*`) |
| `SERVER_EMOJI` | `peacock-bucket-public` | `emojis/{teamId}/{fileUuid}.webp` | Strictly `image/webp` | `1 B .. 1 MB` | `30 min` | `35 min` | `EmojiService.createEmoji` (purges prior soft-deleted duplicate, inserts `custom_emoji`, evicts `TEAM_EMOJIS`, emits `CREATE_EMOJI` -> `/topic/team.{teamId}`) |
| `MESSAGE_FILE` | `peacock-bucket-private` | `channels/{channelId}/{fileUuid}_{safeFileName}` | Safe `type/subtype` (non-XSS/non-XML) | `1 B .. 50 MB` | `10 min` | `15 min` | `CreateMessageService.createMessage` (JSON attachment -> `MESSAGE_DATA` + `CHANNEL_MSG_INDEX`, emits `CREATE_MESSAGE` -> `/topic/channel.{channelId}`) |
| `DM_FILE` | `peacock-bucket-private` | `sessions/{sessionId}/{fileUuid}_{safeFileName}` | Safe `type/subtype` (non-XSS/non-XML) | `1 B .. 50 MB` | `10 min` | `15 min` | `CreateDirectMessageService.createDirectMessage` (JSON attachment -> `DIRECT_MESSAGE_DATA` + `SESSION_MSG_INDEX`, emits `CREATE_PRIVATE_MESSAGE` -> `/topic/session.{sessionId}`) |
| `COMMENT_FILE` | `peacock-bucket-private` | `posts/{postId}/{fileUuid}_{safeFileName}` | Safe `type/subtype` (non-XSS/non-XML) | `1 B .. 50 MB` | `10 min` | `15 min` | `CreateCommentService.createComment` (JSON attachment -> `COMMENT_DATA` + `POST_COMMENT_INDEX`, emits `CREATE_COMMENT` -> `/topic/post.{postId}`) |

### Upload Ticket & MinIO Object State Lifecycle

```mermaid
stateDiagram-v2
    [*] --> POLICY_ISSUED : POST /upload-policy (Ticket Saved in Redis, TTL 35m or 15m)
    POLICY_ISSUED --> EXPIRED_UNUSED : Ticket TTL Elapses Before Upload
    POLICY_ISSUED --> UPLOADED_TO_MINIO : Client Direct POST multipart/form-data to MinIO (204)
    UPLOADED_TO_MINIO --> REJECTED_PURGED : Webhook Missing Ticket / Expired Ticket / Triple-Binding Mismatch -> MinIO removeObject
    UPLOADED_TO_MINIO --> COMMITTING : Webhook Atomic GETDEL Succeeds & markUploadCommitted (24h)
    COMMITTING --> COMMITTED : Domain Service DB Commit + Cache Sync + Realtime Event
    COMMITTING --> COMPENSATED_PURGED : Domain Service Throws -> unmarkUploadCommitted + MinIO removeObject
    COMMITTED --> COMMITTED : Duplicate Webhook Retry Matches UPLOAD_TICKET_COMMITTED (Ignored Safely)
    COMMITTED --> SUPERSEDED_CLEANED : Newer Avatar/Emoji Replaces or User Deletes Asset -> afterCommit removeObject
    EXPIRED_UNUSED --> [*]
    REJECTED_PURGED --> [*]
    COMPENSATED_PURGED --> [*]
    SUPERSEDED_CLEANED --> [*]
```

### Redis Keyspace & Domain Glossary

| Term / `RedisKey` | Pattern / Config | Type / Storage | Base TTL | Store / Component | Details & Fields |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `RedisKey.UPLOAD_TICKET` | `peacockxt:upload:ticket:{ticketId}` | `VALUE` (JSON) | `35 min` (Public) / `15 min` (Private), no jitter | `TicketRedisStore` (**fail-closed**, `stringRedisTemplate`) | Stores `CacheUploadTicket` record (15 fields): `(ticketId, bucket, objectKey, type, userId, membershipId, teamId, emojiName, channelId, sessionId, postId, replyToId, fileName, caption, contentType)`. Consumed once via atomic `GETDEL` (`consumeUploadTicket`). |
| `RedisKey.UPLOAD_TICKET_COMMITTED` | `peacockxt:upload:ticket:{ticketId}:committed` | `VALUE` (`String`) | `24 hours` (no jitter) | `TicketRedisStore` (**fail-closed**, `stringRedisTemplate`) | Stores canonical `"{bucket}/{objectKey}"` written before DB dispatch (`markUploadCommitted`) to distinguish legitimate MinIO webhook retries from replayed/tampered uploads; rolled back via `unmarkUploadCommitted` on persistence error. |
| `UploadPolicyResponse` | Response Record | JSON | Policy-bound | `dto/response/UploadPolicyResponse.java` | `{ "uploadUrl": "<publicBaseUrl>/<bucket>", "fields": { "key", "Content-Type", "x-amz-meta-type", "x-amz-meta-ticket", "policy", "x-amz-signature", ... } }`. Keeps `uploadUrl` separate from `fields` so clients submit `fields` verbatim without MinIO `403 Extra input fields`. |
| Attachment JSON Payload | Stored in `content` column | JSON String | Persistent | `MinioWebhookService.buildFileContentJson` | `{ "type": "pdf"|"image"|"video"|"audio"|"file", "contentPayload": caption_or_fileName, "fileKey": objectKey, "fileName": safeFileName, "mimeType": contentType, "fileSize": bytes }`. |
| `MinioConfig` | `minio.endpoint`, `minio.region` (`us-east-1`), `minio.public-base-url`, `minio.webhook-secret` | Config Bean | App startup | `configuration/MinioConfig.java` | Pins region to avoid network region-discovery calls during local HMAC signing; `PrivateStorageUploader.rewriteToPublicBaseUrl` rewrites internal `minio.endpoint` prefix to `minio.public-base-url`. |

---

## 3. Main Flows (Happy Paths)

### 3.1 Public Asset Upload & Commit (`USER_AVATAR` / `SERVER_EMOJI`)

```mermaid
sequenceDiagram
    participant Client as Client (Web / Mobile)
    participant PubCtrl as PublicStorageController
    participant PubSvc as PublicStorageService
    participant Guard as AccessGuard
    participant Ticket as TicketRedisStore
    participant MinIO as MinIO (peacock-bucket-public)
    participant WHCtrl as MinioWebhookController
    participant WHSvc as MinioWebhookService
    participant Domain as AvatarService / EmojiService

    Client->>PubCtrl: POST /api/v1/public-storage/upload-policy (type, teamId?, emojiName?)
    PubCtrl->>PubSvc: createUploadPolicy(userId, type, teamId, emojiName)
    PubSvc->>Guard: requireActiveCaller (and requireTeamWriter + emoji uniqueness for SERVER_EMOJI)
    PubSvc->>PubSvc: Build locked PostPolicy (image/webp, 5MB or 1MB, 30m exp, x-amz-meta-type & ticket)
    PubSvc->>Ticket: saveUploadTicket(CacheUploadTicket, 35 min)
    PubSvc-->>Client: 200 OK UploadPolicyResponse(uploadUrl, fields)

    Client->>MinIO: POST /peacock-bucket-public (multipart/form-data: fields verbatim + .webp file)
    Note over MinIO: Enforces exact key, image/webp, metadata & size cap
    MinIO-->>Client: 204 No Content

    MinIO->>WHCtrl: Internal POST /api/minio/webhook (Authorization: Bearer webhookSecret)
    WHCtrl->>WHCtrl: Constant-time MessageDigest.isEqual check
    WHCtrl->>WHSvc: processEventPayload(payload)
    WHSvc->>Ticket: Atomic GETDEL UPLOAD_TICKET(ticketId)
    WHSvc->>WHSvc: Verify actualBucket, decoded objectKey & metaType match ticket
    WHSvc->>Ticket: markUploadCommitted(ticketId, actualBucket/objectKey, 24h)
    alt USER_AVATAR
        WHSvc->>Domain: avatarService.updateAvatarLink(objectKey, userId)
        Note over Domain: DB update -> afterCommit: evict USER_PROFILE & delete old avatars/*
    else SERVER_EMOJI
        WHSvc->>Domain: emojiService.createEmoji(teamId, userId, emojiName, objectKey)
        Note over Domain: Purge old DELETED row -> DB insert -> afterCommit: evict TEAM_EMOJIS & emit CREATE_EMOJI
    end
    WHCtrl-->>MinIO: 200 OK "Received"
```

1. `PublicStorageService.createUploadPolicy` authenticates the caller (`requireActiveCaller`) and, for `SERVER_EMOJI`, additionally enforces `requireTeamWriter(userId, teamId)`, validates `emojiName` against `^[A-Za-z0-9_-]{1,64}$`, and rejects duplicate active names (`409 CONFLICT`).
2. `PublicStorageUploader` locally signs an S3 `PostPolicy` (`30 min` expiry) locking `key`, `Content-Type = image/webp`, `x-amz-meta-type`, `x-amz-meta-ticket`, and `content-length-range` (`1..5MB` avatar, `1..1MB` emoji).
3. `CacheUploadTicket` is saved to fail-closed `TicketRedisStore` with a `35 min` TTL (5-minute buffer beyond policy expiry so in-flight uploads finish webhook delivery cleanly).
4. After the client posts directly to MinIO, MinIO invokes `POST /api/minio/webhook` with the shared Bearer token.
5. `MinioWebhookService` atomically consumes the ticket via `GETDEL`, verifies triple binding, marks `UPLOAD_TICKET_COMMITTED` (`24h`), and commits via `AvatarService` (evicting `USER_PROFILE` and deleting superseded `avatars/*` after commit) or `EmojiService` (purging any soft-deleted namesake row, inserting `CustomEmoji`, evicting `TEAM_EMOJIS`, and publishing `CREATE_EMOJI` to `/topic/team.{teamId}`).

### 3.2 Private Attachment Upload & Commit (`MESSAGE_FILE` / `DM_FILE` / `COMMENT_FILE`)

```mermaid
sequenceDiagram
    participant Client as Client (Web / Mobile)
    participant PrivCtrl as PrivateStorageController
    participant PrivSvc as PrivateStorageService
    participant Guard as AccessGuard & Providers
    participant Up as PrivateStorageUploader
    participant Ticket as TicketRedisStore
    participant MinIO as MinIO (peacock-bucket-private)
    participant WHSvc as MinioWebhookService
    participant DomSvc as CreateMessage / CreateDM / CreateComment

    Client->>PrivCtrl: POST /api/v1/private-storage/upload-policy (type, fileName, contentType, scopeId, replyToId?, caption?)
    PrivCtrl->>PrivSvc: createUploadPolicy(...)
    PrivSvc->>PrivSvc: sanitizeFileName(fileName) -> strip path, clean chars, max 80 trailing chars
    PrivSvc->>Guard: requireChannelAccess(write) / requireSessionParticipant / requirePostAccess(write) + validate replyToId
    PrivSvc->>Up: getUploadPolicy(objectKey, type, ticketId, contentType)
    Up->>Up: Validate MIME syntax & reject XSS/XML/+xml -> sign PostPolicy (10m exp, max 50MB)
    PrivSvc->>Ticket: saveUploadTicket(CacheUploadTicket with normalized Content-Type, 15 min)
    PrivSvc-->>Client: 200 OK UploadPolicyResponse(uploadUrl, fields)

    Client->>MinIO: POST /peacock-bucket-private (multipart/form-data: fields verbatim + file)
    MinIO-->>Client: 204 No Content

    MinIO->>WHSvc: Authenticated POST /api/minio/webhook (s3:ObjectCreated:*)
    WHSvc->>Ticket: Atomic GETDEL UPLOAD_TICKET -> verify triple binding -> markUploadCommitted (24h)
    WHSvc->>WHSvc: buildFileContentJson(type=pdf/image/video/audio/file, contentPayload, fileKey, fileName, mimeType, fileSize)
    WHSvc->>DomSvc: createMessage / createDirectMessage / createComment (JSON content, replyToId)
    Note over DomSvc: Re-checks AccessGuard -> DB commit -> afterCommit: Redis cache+ZSet index & RabbitMQ WS event
    WHSvc-->>MinIO: 200 OK "Received"
```

1. `PrivateStorageService.createUploadPolicy` sanitizes `fileName` (stripping directory separators, cleaning special characters to `_`, collapsing `..`, and retaining the trailing `80` characters so file extensions survive truncation).
2. Depending on `type`, it enforces write/participant authorization via `AccessGuard` and validates optional `replyToId` against the target `MessageProvider` / `DirectMessageProvider` / `CommentProvider` (same scope, and not `DELETED` for DM/Comment replies).
3. `PrivateStorageUploader` normalizes and validates `contentType` against strict MIME syntax and the XSS/XML/`+xml` blocklist, signs a `10 min` / `50 MB` `PostPolicy`, and `PrivateStorageService` persists `CacheUploadTicket` with a `15 min` TTL.
4. Upon MinIO upload completion, `MinioWebhookService` constructs the canonical JSON attachment payload (mapping MIME to `pdf`, `image`, `video`, `audio`, or `file`, using `caption` if non-blank else `fileName` for `contentPayload`) and dispatches to `CreateMessageService`, `CreateDirectMessageService`, or `CreateCommentService`.
5. The downstream domain service re-verifies `AccessGuard`, persists the row in MySQL, updates Redis entity + ZSet index, and publishes `CREATE_MESSAGE` / `CREATE_PRIVATE_MESSAGE` / `CREATE_COMMENT` to RabbitMQ/WebSocket after commit.

### 3.3 Zero-Trust Private Batch Download & Anti-N+1 Authorization

```mermaid
flowchart TD
    Req["POST /api/v1/private-storage/batch-download-urls (or GET /download-url)"] --> Dedup["LinkedHashSet dedup on objectNames"]
    Dedup --> Limit{"uniqueKeys.size() > 100?"}
    Limit -->|"Yes"| E413["413 PAYLOAD_TOO_LARGE: The number of objects exceeds the allowed limit (100)"]
    Limit -->|"No"| ParseLoop["For each objectName: reject null/blank, leading '/', '..', or '\\'"]
    ParseLoop --> Split["Split into 3 parts: scopeType / scopeId / filePart"]
    Split --> Group{"scopeType?"}
    Group -->|"channels"| AddCh["Add Long scopeId to channelIds Set"]
    Group -->|"posts"| AddPo["Add Long scopeId to postIds Set"]
    Group -->|"sessions"| AddSe["Add Long scopeId to sessionIds Set"]
    Group -->|"Other"| E400["400 VALIDATION_ERROR: Unauthorized private object prefix"]

    AddCh --> BatchGuard["AccessGuard.requireBatchResourceAccess(userId, channelIds, postIds, sessionIds)"]
    AddPo --> BatchGuard
    AddSe --> BatchGuard

    BatchGuard --> Hydrate["Batch MGET Channels, Posts, Sessions (+ at most 1 SQL IN per miss type)"]
    Hydrate --> TeamCheck["Collect unique teamIds -> verify ACTIVE teams + single USER_MBS check (fallback detailed 403)"]
    TeamCheck --> SessCheck["Verify caller is connectorId or receiverId for every sessionId"]
    SessCheck --> Sign["PrivateStorageUploader.getBatchDownloadUrls: sequential local HMAC presigned GET (10m TTL)"]
    Sign --> Rewrite["rewriteToPublicBaseUrl: replace internal minio.endpoint with minio.public-base-url"]
    Rewrite --> Out["200 OK Map of objectName to presignedUrl (empty string on individual signing exception)"]
```

1. `PrivateStorageService.getBatchDownloadUrls` deduplicates `objectNames` via `LinkedHashSet` and rejects `> 100` unique keys with `413 PAYLOAD_TOO_LARGE`.
2. Every `objectName` is strictly validated against path traversal (`..`, `\`, leading `/`) and parsed into `{channels|posts|sessions}/{Long scopeId}/{file}`, grouping IDs into deduplicated scope sets.
3. `AccessGuard.requireBatchResourceAccess` performs zero-N+1 authorization: 1 `MGET` (+ at most 1 SQL `IN` on miss) per resource type, deduplicated team membership verification via `membershipProvider.getActiveTeamIdsOfUser(userId)` (with single-team fallback for exact `PENDING`/non-member error messaging), and participant verification for every `sessionId`.
4. `PrivateStorageUploader.getBatchDownloadUrls` generates 10-minute presigned `GET` URLs sequentially via local HMAC signing (avoiding `ForkJoinPool.commonPool()` contention), rewrites the internal `minio.endpoint` host to `minio.public-base-url`, and maps any isolated per-key signing error to `""` without failing the whole batch.

### 3.4 Webhook Idempotent Retry & Persistence Failure Compensation

```mermaid
sequenceDiagram
    participant MinIO as MinIO Notification Service
    participant WHSvc as MinioWebhookService
    participant Ticket as TicketRedisStore
    participant Domain as Domain Service (MySQL)

    rect rgb(235, 248, 240)
        Note over MinIO,Domain: Case A - Duplicate MinIO Webhook Retry After Delivery #1 Succeeded
        MinIO->>WHSvc: Retry POST /api/minio/webhook (same ticketId, bucket, objectKey)
        WHSvc->>Ticket: consumeUploadTicket(ticketId) [GETDEL -> returns null]
        WHSvc->>Ticket: findCommittedUploadObject(ticketId) [GET UPLOAD_TICKET_COMMITTED]
        Ticket-->>WHSvc: Matches "{actualBucket}/{objectKey}"
        WHSvc-->>MinIO: Ignore idempotently & preserve MinIO object (200 OK "Received")
    end

    rect rgb(255, 240, 240)
        Note over MinIO,Domain: Case B - Domain DB Persistence Fails After Ticket Consumed
        MinIO->>WHSvc: POST /api/minio/webhook (valid ticketId)
        WHSvc->>Ticket: consumeUploadTicket(ticketId) [GETDEL -> CacheUploadTicket]
        WHSvc->>Ticket: markUploadCommitted(ticketId, actualObjectRef, 24h)
        WHSvc->>Domain: dispatchByType(...) -> Throws Exception (e.g., team deleted / revoked role / DB error)
        WHSvc->>Ticket: unmarkUploadCommitted(ticketId) [DEL committed marker]
        WHSvc->>MinIO: minioClient.removeObject(actualBucket, objectKey) [Compensating cleanup]
        WHSvc-->>MinIO: 200 OK "Received" (prevents useless infinite MinIO retries)
    end
```

1. **Duplicate Delivery Guard:** Because MinIO delivers webhook notifications with at-least-once semantics, a network timeout after Delivery #1 may cause Delivery #2 to arrive after `UPLOAD_TICKET` has already been atomically deleted by `GETDEL`.
2. When `consumeUploadTicket` returns `null`, `MinioWebhookService` checks `UPLOAD_TICKET_COMMITTED`; if the stored string equals `"{actualBucket}/{objectKey}"`, the duplicate webhook is ignored safely and the committed MinIO object is **never deleted**.
3. **Failure Compensation:** Because `markUploadCommitted` executes *before* `dispatchByType`, if domain persistence throws any exception (for instance, the user was kicked from the team or the channel was deleted between policy issuance and upload completion), the `catch` block immediately deletes the committed marker (`unmarkUploadCommitted`) and deletes the orphaned file from MinIO (`removeObject`).

---

## 4. Business Rules

### MinIO Webhook Record Verification & Security Decision Tree

```mermaid
flowchart TD
    In["POST /api/minio/webhook (Authorization Header, JsonNode payload)"] --> Auth{"Constant-time Bearer == minio.webhook-secret?"}
    Auth -->|"No (or secret blank)"| E401["401 Unauthorized: 'Unauthorized'"]
    Auth -->|"Yes"| Recs{"payload.Records non-empty array?"}
    Recs -->|"No"| Done["200 OK: 'Received'"]
    Recs -->|"Yes"| Ev{"eventName startsWith 's3:ObjectCreated:'?"}
    Ev -->|"No"| Skip["Skip record"]
    Ev -->|"Yes"| Bkt{"Bucket is publicBucket or privateBucket & key non-blank?"}
    Bkt -->|"No"| Skip
    Bkt -->|"Yes"| Dec["URLDecoder.decode(rawKey, UTF-8)"]
    Dec -->|"IllegalArgumentException"| SkipMal["Log warning & skip record (avoid HTTP 500 loop)"]
    Dec -->|"Decoded objectKey"| Meta["Extract x-amz-meta-ticket (or ticket) & x-amz-meta-type (or type) case-insensitively"]
    Meta --> HasTkt{"ticketId blank?"}
    HasTkt -->|"Yes"| Seed{"bucket == publicBucket && !objectKey.contains('/')?"}
    Seed -->|"Yes (root seeded asset)"| Skip
    Seed -->|"No (junk upload)"| DelObj["minioClient.removeObject(bucket, objectKey)"]
    HasTkt -->|"No"| GetDel["TicketRedisStore.consumeUploadTicket(ticketId) - Atomic GETDEL"]

    GetDel -->|"null"| CmtChk{"UPLOAD_TICKET_COMMITTED == actualBucket + '/' + objectKey?"}
    CmtChk -->|"Yes (duplicate retry)"| Skip
    CmtChk -->|"No (expired / corrupted / tampered replay)"| DelObj

    GetDel -->|"CacheUploadTicket"| Bind{"bucket == ticket.bucket && key == ticket.objectKey && metaType.equalsIgnoreCase(ticket.type)?"}
    Bind -->|"No (tampered mismatch)"| DelObj
    Bind -->|"Yes"| Mark["markUploadCommitted(ticketId, actualObjectRef, 24h)"]
    Mark --> Disp["dispatchByType(Avatar / Emoji / Message / DM / Comment)"]
    Disp -->|"Success"| Done
    Disp -->|"Exception"| Rollback["unmarkUploadCommitted(ticketId) -> minioClient.removeObject(bucket, objectKey)"] --> Done
```

### Numbered Business Rules (`BR-STR-*`)

- **BR-STR-01 (Strict Bucket & Type Segregation):** Public uploads accept only `USER_AVATAR` and `SERVER_EMOJI` into `peacock-bucket-public`; private uploads accept only `MESSAGE_FILE`, `DM_FILE`, and `COMMENT_FILE` into `peacock-bucket-private`. Unsupported types fail with `400 VALIDATION_ERROR` (`"Unsupported public upload type: ..."` / `"Unsupported private upload type: ..."`).
- **BR-STR-02 (Public WebP-Only & Size Limits):** `PublicStorageUploader` locks `Content-Type` to `image/webp` and `content-length-range` to `1 B .. 5 MB` (`USER_AVATAR`) or `1 B .. 1 MB` (`SERVER_EMOJI`), with a `30 min` `PostPolicy` expiration and `35 min` `UPLOAD_TICKET` TTL.
- **BR-STR-03 (Custom Emoji Naming & Duplicate Prevention):** `SERVER_EMOJI` requires non-null `teamId`, `emojiName` matching `^[A-Za-z0-9_-]{1,64}$` (`400` if invalid), `AccessGuard.requireTeamWriter(userId, teamId)` (`403` for `READER`/non-member), and uniqueness among non-`DELETED` emojis in the team (`409 CONFLICT`: `"Emoji name already exists in this team"`). On webhook commit, `EmojiService.createEmoji` physically deletes any prior soft-deleted row with the same `(teamId, emojiName)` to avoid violating `uk_team_emoji_name`.
- **BR-STR-04 (Public Download Path Traversal Defense):** `PublicStorageUploader.getDownloadUrl` rejects null/blank keys, `..`, and `\`, strips all leading `/` characters (`replaceFirst("^/+", "")`), and rejects slash-only results or consecutive internal slashes (`//`) with `400 VALIDATION_ERROR` (`"Invalid objectName"`).
- **BR-STR-05 (Private Filename Sanitization & Extension Preservation):** `PrivateStorageService.sanitizeFileName` rejects blank names, converts `\` to `/`, takes the basename after the last `/`, rejects `.` and `..`, replaces `[^A-Za-z0-9._-]` with `_`, collapses `\.{2,}` to `.`, and truncates from the **left** to keep the trailing `80` characters (`MAX_FILENAME_LENGTH = 80`) so file extensions are preserved.
- **BR-STR-06 (Private MIME Validation & XSS/XML Blocklist):** `PrivateStorageUploader.validateAndNormalizeContentType` trims and lowercases `contentType`, strips parameters starting at the first `;` (`semicolonIdx >= 0`, so leading-semicolon bypasses like `;text/html` collapse to `""` and fail), enforces strict `^[a-z0-9][a-z0-9!#$&^_.+-]*/[a-z0-9][a-z0-9!#$&^_.+-]*$` syntax, blocks 10 dangerous types (`text/html`, `application/xhtml+xml`, `image/svg+xml`, `application/javascript`, `text/javascript`, `application/x-javascript`, `text/ecmascript`, `application/ecmascript`, `application/xml`, `text/xml`), and blocks **all** `*+xml` variants (`400 VALIDATION_ERROR`).
- **BR-STR-07 (Private Policy Limits & Reply-Target Integrity):** Private `PostPolicy` enforces `1 B .. 50 MB`, `10 min` policy expiry, and `15 min` `UPLOAD_TICKET` TTL. Required scope IDs (`channelId`, `sessionId`, or `postId`) are validated (`400` if null) along with write/participant authorization via `AccessGuard`. Optional `replyToId` is verified to exist within the same channel/session/post (and not `DELETED` for `DM_FILE` and `COMMENT_FILE`).
- **BR-STR-08 (Private Download Prefix Enforcement & 100-Key Batch Cap):** Private download endpoints reject `..`, `\`, leading `/`, malformed `<scopeType>/<Long scopeId>/<file>` paths, or prefixes outside `{channels, posts, sessions}` (`400 VALIDATION_ERROR`), authorize all unique scopes in batch via `AccessGuard.requireBatchResourceAccess`, and enforce a maximum of `100` unique keys per batch request (`413 PAYLOAD_TOO_LARGE`). Presigned GET URLs expire after `10 minutes`.
- **BR-STR-09 (Constant-Time Webhook Authentication):** `MinioWebhookController` requires a non-blank `minio.webhook-secret` and verifies `Authorization` against `"Bearer " + webhookSecret` using `MessageDigest.isEqual` (constant-time comparison against timing attacks), returning `401 Unauthorized` (`"Unauthorized"`) on failure.
- **BR-STR-10 (Webhook Event Filtering & Malformed Percent-Encoding Guard):** `MinioWebhookService` processes only `s3:ObjectCreated:*` events from `{publicBucket, privateBucket}`. `URLDecoder.decode(rawKey, UTF_8)` catches `IllegalArgumentException` (e.g., malformed `100%ZZ.pdf`) and skips the record safely instead of throwing HTTP `500` and triggering infinite MinIO retries.
- **BR-STR-11 (Root Seeded Public Asset Exemption vs. Junk Removal):** Uploaded objects missing `x-amz-meta-ticket` (case-insensitive fallback `ticket`) are deleted immediately from MinIO **except** root-level files in `peacock-bucket-public` (`!objectKey.contains("/")`), which are preserved as seeded default public assets.
- **BR-STR-12 (Single-Use Atomic Ticket & Triple-Binding Verification):** Tickets are consumed exactly once via `GETDEL` (`TicketRedisStore.consumeUploadTicket`). After consumption, `actualBucket`, decoded `objectKey`, and `x-amz-meta-type` (case-insensitive) must all match `CacheUploadTicket`; any mismatch triggers immediate `minioClient.removeObject`.
- **BR-STR-13 (24-Hour Idempotent Retry Guard & Failure Compensation):** Before calling domain services, `MinioWebhookService` writes `UPLOAD_TICKET_COMMITTED = "{bucket}/{objectKey}"` (TTL `24h`). Duplicate webhook retries matching this exact reference are safely ignored; tampered replays targeting a different object with the same `ticketId` fail the equality check and are deleted. Any exception during `dispatchByType` calls `unmarkUploadCommitted` and executes compensating `removeObject`.
- **BR-STR-14 (Attachment JSON Schema & Type Classification):** For private uploads, `MinioWebhookService.buildFileContentJson` classifies `mimeType` (`application/pdf -> "pdf"`, `image/* -> "image"`, `video/* -> "video"`, `audio/* -> "audio"`, else `"file"`), defaults missing MIME to `application/octet-stream`, sets `contentPayload` to non-blank `caption` else `fileName`, and writes `{type, contentPayload, fileKey, fileName, mimeType, fileSize}`.
- **BR-STR-15 (Superseded Public Asset Cleanup & Retry Queue):** `AvatarService` and `EmojiService` delete superseded/deleted MinIO files inside `executeAfterCommit()` **only** when the old key starts with `"avatars/"` or `"emojis/"` (and differs from the new key for avatars). Post-commit exceptions (or missing active transactions) delegate the task to `RedisRetryManager.execute(task)` (up to 3 scheduled attempts every `5s`).
- **BR-STR-16 (Fail-Closed Ticket Storage):** `TicketRedisStore` executes Redis commands directly without `RedisOperationGuard` fallback so Redis outages never allow unverified uploads or ticket bypasses.

---

## 5. Edge Cases & Error Handling

| Scenario | Trigger / Condition | Rule Ref | HTTP Status | Error Code | Exact Message & System Behavior |
| :--- | :--- | :--- | :---: | :--- | :--- |
| Unsupported upload type | Public type not in `{USER_AVATAR, SERVER_EMOJI}` or private type not in `{MESSAGE_FILE, DM_FILE, COMMENT_FILE}` | `BR-STR-01` | `400 Bad Request` | `VALIDATION_ERROR` | `"Unsupported public upload type: <type>"` or `"Unsupported private upload type: <type>"`. |
| Invalid emoji params or duplicate emoji name | Missing `teamId`, `emojiName` fails `^[A-Za-z0-9_-]{1,64}$` (`400`), or active emoji exists in team (`409`) | `BR-STR-03` | `400` / `409` | `VALIDATION_ERROR` / `CONFLICT` | `"Valid teamId and emojiName (1-64 chars: A-Z, a-z, 0-9, _, -) are required"` or `"Emoji name already exists in this team"`. |
| `READER` or non-member requests upload policy | Caller lacks write permission on team/channel/post or is not a DM session participant | `BR-STR-03`, `BR-STR-07` | `403 Forbidden` | `FORBIDDEN` | `"Readers do not have write permission"`, `"You are not a member of this team"`, `"Your membership is pending approval"`, or `"You are not a participant of this private session"`. |
| Blocked or missing `contentType` | Blank, malformed MIME, leading semicolon `;text/html`, blocked XSS/XML type, or any `*+xml` MIME | `BR-STR-06` | `400 Bad Request` | `VALIDATION_ERROR` | `"contentType is required"` or `"Content-Type is invalid or blocked for security reasons: <contentType>"`. |
| Path-traversal or invalid `fileName` | `fileName` is blank, `"."`, `".."`, or collapses to blank/`"."` after sanitization | `BR-STR-05` | `400 Bad Request` | `VALIDATION_ERROR` | `"fileName is required"` or `"Invalid fileName"`. |
| Missing scope ID on private upload | `channelId` null for `MESSAGE_FILE`, `sessionId` null for `DM_FILE`, or `postId` null for `COMMENT_FILE` | `BR-STR-07` | `400 Bad Request` | `VALIDATION_ERROR` | `"channelId is required for MESSAGE_FILE"`, `"sessionId is required for DM_FILE"`, or `"postId is required for COMMENT_FILE"`. |
| Invalid or cross-scope `replyToId` | Reply target missing, belongs to another channel/session/post (`404`), or is `DELETED` for DM/Comment (`409`) | `BR-STR-07` | `404` / `409` | `NOT_FOUND` / `CONFLICT` | `"Reply target message does not exist in this channel"`, `"Cannot reply to a message from another session"`, `"Replied comment not found"`, `"Cannot reply to a comment from another post"`, `"Cannot reply to a deleted message"`, or `"Cannot reply to a deleted comment"`. |
| Client tampers with S3 `PostPolicy` fields or exceeds size cap | Client alters `key`, `Content-Type`, `x-amz-meta-*`, adds extra fields, or uploads `> 1MB`/`5MB`/`50MB` directly to MinIO | `BR-STR-02`, `BR-STR-07` | `403` / `400` *(MinIO)* | *(S3 XML Error)* | MinIO rejects the `multipart/form-data` POST before storing the object; no webhook fires. |
| Path traversal or bad prefix on download URL | `objectName` contains `..`, `\`, leading `/` (private), `//` (public), invalid numeric scope ID, or prefix not in `channels`/`posts`/`sessions` | `BR-STR-04`, `BR-STR-08` | `400 Bad Request` | `VALIDATION_ERROR` | `"Invalid objectName"`, `"Invalid private object path"`, `"Invalid scope ID in object path"`, or `"Unauthorized private object prefix: <prefix>"`. |
| Cross-scope IDOR on single or batch private download | Caller requests `objectName` from a channel/post team or DM session they do not belong to (or deleted resource) | `BR-STR-08` | `403` / `404` | `FORBIDDEN` / `NOT_FOUND` | `AccessGuard.requireBatchResourceAccess` aborts the entire request with `403` or `404` before any presigned URL is signed. |
| Batch download exceeds 100 unique objects | `BatchDownloadRequest.objectNames` has `> 100` unique entries | `BR-STR-08` | `413 Payload Too Large` | `PAYLOAD_TOO_LARGE` | `"The number of objects exceeds the allowed limit (100)"`. Empty list fails `@NotEmpty` with `400 VALIDATION_ERROR` (`"The objectNames list must not be empty"`). |
| Per-object signing error in batch download | MinIO client throws during signing for one key after batch authz succeeded | `BR-STR-08` | `200 OK` | — | `PrivateStorageUploader.getBatchDownloadUrls` logs a warning and maps that specific `objectName` to `""` while returning valid URLs for all other keys. |
| Unauthorized webhook call | Missing/wrong `Authorization: Bearer ...` header or blank `minio.webhook-secret` | `BR-STR-09` | `401 Unauthorized` | *(raw text)* | Returns `"Unauthorized"`; payload is never passed to `MinioWebhookService`. |
| Malformed percent-encoding in MinIO object key | Webhook record contains invalid escape sequence (e.g., `100%ZZ.pdf`) | `BR-STR-10` | `200 OK` | *(raw text)* | Logs warning and skips the malformed record cleanly; returns `"Received"` so MinIO does not enter an infinite HTTP 500 retry loop. |
| Missing upload ticket metadata | Uploaded object has blank `x-amz-meta-ticket` | `BR-STR-11` | `200 OK` | *(raw text)* | Root file in `peacock-bucket-public` (`!key.contains("/")`) is skipped as seeded asset; any other object is immediately deleted from MinIO. |
| Duplicate MinIO webhook retry vs. tampered replay | `GETDEL UPLOAD_TICKET` returns `null` | `BR-STR-13` | `200 OK` | *(raw text)* | If `UPLOAD_TICKET_COMMITTED` equals `"{actualBucket}/{objectKey}"` -> ignored safely (object kept). Otherwise (expired ticket, corrupted JSON, or replayed ticket for another path) -> object deleted from MinIO. |
| Ticket triple-binding mismatch | Decoded `bucket`, `objectKey`, or `x-amz-meta-type` differs from consumed `CacheUploadTicket` | `BR-STR-12` | `200 OK` | *(raw text)* | Logs mismatch warning and immediately calls `minioClient.removeObject(actualBucket, objectKey)`. |
| Domain persistence fails during webhook commit | User kicked, team/channel/post deleted, emoji race, or DB failure during `dispatchByType` | `BR-STR-13` | `200 OK` | *(raw text)* | Calls `ticketRedisStore.unmarkUploadCommitted(ticketId)` and executes compensating `minioClient.removeObject(actualBucket, objectKey)`. |
| Redis unavailable during upload policy or webhook | `TicketRedisStore` fails to write/consume `UPLOAD_TICKET` or `UPLOAD_TICKET_COMMITTED` | `BR-STR-16` | `500 Internal Server Error` | `INTERNAL_ERROR` | Fail-closed behavior: policy issuance aborts before returning signed fields, and webhook fails so MinIO can retry once Redis recovers. |
