package com.github.peacockxt.infrastructure.cache.models;

import lombok.Builder;

import java.time.LocalDateTime;

@Builder
public record CacheUser(
        Long userId,
        String userName,
        String firstName,
        String lastName,
        String email,
        String systemRole,
        String config,
        String status,
        LocalDateTime updateAt,
        LocalDateTime createAt,
        Long createBy,
        Long updateBy,
        String avatarUrl,
        String bio
) {
}
