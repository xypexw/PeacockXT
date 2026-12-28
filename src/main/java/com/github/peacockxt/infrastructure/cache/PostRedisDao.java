package com.github.peacockxt.infrastructure.cache;

import com.github.peacockxt.infrastructure.cache.models.CachePost;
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
public class PostRedisDao {

    private static final int MAX_INDEX_SIZE = 500;

    private final RedisTemplate<String, CachePost> postRedisTemplate;
    private final StringRedisTemplate stringRedisTemplate;
    private final RedisBatch redisBatch;
    private final RedisOperationGuard redisGuard;

    public void cachePostAndIndex(Long teamId, CachePost post) {
        if (teamId == null || post == null || post.getPostId() == null) {
            return;
        }

        redisGuard.safeWrite(() -> {
            Long postId = post.getPostId();

            postRedisTemplate.opsForValue().set(
                    RedisKey.POST_DATA.build(postId),
                    post,
                    addJitter(RedisKey.POST_DATA.getTtl())
            );

            String indexKey = RedisKey.TEAM_POST_INDEX.build(teamId);
            Duration indexTtl = addJitter(RedisKey.TEAM_POST_INDEX.getTtl());
            stringRedisTemplate.execute(
                    RedisLuaScripts.ZSET_ADD_IF_EXISTS,
                    List.of(indexKey),
                    formatLexId(postId),
                    String.valueOf(-(MAX_INDEX_SIZE + 1)),
                    String.valueOf(indexTtl.getSeconds())
            );
        }, "cachePostAndIndex: teamId=" + teamId + ", postId=" + post.getPostId());
    }

    public void cachePosts(List<CachePost> posts) {
        if (posts == null || posts.isEmpty()) {
            return;
        }

        redisGuard.safeWrite(() -> {
            var postMap = HashMap.<String, CachePost>newHashMap(posts.size());
            for (CachePost post : posts) {
                if (post != null && post.getPostId() != null) {
                    postMap.put(RedisKey.POST_DATA.build(post.getPostId()), post);
                }
            }
            redisBatch.multiSetWithTtl(
                    postRedisTemplate,
                    postMap,
                    addJitter(RedisKey.POST_DATA.getTtl())
            );
        }, "cachePosts: size=" + posts.size());
    }

    public CachePost findPost(Long postId) {
        if (postId == null) {
            return null;
        }
        return redisGuard.safeRead(
                () -> postRedisTemplate.opsForValue().get(RedisKey.POST_DATA.build(postId)),
                null,
                "findPost: postId=" + postId
        );
    }

    public List<CachePost> findPosts(List<Long> postIds) {
        if (postIds == null || postIds.isEmpty()) {
            return List.of();
        }

        return redisGuard.safeRead(() -> {
            var keys = buildKeys(RedisKey.POST_DATA, postIds);
            if (keys.isEmpty()) {
                return List.of();
            }
            var posts = postRedisTemplate.opsForValue().multiGet(keys);
            return (posts == null || posts.isEmpty()) ? List.of() : posts;
        }, List.of(), "findPosts: size=" + postIds.size());
    }

    public Set<Long> findPostIdsBefore(Long teamId, Long cursorPostId, int limit) {
        if (teamId == null || limit <= 0) {
            return Set.of();
        }

        return redisGuard.safeRead(() -> {
            String indexKey = RedisKey.TEAM_POST_INDEX.build(teamId);
            Set<String> raw;
            if (cursorPostId == null) {
                raw = stringRedisTemplate.opsForZSet().reverseRange(indexKey, 0, limit - 1);
            } else {
                raw = stringRedisTemplate.opsForZSet().reverseRangeByLex(
                        indexKey,
                        Range.leftUnbounded(Range.Bound.exclusive(formatLexId(cursorPostId))),
                        Limit.limit().count(limit)
                );
            }
            return parseLongSet(raw);
        }, Set.of(), "findPostIdsBefore: teamId=" + teamId + ", cursor=" + cursorPostId);
    }

    public void evictPost(Long postId) {
        if (postId == null) {
            return;
        }
        redisGuard.safeInvalidate(
                () -> postRedisTemplate.delete(RedisKey.POST_DATA.build(postId)),
                "evictPost: postId=" + postId
        );
    }

    public void removePostFromIndex(Long teamId, Long postId) {
        if (teamId == null || postId == null) {
            return;
        }
        redisGuard.safeInvalidate(
                () -> stringRedisTemplate.opsForZSet().remove(
                        RedisKey.TEAM_POST_INDEX.build(teamId),
                        formatLexId(postId)
                ),
                "removePostFromIndex: teamId=" + teamId + ", postId=" + postId
        );
    }

    public void evictTeamPostIndex(Long teamId) {
        if (teamId == null) {
            return;
        }
        redisGuard.safeInvalidate(
                () -> stringRedisTemplate.delete(RedisKey.TEAM_POST_INDEX.build(teamId)),
                "evictTeamPostIndex: teamId=" + teamId
        );
    }

    public void cacheTeamPostIndex(Long teamId, List<Long> postIds) {
        if (teamId == null || postIds == null || postIds.isEmpty()) {
            return;
        }

        redisGuard.safeWrite(() -> {
            String key = RedisKey.TEAM_POST_INDEX.build(teamId);
            var tuples = HashSet.<ZSetOperations.TypedTuple<String>>newHashSet(postIds.size());
            for (Long postId : postIds) {
                if (postId != null) {
                    tuples.add(new DefaultTypedTuple<>(formatLexId(postId), 0.0));
                }
            }
            if (!tuples.isEmpty()) {
                stringRedisTemplate.opsForZSet().add(key, tuples);
                stringRedisTemplate.opsForZSet().removeRange(key, 0, -(MAX_INDEX_SIZE + 1));
                stringRedisTemplate.expire(key, addJitter(RedisKey.TEAM_POST_INDEX.getTtl()));
            }
        }, "cacheTeamPostIndex: teamId=" + teamId + ", size=" + postIds.size());
    }
}
