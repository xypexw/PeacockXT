package com.github.peacockxt.dto.request;

import jakarta.validation.constraints.NotBlank;

public record OAuth2LoginRequest(
        @NotBlank(message = "OAuth2 provider must not be blank")
        String provider,

        @NotBlank(message = "OAuth2 token must not be blank")
        String token,

        String redirectUri
) {}
