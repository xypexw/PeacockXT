package com.github.peacockxt.infrastructure.cache.models;

import lombok.Builder;

import java.time.LocalDateTime;

@Builder
public record CachePost(
        Long postId,
        String title,
        String description,
        String status,
        LocalDateTime createAt,
        LocalDateTime updateAt,
        Long createBy,
        Long updateBy,
        Long teamId
) {
}
