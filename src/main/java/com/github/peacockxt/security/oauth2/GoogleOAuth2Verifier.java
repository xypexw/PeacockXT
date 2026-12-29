package com.github.peacockxt.security.oauth2;

import com.github.peacockxt.dto.request.OAuth2LoginRequest;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.exception.ErrorCode;
import com.github.peacockxt.infrastructure.constants.LoggingStandard;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Field;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Outcome;
import com.github.peacockxt.models.constant.OAuth2Provider;
import com.google.api.client.googleapis.auth.oauth2.GoogleIdToken;
import com.google.api.client.googleapis.auth.oauth2.GoogleIdTokenVerifier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.Locale;

@Component
@Slf4j
public class GoogleOAuth2Verifier implements OAuth2TokenVerifier {

    private final GoogleIdTokenVerifier googleIdTokenVerifier;
    private final List<String> allowedClientIds;

    public GoogleOAuth2Verifier(
            GoogleIdTokenVerifier googleIdTokenVerifier,
            @Value("${oauth2.google.client-ids:}") List<String> rawClientIds
    ) {
        this.googleIdTokenVerifier = googleIdTokenVerifier;
        this.allowedClientIds = rawClientIds.stream()
                .map(String::trim)
                .filter(id -> !id.isEmpty())
                .toList();
    }

    @Override
    public OAuth2Provider provider() {
        return OAuth2Provider.GOOGLE;
    }

    @Override
    public OAuth2UserInfo verify(OAuth2LoginRequest request) {
        if (allowedClientIds.isEmpty()) {
            throw new AppException(ErrorCode.INTERNAL_ERROR, "Google OAuth2 client ID is not configured");
        }

        GoogleIdToken idToken;
        try {
            idToken = googleIdTokenVerifier.verify(request.token().trim());
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            if (log.isDebugEnabled()) {
                LoggingStandard.OAUTH2_TOKEN_REJECTED
                        .apply(log.atDebug(), Outcome.FAILURE)
                        .addKeyValue(Field.LABEL_PROVIDER, OAuth2Provider.GOOGLE.getValue())
                        .addKeyValue(Field.LABEL_REASON, e.getMessage())
                        .log("Rejected malformed or invalid Google ID token");
            }
            throw AppException.unauthorized("Invalid or expired Google ID token");
        } catch (IOException e) {
            LoggingStandard.OAUTH2_JWKS_ERROR
                    .apply(log.atError(), Outcome.FAILURE)
                    .addKeyValue(Field.LABEL_PROVIDER, OAuth2Provider.GOOGLE.getValue())
                    .setCause(e)
                    .log("Failed to fetch Google public keys for ID token verification");
            throw new AppException(ErrorCode.INTERNAL_ERROR, "Unable to verify Google ID token right now");
        }

        if (idToken == null) {
            throw AppException.unauthorized("Invalid or expired Google ID token");
        }

        GoogleIdToken.Payload payload = idToken.getPayload();
        String subject = payload.getSubject();
        String rawEmail = payload.getEmail();
        if (subject == null || subject.isBlank() || rawEmail == null || rawEmail.isBlank()) {
            throw AppException.unauthorized("Google ID token is missing required identity claims");
        }

        String normalizedEmail = rawEmail.trim().toLowerCase(Locale.ROOT);
        String firstName = asTrimmedString(payload.get("given_name"));
        String lastName = asTrimmedString(payload.get("family_name"));

        if (firstName == null && lastName == null) {
            String fullName = asTrimmedString(payload.get("name"));
            if (fullName != null) {
                int spaceIdx = fullName.indexOf(' ');
                if (spaceIdx > 0) {
                    firstName = fullName.substring(0, spaceIdx).trim();
                    lastName = fullName.substring(spaceIdx + 1).trim();
                } else {
                    firstName = fullName;
                }
            }
        }

        return OAuth2UserInfo.builder()
                .provider(OAuth2Provider.GOOGLE)
                .providerUserId(subject.trim())
                .email(normalizedEmail)
                .emailVerified(Boolean.TRUE.equals(payload.getEmailVerified()))
                .firstName(firstName)
                .lastName(lastName)
                .build();
    }

    private String asTrimmedString(Object value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.toString().trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
