package com.github.peacockxt.service.user;

import com.github.peacockxt.dto.response.UserResponse;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.UserSessionRedisStore;
import com.github.peacockxt.infrastructure.cache.models.CacheUser;
import com.github.peacockxt.models.User;
import com.github.peacockxt.models.constant.UserStatus;
import com.github.peacockxt.repository.implementation.UserRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.provider.UserProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Service
@Slf4j
@RequiredArgsConstructor
public class ReadUserService {

    private static final int MAX_BULK_USERS = 100;

    private final UserRepository userRepository;
    private final UserSessionRedisStore userSessionRedisStore;
    private final AccessGuard accessGuard;

    public UserResponse getUserById(Long requesterId, Long targetUserId) {
        accessGuard.requireActiveCaller(requesterId);
        if (targetUserId == null) {
            throw AppException.badRequest("Target userId is required");
        }

        List<UserResponse> users = loadAndMapUsers(requesterId, Collections.singletonList(targetUserId));
        if (users.isEmpty()) {
            throw AppException.notFound("User does not exist");
        }
        return users.get(0);
    }

    public List<UserResponse> getUsersByIds(Long requesterId, List<Long> userIds) {
        accessGuard.requireActiveCaller(requesterId);
        if (userIds == null || userIds.isEmpty()) {
            return Collections.emptyList();
        }
        if (userIds.size() > MAX_BULK_USERS) {
            throw AppException.badRequest("Maximum " + MAX_BULK_USERS + " userIds per request");
        }

        List<Long> uniqueIds = new ArrayList<>(userIds.size());
        for (Long id : new LinkedHashSet<>(userIds)) {
            if (id != null) {
                uniqueIds.add(id);
            }
        }
        if (uniqueIds.isEmpty()) {
            return Collections.emptyList();
        }

        return loadAndMapUsers(requesterId, uniqueIds);
    }

    public UserResponse searchByUsername(Long requesterId, String username) {
        accessGuard.requireActiveCaller(requesterId);
        if (username == null || username.isBlank()) {
            throw AppException.badRequest("Username is required");
        }

        String normalized = username.trim().toLowerCase(Locale.ROOT);
        Long cachedUserId = userSessionRedisStore.findUserIdByUsername(normalized);
        if (cachedUserId != null) {
            return getUserById(requesterId, cachedUserId);
        }

        User entity = userRepository.findByUserName(normalized).orElse(null);
        if (entity == null || isDeleted(entity.getStatus())) {
            throw AppException.notFound("User does not exist");
        }

        CacheUser cacheUser = UserProvider.toCacheUser(entity);
        userSessionRedisStore.cacheUsernameMapping(normalized, cacheUser.userId());
        userSessionRedisStore.cacheUserProfile(cacheUser);

        return toResponse(cacheUser, requesterId);
    }

    private List<UserResponse> loadAndMapUsers(Long requesterId, List<Long> uniqueIds) {
        List<CacheUser> cachedUsers = userSessionRedisStore.findUserProfiles(uniqueIds);
        Map<Long, CacheUser> userMap = new HashMap<>(uniqueIds.size());
        if (cachedUsers != null) {
            for (CacheUser cached : cachedUsers) {
                if (cached != null && cached.userId() != null && !isDeleted(cached.status())) {
                    userMap.put(cached.userId(), cached);
                }
            }
        }

        List<Long> missingIds = new ArrayList<>();
        for (Long id : uniqueIds) {
            if (!userMap.containsKey(id)) {
                missingIds.add(id);
            }
        }

        if (!missingIds.isEmpty()) {
            List<User> dbUsers = userRepository.findAllById(missingIds);
            List<CacheUser> toCache = new ArrayList<>(dbUsers.size());
            for (User entity : dbUsers) {
                if (entity == null || isDeleted(entity.getStatus())) {
                    continue;
                }
                CacheUser cacheUser = UserProvider.toCacheUser(entity);
                userMap.put(cacheUser.userId(), cacheUser);
                toCache.add(cacheUser);
            }
            if (!toCache.isEmpty()) {
                userSessionRedisStore.cacheUserProfiles(toCache);
            }
        }

        List<Long> activeIds = new ArrayList<>(userMap.size());
        for (Long id : uniqueIds) {
            if (userMap.containsKey(id)) {
                activeIds.add(id);
            }
        }
        if (activeIds.isEmpty()) {
            return Collections.emptyList();
        }

        List<UserResponse> responses = new ArrayList<>(activeIds.size());
        for (Long id : activeIds) {
            CacheUser user = userMap.get(id);
            responses.add(toResponse(user, requesterId));
        }
        return responses;
    }

    private UserResponse toResponse(CacheUser user, Long requesterId) {
        boolean isSelf = requesterId.equals(user.userId());
        return UserResponse.builder()
                .userId(user.userId())
                .userName(user.userName())
                .firstName(user.firstName())
                .lastName(user.lastName())
                .fullName(buildFullName(user.firstName(), user.lastName()))
                .email(isSelf ? user.email() : null)
                .status(user.status())
                .avatarUrl(user.avatarUrl())
                .bio(user.bio())
                .createAt(user.createAt())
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

    private boolean isDeleted(String status) {
        return UserStatus.DELETED.matchesIgnoreCase(status);
    }
}
