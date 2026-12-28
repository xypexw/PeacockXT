package com.github.peacockxt.infrastructure.cache;

import com.github.peacockxt.infrastructure.cache.models.CacheChannel;
import com.github.peacockxt.infrastructure.cache.models.CacheTeam;
import com.github.peacockxt.infrastructure.cache.models.CacheTeamSearchResult;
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
public class TeamChannelRedisDao {

    private static final int MAX_INDEX_SIZE = 500;

    private final RedisTemplate<String, CacheChannel> channelRedisTemplate;
    private final StringRedisTemplate stringRedisTemplate;
    private final RedisTemplate<String, CacheTeam> teamRedisTemplate;
    private final RedisTemplate<String, CacheTeamSearchResult> teamSearchRedisTemplate;
    private final RedisBatch redisBatch;
    private final RedisOperationGuard redisGuard;

    // ==========================================
    // 1. TEAM CHANNELS INDEX (ZSET)
    // ==========================================

    public void indexTeamChannel(Long teamId, Long channelId) {
        if (teamId == null || channelId == null) {
            return;
        }
        redisGuard.safeWrite(() -> {
            String indexKey = RedisKey.TEAM_CHANNELS.build(teamId);
            Duration indexTtl = addJitter(RedisKey.TEAM_CHANNELS.getTtl());
            stringRedisTemplate.execute(
                    RedisLuaScripts.ZSET_ADD_IF_EXISTS,
                    List.of(indexKey),
                    formatLexId(channelId),
                    String.valueOf(-(MAX_INDEX_SIZE + 1)),
                    String.valueOf(indexTtl.getSeconds())
            );
        }, "indexTeamChannel: teamId=" + teamId + ", channelId=" + channelId);
    }

    public void removeChannelFromIndex(Long teamId, Long channelId) {
        if (teamId == null || channelId == null) {
            return;
        }
        redisGuard.safeInvalidate(
                () -> stringRedisTemplate.opsForZSet().remove(
                        RedisKey.TEAM_CHANNELS.build(teamId),
                        formatLexId(channelId)
                ),
                "removeChannelFromIndex: teamId=" + teamId + ", channelId=" + channelId
        );
    }

    public void evictTeamChannelIndex(Long teamId) {
        if (teamId == null) {
            return;
        }
        redisGuard.safeInvalidate(
                () -> stringRedisTemplate.delete(RedisKey.TEAM_CHANNELS.build(teamId)),
                "evictTeamChannelIndex: teamId=" + teamId
        );
    }

    public Set<Long> findChannelIdsBefore(Long teamId, Long cursorId, int limit) {
        if (teamId == null || limit <= 0) {
            return Set.of();
        }
        return redisGuard.safeRead(() -> {
            String indexKey = RedisKey.TEAM_CHANNELS.build(teamId);
            Set<String> raw;
            if (cursorId == null) {
                raw = stringRedisTemplate.opsForZSet().reverseRange(indexKey, 0, limit - 1);
            } else {
                raw = stringRedisTemplate.opsForZSet().reverseRangeByLex(
                        indexKey,
                        Range.leftUnbounded(Range.Bound.exclusive(formatLexId(cursorId))),
                        Limit.limit().count(limit)
                );
            }
            return parseLongSet(raw);
        }, Set.of(), "findChannelIdsBefore: teamId=" + teamId + ", cursor=" + cursorId);
    }

    public void cacheTeamChannelIndex(Long teamId, List<Long> channelIds) {
        if (teamId == null || channelIds == null || channelIds.isEmpty()) {
            return;
        }

        redisGuard.safeWrite(() -> {
            String key = RedisKey.TEAM_CHANNELS.build(teamId);
            var tuples = HashSet.<ZSetOperations.TypedTuple<String>>newHashSet(channelIds.size());
            for (Long channelId : channelIds) {
                if (channelId != null) {
                    tuples.add(new DefaultTypedTuple<>(formatLexId(channelId), 0.0));
                }
            }
            if (!tuples.isEmpty()) {
                stringRedisTemplate.opsForZSet().add(key, tuples);
                stringRedisTemplate.opsForZSet().removeRange(key, 0, -(MAX_INDEX_SIZE + 1));
                stringRedisTemplate.expire(key, addJitter(RedisKey.TEAM_CHANNELS.getTtl()));
            }
        }, "cacheTeamChannelIndex: teamId=" + teamId + ", size=" + channelIds.size());
    }

    // ==========================================
    // 2. TEAM INFO
    // ==========================================

    public CacheTeam findTeam(Long teamId) {
        if (teamId == null) {
            return null;
        }
        return redisGuard.safeRead(
                () -> teamRedisTemplate.opsForValue().get(RedisKey.TEAM_INFO.build(teamId)),
                null,
                "findTeam: teamId=" + teamId
        );
    }

    public boolean existsTeam(Long teamId) {
        if (teamId == null) {
            return false;
        }
        return Boolean.TRUE.equals(redisGuard.safeRead(
                () -> teamRedisTemplate.hasKey(RedisKey.TEAM_INFO.build(teamId)),
                false,
                "existsTeam: teamId=" + teamId
        ));
    }

    public List<CacheTeam> findTeams(List<Long> teamIds) {
        if (teamIds == null || teamIds.isEmpty()) {
            return List.of();
        }

        return redisGuard.safeRead(() -> {
            var keys = buildKeys(RedisKey.TEAM_INFO, teamIds);
            if (keys.isEmpty()) {
                return List.of();
            }
            var teams = teamRedisTemplate.opsForValue().multiGet(keys);
            return (teams == null || teams.isEmpty()) ? List.of() : teams;
        }, List.of(), "findTeams: size=" + teamIds.size());
    }

    public void evictTeam(Long teamId) {
        if (teamId == null) {
            return;
        }
        redisGuard.safeInvalidate(
                () -> teamRedisTemplate.delete(RedisKey.TEAM_INFO.build(teamId)),
                "evictTeam: teamId=" + teamId
        );
    }

    public void cacheTeam(CacheTeam team) {
        if (team == null || team.getTeamId() == null) {
            return;
        }

        redisGuard.safeWrite(
                () -> teamRedisTemplate.opsForValue().set(
                        RedisKey.TEAM_INFO.build(team.getTeamId()),
                        team,
                        addJitter(RedisKey.TEAM_INFO.getTtl())
                ),
                "cacheTeam: teamId=" + team.getTeamId()
        );
    }

    public void cacheTeams(List<CacheTeam> teams) {
        if (teams == null || teams.isEmpty()) {
            return;
        }

        redisGuard.safeWrite(() -> {
            var teamMap = HashMap.<String, CacheTeam>newHashMap(teams.size());
            for (CacheTeam team : teams) {
                if (team != null && team.getTeamId() != null) {
                    teamMap.put(RedisKey.TEAM_INFO.build(team.getTeamId()), team);
                }
            }
            redisBatch.multiSetWithTtl(
                    teamRedisTemplate,
                    teamMap,
                    addJitter(RedisKey.TEAM_INFO.getTtl())
            );
        }, "cacheTeams: size=" + teams.size());
    }

    // ==========================================
    // 2.1 TEAM NAME SEARCH CACHE (EXACT MATCH)
    // ==========================================

    public CacheTeamSearchResult findTeamSearchResult(String normalizedName) {
        if (normalizedName == null || normalizedName.isBlank()) {
            return null;
        }
        return redisGuard.safeRead(
                () -> teamSearchRedisTemplate.opsForValue().get(RedisKey.TEAM_SEARCH_NAME.build(normalizedName)),
                null,
                "findTeamSearchResult: name=" + normalizedName
        );
    }

    public void cacheTeamSearchResult(String normalizedName, CacheTeamSearchResult result) {
        if (normalizedName == null || normalizedName.isBlank() || result == null) {
            return;
        }
        redisGuard.safeWrite(
                () -> teamSearchRedisTemplate.opsForValue().set(
                        RedisKey.TEAM_SEARCH_NAME.build(normalizedName),
                        result,
                        RedisKey.TEAM_SEARCH_NAME.getTtl()
                ),
                "cacheTeamSearchResult: name=" + normalizedName
        );
    }

    public void evictTeamSearchResult(String normalizedName) {
        if (normalizedName == null || normalizedName.isBlank()) {
            return;
        }
        redisGuard.safeInvalidate(
                () -> teamSearchRedisTemplate.delete(RedisKey.TEAM_SEARCH_NAME.build(normalizedName)),
                "evictTeamSearchResult: name=" + normalizedName
        );
    }

    // ==========================================
    // 3. CHANNEL INFO
    // ==========================================

    public void cacheChannel(CacheChannel channel) {
        if (channel == null || channel.getChannelId() == null) {
            return;
        }
        redisGuard.safeWrite(
                () -> channelRedisTemplate.opsForValue().set(
                        RedisKey.CHANNEL_INFO.build(channel.getChannelId()),
                        channel,
                        addJitter(RedisKey.CHANNEL_INFO.getTtl())
                ),
                "cacheChannel: channelId=" + channel.getChannelId()
        );
    }

    public CacheChannel findChannel(Long channelId) {
        if (channelId == null) {
            return null;
        }
        return redisGuard.safeRead(
                () -> channelRedisTemplate.opsForValue().get(RedisKey.CHANNEL_INFO.build(channelId)),
                null,
                "findChannel: channelId=" + channelId
        );
    }

    public boolean existsChannel(Long channelId) {
        if (channelId == null) {
            return false;
        }
        return Boolean.TRUE.equals(redisGuard.safeRead(
                () -> channelRedisTemplate.hasKey(RedisKey.CHANNEL_INFO.build(channelId)),
                false,
                "existsChannel: channelId=" + channelId
        ));
    }

    public void evictChannel(Long channelId) {
        if (channelId == null) {
            return;
        }
        redisGuard.safeInvalidate(
                () -> channelRedisTemplate.delete(RedisKey.CHANNEL_INFO.build(channelId)),
                "evictChannel: channelId=" + channelId
        );
    }

    public void cacheChannels(List<CacheChannel> channels) {
        if (channels == null || channels.isEmpty()) {
            return;
        }

        redisGuard.safeWrite(() -> {
            var channelMap = HashMap.<String, CacheChannel>newHashMap(channels.size());
            for (CacheChannel channel : channels) {
                if (channel != null && channel.getChannelId() != null) {
                    channelMap.put(RedisKey.CHANNEL_INFO.build(channel.getChannelId()), channel);
                }
            }
            redisBatch.multiSetWithTtl(
                    channelRedisTemplate,
                    channelMap,
                    addJitter(RedisKey.CHANNEL_INFO.getTtl())
            );
        }, "cacheChannels: size=" + channels.size());
    }

    public List<CacheChannel> findChannels(List<Long> channelIds) {
        if (channelIds == null || channelIds.isEmpty()) {
            return List.of();
        }

        return redisGuard.safeRead(() -> {
            var keys = buildKeys(RedisKey.CHANNEL_INFO, channelIds);
            if (keys.isEmpty()) {
                return List.of();
            }
            var channels = channelRedisTemplate.opsForValue().multiGet(keys);
            return (channels == null || channels.isEmpty()) ? List.of() : channels;
        }, List.of(), "findChannels: size=" + channelIds.size());
    }
}
