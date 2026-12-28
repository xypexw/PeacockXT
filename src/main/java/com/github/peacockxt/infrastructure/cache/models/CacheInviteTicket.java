package com.github.peacockxt.infrastructure.cache.models;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.Builder;

import java.time.LocalDateTime;

@Builder
public record CacheInviteTicket(
        String code,
        @JsonFormat(shape = JsonFormat.Shape.STRING) Long teamId,
        String role,
        @JsonFormat(shape = JsonFormat.Shape.STRING) Long createdBy,
        Integer remainingUses,
        LocalDateTime expiresAt
) {
}
