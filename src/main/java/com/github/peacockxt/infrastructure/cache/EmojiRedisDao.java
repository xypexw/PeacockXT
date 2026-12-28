package com.github.peacockxt.infrastructure.cache;

import com.github.peacockxt.infrastructure.cache.models.CacheCustomEmoji;
import com.github.peacockxt.infrastructure.constants.RedisKey;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.github.peacockxt.infrastructure.cache.RedisCacheUtils.addJitter;

@Component
@RequiredArgsConstructor
public class EmojiRedisDao {

    private final RedisTemplate<String, CacheCustomEmoji> customEmojiRedisTemplate;
    private final RedisOperationGuard redisGuard;

    public Map<String, CacheCustomEmoji> findTeamEmojis(Long teamId) {
        if (teamId == null) {
            return Map.of();
        }
        return redisGuard.safeRead(() -> {
            String key = RedisKey.TEAM_EMOJIS.build(teamId);
            var entries = customEmojiRedisTemplate.<String, CacheCustomEmoji>opsForHash().entries(key);
            return entries.isEmpty() ? Map.of() : entries;
        }, Map.of(), "findTeamEmojis: teamId=" + teamId);
    }

    public void cacheTeamEmojis(Long teamId, List<CacheCustomEmoji> emojis) {
        if (teamId == null || emojis == null || emojis.isEmpty()) {
            return;
        }

        redisGuard.safeWrite(() -> {
            String key = RedisKey.TEAM_EMOJIS.build(teamId);
            var emojiMap = HashMap.<String, CacheCustomEmoji>newHashMap(emojis.size());
            for (CacheCustomEmoji emoji : emojis) {
                if (emoji != null && emoji.getEmojiName() != null) {
                    emojiMap.put(emoji.getEmojiName(), emoji);
                }
            }
            if (!emojiMap.isEmpty()) {
                customEmojiRedisTemplate.opsForHash().putAll(key, emojiMap);
                customEmojiRedisTemplate.expire(key, addJitter(RedisKey.TEAM_EMOJIS.getTtl()));
            }
        }, "cacheTeamEmojis: teamId=" + teamId + ", size=" + emojis.size());
    }

    public void evictEmoji(Long teamId, String emojiName) {
        if (teamId == null || emojiName == null) {
            return;
        }
        redisGuard.safeInvalidate(
                () -> customEmojiRedisTemplate.<String, CacheCustomEmoji>opsForHash()
                        .delete(RedisKey.TEAM_EMOJIS.build(teamId), emojiName),
                "evictEmoji: teamId=" + teamId + ", emojiName=" + emojiName
        );
    }

    public void evictTeamEmojis(Long teamId) {
        if (teamId == null) {
            return;
        }
        redisGuard.safeInvalidate(
                () -> customEmojiRedisTemplate.delete(RedisKey.TEAM_EMOJIS.build(teamId)),
                "evictTeamEmojis: teamId=" + teamId
        );
    }
}
