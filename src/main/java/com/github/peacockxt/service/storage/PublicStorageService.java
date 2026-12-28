package com.github.peacockxt.service.storage;

import com.github.peacockxt.dto.response.UploadPolicyResponse;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.TicketRedisStore;
import com.github.peacockxt.infrastructure.cache.models.CacheUploadTicket;
import com.github.peacockxt.infrastructure.constants.RedisKey;
import com.github.peacockxt.infrastructure.storage.PublicStorageUploader;
import com.github.peacockxt.repository.implementation.CustomEmojiRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
public class PublicStorageService {

    private static final String TYPE_USER_AVATAR = "USER_AVATAR";
    private static final String TYPE_SERVER_EMOJI = "SERVER_EMOJI";
    private static final Pattern EMOJI_NAME_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    private final PublicStorageUploader storageUploader;
    private final TicketRedisStore ticketRedisStore;
    private final AccessGuard accessGuard;
    private final CustomEmojiRepository customEmojiRepository;

    public UploadPolicyResponse createUploadPolicy(Long userId, String type, Long teamId, String emojiName) {
        accessGuard.requireActiveCaller(userId);

        String normalizedType = type.trim().toUpperCase(Locale.ROOT);
        String ticketId = UUID.randomUUID().toString();
        String fileUuid = UUID.randomUUID().toString();

        String objectKey;
        long maxFileSize;
        Long resolvedTeamId = null;
        String resolvedEmojiName = null;

        switch (normalizedType) {
            case TYPE_USER_AVATAR -> {
                objectKey = "avatars/" + userId + "/" + fileUuid + ".webp";
                maxFileSize = PublicStorageUploader.AVATAR_MAX_FILE_SIZE;
            }
            case TYPE_SERVER_EMOJI -> {
                resolvedTeamId = teamId;
                resolvedEmojiName = emojiName != null ? emojiName.trim() : null;
                if (resolvedTeamId == null || resolvedEmojiName == null || !EMOJI_NAME_PATTERN.matcher(resolvedEmojiName).matches()) {
                    throw AppException.badRequest("Valid teamId and emojiName (1-64 chars: A-Z, a-z, 0-9, _, -) are required");
                }
                accessGuard.requireTeamWriter(userId, resolvedTeamId);
                if (customEmojiRepository.findActiveByTeamIdAndEmojiName(resolvedTeamId, resolvedEmojiName).isPresent()) {
                    throw AppException.conflict("Emoji name already exists in this team");
                }
                objectKey = "emojis/" + resolvedTeamId + "/" + fileUuid + ".webp";
                maxFileSize = PublicStorageUploader.EMOJI_MAX_FILE_SIZE;
            }
            default -> throw AppException.badRequest("Unsupported public upload type: " + type);
        }

        UploadPolicyResponse policyData = storageUploader.getUploadPolicy(objectKey, normalizedType, ticketId, maxFileSize);

        CacheUploadTicket ticket = CacheUploadTicket.builder()
                .ticketId(ticketId)
                .bucket(storageUploader.getBucketName())
                .objectKey(objectKey)
                .type(normalizedType)
                .userId(userId)
                .teamId(resolvedTeamId)
                .emojiName(resolvedEmojiName)
                .contentType(PublicStorageUploader.ALLOWED_CONTENT_TYPE)
                .build();

        ticketRedisStore.saveUploadTicket(ticket, RedisKey.UPLOAD_TICKET.getTtl());
        return policyData;
    }

    public String getDownloadUrl(String objectName) {
        return storageUploader.getDownloadUrl(objectName);
    }
}
