package com.github.peacockxt.infrastructure.cache;

import com.github.peacockxt.infrastructure.cache.models.CachePrivateSession;
import com.github.peacockxt.infrastructure.constants.RedisKey;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.DefaultTypedTuple;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.github.peacockxt.infrastructure.cache.RedisCacheUtils.addJitter;
import static com.github.peacockxt.infrastructure.cache.RedisCacheUtils.buildKeys;
import static com.github.peacockxt.infrastructure.cache.RedisCacheUtils.formatLexId;
import static com.github.peacockxt.infrastructure.cache.RedisCacheUtils.parseLongSet;

@Component
@RequiredArgsConstructor
public class PrivateSessionRedisDao {

    private static final int MAX_INDEX_SIZE = 1_000;

    private final RedisTemplate<String, CachePrivateSession> privateSessionRedisTemplate;
    private final StringRedisTemplate stringRedisTemplate;
    private final RedisBatch redisBatch;
    private final RedisOperationGuard redisGuard;

    public void cacheSession(CachePrivateSession session) {
        if (session == null || session.getId() == null) {
            return;
        }
        redisGuard.safeWrite(
                () -> privateSessionRedisTemplate.opsForValue().set(
                        RedisKey.PRIVATE_SESSION_INFO.build(session.getId()),
                        session,
                        addJitter(RedisKey.PRIVATE_SESSION_INFO.getTtl())
                ),
                "cacheSession: sessionId=" + session.getId()
        );
    }

    public CachePrivateSession findSession(Long sessionId) {
        if (sessionId == null) {
            return null;
        }
        return redisGuard.safeRead(
                () -> privateSessionRedisTemplate.opsForValue().get(RedisKey.PRIVATE_SESSION_INFO.build(sessionId)),
                null,
                "findSession: sessionId=" + sessionId
        );
    }

    public void indexSessionForParticipants(Long receiverId, Long connectorId, Long sessionId) {
        if (receiverId == null || connectorId == null || sessionId == null) {
            return;
        }
        redisGuard.safeWrite(() -> {
            Duration indexTtl = addJitter(RedisKey.USER_INBOX_INDEX.getTtl());
            String formattedId = formatLexId(sessionId);
            String trimArg = String.valueOf(-(MAX_INDEX_SIZE + 1));
            String ttlArg = String.valueOf(indexTtl.getSeconds());

            stringRedisTemplate.execute(
                    RedisLuaScripts.ZSET_ADD_IF_EXISTS,
                    List.of(RedisKey.USER_INBOX_INDEX.build(receiverId)),
                    formattedId, trimArg, ttlArg
            );
            if (!receiverId.equals(connectorId)) {
                stringRedisTemplate.execute(
                        RedisLuaScripts.ZSET_ADD_IF_EXISTS,
                        List.of(RedisKey.USER_INBOX_INDEX.build(connectorId)),
                        formattedId, trimArg, ttlArg
                );
            }
        }, "indexSessionForParticipants: sessionId=" + sessionId);
    }

    public Set<Long> findUserInboxSessionIds(Long userId) {
        if (userId == null) {
            return Set.of();
        }
        return redisGuard.safeRead(() -> {
            Set<String> raw = stringRedisTemplate.opsForZSet()
                    .reverseRange(RedisKey.USER_INBOX_INDEX.build(userId), 0, -1);
            return parseLongSet(raw);
        }, Set.of(), "findUserInboxSessionIds: userId=" + userId);
    }

    public List<CachePrivateSession> findSessions(List<Long> sessionIds) {
        if (sessionIds == null || sessionIds.isEmpty()) {
            return List.of();
        }
        return redisGuard.safeRead(() -> {
            var keys = buildKeys(RedisKey.PRIVATE_SESSION_INFO, sessionIds);
            if (keys.isEmpty()) {
                return List.of();
            }
            var result = privateSessionRedisTemplate.opsForValue().multiGet(keys);
            return (result == null || result.isEmpty()) ? List.of() : result;
        }, List.of(), "findSessions: size=" + sessionIds.size());
    }

    public void cacheUserInboxIndex(Long userId, List<Long> sessionIds) {
        if (userId == null || sessionIds == null || sessionIds.isEmpty()) {
            return;
        }
        redisGuard.safeWrite(() -> {
            String key = RedisKey.USER_INBOX_INDEX.build(userId);
            var tuples = HashSet.<ZSetOperations.TypedTuple<String>>newHashSet(sessionIds.size());
            for (Long id : sessionIds) {
                if (id != null) {
                    tuples.add(new DefaultTypedTuple<>(formatLexId(id), 0.0));
                }
            }
            if (!tuples.isEmpty()) {
                stringRedisTemplate.opsForZSet().add(key, tuples);
                stringRedisTemplate.opsForZSet().removeRange(key, 0, -(MAX_INDEX_SIZE + 1));
                stringRedisTemplate.expire(key, addJitter(RedisKey.USER_INBOX_INDEX.getTtl()));
            }
        }, "cacheUserInboxIndex: userId=" + userId + ", size=" + sessionIds.size());
    }

    public void cacheSessions(List<CachePrivateSession> sessions) {
        if (sessions == null || sessions.isEmpty()) {
            return;
        }
        redisGuard.safeWrite(() -> {
            var sessionMap = HashMap.<String, CachePrivateSession>newHashMap(sessions.size());
            for (CachePrivateSession session : sessions) {
                if (session != null && session.getId() != null) {
                    sessionMap.put(RedisKey.PRIVATE_SESSION_INFO.build(session.getId()), session);
                }
            }
            redisBatch.multiSetWithTtl(
                    privateSessionRedisTemplate,
                    sessionMap,
                    addJitter(RedisKey.PRIVATE_SESSION_INFO.getTtl())
            );
        }, "cacheSessions: size=" + sessions.size());
    }

    public void evictSession(Long sessionId) {
        if (sessionId == null) {
            return;
        }
        redisGuard.safeInvalidate(
                () -> privateSessionRedisTemplate.delete(RedisKey.PRIVATE_SESSION_INFO.build(sessionId)),
                "evictSession: sessionId=" + sessionId
        );
    }
}
