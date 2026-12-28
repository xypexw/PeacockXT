package com.github.peacockxt.infrastructure.cache;

import com.github.peacockxt.infrastructure.constants.RedisKey;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Shared zero-Stream utilities for Redis key building, TTL jitter, and lex-sortable Snowflake IDs.
 */
public final class RedisCacheUtils {

    private static final long MAX_JITTER_SECONDS = 1_800L;

    private RedisCacheUtils() {
    }

    public static Duration addJitter(Duration baseTtl) {
        if (baseTtl == null) {
            return null;
        }
        return baseTtl.plusSeconds(ThreadLocalRandom.current().nextLong(MAX_JITTER_SECONDS));
    }

    public static String formatLexId(Long id) {
        return "%019d".formatted(id);
    }

    public static Set<Long> parseLongSet(Set<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        var result = LinkedHashSet.<Long>newLinkedHashSet(raw.size());
        for (String value : raw) {
            result.add(Long.parseLong(value));
        }
        return result;
    }

    public static List<String> buildKeys(RedisKey keyTemplate, List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        var keys = new ArrayList<String>(ids.size());
        for (Long id : ids) {
            if (id != null) {
                keys.add(keyTemplate.build(id));
            }
        }
        return keys;
    }

    public static Duration resolveTtl(Duration requestedTtl, Duration defaultTtl) {
        return (requestedTtl != null && !requestedTtl.isNegative() && !requestedTtl.isZero())
                ? requestedTtl
                : defaultTtl;
    }
}
