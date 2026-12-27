package com.github.peacockxt.security.oauth2;

import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.models.constant.OAuth2Provider;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

@Component
public class OAuth2VerifierRegistry {

    private final Map<OAuth2Provider, OAuth2TokenVerifier> verifiers = new EnumMap<>(OAuth2Provider.class);

    public OAuth2VerifierRegistry(List<OAuth2TokenVerifier> verifierBeans) {
        for (OAuth2TokenVerifier verifier : verifierBeans) {
            verifiers.put(verifier.provider(), verifier);
        }
    }

    public OAuth2TokenVerifier resolve(String rawProvider) {
        OAuth2Provider provider = OAuth2Provider.parse(rawProvider);
        if (provider == null) {
            throw AppException.badRequest("Unsupported OAuth2 provider: " + rawProvider);
        }
        OAuth2TokenVerifier verifier = verifiers.get(provider);
        if (verifier == null) {
            throw AppException.badRequest("OAuth2 provider is not enabled: " + provider.getValue());
        }
        return verifier;
    }
}
