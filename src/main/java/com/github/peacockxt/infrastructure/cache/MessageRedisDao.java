package com.github.peacockxt.infrastructure.cache;

import com.github.peacockxt.infrastructure.cache.models.CacheMessage;
import com.github.peacockxt.infrastructure.constants.RedisKey;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.Limit;
import org.springframework.data.redis.core.DefaultTypedTuple;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations.TypedTuple;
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
public class MessageRedisDao {

    private static final int MAX_INDEX_SIZE = 300;

    private final RedisTemplate<String, CacheMessage> messageRedisTemplate;
    private final StringRedisTemplate stringRedisTemplate;
    private final RedisBatch redisBatch;
    private final RedisOperationGuard redisGuard;

    public void cacheMessageAndIndex(Long channelId, CacheMessage message) {
        if (channelId == null || message == null || message.getMessageId() == null) {
            return;
        }

        redisGuard.safeWrite(() -> {
            Long messageId = message.getMessageId();

            messageRedisTemplate.opsForValue().set(
                    RedisKey.MESSAGE_DATA.build(messageId),
                    message,
                    addJitter(RedisKey.MESSAGE_DATA.getTtl())
            );

            String indexKey = RedisKey.CHANNEL_MSG_INDEX.build(channelId);
            Duration indexTtl = addJitter(RedisKey.CHANNEL_MSG_INDEX.getTtl());
            stringRedisTemplate.execute(
                    RedisLuaScripts.ZSET_ADD_IF_EXISTS,
                    List.of(indexKey),
                    formatLexId(messageId),
                    String.valueOf(-(MAX_INDEX_SIZE + 1)),
                    String.valueOf(indexTtl.getSeconds())
            );
        }, "cacheMessageAndIndex: channelId=" + channelId + ", messageId=" + message.getMessageId());
    }

    public CacheMessage findMessage(Long messageId) {
        if (messageId == null) {
            return null;
        }
        return redisGuard.safeRead(
                () -> messageRedisTemplate.opsForValue().get(RedisKey.MESSAGE_DATA.build(messageId)),
                null,
                "findMessage: messageId=" + messageId
        );
    }

    public List<CacheMessage> findMessages(List<Long> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) {
            return List.of();
        }

        return redisGuard.safeRead(() -> {
            var keys = buildKeys(RedisKey.MESSAGE_DATA, messageIds);
            if (keys.isEmpty()) {
                return List.of();
            }
            var messages = messageRedisTemplate.opsForValue().multiGet(keys);
            return (messages == null || messages.isEmpty()) ? List.of() : messages;
        }, List.of(), "findMessages: size=" + messageIds.size());
    }

    public boolean existsMessage(Long messageId) {
        if (messageId == null) {
            return false;
        }
        return Boolean.TRUE.equals(redisGuard.safeRead(
                () -> messageRedisTemplate.hasKey(RedisKey.MESSAGE_DATA.build(messageId)),
                false,
                "existsMessage: messageId=" + messageId
        ));
    }

    public Set<Long> findMessageIdsBefore(Long channelId, Long cursorMessageId, int limit) {
        if (channelId == null || limit <= 0) {
            return Set.of();
        }

        return redisGuard.safeRead(() -> {
            String indexKey = RedisKey.CHANNEL_MSG_INDEX.build(channelId);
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
        }, Set.of(), "findMessageIdsBefore: channelId=" + channelId + ", cursor=" + cursorMessageId);
    }

    public void evictMessage(Long messageId) {
        if (messageId == null) {
            return;
        }
        redisGuard.safeInvalidate(
                () -> messageRedisTemplate.delete(RedisKey.MESSAGE_DATA.build(messageId)),
                "evictMessage: messageId=" + messageId
        );
    }

    public void evictChannelMessageIndex(Long channelId) {
        if (channelId == null) {
            return;
        }
        redisGuard.safeInvalidate(
                () -> stringRedisTemplate.delete(RedisKey.CHANNEL_MSG_INDEX.build(channelId)),
                "evictChannelMessageIndex: channelId=" + channelId
        );
    }

    public void cacheMessages(List<CacheMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }

        redisGuard.safeWrite(() -> {
            var messageMap = HashMap.<String, CacheMessage>newHashMap(messages.size());
            for (CacheMessage message : messages) {
                if (message != null && message.getMessageId() != null) {
                    messageMap.put(RedisKey.MESSAGE_DATA.build(message.getMessageId()), message);
                }
            }
            redisBatch.multiSetWithTtl(
                    messageRedisTemplate,
                    messageMap,
                    addJitter(RedisKey.MESSAGE_DATA.getTtl())
            );
        }, "cacheMessages: size=" + messages.size());
    }

    public void cacheChannelMessageIndex(Long channelId, List<Long> messageIds) {
        if (channelId == null || messageIds == null || messageIds.isEmpty()) {
            return;
        }

        redisGuard.safeWrite(() -> {
            String key = RedisKey.CHANNEL_MSG_INDEX.build(channelId);
            var tuples = HashSet.<TypedTuple<String>>newHashSet(messageIds.size());
            for (Long messageId : messageIds) {
                if (messageId != null) {
                    tuples.add(new DefaultTypedTuple<>(formatLexId(messageId), 0.0));
                }
            }
            if (!tuples.isEmpty()) {
                stringRedisTemplate.opsForZSet().add(key, tuples);
                stringRedisTemplate.opsForZSet().removeRange(key, 0, -(MAX_INDEX_SIZE + 1));
                stringRedisTemplate.expire(key, addJitter(RedisKey.CHANNEL_MSG_INDEX.getTtl()));
            }
        }, "cacheChannelMessageIndex: channelId=" + channelId + ", size=" + messageIds.size());
    }
}
