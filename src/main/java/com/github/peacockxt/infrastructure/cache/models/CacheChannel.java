package com.github.peacockxt.infrastructure.cache.models;

import lombok.Builder;

import java.time.LocalDateTime;

@Builder
public record CacheChannel(
        Long channelId,
        String name,
        String description,
        String status,
        Long createBy,
        Long updateBy,
        LocalDateTime createAt,
        LocalDateTime updateAt,
        Long teamId
) {
}
