package com.github.peacockxt.dto.request.createrequest;

public record CreateMembershipRequest(
        Long targetUserId,
        String role
) {}