package com.github.peacockxt.dto.request.createrequest;

public record CreateTeamRequest(
        String description,
        String name,
        String type
) {}