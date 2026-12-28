package com.github.peacockxt.infrastructure.cache;

import com.github.peacockxt.infrastructure.cache.models.CacheUser;
import com.github.peacockxt.infrastructure.constants.RedisKey;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.github.peacockxt.infrastructure.cache.RedisCacheUtils.addJitter;
import static com.github.peacockxt.infrastructure.cache.RedisCacheUtils.buildKeys;

@Component
@RequiredArgsConstructor
public class UserSessionRedisDao {

    private final RedisTemplate<String, CacheUser> userRedisTemplate;
    private final RedisTemplate<String, Long> userIdRedisTemplate;
    private final StringRedisTemplate stringRedisTemplate;
    private final RedisBatch redisBatch;
    private final RedisOperationGuard redisGuard;

    // ==========================================
    // 1. USERNAME - USER_ID MAPPING
    // ==========================================

    public void cacheUsernameMapping(String username, Long userId) {
        if (username == null || userId == null) {
            return;
        }
        redisGuard.safeWrite(
                () -> userIdRedisTemplate.opsForValue().set(
                        RedisKey.USER_MAPPING_USERNAME.build(username),
                        userId,
                        addJitter(RedisKey.USER_MAPPING_USERNAME.getTtl())
                ),
                "cacheUsernameMapping: username=" + username + ", userId=" + userId
        );
    }

    public Long findUserIdByUsername(String username) {
        if (username == null) {
            return null;
        }
        return redisGuard.safeRead(
                () -> userIdRedisTemplate.opsForValue().get(RedisKey.USER_MAPPING_USERNAME.build(username)),
                null,
                "findUserIdByUsername: username=" + username
        );
    }

    // ==========================================
    // 2. USER PROFILE CACHE
    // ==========================================

    public boolean existsUserProfile(Long userId) {
        if (userId == null) {
            return false;
        }
        return Boolean.TRUE.equals(redisGuard.safeRead(
                () -> userRedisTemplate.hasKey(RedisKey.USER_PROFILE.build(userId)),
                false,
                "existsUserProfile: userId=" + userId
        ));
    }

    public void cacheUserProfile(CacheUser user) {
        if (user == null || user.getUserId() == null) {
            return;
        }
        redisGuard.safeWrite(
                () -> userRedisTemplate.opsForValue().set(
                        RedisKey.USER_PROFILE.build(user.getUserId()),
                        user,
                        addJitter(RedisKey.USER_PROFILE.getTtl())
                ),
                "cacheUserProfile: userId=" + user.getUserId()
        );
    }

    public CacheUser findUserProfile(Long userId) {
        if (userId == null) {
            return null;
        }
        return redisGuard.safeRead(
                () -> userRedisTemplate.opsForValue().get(RedisKey.USER_PROFILE.build(userId)),
                null,
                "findUserProfile: userId=" + userId
        );
    }

    public List<CacheUser> findUserProfiles(List<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return List.of();
        }
        return redisGuard.safeRead(() -> {
            var keys = buildKeys(RedisKey.USER_PROFILE, userIds);
            if (keys.isEmpty()) {
                return List.of();
            }
            var cached = userRedisTemplate.opsForValue().multiGet(keys);
            return (cached == null || cached.isEmpty()) ? List.of() : cached;
        }, List.of(), "findUserProfiles: size=" + userIds.size());
    }

    public void cacheUserProfiles(List<CacheUser> users) {
        if (users == null || users.isEmpty()) {
            return;
        }
        redisGuard.safeWrite(() -> {
            var profileMap = HashMap.<String, CacheUser>newHashMap(users.size());
            for (CacheUser user : users) {
                if (user != null && user.getUserId() != null) {
                    profileMap.put(RedisKey.USER_PROFILE.build(user.getUserId()), user);
                }
            }
            redisBatch.multiSetWithTtl(
                    userRedisTemplate,
                    profileMap,
                    addJitter(RedisKey.USER_PROFILE.getTtl())
            );
        }, "cacheUserProfiles: size=" + users.size());
    }

    public void evictUserProfile(Long userId) {
        if (userId == null) {
            return;
        }
        redisGuard.safeInvalidate(
                () -> userRedisTemplate.delete(RedisKey.USER_PROFILE.build(userId)),
                "evictUserProfile: userId=" + userId
        );
    }

    // ==========================================
    // 3. SESSION & REFRESH TOKEN (AUTH)
    // ==========================================

    public void saveSessionToken(Long userId, String accessToken) {
        if (userId == null || accessToken == null || accessToken.isBlank()) {
            return;
        }
        redisGuard.safeWrite(
                () -> stringRedisTemplate.opsForValue().set(
                        RedisKey.SESSION_TOKEN.build(accessToken),
                        String.valueOf(userId),
                        RedisKey.SESSION_TOKEN.getTtl()
                ),
                "saveSessionToken: userId=" + userId
        );
    }

    public void saveRefreshToken(Long userId, String refreshToken) {
        if (userId == null || refreshToken == null || refreshToken.isBlank()) {
            return;
        }
        redisGuard.safeWrite(
                () -> stringRedisTemplate.opsForValue().set(
                        RedisKey.REFRESH_TOKEN.build(refreshToken),
                        String.valueOf(userId),
                        RedisKey.REFRESH_TOKEN.getTtl()
                ),
                "saveRefreshToken: userId=" + userId
        );
    }

    public String findUserIdByRefreshToken(String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) {
            return null;
        }
        return redisGuard.safeRead(
                () -> stringRedisTemplate.opsForValue().get(RedisKey.REFRESH_TOKEN.build(refreshToken)),
                null,
                "findUserIdByRefreshToken"
        );
    }

    public boolean existsSessionToken(String tokenKey) {
        if (tokenKey == null || tokenKey.isBlank()) {
            return false;
        }
        return Boolean.TRUE.equals(redisGuard.safeRead(
                () -> stringRedisTemplate.hasKey(RedisKey.SESSION_TOKEN.build(tokenKey)),
                false,
                "existsSessionToken"
        ));
    }

    // ==========================================
    // 4. USER PRESENCE (ONLINE STATUS)
    // ==========================================

    public void markUserOnline(Long userId) {
        if (userId == null) {
            return;
        }
        redisGuard.safeWrite(
                () -> stringRedisTemplate.opsForValue().set(
                        RedisKey.USER_ONLINE.build(userId),
                        String.valueOf(System.currentTimeMillis()),
                        RedisKey.USER_ONLINE.getTtl()
                ),
                "markUserOnline: userId=" + userId
        );
    }

    public boolean isUserOnline(Long userId) {
        if (userId == null) {
            return false;
        }
        return Boolean.TRUE.equals(redisGuard.safeRead(
                () -> stringRedisTemplate.hasKey(RedisKey.USER_ONLINE.build(userId)),
                false,
                "isUserOnline: userId=" + userId
        ));
    }

    public Set<Long> findOnlineUserIds(List<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Set.of();
        }
        return redisGuard.safeRead(() -> {
            var keys = buildKeys(RedisKey.USER_ONLINE, userIds);
            if (keys.isEmpty()) {
                return Set.of();
            }
            var values = stringRedisTemplate.opsForValue().multiGet(keys);
            if (values == null || values.isEmpty()) {
                return Set.of();
            }
            var onlineIds = HashSet.<Long>newHashSet(values.size());
            int valueIndex = 0;
            for (Long userId : userIds) {
                if (userId == null) {
                    continue;
                }
                if (valueIndex >= values.size()) {
                    break;
                }
                if (values.get(valueIndex) != null) {
                    onlineIds.add(userId);
                }
                valueIndex++;
            }
            return onlineIds;
        }, Set.of(), "findOnlineUserIds: size=" + userIds.size());
    }
}
