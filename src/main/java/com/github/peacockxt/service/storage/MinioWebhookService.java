package com.github.peacockxt.service.storage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.peacockxt.infrastructure.cache.TicketRedisStore;
import com.github.peacockxt.infrastructure.cache.models.CacheUploadTicket;
import com.github.peacockxt.infrastructure.constants.LoggingStandard;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Field;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Outcome;
import com.github.peacockxt.service.comment.CreateCommentService;
import com.github.peacockxt.service.directmessage.CreateDirectMessageService;
import com.github.peacockxt.service.message.CreateMessageService;
import io.minio.MinioClient;
import io.minio.RemoveObjectArgs;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

@Service
@Slf4j
@RequiredArgsConstructor
public class MinioWebhookService {

    private static final String TYPE_USER_AVATAR = "USER_AVATAR";
    private static final String TYPE_SERVER_EMOJI = "SERVER_EMOJI";
    private static final String TYPE_MESSAGE_FILE = "MESSAGE_FILE";
    private static final String TYPE_DM_FILE = "DM_FILE";
    private static final String TYPE_COMMENT_FILE = "COMMENT_FILE";

    private final MinioClient minioClient;
    private final TicketRedisStore ticketRedisStore;
    private final ObjectMapper objectMapper;
    private final AvatarService avatarService;
    private final EmojiService emojiService;
    private final CreateMessageService createMessageService;
    private final CreateDirectMessageService createDirectMessageService;
    private final CreateCommentService createCommentService;

    @Value("${minio.public.bucket-name}")
    private String publicBucket;

    @Value("${minio.private.bucket-name}")
    private String privateBucket;

    public void processEventPayload(JsonNode payload) {
        if (payload == null) {
            return;
        }
        JsonNode records = payload.path("Records");
        if (!records.isArray() || records.isEmpty()) {
            return;
        }

        for (JsonNode record : records) {
            processRecord(record);
        }
    }

    private void processRecord(JsonNode record) {
        String eventName = record.path("eventName").asText("");
        if (!eventName.startsWith("s3:ObjectCreated:")) {
            if (log.isDebugEnabled()) {
                LoggingStandard.STORAGE_WEBHOOK_SKIPPED
                        .apply(log.atDebug(), Outcome.SUCCESS)
                        .addKeyValue(Field.LABEL_MINIO_EVENT_NAME, eventName)
                        .addKeyValue(Field.LABEL_REASON, "non_creation_event")
                        .log("Ignoring non-creation MinIO event");
            }
            return;
        }

        String actualBucket = record.path("s3").path("bucket").path("name").asText("");
        String rawKey = record.path("s3").path("object").path("key").asText("");
        if (actualBucket.isBlank() || rawKey.isBlank()) {
            return;
        }
        if (!actualBucket.equals(publicBucket) && !actualBucket.equals(privateBucket)) {
            LoggingStandard.STORAGE_WEBHOOK_REJECTED
                    .apply(log.atWarn(), Outcome.FAILURE)
                    .addKeyValue(Field.LABEL_BUCKET, actualBucket)
                    .addKeyValue(Field.LABEL_REASON, "unmanaged_bucket")
                    .log("Ignoring MinIO event from unmanaged bucket");
            return;
        }

        // Catch malformed percent-encoding (e.g., "100%ZZ.pdf") and skip the record safely instead of returning HTTP 500
        String objectKey;
        try {
            objectKey = URLDecoder.decode(rawKey, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            LoggingStandard.STORAGE_WEBHOOK_REJECTED
                    .apply(log.atWarn(), Outcome.FAILURE)
                    .addKeyValue(Field.LABEL_BUCKET, actualBucket)
                    .addKeyValue(Field.LABEL_OBJECT_KEY, rawKey)
                    .addKeyValue(Field.LABEL_REASON, "malformed_object_key")
                    .log("Skipped MinIO event with malformed percent-encoding");
            return;
        }
        long fileSize = record.path("s3").path("object").path("size").asLong(0L);
        JsonNode userMetadata = record.path("s3").path("object").path("userMetadata");

        String ticketId = extractMetadataIgnoreCase(userMetadata, "x-amz-meta-ticket", "ticket");
        String metaType = extractMetadataIgnoreCase(userMetadata, "x-amz-meta-type", "type");

        if (ticketId.isBlank()) {
            if (actualBucket.equals(publicBucket) && !objectKey.contains("/")) {
                LoggingStandard.STORAGE_WEBHOOK_SKIPPED
                        .apply(log.atInfo(), Outcome.SUCCESS)
                        .addKeyValue(Field.LABEL_BUCKET, actualBucket)
                        .addKeyValue(Field.LABEL_OBJECT_KEY, objectKey)
                        .addKeyValue(Field.LABEL_REASON, "seeded_public_asset")
                        .log("Skipping root seeded public asset without ticket");
                return;
            }
            LoggingStandard.STORAGE_WEBHOOK_REJECTED
                    .apply(log.atWarn(), Outcome.FAILURE)
                    .addKeyValue(Field.LABEL_BUCKET, actualBucket)
                    .addKeyValue(Field.LABEL_OBJECT_KEY, objectKey)
                    .addKeyValue(Field.LABEL_REASON, "missing_ticket_metadata")
                    .log("Missing upload ticket metadata, removing junk object");
            deleteObject(actualBucket, objectKey);
            return;
        }
        String actualObjectRef = actualBucket + "/" + objectKey;

        CacheUploadTicket ticket = ticketRedisStore.consumeUploadTicket(ticketId);
        if (ticket == null) {
            // Idempotent retry guard: if the ticket was already consumed on delivery #1 and this exact
            // object was committed, ignore the duplicate webhook and never delete the valid MinIO object.
            String committedObjectRef = ticketRedisStore.findCommittedUploadObject(ticketId);
            if (actualObjectRef.equals(committedObjectRef)) {
                LoggingStandard.STORAGE_WEBHOOK_DUPLICATE
                        .apply(log.atInfo(), Outcome.SUCCESS)
                        .addKeyValue(Field.LABEL_BUCKET, actualBucket)
                        .addKeyValue(Field.LABEL_OBJECT_KEY, objectKey)
                        .addKeyValue(Field.LABEL_TICKET_ID, ticketId)
                        .log("Ignoring duplicate MinIO webhook delivery for committed object");
                return;
            }

            LoggingStandard.STORAGE_WEBHOOK_REJECTED
                    .apply(log.atWarn(), Outcome.FAILURE)
                    .addKeyValue(Field.LABEL_BUCKET, actualBucket)
                    .addKeyValue(Field.LABEL_OBJECT_KEY, objectKey)
                    .addKeyValue(Field.LABEL_TICKET_ID, ticketId)
                    .addKeyValue(Field.LABEL_REASON, "invalid_or_expired_ticket")
                    .log("Invalid, expired, or replayed upload ticket, removing object");
            deleteObject(actualBucket, objectKey);
            return;
        }

        String expectedBucket = ticket.bucket() != null ? ticket.bucket() : "";
        String expectedKey = ticket.objectKey() != null ? ticket.objectKey() : "";
        String expectedType = ticket.type() != null ? ticket.type() : "";

        if (!actualBucket.equals(expectedBucket)
                || !objectKey.equals(expectedKey)
                || !expectedType.equalsIgnoreCase(metaType)) {
            LoggingStandard.STORAGE_WEBHOOK_REJECTED
                    .apply(log.atWarn(), Outcome.FAILURE)
                    .addKeyValue(Field.LABEL_TICKET_ID, ticketId)
                    .addKeyValue(Field.LABEL_BUCKET, actualBucket)
                    .addKeyValue(Field.LABEL_OBJECT_KEY, objectKey)
                    .addKeyValue(Field.LABEL_UPLOAD_TYPE, metaType)
                    .addKeyValue(Field.LABEL_EXPECTED_BUCKET, expectedBucket)
                    .addKeyValue(Field.LABEL_EXPECTED_KEY, expectedKey)
                    .addKeyValue(Field.LABEL_EXPECTED_TYPE, expectedType)
                    .addKeyValue(Field.LABEL_REASON, "ticket_mismatch")
                    .log("Upload ticket metadata mismatch, removing object");
            deleteObject(actualBucket, objectKey);
            return;
        }

        // Record committed marker before DB persistence to guard against both early and post-commit retries
        ticketRedisStore.markUploadCommitted(ticketId, actualObjectRef);

        try {
            dispatchByType(expectedType, objectKey, fileSize, ticket);
        } catch (Exception e) {
            // Roll back committed marker on persistence failure before compensating object deletion
            ticketRedisStore.unmarkUploadCommitted(ticketId);
            LoggingStandard.STORAGE_WEBHOOK_COMPENSATED
                    .apply(log.atError(), Outcome.FAILURE)
                    .addKeyValue(Field.LABEL_TICKET_ID, ticketId)
                    .addKeyValue(Field.LABEL_UPLOAD_TYPE, expectedType)
                    .addKeyValue(Field.LABEL_BUCKET, actualBucket)
                    .addKeyValue(Field.LABEL_OBJECT_KEY, objectKey)
                    .setCause(e)
                    .log("Domain persistence failed after MinIO upload, compensating by removing object");
            deleteObject(actualBucket, objectKey);
        }
    }

    private void dispatchByType(String type, String objectKey, long fileSize, CacheUploadTicket ticket) throws Exception {
        long userId = ticket.userId();
        switch (type) {
            case TYPE_USER_AVATAR -> avatarService.updateAvatarLink(objectKey, userId);

            case TYPE_SERVER_EMOJI -> emojiService.createEmoji(
                    ticket.teamId(), userId, ticket.emojiName(), objectKey
            );

            case TYPE_MESSAGE_FILE -> {
                String contentJson = buildFileContentJson(objectKey, fileSize, ticket);
                createMessageService.createMessage(userId, contentJson, ticket.replyToId(), ticket.channelId());
            }

            case TYPE_DM_FILE -> {
                String contentJson = buildFileContentJson(objectKey, fileSize, ticket);
                createDirectMessageService.createDirectMessage(userId, contentJson, ticket.replyToId(), ticket.sessionId());
            }

            case TYPE_COMMENT_FILE -> {
                String contentJson = buildFileContentJson(objectKey, fileSize, ticket);
                createCommentService.createComment(userId, ticket.postId(), contentJson, ticket.replyToId());
            }

            default -> throw new IllegalStateException("Unsupported ticket type: " + type);
        }
    }

    private String buildFileContentJson(String objectKey, long fileSize, CacheUploadTicket ticket) throws Exception {
        String fileName = ticket.fileName() != null ? ticket.fileName() : "";
        String caption = ticket.caption() != null ? ticket.caption() : "";
        String mimeType = (ticket.contentType() != null && !ticket.contentType().isBlank())
                ? ticket.contentType()
                : "application/octet-stream";

        String resolvedType = resolveAttachmentType(mimeType);
        String contentPayload = !caption.isBlank() ? caption : fileName;

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", resolvedType);
        payload.put("contentPayload", contentPayload);
        payload.put("fileKey", objectKey);
        payload.put("fileName", fileName);
        payload.put("mimeType", mimeType);
        payload.put("fileSize", fileSize);
        return objectMapper.writeValueAsString(payload);
    }

    private String resolveAttachmentType(String mimeType) {
        String lower = mimeType.toLowerCase(Locale.ROOT);
        if ("application/pdf".equals(lower)) {
            return "pdf";
        }
        if (lower.startsWith("image/")) {
            return "image";
        }
        if (lower.startsWith("video/")) {
            return "video";
        }
        if (lower.startsWith("audio/")) {
            return "audio";
        }
        return "file";
    }

    private String extractMetadataIgnoreCase(JsonNode userMetadata, String primaryKey, String fallbackKey) {
        if (userMetadata == null || !userMetadata.isObject()) {
            return "";
        }
        String fallbackMatch = "";
        for (Map.Entry<String, JsonNode> entry : userMetadata.properties()) {
            String key = entry.getKey();
            if (primaryKey.equalsIgnoreCase(key)) {
                return entry.getValue().asText("").trim();
            }
            if (fallbackKey.equalsIgnoreCase(key)) {
                fallbackMatch = entry.getValue().asText("").trim();
            }
        }
        return fallbackMatch;
    }

    private void deleteObject(String bucket, String key) {
        try {
            minioClient.removeObject(
                    RemoveObjectArgs.builder()
                            .bucket(bucket)
                            .object(key)
                            .build()
            );
            LoggingStandard.STORAGE_OBJECT_DELETED
                    .apply(log.atInfo(), Outcome.SUCCESS)
                    .addKeyValue(Field.LABEL_BUCKET, bucket)
                    .addKeyValue(Field.LABEL_OBJECT_KEY, key)
                    .addKeyValue(Field.LABEL_REASON, "unauthorized_or_uncommitted")
                    .log("Removed unauthorized or uncommitted object from MinIO");
        } catch (Exception e) {
            LoggingStandard.STORAGE_OBJECT_DELETE_FAILED
                    .apply(log.atError(), Outcome.FAILURE)
                    .addKeyValue(Field.LABEL_BUCKET, bucket)
                    .addKeyValue(Field.LABEL_OBJECT_KEY, key)
                    .setCause(e)
                    .log("Failed to remove object from MinIO");
        }
    }
}
