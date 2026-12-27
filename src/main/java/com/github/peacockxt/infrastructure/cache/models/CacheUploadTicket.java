package com.github.peacockxt.infrastructure.cache.models;

import lombok.Builder;

@Builder
public record CacheUploadTicket(
        String ticketId,
        String bucket,
        String objectKey,
        String type,
        Long userId,
        Long membershipId,
        Long teamId,
        String emojiName,
        Long channelId,
        Long sessionId,
        Long postId,
        Long replyToId,
        String fileName,
        String caption,
        String contentType
) {
}
