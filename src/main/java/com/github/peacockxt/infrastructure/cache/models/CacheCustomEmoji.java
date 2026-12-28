package com.github.peacockxt.infrastructure.cache.models;

import lombok.Builder;

@Builder
public record CacheCustomEmoji(
        Long emojiId,
        String emojiName,
        String imageUrl,
        Long createBy,
        Long teamId,
        String status
) {
}
