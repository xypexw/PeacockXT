package com.github.peacockxt.infrastructure.cache.models;

import lombok.Builder;

import java.time.LocalDateTime;

@Builder
public record CacheMembership(
        Long membershipId,
        Long userId,
        Long teamId,
        String role,
        String status,
        LocalDateTime joinedAt
) {
}
