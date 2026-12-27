package com.github.peacockxt.security.oauth2;

import com.github.peacockxt.models.constant.OAuth2Provider;
import lombok.Builder;

@Builder
public record OAuth2UserInfo(
        OAuth2Provider provider,
        String providerUserId,
        String email,
        boolean emailVerified,
        String firstName,
        String lastName
) {}
