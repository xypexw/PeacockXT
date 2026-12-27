package com.github.peacockxt.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;

import java.time.LocalDateTime;

@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public record InviteTicketResponse(
        String code,
        Long teamId,
        String teamName,
        String teamDescription,
        String role,
        Integer remainingUses,
        LocalDateTime expiresAt
) {}
