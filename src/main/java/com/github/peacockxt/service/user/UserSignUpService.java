package com.github.peacockxt.service.user;

import com.github.peacockxt.dto.request.createrequest.RegisterRequest;
import com.github.peacockxt.dto.response.TokenResponse;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.UserSessionRedisStore;
import com.github.peacockxt.infrastructure.cache.models.CacheUser;
import com.github.peacockxt.models.User;
import com.github.peacockxt.models.constant.UserStatus;
import com.github.peacockxt.repository.implementation.UserRepository;
import com.github.peacockxt.security.JwtService;
import com.github.peacockxt.service.SnowflakeIdGenerator;
import com.github.peacockxt.service.provider.UserProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.Locale;

@Service
@RequiredArgsConstructor
@Slf4j
public class UserSignUpService {

    private static final String DEFAULT_AVATAR = "default_avatar";
    private static final String DEFAULT_SYSTEM_ROLE = "MEMBER";
    private static final int ACCESS_TOKEN_EXP = 900_000;
    private static final int REFRESH_TOKEN_EXP = 604_800_000;

    private final UserRepository userRepository;
    private final UserSessionRedisStore userSessionRedisStore;
    private final PasswordEncoder passwordEncoder;
    private final SnowflakeIdGenerator snowflakeIdGenerator;
    private final JwtService jwtService;

    @Transactional
    public TokenResponse register(RegisterRequest request) {
        String normalizedUsername = request.username().trim().toLowerCase(Locale.ROOT);
        String normalizedEmail = request.email().trim().toLowerCase(Locale.ROOT);
        String firstName = request.firstName().trim();
        String lastName = request.lastName().trim();

        if (userRepository.existsByUserName(normalizedUsername)) {
            throw AppException.conflict("Username already exists");
        }
        if (userRepository.existsByEmail(normalizedEmail)) {
            throw AppException.conflict("Email already exists");
        }

        LocalDateTime now = LocalDateTime.now();
        Long userId = snowflakeIdGenerator.nextId();

        User user = User.builder()
                .userId(userId)
                .userName(normalizedUsername)
                .email(normalizedEmail)
                .password(passwordEncoder.encode(request.password()))
                .firstName(firstName)
                .lastName(lastName)
                .avatarUrl(DEFAULT_AVATAR)
                .status(UserStatus.ACTIVE.getValue())
                .systemRole(DEFAULT_SYSTEM_ROLE)
                .createAt(now)
                .updateAt(now)
                .createBy(userId)
                .updateBy(userId)
                .build();

        userRepository.saveAndFlush(user);

        String accessToken = jwtService.generateAccessToken(
                user.getUserId(), user.getUserName(), user.getSystemRole(), ACCESS_TOKEN_EXP
        );
        String refreshToken = jwtService.generateRefreshToken(user.getUserId(), REFRESH_TOKEN_EXP);

        CacheUser cacheUser = UserProvider.toCacheUser(user);
        afterCommit(() -> {
            userSessionRedisStore.cacheUserProfile(cacheUser);
            userSessionRedisStore.cacheUsernameMapping(normalizedUsername, userId);
            userSessionRedisStore.saveSessionToken(userId, accessToken);
            userSessionRedisStore.saveRefreshToken(userId, refreshToken);
        });

        return TokenResponse.builder()
                .accessToken(accessToken)
                .refreshToken(refreshToken)
                .build();
    }

    private void afterCommit(Runnable task) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }
}
