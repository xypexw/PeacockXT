package com.github.peacockxt.infrastructure.cache.models;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CacheInviteTicket {
    private String code;

    @JsonFormat(shape = JsonFormat.Shape.STRING)
    private Long teamId;

    private String role;

    @JsonFormat(shape = JsonFormat.Shape.STRING)
    private Long createdBy;

    private Integer remainingUses;
    private LocalDateTime expiresAt;
}
