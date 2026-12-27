package com.github.peacockxt.infrastructure.cache;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.peacockxt.infrastructure.cache.models.CacheInviteTicket;
import com.github.peacockxt.infrastructure.cache.models.CacheUploadTicket;
import com.github.peacockxt.infrastructure.constants.RedisKey;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * Centralized fail-closed Redis DAO for security-sensitive tickets and idempotency logs:
 * Team Invite Tickets, WebSocket Handshake Tickets, Storage Upload Tickets, and {@code IK_LOG}.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class TicketRedisDao {

    /**
     * Atomically validates and decrements {@code remainingUses} on a single invite ticket key.
     * Relies on {@code teamId} and {@code createdBy} being serialized as JSON strings so Lua's
     * 53-bit double precision never truncates 64-bit Snowflake IDs.
     */
    private static final DefaultRedisScript<String> CONSUME_INVITE_SCRIPT = new DefaultRedisScript<>(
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

    private final RedisTemplate<String, CacheInviteTicket> inviteTicketRedisTemplate;
    private final StringRedisTemplate stringRedisTemplate;
    private final ObjectMapper objectMapper;

    // ==========================================
    // 1. TEAM INVITE TICKET
    // ==========================================

    public void saveInviteTicket(CacheInviteTicket ticket, Duration ttl) {
        if (ticket == null || ticket.getCode() == null || ticket.getCode().isBlank()) {
            return;
        }
        Duration effectiveTtl = resolveTtl(ttl, RedisKey.TEAM_INVITE_TICKET.getTtl());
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
                List.of(RedisKey.TEAM_INVITE_TICKET.build(code))
        );
        if (rawJson == null || rawJson.isBlank()) {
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

    // ==========================================
    // 2. WEBSOCKET TICKET
    // ==========================================

    public void saveWsTicket(String ticket, Long userId) {
        if (ticket == null || ticket.isBlank() || userId == null) {
            return;
        }
        stringRedisTemplate.opsForValue().set(
                RedisKey.WS_TICKET.build(ticket),
                String.valueOf(userId),
                RedisKey.WS_TICKET.getTtl()
        );
    }

    public Long consumeWsTicket(String ticket) {
        if (ticket == null || ticket.isBlank()) {
            return null;
        }
        String userIdRaw = stringRedisTemplate.opsForValue().getAndDelete(RedisKey.WS_TICKET.build(ticket));
        if (userIdRaw == null || userIdRaw.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(userIdRaw.trim());
        } catch (NumberFormatException e) {
            log.warn("Malformed userId in WS ticket [{}]: {}", ticket, userIdRaw);
            return null;
        }
    }

    // ==========================================
    // 3. STORAGE UPLOAD TICKET
    // ==========================================

    public void saveUploadTicket(CacheUploadTicket ticket, Duration ttl) {
        if (ticket == null || ticket.ticketId() == null || ticket.ticketId().isBlank()) {
            return;
        }
        Duration effectiveTtl = resolveTtl(ttl, RedisKey.UPLOAD_TICKET.getTtl());
        try {
            String json = objectMapper.writeValueAsString(ticket);
            stringRedisTemplate.opsForValue().set(
                    RedisKey.UPLOAD_TICKET.build(ticket.ticketId()),
                    json,
                    effectiveTtl
            );
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize upload ticket: " + e.getMessage(), e);
        }
    }

    public CacheUploadTicket consumeUploadTicket(String ticketId) {
        if (ticketId == null || ticketId.isBlank()) {
            return null;
        }
        String rawJson = stringRedisTemplate.opsForValue().getAndDelete(RedisKey.UPLOAD_TICKET.build(ticketId));
        if (rawJson == null || rawJson.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(rawJson, CacheUploadTicket.class);
        } catch (Exception e) {
            log.error("Corrupted upload ticket JSON for [{}]: {}", ticketId, e.getMessage());
            return null;
        }
    }

    public String getCommittedUploadObject(String ticketId) {
        if (ticketId == null || ticketId.isBlank()) {
            return null;
        }
        return stringRedisTemplate.opsForValue().get(RedisKey.UPLOAD_TICKET_COMMITTED.build(ticketId));
    }

    public void markUploadCommitted(String ticketId, String objectRef) {
        if (ticketId == null || ticketId.isBlank() || objectRef == null || objectRef.isBlank()) {
            return;
        }
        stringRedisTemplate.opsForValue().set(
                RedisKey.UPLOAD_TICKET_COMMITTED.build(ticketId),
                objectRef,
                RedisKey.UPLOAD_TICKET_COMMITTED.getTtl()
        );
    }

    public void unmarkUploadCommitted(String ticketId) {
        if (ticketId == null || ticketId.isBlank()) {
            return;
        }
        stringRedisTemplate.delete(RedisKey.UPLOAD_TICKET_COMMITTED.build(ticketId));
    }

    // ==========================================
    // 4. IDEMPOTENCY LOG (IK_LOG)
    // ==========================================

    public String buildIdempotencyKey(String userId, String method, String url, String idempotencyKey) {
        return RedisKey.IK_LOG.build(userId, method, url, idempotencyKey);
    }

    public Boolean acquireIdempotencyLock(String ikKey, String initialStatus) {
        return stringRedisTemplate.opsForValue().setIfAbsent(ikKey, initialStatus, RedisKey.IK_LOG.getTtl());
    }

    public String getIdempotencyStatus(String ikKey) {
        return stringRedisTemplate.opsForValue().get(ikKey);
    }

    public void saveIdempotencyStatus(String ikKey, String status) {
        stringRedisTemplate.opsForValue().set(ikKey, status, RedisKey.IK_LOG.getTtl());
    }

    public void deleteIdempotencyLog(String ikKey) {
        stringRedisTemplate.delete(ikKey);
    }

    private Duration resolveTtl(Duration requestedTtl, Duration defaultTtl) {
        return (requestedTtl != null && !requestedTtl.isNegative() && !requestedTtl.isZero())
                ? requestedTtl
                : defaultTtl;
    }
}
