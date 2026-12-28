package com.github.peacockxt.infrastructure.cache.models;

import lombok.Builder;

import java.time.LocalDateTime;

@Builder
public record CacheDirectMessage(
        Long messageId,
        String content,
        Long senderId,
        String status,
        LocalDateTime updatedAt,
        LocalDateTime createAt,
        LocalDateTime sendAt,
        Long replyToId,
        Long sessionId
) {
}
