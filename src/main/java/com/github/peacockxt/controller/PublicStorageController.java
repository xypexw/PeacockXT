package com.github.peacockxt.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.peacockxt.dto.response.UploadPolicyResponse;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.constants.RedisKey;
import com.github.peacockxt.infrastructure.storage.PublicStorageUploader;
import com.github.peacockxt.repository.implementation.CustomEmojiRepository;
import com.github.peacockxt.security.guard.AccessGuard;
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
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/v1/public-storage")
@RequiredArgsConstructor
public class PublicStorageController {

    private static final String TYPE_USER_AVATAR = "USER_AVATAR";
    private static final String TYPE_SERVER_EMOJI = "SERVER_EMOJI";
    private static final Duration TICKET_TTL = Duration.ofMinutes(35);
    private static final Pattern EMOJI_NAME_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    private final PublicStorageUploader storageUploader;
    private final StringRedisTemplate stringRedisTemplate;
    private final ObjectMapper objectMapper;
    private final AccessGuard accessGuard;
    private final CustomEmojiRepository customEmojiRepository;

    public record PublicUploadPolicyRequest(
            @NotBlank(message = "Upload type is required")
            String type,
            Long teamId,
            String emojiName
    ) {}

    @PostMapping("/upload-policy")
    public ResponseEntity<UploadPolicyResponse> getUploadPolicy(
            @RequestHeader("X-User-Id") Long userId,
            @Valid @RequestBody PublicUploadPolicyRequest request
    ) {
        accessGuard.requireActiveCaller(userId);

        String normalizedType = request.type().trim().toUpperCase(Locale.ROOT);
        String ticketId = UUID.randomUUID().toString();
        String fileUuid = UUID.randomUUID().toString();

        String objectKey;
        long maxFileSize;
        Long teamId = null;
        String emojiName = null;

        switch (normalizedType) {
            case TYPE_USER_AVATAR -> {
                objectKey = "avatars/" + userId + "/" + fileUuid + ".webp";
                maxFileSize = PublicStorageUploader.AVATAR_MAX_FILE_SIZE;
            }
            case TYPE_SERVER_EMOJI -> {
                teamId = request.teamId();
                emojiName = request.emojiName() != null ? request.emojiName().trim() : null;
                if (teamId == null || emojiName == null || !EMOJI_NAME_PATTERN.matcher(emojiName).matches()) {
                    throw AppException.badRequest("Valid teamId and emojiName (1-64 chars: A-Z, a-z, 0-9, _, -) are required");
                }
                accessGuard.requireTeamWriter(userId, teamId);
                if (customEmojiRepository.getCustomEmojiByTeamIdAndEmojiName(teamId, emojiName) != null) {
                    throw AppException.conflict("Emoji name already exists in this team");
                }
                objectKey = "emojis/" + teamId + "/" + fileUuid + ".webp";
                maxFileSize = PublicStorageUploader.EMOJI_MAX_FILE_SIZE;
            }
            default -> throw AppException.badRequest("Unsupported public upload type: " + request.type());
        }

        UploadPolicyResponse policyData = storageUploader.getUploadPolicy(objectKey, normalizedType, ticketId, maxFileSize);

        Map<String, Object> ticket = new LinkedHashMap<>();
        ticket.put("ticketId", ticketId);
        ticket.put("bucket", storageUploader.getBucketName());
        ticket.put("objectKey", objectKey);
        ticket.put("type", normalizedType);
        ticket.put("userId", userId);
        ticket.put("teamId", teamId);
        ticket.put("emojiName", emojiName);
        ticket.put("contentType", PublicStorageUploader.ALLOWED_CONTENT_TYPE);
        saveUploadTicket(ticketId, ticket);
        return ResponseEntity.ok(policyData);
    }

    @GetMapping("/download-url")
    public ResponseEntity<Map<String, String>> getDownloadUrl(@RequestParam String objectName) {
        String downloadUrl = storageUploader.getDownloadUrl(objectName);
        return ResponseEntity.ok(Map.of("url", downloadUrl));
    }

    private void saveUploadTicket(String ticketId, Map<String, Object> ticket) {
        try {
            String json = objectMapper.writeValueAsString(ticket);
            stringRedisTemplate.opsForValue().set(RedisKey.UPLOAD_TICKET.build(ticketId), json, TICKET_TTL);
        } catch (Exception e) {
            throw new RuntimeException("Failed to persist public upload ticket: " + e.getMessage(), e);
        }
    }
}
