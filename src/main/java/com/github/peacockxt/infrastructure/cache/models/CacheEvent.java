package com.github.peacockxt.infrastructure.cache.models;

import lombok.Builder;

import java.time.LocalDateTime;

@Builder
public record CacheEvent(
        Long eventId,
        String title,
        String content,
        String status,
        Long createBy,
        LocalDateTime createAt,
        LocalDateTime startTime,
        LocalDateTime endTime,
        Long teamId
) {
}
