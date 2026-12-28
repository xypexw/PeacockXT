package com.github.peacockxt.infrastructure.cache;

import com.github.peacockxt.infrastructure.cache.models.CacheEvent;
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
public class EventRedisDao {

    private static final int MAX_INDEX_SIZE = 500;

    private final RedisTemplate<String, CacheEvent> eventRedisTemplate;
    private final StringRedisTemplate stringRedisTemplate;
    private final RedisBatch redisBatch;
    private final RedisOperationGuard redisGuard;

    public void cacheEventAndIndex(Long teamId, CacheEvent event) {
        if (teamId == null || event == null || event.getEventId() == null) {
            return;
        }

        redisGuard.safeWrite(() -> {
            Long eventId = event.getEventId();

            eventRedisTemplate.opsForValue().set(
                    RedisKey.EVENT_DATA.build(eventId),
                    event,
                    addJitter(RedisKey.EVENT_DATA.getTtl())
            );

            String indexKey = RedisKey.TEAM_EVENT_INDEX.build(teamId);
            Duration indexTtl = addJitter(RedisKey.TEAM_EVENT_INDEX.getTtl());
            stringRedisTemplate.execute(
                    RedisLuaScripts.ZSET_ADD_IF_EXISTS,
                    List.of(indexKey),
                    formatLexId(eventId),
                    String.valueOf(-(MAX_INDEX_SIZE + 1)),
                    String.valueOf(indexTtl.getSeconds())
            );
        }, "cacheEventAndIndex: teamId=" + teamId + ", eventId=" + event.getEventId());
    }

    public void cacheEvents(List<CacheEvent> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        redisGuard.safeWrite(() -> {
            var eventMap = HashMap.<String, CacheEvent>newHashMap(events.size());
            for (CacheEvent event : events) {
                if (event != null && event.getEventId() != null) {
                    eventMap.put(RedisKey.EVENT_DATA.build(event.getEventId()), event);
                }
            }
            redisBatch.multiSetWithTtl(
                    eventRedisTemplate,
                    eventMap,
                    addJitter(RedisKey.EVENT_DATA.getTtl())
            );
        }, "cacheEvents: size=" + events.size());
    }

    public void cacheTeamEventIndex(Long teamId, List<Long> eventIds) {
        if (teamId == null || eventIds == null || eventIds.isEmpty()) {
            return;
        }
        redisGuard.safeWrite(() -> {
            String indexKey = RedisKey.TEAM_EVENT_INDEX.build(teamId);
            var tuples = HashSet.<ZSetOperations.TypedTuple<String>>newHashSet(eventIds.size());
            for (Long eventId : eventIds) {
                if (eventId != null) {
                    tuples.add(new DefaultTypedTuple<>(formatLexId(eventId), 0.0));
                }
            }
            if (!tuples.isEmpty()) {
                stringRedisTemplate.opsForZSet().add(indexKey, tuples);
                stringRedisTemplate.opsForZSet().removeRange(indexKey, 0, -(MAX_INDEX_SIZE + 1));
                stringRedisTemplate.expire(indexKey, addJitter(RedisKey.TEAM_EVENT_INDEX.getTtl()));
            }
        }, "cacheTeamEventIndex: teamId=" + teamId + ", size=" + eventIds.size());
    }

    public CacheEvent findEvent(Long eventId) {
        if (eventId == null) {
            return null;
        }
        return redisGuard.safeRead(
                () -> eventRedisTemplate.opsForValue().get(RedisKey.EVENT_DATA.build(eventId)),
                null,
                "findEvent: eventId=" + eventId
        );
    }

    public List<CacheEvent> findEvents(List<Long> eventIds) {
        if (eventIds == null || eventIds.isEmpty()) {
            return List.of();
        }
        return redisGuard.safeRead(() -> {
            var keys = buildKeys(RedisKey.EVENT_DATA, eventIds);
            if (keys.isEmpty()) {
                return List.of();
            }
            var events = eventRedisTemplate.opsForValue().multiGet(keys);
            return (events == null || events.isEmpty()) ? List.of() : events;
        }, List.of(), "findEvents: size=" + eventIds.size());
    }

    public Set<Long> findEventIdsBefore(Long teamId, Long cursorEventId, int limit) {
        if (teamId == null || limit <= 0) {
            return Set.of();
        }
        return redisGuard.safeRead(() -> {
            String indexKey = RedisKey.TEAM_EVENT_INDEX.build(teamId);
            Set<String> raw;
            if (cursorEventId == null) {
                raw = stringRedisTemplate.opsForZSet().reverseRange(indexKey, 0, limit - 1);
            } else {
                raw = stringRedisTemplate.opsForZSet().reverseRangeByLex(
                        indexKey,
                        Range.leftUnbounded(Range.Bound.exclusive(formatLexId(cursorEventId))),
                        Limit.limit().count(limit)
                );
            }
            return parseLongSet(raw);
        }, Set.of(), "findEventIdsBefore: teamId=" + teamId + ", cursor=" + cursorEventId);
    }

    public void evictEventAndIndex(Long teamId, Long eventId) {
        if (teamId == null || eventId == null) {
            return;
        }
        redisGuard.safeInvalidate(() -> {
            eventRedisTemplate.delete(RedisKey.EVENT_DATA.build(eventId));
            stringRedisTemplate.opsForZSet().remove(
                    RedisKey.TEAM_EVENT_INDEX.build(teamId),
                    formatLexId(eventId)
            );
        }, "evictEventAndIndex: teamId=" + teamId + ", eventId=" + eventId);
    }

    public void evictTeamEventIndex(Long teamId) {
        if (teamId == null) {
            return;
        }
        redisGuard.safeInvalidate(
                () -> stringRedisTemplate.delete(RedisKey.TEAM_EVENT_INDEX.build(teamId)),
                "evictTeamEventIndex: teamId=" + teamId
        );
    }
}
