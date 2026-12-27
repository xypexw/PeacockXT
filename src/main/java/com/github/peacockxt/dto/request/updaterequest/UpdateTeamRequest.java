package com.github.peacockxt.dto.request.updaterequest;

import jakarta.validation.constraints.Size;

public record UpdateTeamRequest(
        @Size(max = 255, message = "Team name must not exceed 255 characters")
        String name,
        String description,
        String type
) {}