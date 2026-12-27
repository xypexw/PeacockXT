package com.github.peacockxt.dto.request.createrequest;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

public record CreateInviteRequest(
        String role,

        @Min(value = 5, message = "Invite expiration must be at least 5 minutes")
        @Max(value = 10080, message = "Invite expiration must not exceed 7 days (10080 minutes)")
        Integer expiresInMinutes,

        @Min(value = 1, message = "maxUses must be at least 1")
        @Max(value = 1000, message = "maxUses must not exceed 1000")
        Integer maxUses
) {}
