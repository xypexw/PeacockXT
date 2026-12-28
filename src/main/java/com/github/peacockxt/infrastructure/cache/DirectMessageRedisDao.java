package com.github.peacockxt.infrastructure.cache;

import com.github.peacockxt.infrastructure.cache.models.CacheDirectMessage;
import com.github.peacockxt.infrastructure.constants.RedisKey;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.Limit;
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
public class DirectMessageRedisDao {

    private static final int MAX_INDEX_SIZE = 300;

    private final RedisTemplate<String, CacheDirectMessage> dmRedisTemplate;
    private final StringRedisTemplate stringRedisTemplate;
    private final RedisBatch redisBatch;
    private final RedisOperationGuard redisGuard;

    public void cacheDirectMessageAndIndex(Long sessionId, CacheDirectMessage message) {
        if (sessionId == null || message == null || message.getMessageId() == null) {
            return;
        }

        redisGuard.safeWrite(() -> {
            Long messageId = message.getMessageId();

            dmRedisTemplate.opsForValue().set(
                    RedisKey.DIRECT_MESSAGE_DATA.build(messageId),
                    message,
                    addJitter(RedisKey.DIRECT_MESSAGE_DATA.getTtl())
            );

            String indexKey = RedisKey.SESSION_MSG_INDEX.build(sessionId);
            Duration indexTtl = addJitter(RedisKey.SESSION_MSG_INDEX.getTtl());
            stringRedisTemplate.execute(
                    RedisLuaScripts.ZSET_ADD_IF_EXISTS,
                    List.of(indexKey),
                    formatLexId(messageId),
                    String.valueOf(-(MAX_INDEX_SIZE + 1)),
                    String.valueOf(indexTtl.getSeconds())
            );
        }, "cacheDirectMessageAndIndex: sessionId=" + sessionId + ", messageId=" + message.getMessageId());
    }

    public void cacheSessionMessageIndex(Long sessionId, List<Long> messageIds) {
        if (sessionId == null || messageIds == null || messageIds.isEmpty()) {
            return;
        }

        redisGuard.safeWrite(() -> {
            String key = RedisKey.SESSION_MSG_INDEX.build(sessionId);
            var tuples = HashSet.<ZSetOperations.TypedTuple<String>>newHashSet(messageIds.size());
            for (Long messageId : messageIds) {
                if (messageId != null) {
                    tuples.add(new DefaultTypedTuple<>(formatLexId(messageId), 0.0));
                }
            }
            if (!tuples.isEmpty()) {
                stringRedisTemplate.opsForZSet().add(key, tuples);
                stringRedisTemplate.opsForZSet().removeRange(key, 0, -(MAX_INDEX_SIZE + 1));
                stringRedisTemplate.expire(key, addJitter(RedisKey.SESSION_MSG_INDEX.getTtl()));
            }
        }, "cacheSessionMessageIndex: sessionId=" + sessionId + ", size=" + messageIds.size());
    }

    public void cacheDirectMessages(List<CacheDirectMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }

        redisGuard.safeWrite(() -> {
            var messageMap = HashMap.<String, CacheDirectMessage>newHashMap(messages.size());
            for (CacheDirectMessage message : messages) {
                if (message != null && message.getMessageId() != null) {
                    messageMap.put(RedisKey.DIRECT_MESSAGE_DATA.build(message.getMessageId()), message);
                }
            }

            redisBatch.multiSetWithTtl(
                    dmRedisTemplate,
                    messageMap,
                    addJitter(RedisKey.DIRECT_MESSAGE_DATA.getTtl())
            );
        }, "cacheDirectMessages: size=" + messages.size());
    }

    public CacheDirectMessage findDirectMessage(Long messageId) {
        if (messageId == null) {
            return null;
        }
        return redisGuard.safeRead(
                () -> dmRedisTemplate.opsForValue().get(RedisKey.DIRECT_MESSAGE_DATA.build(messageId)),
                null,
                "findDirectMessage: messageId=" + messageId
        );
    }

    public List<CacheDirectMessage> findDirectMessages(List<Long> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) {
            return List.of();
        }

        return redisGuard.safeRead(() -> {
            var keys = buildKeys(RedisKey.DIRECT_MESSAGE_DATA, messageIds);
            if (keys.isEmpty()) {
                return List.of();
            }
            var messages = dmRedisTemplate.opsForValue().multiGet(keys);
            return (messages == null || messages.isEmpty()) ? List.of() : messages;
        }, List.of(), "findDirectMessages: size=" + messageIds.size());
    }

    public Set<Long> findDirectMessageIdsBefore(Long sessionId, Long cursorMessageId, int limit) {
        if (sessionId == null || limit <= 0) {
            return Set.of();
        }

        return redisGuard.safeRead(() -> {
            String indexKey = RedisKey.SESSION_MSG_INDEX.build(sessionId);
            Set<String> raw;
            if (cursorMessageId == null) {
                raw = stringRedisTemplate.opsForZSet().reverseRange(indexKey, 0, limit - 1);
            } else {
                raw = stringRedisTemplate.opsForZSet().reverseRangeByLex(
                        indexKey,
                        Range.leftUnbounded(Range.Bound.exclusive(formatLexId(cursorMessageId))),
                        Limit.limit().count(limit)
                );
            }
            return parseLongSet(raw);
        }, Set.of(), "findDirectMessageIdsBefore: sessionId=" + sessionId + ", cursor=" + cursorMessageId);
    }

    public void evictDirectMessage(Long messageId) {
        if (messageId == null) {
            return;
        }
        redisGuard.safeInvalidate(
                () -> dmRedisTemplate.delete(RedisKey.DIRECT_MESSAGE_DATA.build(messageId)),
                "evictDirectMessage: messageId=" + messageId
        );
    }
}
