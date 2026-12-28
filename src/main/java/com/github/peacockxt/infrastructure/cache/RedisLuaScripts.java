package com.github.peacockxt.infrastructure.cache;

import org.springframework.data.redis.core.script.DefaultRedisScript;

/**
 * Centralized Lua scripts for atomic Redis operations across cache and ticket stores.
 */
public final class RedisLuaScripts {

    private RedisLuaScripts() {
    }

    /**
     * Appends a zero-padded lex ID into an existing ZSet index, trims oldest entries beyond capacity,
     * and refreshes TTL. No-op when the index key is cold (does not exist).
     *
     * <p>{@code KEYS[1]} = indexKey, {@code ARGV[1]} = formattedLexId,
     * {@code ARGV[2]} = trimStop ({@code -(maxSize + 1)}), {@code ARGV[3]} = ttlSeconds</p>
     */
    public static final DefaultRedisScript<Long> ZSET_ADD_IF_EXISTS = new DefaultRedisScript<>(
            """
            if redis.call('EXISTS', KEYS[1]) == 1 then
                redis.call('ZADD', KEYS[1], 0, ARGV[1])
                redis.call('ZREMRANGEBYRANK', KEYS[1], 0, tonumber(ARGV[2]))
                redis.call('EXPIRE', KEYS[1], tonumber(ARGV[3]))
                return 1
            end
            return 0
            """,
            Long.class
    );

    /**
     * Adds a member into an existing Set index and refreshes TTL. No-op when the Set key is cold.
     *
     * <p>{@code KEYS[1]} = setKey, {@code ARGV[1]} = member, {@code ARGV[2]} = ttlSeconds</p>
     */
    public static final DefaultRedisScript<Long> SET_ADD_IF_EXISTS = new DefaultRedisScript<>(
            """
            if redis.call('EXISTS', KEYS[1]) == 1 then
                redis.call('SADD', KEYS[1], ARGV[1])
                redis.call('EXPIRE', KEYS[1], tonumber(ARGV[2]))
                return 1
            end
            return 0
            """,
            Long.class
    );

    /**
     * Atomically replaces a Set index in chunks of 500 to avoid Lua {@code unpack} stack overflow.
     *
     * <p>{@code KEYS[1]} = setKey, {@code ARGV[1]} = ttlSeconds, {@code ARGV[2..n]} = members</p>
     */
    public static final DefaultRedisScript<Long> SET_REPLACE_ATOMIC = new DefaultRedisScript<>(
            """
            redis.call('DEL', KEYS[1])
            for i = 2, #ARGV, 500 do
                redis.call('SADD', KEYS[1], unpack(ARGV, i, math.min(i + 499, #ARGV)))
            end
            redis.call('EXPIRE', KEYS[1], tonumber(ARGV[1]))
            return 1
            """,
            Long.class
    );

    /**
     * Atomically validates and decrements {@code remainingUses} on a single team invite ticket key.
     * Relies on {@code teamId} and {@code createdBy} being serialized as JSON strings so Lua's
     * 53-bit double precision never truncates 64-bit Snowflake IDs.
     *
     * <p>{@code KEYS[1]} = inviteTicketKey</p>
     */
    public static final DefaultRedisScript<String> CONSUME_INVITE_TICKET = new DefaultRedisScript<>(
            """
            local raw = redis.call('GET', KEYS[1])
            if not raw then return nil end
            local t = cjson.decode(raw)
            local rem = t['remainingUses']
            if rem == nil or rem == cjson.null then return raw end
            if rem <= 0 then
                redis.call('DEL', KEYS[1])
                return nil
            end
            if rem == 1 then
                redis.call('DEL', KEYS[1])
                return raw
            end
            t['remainingUses'] = rem - 1
            redis.call('SET', KEYS[1], cjson.encode(t), 'KEEPTTL')
            return raw
            """,
            String.class
    );
}
