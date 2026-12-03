package com.github.peacockxt;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.infrastructure.constants.RedisKey;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Full-stack Testcontainers integration tests for {@code DirectMessageController}
 * ({@code /api/v1/private-sessions/{sessionId}/messages}).
 */
class DirectMessageControllerTest extends AbstractIntegrationTest {

    /**
     * Verifies cursor-paginated listing of Session 1's 68 seeded DMs (50 + 18 descending),
     * including deleted tombstone rows, while exposing {@code DirectMessageResponse.createAt == null} bug.
     *
     * <p><b>Request / Input:</b>
     * 1) {@code GET /api/v1/private-sessions/7650008000001/messages} with {@code X-User-Id: 7650000000001};
     * 2) {@code GET /api/v1/private-sessions/7650008000001/messages?cursorId={lastIdFromPage1}}.</p>
     * <p><b>Expected Output:</b> Page 1 = 50 items, Page 2 = 18 items (strictly descending, tombstone included);
     * BUG confirmed: {@code createAt} is always {@code null} because {@code ReadDirectMessageService} never sets it.</p>
     */
    @Test
    void getDirectMessages_session1_paginates50Then18AndExposesNullCreateAtBug() throws Exception {
        MvcResult p1 = mockMvc.perform(get("/api/v1/private-sessions/{sessionId}/messages",
                        SeedData.SESSION_MARCUS_SARAH)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(50)))
                .andExpect(jsonPath("$[0].messageId").isString())
                .andExpect(jsonPath("$[0].createAt").value(nullValue()))
                .andReturn();

        var a1 = objectMapper.readTree(p1.getResponse().getContentAsString());
        long prev = Long.MAX_VALUE;
        for (var n : a1) {
            long id = Long.parseLong(n.get("messageId").asText());
            assertThat(id).isLessThan(prev);
            prev = id;
        }

        mockMvc.perform(get("/api/v1/private-sessions/{sessionId}/messages", SeedData.SESSION_MARCUS_SARAH)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .param("cursorId", String.valueOf(prev)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(18)));
    }

    /**
     * Verifies non-participants and unknown sessions are rejected on {@code GET} with HTTP 400.
     *
     * <p><b>Request / Input:</b>
     * 1) James ({@code 7650000000003}) reading Marcus-Sarah session ({@code 7650008000001});
     * 2) Marcus reading non-existent session ({@code 999999999999991}).</p>
     * <p><b>Expected Output:</b>
     * 1) {@code 400 Bad Request} ({@code "User does not belong to this session"});
     * 2) {@code 400 Bad Request} ({@code "Session Not Found"}).</p>
     */
    @Test
    void getDirectMessages_nonParticipantOrUnknownSession_returns400() throws Exception {
        mockMvc.perform(get("/api/v1/private-sessions/{sessionId}/messages", SeedData.SESSION_MARCUS_SARAH)
                        .header("X-User-Id", SeedData.USER_JAMES_MEMBER_T1))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("User does not belong to this session"));

        mockMvc.perform(get("/api/v1/private-sessions/{sessionId}/messages", SeedData.NON_EXISTENT_SESSION_ID)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Session Not Found"));
    }

    /**
     * Verifies sending a DM persists to MySQL, updates warm Redis ZSET, and publishes {@code CREATE_PRIVATE_MESSAGE}.
     *
     * <p><b>Request / Input:</b> Warm Session 1 ZSET, then send
     * {@code POST /api/v1/private-sessions/7650008000001/messages} as Marcus with JSON
     * {@code {"content":"{\"type\":\"text\",\"contentPayload\":\"Ping Sarah\"}","replyToId":7650009000002}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 201 Created}; RabbitMQ topic {@code /topic/session.7650008000001}
     * receives {@code CREATE_PRIVATE_MESSAGE}; subsequent GET shows the new DM at index 0 with reply metadata.</p>
     */
    @Test
    void createDirectMessage_validParticipant_persistsUpdatesWarmCacheAndEmitsEvent() throws Exception {
        mockMvc.perform(get("/api/v1/private-sessions/{sessionId}/messages", SeedData.SESSION_MARCUS_SARAH)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isOk());

        String content = "{\"type\":\"text\",\"contentPayload\":\"Ping Sarah\"}";
        String routingKey = WebsocketDestination.PRIVATE_SESSION.getDestination(SeedData.SESSION_MARCUS_SARAH);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(post("/api/v1/private-sessions/{sessionId}/messages", SeedData.SESSION_MARCUS_SARAH)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(Map.of(
                                        "content", content,
                                        "replyToId", SeedData.DM_S1_BY_SARAH
                                ))))
                        .andExpect(status().isCreated())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("CREATE_PRIVATE_MESSAGE");

        mockMvc.perform(get("/api/v1/private-sessions/{sessionId}/messages", SeedData.SESSION_MARCUS_SARAH)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].content").value(content))
                .andExpect(jsonPath("$[0].replyToId").value(String.valueOf(SeedData.DM_S1_BY_SARAH)));
    }

    /**
     * [BUG REPRO] Demonstrates critical participant check omission in {@code CreateDirectMessageService}:
     * any third-party user can inject direct messages into another pair's private session.
     *
     * <p><b>Request / Input:</b> Michael ({@code 7650000000007}, NOT a participant in Marcus-Sarah session)
     * sends {@code POST /api/v1/private-sessions/7650008000001/messages}.</p>
     * <p><b>Expected Output (Correct Spec):</b> HTTP {@code 400/403} rejecting non-participant.</p>
     * <p><b>Actual Output (BUG):</b> HTTP {@code 201 Created} and DM stored in Marcus-Sarah's private session.</p>
     */
    @Test
    void bug_createDirectMessage_nonParticipantAllowedToInjectIntoAnySession() throws Exception {
        mockMvc.perform(post("/api/v1/private-sessions/{sessionId}/messages", SeedData.SESSION_MARCUS_SARAH)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MICHAEL_LEADER_T2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Intruder message\",\"replyToId\":null}"))
                .andExpect(status().isCreated());

        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM `direct_message` WHERE session_id = ? AND sender_id = ?",
                Integer.class, SeedData.SESSION_MARCUS_SARAH, SeedData.USER_MICHAEL_LEADER_T2);
        assertThat(count).isEqualTo(1);
    }

    /**
     * [BUG REPRO] Demonstrates critical cross-session {@code replyToId} privacy leak:
     * Sarah (NOT in Marcus-Michael Session 2) sets {@code replyToId} to a DM from Session 2 and reads
     * Marcus & Michael's private message content via {@code replyContent} (even on DB cache miss).
     *
     * <p><b>Request / Input:</b> Sarah sends {@code POST /api/v1/private-sessions/7650008000001/messages}
     * with {@code replyToId = 7650009000004} (DM from Session 2), flushes Redis, and reads Session 1.</p>
     * <p><b>Expected Output (Correct Spec):</b> Cross-session {@code replyToId} rejected or filtered out.</p>
     * <p><b>Actual Output (BUG):</b> {@code GET} leaks Session 2's private DM text in {@code $[0].replyContent}.</p>
     */
    @Test
    void bug_createDirectMessage_crossSessionReplyToId_leaksForeignPrivateMessage() throws Exception {
        String victimContent = jdbcTemplate.queryForObject(
                "SELECT content FROM `direct_message` WHERE message_id = ?", String.class, SeedData.DM_S2_BY_MARCUS);

        mockMvc.perform(post("/api/v1/private-sessions/{sessionId}/messages", SeedData.SESSION_MARCUS_SARAH)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "content", "Sniffing other session DM",
                                "replyToId", SeedData.DM_S2_BY_MARCUS
                        ))))
                .andExpect(status().isCreated());

        flushRedis();
        mockMvc.perform(get("/api/v1/private-sessions/{sessionId}/messages", SeedData.SESSION_MARCUS_SARAH)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].replyToId").value(String.valueOf(SeedData.DM_S2_BY_MARCUS)))
                .andExpect(jsonPath("$[0].replyContent").value(victimContent));
    }

    /**
     * Verifies sender can update their DM, evicting {@code DIRECT_MESSAGE_DATA} and emitting {@code UPDATE_PRIVATE_MESSAGE}.
     *
     * <p><b>Request / Input:</b> {@code PUT /api/v1/private-sessions/7650008000001/messages/7650009000001}
     * as Marcus with {@code {"content":"Updated DM"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK}; DB {@code status="EDITED"}; {@code DIRECT_MESSAGE_DATA} deleted;
     * RabbitMQ receives {@code UPDATE_PRIVATE_MESSAGE}.</p>
     */
    @Test
    void updateDirectMessage_bySender_updatesDbEvictsCacheAndEmitsEvent() throws Exception {
        stringRedisTemplate.opsForValue().set(RedisKey.DIRECT_MESSAGE_DATA.build(SeedData.DM_S1_BY_MARCUS), "{}");

        String routingKey = WebsocketDestination.PRIVATE_SESSION.getDestination(SeedData.SESSION_MARCUS_SARAH);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(put("/api/v1/private-sessions/{sessionId}/messages/{messageId}",
                                SeedData.SESSION_MARCUS_SARAH, SeedData.DM_S1_BY_MARCUS)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"content\":\"Updated DM\"}"))
                        .andExpect(status().isOk())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("UPDATE_PRIVATE_MESSAGE");
        assertThat(stringRedisTemplate.hasKey(RedisKey.DIRECT_MESSAGE_DATA.build(SeedData.DM_S1_BY_MARCUS))).isFalse();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM `direct_message` WHERE message_id = ?", String.class, SeedData.DM_S1_BY_MARCUS))
                .isEqualTo("EDITED");
    }

    /**
     * [BUG REPRO] Demonstrates two critical authorization bugs in {@code UpdateDirectMessageService}:
     * (1) the other participant can edit the sender's DM, and
     * (2) a participant of Session 1 can edit/delete a DM belonging to Session 2 (cross-session IDOR).
     *
     * <p><b>Request / Input:</b>
     * 1) Sarah edits Marcus's DM {@code 7650009000001} in Session 1;
     * 2) Sarah calls {@code PUT /api/v1/private-sessions/7650008000001/messages/7650009000004} (Session 2 DM)
     * and {@code DELETE /api/v1/private-sessions/7650008000001/messages/7650009000004}.</p>
     * <p><b>Expected Output (Correct Spec):</b> All rejected with HTTP {@code 400/403}.</p>
     * <p><b>Actual Output (BUG):</b> All succeed with HTTP {@code 200 OK}, modifying/tombstoning Session 2's private DM.</p>
     */
    @Test
    void bug_updateAndDeleteDirectMessage_partnerEditAndCrossSessionIdor() throws Exception {
        mockMvc.perform(put("/api/v1/private-sessions/{sessionId}/messages/{messageId}",
                        SeedData.SESSION_MARCUS_SARAH, SeedData.DM_S1_BY_MARCUS)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Partner overwrote sender DM\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(put("/api/v1/private-sessions/{sessionId}/messages/{messageId}",
                        SeedData.SESSION_MARCUS_SARAH, SeedData.DM_S2_BY_MARCUS)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Cross-session DM hijack\"}"))
                .andExpect(status().isOk());

        assertThat(jdbcTemplate.queryForObject(
                "SELECT content FROM `direct_message` WHERE message_id = ?", String.class, SeedData.DM_S2_BY_MARCUS))
                .isEqualTo("Cross-session DM hijack");

        mockMvc.perform(delete("/api/v1/private-sessions/{sessionId}/messages/{messageId}",
                        SeedData.SESSION_MARCUS_SARAH, SeedData.DM_S2_BY_MARCUS)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isOk());

        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM `direct_message` WHERE message_id = ?", String.class, SeedData.DM_S2_BY_MARCUS))
                .isEqualTo("DELETED");
    }

    /**
     * [BUG REPRO] Demonstrates {@code PUT} on a deleted DM resurrects its tombstone back to {@code EDITED}.
     *
     * <p><b>Request / Input:</b> {@code PUT /api/v1/private-sessions/7650008000001/messages/7650009000079}
     * (already {@code DELETED} in {@code Database.sql}) by Marcus.</p>
     * <p><b>Expected Output (Correct Spec):</b> HTTP {@code 400 Bad Request}.</p>
     * <p><b>Actual Output (BUG):</b> HTTP {@code 200 OK} and DB status flips to {@code EDITED}.</p>
     */
    @Test
    void bug_updateDirectMessage_deletedTombstone_resurrectsToEdited() throws Exception {
        mockMvc.perform(put("/api/v1/private-sessions/{sessionId}/messages/{messageId}",
                        SeedData.SESSION_MARCUS_SARAH, SeedData.DM_S1_DELETED)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Resurrected DM\"}"))
                .andExpect(status().isOk());

        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM `direct_message` WHERE message_id = ?", String.class, SeedData.DM_S1_DELETED))
                .isEqualTo("EDITED");
    }

    /**
     * Verifies deleting a DM writes tombstone content and emits past-tense {@code DELETED_PRIVATE_MESSAGE} event.
     *
     * <p><b>Request / Input:</b> {@code DELETE /api/v1/private-sessions/7650008000001/messages/7650009000001} as Marcus.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK}; DB {@code status="DELETED"},
     * {@code content="Message have been deleted"}; RabbitMQ receives {@code DELETED_PRIVATE_MESSAGE}.</p>
     */
    @Test
    void deleteDirectMessage_validParticipant_writesTombstoneAndEmitsDeletedPrivateMessageEvent() throws Exception {
        String routingKey = WebsocketDestination.PRIVATE_SESSION.getDestination(SeedData.SESSION_MARCUS_SARAH);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(delete("/api/v1/private-sessions/{sessionId}/messages/{messageId}",
                                SeedData.SESSION_MARCUS_SARAH, SeedData.DM_S1_BY_MARCUS)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                        .andExpect(status().isOk())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("DELETED_PRIVATE_MESSAGE");
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, content FROM `direct_message` WHERE message_id = ?", SeedData.DM_S1_BY_MARCUS);
        assertThat(row.get("status")).isEqualTo("DELETED");
        assertThat(row.get("content")).isEqualTo("Message have been deleted");
    }

    /**
     * [BUG REPRO] Demonstrates {@code DirectMessage} allows {@code content: null} silently without validation.
     *
     * <p><b>Request / Input:</b> {@code POST /api/v1/private-sessions/7650008000001/messages}
     * with {@code {"content":null,"replyToId":null}}.</p>
     * <p><b>Expected Output (Correct Spec):</b> HTTP {@code 400 Bad Request}.</p>
     * <p><b>Actual Output (BUG):</b> HTTP {@code 201 Created} storing a row with {@code content IS NULL}.</p>
     */
    @Test
    void bug_createDirectMessage_nullContent_acceptedSilently() throws Exception {
        mockMvc.perform(post("/api/v1/private-sessions/{sessionId}/messages", SeedData.SESSION_MARCUS_SARAH)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":null,\"replyToId\":null}"))
                .andExpect(status().isCreated());

        Integer nullCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM `direct_message` WHERE session_id = ? AND content IS NULL",
                Integer.class, SeedData.SESSION_MARCUS_SARAH);
        assertThat(nullCount).isEqualTo(1);
    }
}
