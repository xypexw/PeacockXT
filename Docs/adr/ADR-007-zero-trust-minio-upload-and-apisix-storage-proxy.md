# ADR-007: Zero-Trust MinIO Direct Upload, Authenticated Webhook & APISIX Storage Proxy

- **Status:** Accepted *(Updated 2026-12-28: Extracted `PublicStorageService`/`PrivateStorageService`, consolidated `CacheUploadTicket` + `UPLOAD_TICKET_COMMITTED` into `TicketRedisStore`, added batch download authorization via `AccessGuard.requireBatchResourceAccess`)*
- **Date:** 2026-11-29 (Updated 2026-12-28)
- **Components:** `controller/PublicStorageController.java`, `controller/PrivateStorageController.java`, `controller/MinioWebhookController.java`, `service/storage/PublicStorageService.java`, `service/storage/PrivateStorageService.java`, `service/storage/MinioWebhookService.java`, `infrastructure/storage/PublicStorageUploader.java`, `infrastructure/storage/PrivateStorageUploader.java`, `infrastructure/cache/TicketRedisStore.java`, `infrastructure/cache/models/CacheUploadTicket.java`, `configuration/MinioConfig.java`

---

## Context

Direct client-to-MinIO uploads keep large binary streams off Spring Boot and APISIX worker pools. However, trusting client-supplied `objectKey`s, letting clients invoke avatar/emoji DB persistence directly, signing internal container URLs (`http://minio:9000`), or accepting unauthenticated MinIO webhooks introduces object-overwrite IDOR, phantom DB links, `SignatureDoesNotMatch` proxy failures, and unauthorized file deletion risks.

## Zero-Trust Upload, Idempotent Webhook & Compensation Sequence

```mermaid
sequenceDiagram
    participant C as Client
    participant SVC as Public/PrivateStorageService
    participant AG as AccessGuard
    participant TS as TicketRedisStore
    participant MINIO as MinIO (via APISIX S3 V4 Proxy)
    participant WH as MinioWebhookController & Service
    participant DOM as Target Domain Service + MySQL

    C->>SVC: POST /api/v1/{public,private}-storage/upload-policy (X-User-Id)
    SVC->>AG: Verify active caller + team/channel/post/session write access (+ replyToId scope)
    SVC->>TS: saveUploadTicket(CacheUploadTicket, 35m public / 15m private)
    SVC-->>C: UploadPolicyResponse{ uploadUrl, fields (exact key, Content-Type, x-amz-meta-ticket, x-amz-meta-type, size range) }

    C->>MINIO: POST multipart/form-data (fields verbatim + binary file)
    MINIO-->>C: 204 No Content
    MINIO->>WH: POST /api/minio/webhook (Authorization: Bearer <MINIO_WEBHOOK_SECRET>)
    WH->>WH: Constant-time MessageDigest.isEqual() secret verification
    WH->>TS: consumeUploadTicket(ticketId) via atomic GETDEL

    alt Ticket Found & Matches (bucket, objectKey, type)
        WH->>TS: markUploadCommitted(ticketId, "{bucket}/{objectKey}", 24h)
        WH->>DOM: Dispatch (Avatar / Emoji / Message / DM / Comment)
        alt Domain Persistence Succeeds
            DOM-->>WH: Committed + Realtime Event Emitted
            WH-->>MINIO: 200 OK ("Received")
        else Domain Persistence Throws
            WH->>TS: unmarkUploadCommitted(ticketId)
            WH->>MINIO: Compensation removeObject(bucket, objectKey)
            WH-->>MINIO: 200 OK ("Received")
        end
    else Ticket Missing (Duplicate Retry or Forged Upload)
        WH->>TS: findCommittedUploadObject(ticketId)
        alt Committed Marker Matches "{bucket}/{objectKey}"
            WH-->>MINIO: 200 OK (Idempotent Ignore — Keep Valid Object)
        else Uncommitted / Tampered / Expired
            WH->>MINIO: Compensation removeObject(bucket, objectKey)
            WH-->>MINIO: 200 OK ("Received")
        end
    end
```

## Decision

### 1. Thin Storage Controllers + Server-Issued Scoped Keys (`PublicStorageService` / `PrivateStorageService`)
- Clients never choose raw storage paths or trigger DB persistence directly for uploaded files.
- `PublicStorageService` and `PrivateStorageService` enforce `AccessGuard` write permissions, sanitize filenames (`sanitizeFileName` collapses `\.{2,}` -> `.`, strips path separators, caps at `80` chars), validate `replyToId` upfront for `MESSAGE_FILE` / `DM_FILE` / `COMMENT_FILE`, mint a UUID `ticketId` and scoped `objectKey`, and persist a `CacheUploadTicket` record into fail-closed `TicketRedisStore`:
  - **Public (`35m` TTL, `image/webp` only):** `USER_AVATAR` (`avatars/{userId}/{uuid}.webp`, max `5 MB`), `SERVER_EMOJI` (`emojis/{teamId}/{uuid}.webp`, max `1 MB`, pre-checks active duplicate name).
  - **Private (`15m` TTL, max `50 MB`, strict MIME regex + XSS/XML/`+xml` denylist):** `MESSAGE_FILE` (`channels/{channelId}/{uuid}_{safeFileName}`), `DM_FILE` (`sessions/{sessionId}/{uuid}_{safeFileName}`), `COMMENT_FILE` (`posts/{postId}/{uuid}_{safeFileName}`).
- Both uploaders return `UploadPolicyResponse(uploadUrl, fields)` so clients send all signed S3 `PostPolicy` fields verbatim without triggering MinIO `403 Extra input fields`.
- **Batch Private Downloads (`POST /api/v1/private-storage/batch-download-urls`):** Deduplicates keys, enforces `MAX_BATCH_LIMIT = 100` (`413 PAYLOAD_TOO_LARGE`), rejects path traversal (`..`, `\`, leading `/`), parses scope prefixes (`channels/`, `posts/`, `sessions/`), and authorizes all resources in a single batch via `AccessGuard.requireBatchResourceAccess` (zero N+1 queries).

### 2. Authenticated Idempotent Webhook & Compensation (`MinioWebhookController` + `MinioWebhookService`)
- `MinioWebhookController` validates `Authorization: Bearer <minio.webhook-secret>` using constant-time `MessageDigest.isEqual(...)` (`401 Unauthorized` on mismatch).
- `MinioWebhookService` skips non-`s3:ObjectCreated:*` events, unmanaged buckets, malformed percent-encoded keys (`IllegalArgumentException` caught safely), and ticketless root-level seeded public files (`!objectKey.contains("/")`).
- Uses `TicketRedisStore.consumeUploadTicket` (atomic `GETDEL`) plus `RedisKey.UPLOAD_TICKET_COMMITTED` (`peacockxt:upload:ticket:%s:committed`, TTL `24h`) to make at-least-once MinIO retries idempotent while deleting tampered, expired, or failed-persistence objects.

### 3. APISIX Hardening & Offline S3 V4 Signing
- `MinioConfig` pins `.region("us-east-1")` so presigned URLs and `PostPolicy` signatures generate offline with zero network calls; empty default `minio.public-base-url` produces relative `/peacock-bucket-*` URLs compatible with localhost and Cloudflare tunnels.
- APISIX (`apisix.yaml`) blocks `/api/minio/*`, `/actuator/*`, `/swagger-ui/*`, `/v3/api-docs/*` externally (`403`) and proxies `/peacock-bucket-public/*` and `/peacock-bucket-private/*` (`GET`/`HEAD`/`POST`/`OPTIONS` only; blocks `PUT`/`DELETE`) with `upstream_host: minio:9000`.

## Invariants

- Never expose `/api/minio/*` or MinIO ports `9000`/`9001` outside the private network.
- Always authorize private downloads (single and batch) via `AccessGuard.requireBatchResourceAccess` against `X-User-Id`.
- Never re-enable arbitrary client `objectKey` mutation endpoints or client-facing `delete-url` endpoints.
