package com.github.peacockxt.infrastructure.cache.models;

import lombok.Builder;

import java.time.LocalDateTime;

@Builder
public record CacheTeam(
        Long teamId,
        String name,
        String description,
        String status,
        String type,
        LocalDateTime createAt,
        LocalDateTime updateAt,
        Long createBy,
        Long updateBy
) {
}
