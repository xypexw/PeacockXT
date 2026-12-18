package com.github.peacockxt.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.peacockxt.dto.request.BatchDownloadRequest;
import com.github.peacockxt.dto.response.UploadPolicyResponse;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.models.CacheComment;
import com.github.peacockxt.infrastructure.cache.models.CacheDirectMessage;
import com.github.peacockxt.infrastructure.constants.RedisKey;
import com.github.peacockxt.infrastructure.storage.PrivateStorageUploader;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.provider.CommentProvider;
import com.github.peacockxt.service.provider.DirectMessageProvider;
import com.github.peacockxt.service.provider.MessageProvider;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/private-storage")
@RequiredArgsConstructor
public class PrivateStorageController {

    private static final String TYPE_MESSAGE_FILE = "MESSAGE_FILE";
    private static final String TYPE_DM_FILE = "DM_FILE";
    private static final String TYPE_COMMENT_FILE = "COMMENT_FILE";
    private static final Duration TICKET_TTL = Duration.ofMinutes(15);
    private static final int MAX_BATCH_LIMIT = 100;
    private static final int MAX_FILENAME_LENGTH = 80;

    private final PrivateStorageUploader storageUploader;
    private final StringRedisTemplate stringRedisTemplate;
    private final ObjectMapper objectMapper;
    private final AccessGuard accessGuard;
    private final MessageProvider messageProvider;
    private final DirectMessageProvider directMessageProvider;
    private final CommentProvider commentProvider;

    public record PrivateUploadPolicyRequest(
            @NotBlank(message = "Upload type is required")
            String type,
            @NotBlank(message = "fileName is required")
            String fileName,
            @NotBlank(message = "contentType is required")
            String contentType,
            Long channelId,
            Long sessionId,
            Long postId,
            Long replyToId,
            String caption
    ) {}

    @PostMapping("/upload-policy")
    public ResponseEntity<UploadPolicyResponse> getUploadPolicy(
            @RequestHeader("X-User-Id") Long userId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId,
            @Valid @RequestBody PrivateUploadPolicyRequest request
    ) {
        String safeFileName = sanitizeFileName(request.fileName());
        String normalizedType = request.type().trim().toUpperCase(Locale.ROOT);
        String ticketId = UUID.randomUUID().toString();
        String fileUuid = UUID.randomUUID().toString();

        String objectKey;
        switch (normalizedType) {
            case TYPE_MESSAGE_FILE -> {
                if (request.channelId() == null) {
                    throw AppException.badRequest("channelId is required for MESSAGE_FILE");
                }
                accessGuard.requireChannelAccess(userId, request.channelId(), null, true);
                if (request.replyToId() != null) {
                    var replyTarget = messageProvider.findById(request.replyToId()).orElse(null);
                    if (replyTarget == null || !Objects.equals(request.channelId(), replyTarget.getChannelId())) {
                        throw AppException.notFound("Reply target message does not exist in this channel");
                    }
                }
                objectKey = "channels/" + request.channelId() + "/" + fileUuid + "_" + safeFileName;
            }
            case TYPE_DM_FILE -> {
                if (request.sessionId() == null) {
                    throw AppException.badRequest("sessionId is required for DM_FILE");
                }
                accessGuard.requireSessionParticipant(userId, request.sessionId());
                if (request.replyToId() != null) {
                    CacheDirectMessage replyTarget = directMessageProvider.findById(request.replyToId()).orElse(null);
                    if (replyTarget == null || !request.sessionId().equals(replyTarget.getSessionId())) {
                        throw AppException.notFound("Cannot reply to a message from another session");
                    }
                    if (EntityStatus.DELETED.matches(replyTarget.getStatus())) {
                        throw AppException.conflict("Cannot reply to a deleted message");
                    }
                }
                objectKey = "sessions/" + request.sessionId() + "/" + fileUuid + "_" + safeFileName;
            }
            case TYPE_COMMENT_FILE -> {
                if (request.postId() == null) {
                    throw AppException.badRequest("postId is required for COMMENT_FILE");
                }
                accessGuard.requirePostAccess(userId, request.postId(), null, true);
                if (request.replyToId() != null) {
                    CacheComment replyTarget = commentProvider.findById(request.replyToId())
                            .orElseThrow(() -> AppException.notFound("Replied comment not found"));
                    if (!request.postId().equals(replyTarget.getPostId())) {
                        throw AppException.notFound("Cannot reply to a comment from another post");
                    }
                    if (EntityStatus.DELETED.matches(replyTarget.getStatus())) {
                        throw AppException.conflict("Cannot reply to a deleted comment");
                    }
                }
                objectKey = "posts/" + request.postId() + "/" + fileUuid + "_" + safeFileName;
            }
            default -> throw AppException.badRequest("Unsupported private upload type: " + request.type());
        }

        UploadPolicyResponse policyData = storageUploader.getUploadPolicy(
                objectKey, normalizedType, ticketId, request.contentType()
        );

        Map<String, Object> ticket = new LinkedHashMap<>();
        ticket.put("ticketId", ticketId);
        ticket.put("bucket", storageUploader.getBucketName());
        ticket.put("objectKey", objectKey);
        ticket.put("type", normalizedType);
        ticket.put("userId", userId);
        ticket.put("membershipId", membershipId);
        ticket.put("channelId", request.channelId());
        ticket.put("sessionId", request.sessionId());
        ticket.put("postId", request.postId());
        ticket.put("replyToId", request.replyToId());
        ticket.put("fileName", safeFileName);
        ticket.put("caption", request.caption());
        ticket.put("contentType", policyData.fields().get("Content-Type"));

        saveUploadTicket(ticketId, ticket);
        return ResponseEntity.ok(policyData);
    }

    @GetMapping("/download-url")
    public ResponseEntity<Map<String, String>> getDownloadUrl(
            @RequestHeader("X-User-Id") Long userId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId,
            @RequestParam String objectName
    ) {
        validateCanDownloadObject(objectName, userId, new HashSet<>());
        String downloadUrl = storageUploader.getDownloadUrl(objectName);
        return ResponseEntity.ok(Map.of("url", downloadUrl));
    }

    @PostMapping("/batch-download-urls")
    public ResponseEntity<Map<String, String>> getBatchDownloadUrls(
            @RequestHeader("X-User-Id") Long userId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId,
            @Valid @RequestBody BatchDownloadRequest request
    ) {
        List<String> uniqueKeys = new ArrayList<>(new LinkedHashSet<>(request.getObjectNames()));
        if (uniqueKeys.size() > MAX_BATCH_LIMIT) {
            throw AppException.payloadTooLarge(
                    "The number of objects exceeds the allowed limit (" + MAX_BATCH_LIMIT + ")"
            );
        }

        Set<String> validatedScopes = new HashSet<>();
        for (String objectName : uniqueKeys) {
            validateCanDownloadObject(objectName, userId, validatedScopes);
        }

        Map<String, String> response = storageUploader.getBatchDownloadUrls(uniqueKeys);
        return ResponseEntity.ok(response);
    }

    private void validateCanDownloadObject(String objectName, Long userId, Set<String> validatedScopes) {
        if (objectName == null || objectName.isBlank()
                || objectName.startsWith("/")
                || objectName.contains("..")
                || objectName.contains("\\")) {
            throw AppException.badRequest("Invalid objectName");
        }
        String[] parts = objectName.split("/", 3);
        if (parts.length < 3 || parts[2].isBlank()) {
            throw AppException.badRequest("Invalid private object path");
        }

        String scopeType = parts[0];
        long scopeId;
        try {
            scopeId = Long.parseLong(parts[1]);
        } catch (NumberFormatException e) {
            throw AppException.badRequest("Invalid scope ID in object path");
        }

        String scopeKey = scopeType + ":" + scopeId;
        if (validatedScopes.contains(scopeKey)) {
            return;
        }

        switch (scopeType) {
            case "channels" -> accessGuard.requireChannelAccess(userId, scopeId, null, false);
            case "sessions" -> accessGuard.requireSessionParticipant(userId, scopeId);
            case "posts" -> accessGuard.requirePostAccess(userId, scopeId, null, false);
            default -> throw AppException.badRequest("Unauthorized private object prefix: " + scopeType);
        }

        validatedScopes.add(scopeKey);
    }

    private String sanitizeFileName(String rawFileName) {
        if (rawFileName == null || rawFileName.isBlank()) {
            throw AppException.badRequest("fileName is required");
        }
        String normalized = rawFileName.trim().replace("\\", "/");
        int lastSlash = normalized.lastIndexOf('/');
        if (lastSlash >= 0) {
            normalized = normalized.substring(lastSlash + 1);
        }
        if (normalized.isBlank() || normalized.equals(".") || normalized.equals("..")) {
            throw AppException.badRequest("Invalid fileName");
        }

        String cleaned = normalized.replaceAll("[^A-Za-z0-9._-]", "_")
                .replaceAll("\\.{2,}", ".");

        if (cleaned.isBlank() || cleaned.equals(".")) {
            throw AppException.badRequest("Invalid fileName");
        }
        if (cleaned.length() > MAX_FILENAME_LENGTH) {
            cleaned = cleaned.substring(cleaned.length() - MAX_FILENAME_LENGTH);
        }
        return cleaned;
    }

    private void saveUploadTicket(String ticketId, Map<String, Object> ticket) {
        try {
            String json = objectMapper.writeValueAsString(ticket);
            stringRedisTemplate.opsForValue().set(RedisKey.UPLOAD_TICKET.build(ticketId), json, TICKET_TTL);
        } catch (Exception e) {
            throw new RuntimeException("Failed to persist private upload ticket: " + e.getMessage(), e);
        }
    }
}
