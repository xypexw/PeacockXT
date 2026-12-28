package com.github.peacockxt.infrastructure.cache.models;

import lombok.Builder;

import java.time.LocalDateTime;

@Builder
public record CacheMessage(
        Long messageId,
        String content,
        Long senderId,
        LocalDateTime createAt,
        LocalDateTime updateAt,
        String status,
        Long replyToId,
        Long channelId
) {
}
