package com.github.peacockxt.infrastructure.cache;

import com.github.peacockxt.infrastructure.cache.models.CacheComment;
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
public class CommentRedisDao {

    private static final int MAX_INDEX_SIZE = 500;

    private final RedisTemplate<String, CacheComment> commentRedisTemplate;
    private final StringRedisTemplate stringRedisTemplate;
    private final RedisBatch redisBatch;
    private final RedisOperationGuard redisGuard;

    public void cacheCommentAndIndex(Long postId, CacheComment comment) {
        if (postId == null || comment == null || comment.getCommentId() == null) {
            return;
        }

        redisGuard.safeWrite(() -> {
            Long commentId = comment.getCommentId();

            commentRedisTemplate.opsForValue().set(
                    RedisKey.COMMENT_DATA.build(commentId),
                    comment,
                    addJitter(RedisKey.COMMENT_DATA.getTtl())
            );

            String indexKey = RedisKey.POST_COMMENT_INDEX.build(postId);
            Duration indexTtl = addJitter(RedisKey.POST_COMMENT_INDEX.getTtl());
            stringRedisTemplate.execute(
                    RedisLuaScripts.ZSET_ADD_IF_EXISTS,
                    List.of(indexKey),
                    formatLexId(commentId),
                    String.valueOf(-(MAX_INDEX_SIZE + 1)),
                    String.valueOf(indexTtl.getSeconds())
            );
        }, "cacheCommentAndIndex: postId=" + postId + ", commentId=" + comment.getCommentId());
    }

    public void cacheComments(List<CacheComment> comments) {
        if (comments == null || comments.isEmpty()) {
            return;
        }

        redisGuard.safeWrite(() -> {
            var commentMap = HashMap.<String, CacheComment>newHashMap(comments.size());
            for (CacheComment comment : comments) {
                if (comment != null && comment.getCommentId() != null) {
                    commentMap.put(RedisKey.COMMENT_DATA.build(comment.getCommentId()), comment);
                }
            }
            redisBatch.multiSetWithTtl(
                    commentRedisTemplate,
                    commentMap,
                    addJitter(RedisKey.COMMENT_DATA.getTtl())
            );
        }, "cacheComments: size=" + comments.size());
    }

    public void cacheComment(CacheComment comment) {
        if (comment == null || comment.getCommentId() == null) {
            return;
        }

        redisGuard.safeWrite(
                () -> commentRedisTemplate.opsForValue().set(
                        RedisKey.COMMENT_DATA.build(comment.getCommentId()),
                        comment,
                        addJitter(RedisKey.COMMENT_DATA.getTtl())
                ),
                "cacheComment: commentId=" + comment.getCommentId()
        );
    }

    public void cacheCommentIndex(Long postId, List<Long> commentIds) {
        if (postId == null || commentIds == null || commentIds.isEmpty()) {
            return;
        }

        redisGuard.safeWrite(() -> {
            String key = RedisKey.POST_COMMENT_INDEX.build(postId);
            var tuples = HashSet.<ZSetOperations.TypedTuple<String>>newHashSet(commentIds.size());
            for (Long commentId : commentIds) {
                if (commentId != null) {
                    tuples.add(new DefaultTypedTuple<>(formatLexId(commentId), 0.0));
                }
            }
            if (!tuples.isEmpty()) {
                stringRedisTemplate.opsForZSet().add(key, tuples);
                stringRedisTemplate.opsForZSet().removeRange(key, 0, -(MAX_INDEX_SIZE + 1));
                stringRedisTemplate.expire(key, addJitter(RedisKey.POST_COMMENT_INDEX.getTtl()));
            }
        }, "cacheCommentIndex: postId=" + postId + ", size=" + commentIds.size());
    }

    public CacheComment findComment(Long commentId) {
        if (commentId == null) {
            return null;
        }
        return redisGuard.safeRead(
                () -> commentRedisTemplate.opsForValue().get(RedisKey.COMMENT_DATA.build(commentId)),
                null,
                "findComment: commentId=" + commentId
        );
    }

    public List<CacheComment> findComments(List<Long> commentIds) {
        if (commentIds == null || commentIds.isEmpty()) {
            return List.of();
        }

        return redisGuard.safeRead(() -> {
            var keys = buildKeys(RedisKey.COMMENT_DATA, commentIds);
            if (keys.isEmpty()) {
                return List.of();
            }
            var comments = commentRedisTemplate.opsForValue().multiGet(keys);
            return (comments == null || comments.isEmpty()) ? List.of() : comments;
        }, List.of(), "findComments: size=" + commentIds.size());
    }

    public Set<Long> findCommentIdsBefore(Long postId, Long cursorCommentId, int limit) {
        if (postId == null || limit <= 0) {
            return Set.of();
        }

        return redisGuard.safeRead(() -> {
            String indexKey = RedisKey.POST_COMMENT_INDEX.build(postId);
            Set<String> raw;
            if (cursorCommentId == null) {
                raw = stringRedisTemplate.opsForZSet().reverseRange(indexKey, 0, limit - 1);
            } else {
                raw = stringRedisTemplate.opsForZSet().reverseRangeByLex(
                        indexKey,
                        Range.leftUnbounded(Range.Bound.exclusive(formatLexId(cursorCommentId))),
                        Limit.limit().count(limit)
                );
            }
            return parseLongSet(raw);
        }, Set.of(), "findCommentIdsBefore: postId=" + postId + ", cursor=" + cursorCommentId);
    }

    public void evictComment(Long commentId) {
        if (commentId == null) {
            return;
        }
        redisGuard.safeInvalidate(
                () -> commentRedisTemplate.delete(RedisKey.COMMENT_DATA.build(commentId)),
                "evictComment: commentId=" + commentId
        );
    }

    public void removeCommentFromIndex(Long postId, Long commentId) {
        if (postId == null || commentId == null) {
            return;
        }
        redisGuard.safeInvalidate(
                () -> stringRedisTemplate.opsForZSet().remove(
                        RedisKey.POST_COMMENT_INDEX.build(postId),
                        formatLexId(commentId)
                ),
                "removeCommentFromIndex: postId=" + postId + ", commentId=" + commentId
        );
    }

    public void evictPostCommentIndex(Long postId) {
        if (postId == null) {
            return;
        }
        redisGuard.safeInvalidate(
                () -> stringRedisTemplate.delete(RedisKey.POST_COMMENT_INDEX.build(postId)),
                "evictPostCommentIndex: postId=" + postId
        );
    }
}
