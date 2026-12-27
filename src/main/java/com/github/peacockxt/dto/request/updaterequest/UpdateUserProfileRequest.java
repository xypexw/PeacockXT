package com.github.peacockxt.dto.request.updaterequest;

import jakarta.validation.constraints.Size;

public record UpdateUserProfileRequest(
        @Size(max = 100, message = "First name must not exceed 100 characters")
        String firstName,

        @Size(max = 100, message = "Last name must not exceed 100 characters")
        String lastName,

        @Size(max = 500, message = "Bio must not exceed 500 characters")
        String bio
) {}
