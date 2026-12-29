package com.github.peacockxt.service.user;

import com.github.peacockxt.dto.request.OAuth2LoginRequest;
import com.github.peacockxt.dto.response.TokenResponse;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.constants.LoggingStandard;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Field;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Outcome;
import com.github.peacockxt.models.User;
import com.github.peacockxt.models.UserOAuthIdentity;
import com.github.peacockxt.models.constant.UserStatus;
import com.github.peacockxt.repository.implementation.UserOAuthIdentityRepository;
import com.github.peacockxt.repository.implementation.UserRepository;
import com.github.peacockxt.security.oauth2.OAuth2UserInfo;
import com.github.peacockxt.security.oauth2.OAuth2VerifierRegistry;
import com.github.peacockxt.service.SnowflakeIdGenerator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.Optional;

@Service
@RequiredArgsConstructor
@Slf4j
public class Oauth2UserLoginService {

    private static final String DEFAULT_AVATAR = "default_avatar";
    private static final String DEFAULT_SYSTEM_ROLE = "MEMBER";
    private static final int MAX_USERNAME_BASE_LEN = 35;
    private static final int USERNAME_RETRY_LIMIT = 3;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final OAuth2VerifierRegistry verifierRegistry;
    private final UserOAuthIdentityRepository oauthIdentityRepository;
    private final UserRepository userRepository;
    private final UserLoginService userLoginService;
    private final SnowflakeIdGenerator snowflakeIdGenerator;
    private final TransactionTemplate transactionTemplate;

    public TokenResponse login(OAuth2LoginRequest request) {
        // 1. Verify OAuth2/OIDC token outside DB transaction (zero HikariCP connection held)
        OAuth2UserInfo userInfo = verifierRegistry.resolve(request.provider()).verify(request);

        if (!userInfo.emailVerified()) {
            throw AppException.forbidden("OAuth2 account email is not verified");
        }

        // 2. Lookup, auto-link by verified email, or JIT-provision in a short DB transaction
        User user = resolveOrProvisionUser(userInfo);

        if (UserStatus.isBlocked(user.getStatus())) {
            throw AppException.forbidden("Account is locked or disabled");
        }

        // 3. Issue JWT pair and warm Redis session/profile caches after DB commit
        return userLoginService.issueTokensForUser(user);
    }

    private User resolveOrProvisionUser(OAuth2UserInfo userInfo) {
        try {
            User resolved = transactionTemplate.execute(status -> findOrCreateInTransaction(userInfo));
            if (resolved == null) {
                throw AppException.unauthorized("Unable to resolve user account");
            }
            return resolved;
        } catch (DataIntegrityViolationException raceEx) {
            // Concurrent first-time login double-click: retry clean lookup on the winning row
            LoggingStandard.OAUTH2_PROVISION_RACE
                    .apply(log.atInfo(), Outcome.SUCCESS)
                    .addKeyValue(Field.LABEL_PROVIDER, userInfo.provider().getValue())
                    .addKeyValue(Field.LABEL_PROVIDER_USER_ID, userInfo.providerUserId())
                    .log("Concurrent OAuth2 provisioning detected, re-fetching existing user");
            User existing = transactionTemplate.execute(status -> lookupExistingUser(userInfo));
            if (existing != null) {
                return existing;
            }
            throw raceEx;
        }
    }

    private User findOrCreateInTransaction(OAuth2UserInfo userInfo) {
        String provider = userInfo.provider().getValue();
        String providerUserId = userInfo.providerUserId();

        // Branch 1: Returning user via immutable (provider, sub)
        Optional<UserOAuthIdentity> existingIdentity =
                oauthIdentityRepository.findByProviderAndProviderUserId(provider, providerUserId);
        if (existingIdentity.isPresent()) {
            return userRepository.findById(existingIdentity.get().getUserId())
                    .orElseThrow(() -> AppException.unauthorized("User does not exist"));
        }

        LocalDateTime now = LocalDateTime.now();

        // Branch 2: Safe auto-link to existing account with verified email
        Optional<User> existingByEmailOpt = userRepository.findByEmail(userInfo.email());
        if (existingByEmailOpt.isPresent()) {
            User existingByEmail = existingByEmailOpt.get();
            if (UserStatus.isBlocked(existingByEmail.getStatus())) {
                throw AppException.forbidden("Account is locked or disabled");
            }
            saveIdentity(existingByEmail.getUserId(), provider, providerUserId, userInfo.email(), now);
            return existingByEmail;
        }

        // Branch 3: JIT account creation
        Long userId = snowflakeIdGenerator.nextId();
        String username = generateUniqueUsername(userInfo.email(), userId);
        String firstName = (userInfo.firstName() != null && !userInfo.firstName().isBlank())
                ? userInfo.firstName()
                : extractEmailPrefix(userInfo.email());

        User newUser = User.builder()
                .userId(userId)
                .userName(username)
                .email(userInfo.email())
                .password(UserLoginService.OAUTH2_NO_LOCAL_PASSWORD)
                .firstName(firstName)
                .lastName(userInfo.lastName())
                .avatarUrl(DEFAULT_AVATAR)
                .status(UserStatus.ACTIVE.getValue())
                .systemRole(DEFAULT_SYSTEM_ROLE)
                .createAt(now)
                .updateAt(now)
                .createBy(userId)
                .updateBy(userId)
                .build();

        userRepository.saveAndFlush(newUser);
        saveIdentity(userId, provider, providerUserId, userInfo.email(), now);
        return newUser;
    }

    private User lookupExistingUser(OAuth2UserInfo userInfo) {
        return oauthIdentityRepository
                .findByProviderAndProviderUserId(userInfo.provider().getValue(), userInfo.providerUserId())
                .flatMap(identity -> userRepository.findById(identity.getUserId()))
                .or(() -> userRepository.findByEmail(userInfo.email()))
                .orElse(null);
    }

    private void saveIdentity(Long userId, String provider, String providerUserId, String email, LocalDateTime now) {
        UserOAuthIdentity identity = UserOAuthIdentity.builder()
                .identityId(snowflakeIdGenerator.nextId())
                .userId(userId)
                .provider(provider)
                .providerUserId(providerUserId)
                .providerEmail(email)
                .createAt(now)
                .build();
        oauthIdentityRepository.saveAndFlush(identity);
    }

    private String generateUniqueUsername(String email, Long userId) {
        String rawPrefix = extractEmailPrefix(email);
        String sanitized = rawPrefix.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]", "");
        if (sanitized.length() < 3) {
            sanitized = "user";
        }
        if (sanitized.length() > MAX_USERNAME_BASE_LEN) {
            sanitized = sanitized.substring(0, MAX_USERNAME_BASE_LEN);
        }
        if (!userRepository.existsByUserName(sanitized)) {
            return sanitized;
        }
        for (int i = 0; i < USERNAME_RETRY_LIMIT; i++) {
            String suffix = Long.toUnsignedString(SECURE_RANDOM.nextLong(), 36);
            String shortSuffix = suffix.length() > 6 ? suffix.substring(0, 6) : suffix;
            String candidate = sanitized + "_" + shortSuffix;
            if (!userRepository.existsByUserName(candidate)) {
                return candidate;
            }
        }
        return "u_" + userId;
    }

    private String extractEmailPrefix(String email) {
        int atIdx = email.indexOf('@');
        return atIdx > 0 ? email.substring(0, atIdx) : email;
    }
}
