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
 * Full-stack Testcontainers integration tests for {@code MessageController}
 * ({@code /api/v1/channels/{channelId}/messages}).
 */
class MessageControllerTest extends AbstractIntegrationTest {

    /**
     * Verifies cursor-paginated listing of Channel 1's 80 seeded messages across 3 pages (30 + 30 + 20)
     * in descending ID order, confirming deleted tombstone rows are preserved in output.
     *
     * <p><b>Request / Input:</b> Three consecutive {@code GET /api/v1/channels/7650002000001/messages}
     * calls with {@code X-Membership-Id: 7650001000001}, passing {@code cursorId} from previous page.</p>
     * <p><b>Expected Output:</b> Page 1 = 30, Page 2 = 30, Page 3 = 20 (total 80 strictly descending,
     * including soft-deleted tombstone messages with {@code status="DELETED"}).</p>
     */
    @Test
    void getMessages_channel1_paginates30Then30Then20DescendingAndIncludesTombstones() throws Exception {
        MvcResult p1 = mockMvc.perform(get("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(30)))
                .andExpect(jsonPath("$[0].messageId").isString())
                .andExpect(jsonPath("$[0].createAt").isArray())
                .andReturn();

        var a1 = objectMapper.readTree(p1.getResponse().getContentAsString());
        long cursor1 = Long.parseLong(a1.get(a1.size() - 1).get("messageId").asText());

        MvcResult p2 = mockMvc.perform(get("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN)
                        .param("cursorId", String.valueOf(cursor1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(30)))
                .andReturn();

        var a2 = objectMapper.readTree(p2.getResponse().getContentAsString());
        long cursor2 = Long.parseLong(a2.get(a2.size() - 1).get("messageId").asText());

        MvcResult p3 = mockMvc.perform(get("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN)
                        .param("cursorId", String.valueOf(cursor2)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(20)))
                .andReturn();

        boolean sawDeleted = false;
        for (var arr : new com.fasterxml.jackson.databind.JsonNode[]{a1, a2,
                objectMapper.readTree(p3.getResponse().getContentAsString())}) {
            for (var n : arr) {
                if ("DELETED".equals(n.get("status").asText())) {
                    sawDeleted = true;
                }
            }
        }
        assertThat(sawDeleted).isTrue();
    }

    /**
     * Verifies reading messages from a deleted channel or with a foreign team's membership returns HTTP 400.
     *
     * <p><b>Request / Input:</b>
     * 1) {@code GET /api/v1/channels/7650002000056/messages} (deleted channel);
     * 2) {@code GET /api/v1/channels/7650002000001/messages} with Team 2 membership ({@code 7650001000002}).</p>
     * <p><b>Expected Output:</b> Both return HTTP {@code 400 Bad Request}.</p>
     */
    @Test
    void getMessages_deletedChannelOrForeignMembership_returns400() throws Exception {
        mockMvc.perform(get("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_DELETED)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM2_ADMIN))
                .andExpect(status().isBadRequest());
    }

    /**
     * Verifies creating a channel message persists to MySQL, updates warm Redis ZSET, and emits {@code CREATE_MESSAGE}.
     *
     * <p><b>Request / Input:</b> Warm Channel 1 ZSET, then send {@code POST /api/v1/channels/7650002000001/messages}
     * as Sarah with JSON {@code {"content":"{\"type\":\"text\",\"contentPayload\":\"Ship it!\"}","replyId":7650003000001}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 201 Created}; RabbitMQ topic {@code /topic/channel.7650002000001} receives
     * {@code CREATE_MESSAGE}; subsequent GET returns the new message at index 0 with reply metadata populated.</p>
     */
    @Test
    void createMessage_validMember_persistsUpdatesWarmCacheAndEmitsEvent() throws Exception {
        mockMvc.perform(get("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                .andExpect(status().isOk());

        String content = "{\"type\":\"text\",\"contentPayload\":\"Ship it!\"}";
        String routingKey = WebsocketDestination.CHANNEL.getDestination(SeedData.CHANNEL_T1_GENERAL);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(post("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                                .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(Map.of(
                                        "content", content,
                                        "replyId", SeedData.MSG_CH1_BY_SARAH
                                ))))
                        .andExpect(status().isCreated())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("CREATE_MESSAGE");

        mockMvc.perform(get("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].content").value(content))
                .andExpect(jsonPath("$[0].replyToId").value(String.valueOf(SeedData.MSG_CH1_BY_SARAH)));
    }

    /**
     * Verifies a {@code READER} member using their own real membership ID cannot send messages.
     *
     * <p><b>Request / Input:</b> {@code POST /api/v1/channels/7650002000001/messages} as Maya
     * ({@code USER_MAYA_READER}, {@code MBS_MAYA_TEAM1_READER}).</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request}.</p>
     */
    @Test
    void createMessage_readerWithOwnMembership_returns400() throws Exception {
        mockMvc.perform(post("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MAYA_READER)
                        .header("X-Membership-Id", SeedData.MBS_MAYA_TEAM1_READER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"blocked\",\"replyId\":null}"))
                .andExpect(status().isBadRequest());
    }

    /**
     * [BUG REPRO] Demonstrates critical cross-team and READER bypass in {@code MessagePolicy.validateCanCreateMessage}:
     * neither {@code channel.teamId == membership.teamId} nor {@code membership.userId == userId} is checked.
     *
     * <p><b>Request / Input:</b>
     * 1) Michael (Team 2 only) posts to Team 1 Channel 1 using his Team 2 membership;
     * 2) Maya ({@code READER}) posts to Team 1 Channel 1 passing Sarah's membership ID.</p>
     * <p><b>Expected Output (Correct Spec):</b> Both rejected with HTTP {@code 400/403}.</p>
     * <p><b>Actual Output (BUG):</b> Both succeed with HTTP {@code 201 Created}.</p>
     */
    @Test
    void bug_createMessage_crossTeamAndForeignMembershipSpoofing_bypassesPolicy() throws Exception {
        mockMvc.perform(post("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MICHAEL_LEADER_T2)
                        .header("X-Membership-Id", SeedData.MBS_MICHAEL_TEAM2_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Cross-team injection\",\"replyId\":null}"))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MAYA_READER)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Reader spoofed membership\",\"replyId\":null}"))
                .andExpect(status().isCreated());
    }

    /**
     * [BUG REPRO] Demonstrates cross-team {@code replyId} data leak via Redis cache hit vs cache miss divergence:
     * replying to a cached message from Team 2 leaks its content in Team 1's GET response while cached,
     * then disappears after Redis flush because DB fallback filters by {@code channelId}.
     *
     * <p><b>Request / Input:</b>
     * 1) Michael posts a secret message in Team 2 channel {@code 7650002000008} (cached in Redis {@code MESSAGE_DATA});
     * 2) Sarah posts in Team 1 channel {@code 7650002000001} with {@code replyId = secretTeam2MsgId};
     * 3) Sarah reads Team 1 channel before and after {@code flushRedis()}.</p>
     * <p><b>Expected Output (Correct Spec):</b> Cross-channel {@code replyId} rejected or never leaked.</p>
     * <p><b>Actual Output (BUG):</b> Before Redis flush, {@code $[0].replyContent} leaks Team 2's secret message;
     * after Redis flush, {@code $[0].replyContent} becomes {@code null}.</p>
     */
    @Test
    void bug_createMessage_crossTeamReplyId_leaksForeignMessageOnRedisHitOnly() throws Exception {
        String secret = "{\"type\":\"text\",\"contentPayload\":\"SECRET_SALES_FORECAST_Q4\"}";
        mockMvc.perform(post("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T2_SALES_FLOOR)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MICHAEL_LEADER_T2)
                        .header("X-Membership-Id", SeedData.MBS_MICHAEL_TEAM2_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("content", secret))))
                .andExpect(status().isCreated());

        Long secretMsgId = jdbcTemplate.queryForObject(
                "SELECT message_id FROM `message` WHERE channel_id = ? AND content = ?",
                Long.class, SeedData.CHANNEL_T2_SALES_FLOOR, secret);
        assertThat(secretMsgId).isNotNull();

        mockMvc.perform(post("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "content", "Cross-channel probe",
                                "replyId", secretMsgId
                        ))))
                .andExpect(status().isCreated());

        // Cache hit: leaks foreign team message content!
        mockMvc.perform(get("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].replyContent").value(secret));

        // Cache miss after flush: DB query filters by channel_id -> replyContent disappears
        flushRedis();
        mockMvc.perform(get("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].replyContent").value(nullValue()));
    }

    /**
     * Verifies editing a message updates DB content/status, evicts {@code MESSAGE_DATA}, and emits {@code UPDATE_MESSAGE}.
     *
     * <p><b>Request / Input:</b> {@code PUT /api/v1/channels/7650002000001/messages/7650003000001}
     * as Sarah with {@code {"content":"Edited message text"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK}; DB {@code status="EDITED"}, {@code content="Edited message text"};
     * Redis {@code MESSAGE_DATA} deleted; RabbitMQ receives {@code UPDATE_MESSAGE}.</p>
     */
    @Test
    void editMessage_validRequest_updatesDbEvictsCacheAndEmitsEvent() throws Exception {
        stringRedisTemplate.opsForValue().set(RedisKey.MESSAGE_DATA.build(SeedData.MSG_CH1_BY_SARAH), "{}");

        String routingKey = WebsocketDestination.CHANNEL.getDestination(SeedData.CHANNEL_T1_GENERAL);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(put("/api/v1/channels/{channelId}/messages/{messageId}",
                                SeedData.CHANNEL_T1_GENERAL, SeedData.MSG_CH1_BY_SARAH)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                                .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"content\":\"Edited message text\"}"))
                        .andExpect(status().isOk())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("UPDATE_MESSAGE");
        assertThat(stringRedisTemplate.hasKey(RedisKey.MESSAGE_DATA.build(SeedData.MSG_CH1_BY_SARAH))).isFalse();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM `message` WHERE message_id = ?", String.class, SeedData.MSG_CH1_BY_SARAH))
                .isEqualTo("EDITED");
    }

    /**
     * [BUG REPRO] Demonstrates complete authorization bypass + cross-channel IDOR on {@code PUT} & {@code DELETE}:
     * {@code MessageController} never passes {@code userId}/{@code membershipId} to services and never checks
     * {@code message.channelId == channelId}.
     *
     * <p><b>Request / Input:</b> Michael (NOT in Team 1, NOT author) calls
     * {@code PUT /api/v1/channels/7650002000008/messages/7650003000001} (Team 2 channel URL + Team 1 message ID)
     * and then {@code DELETE /api/v1/channels/7650002000008/messages/7650003000001}.</p>
     * <p><b>Expected Output (Correct Spec):</b> HTTP {@code 400/403} rejecting non-author and cross-channel access.</p>
     * <p><b>Actual Output (BUG):</b> Both succeed with HTTP {@code 200 OK}, modifying and tombstoning Sarah's Team 1 message.</p>
     */
    @Test
    void bug_editAndDeleteMessage_completeAuthBypassAndCrossChannelIdor() throws Exception {
        mockMvc.perform(put("/api/v1/channels/{channelId}/messages/{messageId}",
                        SeedData.CHANNEL_T2_SALES_FLOOR, SeedData.MSG_CH1_BY_SARAH)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MICHAEL_LEADER_T2)
                        .header("X-Membership-Id", SeedData.MBS_MICHAEL_TEAM2_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Pwned cross-channel\"}"))
                .andExpect(status().isOk());

        assertThat(jdbcTemplate.queryForObject(
                "SELECT content FROM `message` WHERE message_id = ?", String.class, SeedData.MSG_CH1_BY_SARAH))
                .isEqualTo("Pwned cross-channel");

        mockMvc.perform(delete("/api/v1/channels/{channelId}/messages/{messageId}",
                        SeedData.CHANNEL_T2_SALES_FLOOR, SeedData.MSG_CH1_BY_SARAH)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MICHAEL_LEADER_T2)
                        .header("X-Membership-Id", SeedData.MBS_MICHAEL_TEAM2_LEADER))
                .andExpect(status().isOk());

        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM `message` WHERE message_id = ?", String.class, SeedData.MSG_CH1_BY_SARAH))
                .isEqualTo("DELETED");
    }

    /**
     * [BUG REPRO] Demonstrates {@code PUT} on a deleted message resurrects its tombstone back to {@code EDITED}.
     *
     * <p><b>Request / Input:</b> {@code PUT /api/v1/channels/7650002000001/messages/7650003000085}
     * (already {@code DELETED} in {@code Database.sql}).</p>
     * <p><b>Expected Output (Correct Spec):</b> HTTP {@code 400 Bad Request} rejecting edits on deleted messages.</p>
     * <p><b>Actual Output (BUG):</b> HTTP {@code 200 OK}, DB status flips from {@code DELETED} to {@code EDITED}.</p>
     */
    @Test
    void bug_editMessage_deletedTombstone_resurrectsToEdited() throws Exception {
        mockMvc.perform(put("/api/v1/channels/{channelId}/messages/{messageId}",
                        SeedData.CHANNEL_T1_GENERAL, SeedData.MSG_CH1_DELETED)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Resurrected tombstone\"}"))
                .andExpect(status().isOk());

        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM `message` WHERE message_id = ?", String.class, SeedData.MSG_CH1_DELETED))
                .isEqualTo("EDITED");
    }

    /**
     * Verifies deleting a message writes tombstone text, preserves its ZSET position, and emits {@code DELETE_MESSAGE}.
     *
     * <p><b>Request / Input:</b> Warm Channel 1 ZSET, then send
     * {@code DELETE /api/v1/channels/7650002000001/messages/7650003000001} as Sarah.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK}; DB {@code status="DELETED"},
     * {@code content="Message has been deleted"}; ZSET STILL retains ID; RabbitMQ receives {@code DELETE_MESSAGE}.</p>
     */
    @Test
    void deleteMessage_validRequest_writesTombstonePreservesZsetAndEmitsEvent() throws Exception {
        mockMvc.perform(get("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                .andExpect(status().isOk());

        String routingKey = WebsocketDestination.CHANNEL.getDestination(SeedData.CHANNEL_T1_GENERAL);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(delete("/api/v1/channels/{channelId}/messages/{messageId}",
                                SeedData.CHANNEL_T1_GENERAL, SeedData.MSG_CH1_BY_SARAH)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                                .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                        .andExpect(status().isOk())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("DELETE_MESSAGE");
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, content FROM `message` WHERE message_id = ?", SeedData.MSG_CH1_BY_SARAH);
        assertThat(row.get("status")).isEqualTo("DELETED");
        assertThat(row.get("content")).isEqualTo("Message has been deleted");
        assertThat(stringRedisTemplate.opsForZSet().score(
                RedisKey.CHANNEL_MSG_INDEX.build(SeedData.CHANNEL_T1_GENERAL),
                String.format("%019d", SeedData.MSG_CH1_BY_SARAH))).isNotNull();
    }

    /**
     * [BUG REPRO] Demonstrates {@code content: null} on {@code POST} violates MySQL {@code NOT NULL} returning HTTP 500.
     *
     * <p><b>Request / Input:</b> {@code POST /api/v1/channels/7650002000001/messages} with {@code {"content":null}}.</p>
     * <p><b>Expected Output (Correct Spec):</b> HTTP {@code 400 Bad Request}.</p>
     * <p><b>Actual Output (BUG):</b> HTTP {@code 500 Internal Server Error}.</p>
     */
    @Test
    void bug_createMessage_nullContent_returns500DataIntegrityViolation() throws Exception {
        mockMvc.perform(post("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":null,\"replyId\":null}"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("INTERNAL_SERVER_ERROR"));
    }
}
