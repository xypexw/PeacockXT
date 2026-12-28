package com.github.peacockxt.service.user;

import com.github.peacockxt.dto.request.updaterequest.UpdateUserProfileRequest;
import com.github.peacockxt.dto.response.UserResponse;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.UserSessionRedisStore;
import com.github.peacockxt.models.User;
import com.github.peacockxt.models.constant.UserStatus;
import com.github.peacockxt.repository.implementation.UserRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;

@Service
@RequiredArgsConstructor
@Slf4j
public class UserProfileService {

    private final UserRepository userRepository;
    private final UserSessionRedisStore userSessionRedisStore;
    private final AccessGuard accessGuard;

    @Transactional
    public UserResponse updateProfile(Long userId, UpdateUserProfileRequest request) {
        accessGuard.requireActiveCaller(userId);
        if (request == null || (request.firstName() == null && request.lastName() == null && request.bio() == null)) {
            throw AppException.badRequest("At least one profile field must be provided");
        }

        if (request.firstName() != null && request.firstName().isBlank()) {
            throw AppException.badRequest("First name must not be blank");
        }
        if (request.lastName() != null && request.lastName().isBlank()) {
            throw AppException.badRequest("Last name must not be blank");
        }
        if (request.bio() != null && request.bio().isBlank()) {
            throw AppException.badRequest("Bio must not be blank");
        }

        User user = userRepository.findById(userId).orElse(null);
        if (user == null || UserStatus.DELETED.matchesIgnoreCase(user.getStatus())) {
            throw AppException.notFound("User does not exist");
        }
        if (UserStatus.isBlocked(user.getStatus())) {
            throw AppException.forbidden("User account is blocked or deleted");
        }

        if (request.firstName() != null) {
            user.setFirstName(request.firstName().trim());
        }
        if (request.lastName() != null) {
            user.setLastName(request.lastName().trim());
        }
        if (request.bio() != null) {
            user.setBio(request.bio().trim());
        }
        user.setUpdateAt(LocalDateTime.now());
        user.setUpdateBy(userId);

        userRepository.save(user);

        afterCommit(() -> userSessionRedisStore.evictUserProfile(userId));

        return UserResponse.builder()
                .userId(user.getUserId())
                .userName(user.getUserName())
                .firstName(user.getFirstName())
                .lastName(user.getLastName())
                .fullName(buildFullName(user.getFirstName(), user.getLastName()))
                .email(user.getEmail())
                .status(user.getStatus())
                .avatarUrl(user.getAvatarUrl())
                .bio(user.getBio())
                .createAt(user.getCreateAt())
                .build();
    }

    private String buildFullName(String firstName, String lastName) {
        String first = firstName == null ? "" : firstName.trim();
        String last = lastName == null ? "" : lastName.trim();
        if (first.isEmpty() && last.isEmpty()) {
            return null;
        }
        if (first.isEmpty()) {
            return last;
        }
        if (last.isEmpty()) {
            return first;
        }
        return first + " " + last;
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
