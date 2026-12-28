package com.github.peacockxt.infrastructure.cache.models;

import lombok.Builder;

import java.time.LocalDateTime;

@Builder
public record CachePrivateSession(
        Long id,
        Long connectorId,
        Long receiverId,
        LocalDateTime createAt,
        String status,
        Long createBy
) {
}
