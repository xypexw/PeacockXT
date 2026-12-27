package com.github.peacockxt.infrastructure.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.peacockxt.infrastructure.cache.models.CacheInviteTicket;
import com.github.peacockxt.infrastructure.constants.RedisKey;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Collections;

@Component
@RequiredArgsConstructor
public class TicketRedisDao {

    /**
     * Atomically validates and decrements {@code remainingUses} on a single invite ticket key.
     * Relies on {@code teamId} and {@code createdBy} being serialized as JSON strings so Lua's
     * 53-bit double precision never truncates 64-bit Snowflake IDs.
     */
    private static final DefaultRedisScript<String> CONSUME_INVITE_SCRIPT = new DefaultRedisScript<>(
            "local raw = redis.call('GET', KEYS[1]); " +
            "if not raw then return nil end; " +
            "local t = cjson.decode(raw); " +
            "local rem = t['remainingUses']; " +
            "if rem == nil or rem == cjson.null then return raw end; " +
            "if rem <= 0 then redis.call('DEL', KEYS[1]); return nil end; " +
            "if rem == 1 then redis.call('DEL', KEYS[1]); return raw end; " +
            "t['remainingUses'] = rem - 1; " +
            "redis.call('SET', KEYS[1], cjson.encode(t), 'KEEPTTL'); " +
            "return raw;",
            String.class
    );

    private final RedisTemplate<String, CacheInviteTicket> inviteTicketRedisTemplate;
    private final StringRedisTemplate stringRedisTemplate;
    private final ObjectMapper objectMapper;

    public void saveInviteTicket(CacheInviteTicket ticket, Duration ttl) {
        if (ticket == null || ticket.getCode() == null || ticket.getCode().isBlank()) {
            return;
        }
        Duration effectiveTtl = (ttl != null && !ttl.isNegative() && !ttl.isZero())
                ? ttl
                : RedisKey.TEAM_INVITE_TICKET.getTtl();
        inviteTicketRedisTemplate.opsForValue().set(
                RedisKey.TEAM_INVITE_TICKET.build(ticket.getCode()),
                ticket,
                effectiveTtl
        );
    }

    public CacheInviteTicket getInviteTicket(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return inviteTicketRedisTemplate.opsForValue().get(RedisKey.TEAM_INVITE_TICKET.build(code));
    }

    public CacheInviteTicket consumeInviteTicket(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        String rawJson = stringRedisTemplate.execute(
                CONSUME_INVITE_SCRIPT,
                Collections.singletonList(RedisKey.TEAM_INVITE_TICKET.build(code))
        );
        if (rawJson.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(rawJson, CacheInviteTicket.class);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to deserialize consumed invite ticket: " + e.getMessage(), e);
        }
    }

    public void deleteInviteTicket(String code) {
        if (code == null || code.isBlank()) {
            return;
        }
        inviteTicketRedisTemplate.delete(RedisKey.TEAM_INVITE_TICKET.build(code));
    }
}
