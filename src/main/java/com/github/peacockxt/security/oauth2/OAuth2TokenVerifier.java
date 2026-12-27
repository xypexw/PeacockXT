package com.github.peacockxt.security.oauth2;

import com.github.peacockxt.dto.request.OAuth2LoginRequest;
import com.github.peacockxt.models.constant.OAuth2Provider;

public interface OAuth2TokenVerifier {

    OAuth2Provider provider();

    OAuth2UserInfo verify(OAuth2LoginRequest request);
}
