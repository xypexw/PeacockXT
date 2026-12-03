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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Full-stack Testcontainers integration tests for {@code EventController}
 * ({@code /api/v1/teams/{teamId}/events}).
 */
class EventControllerTest extends AbstractIntegrationTest {

    /**
     * Verifies cursor-paginated listing of Team 1's 26 active seeded events (27 total minus 1 DELETED)
     * in descending order, verifying no {@code numberAttend} field exists after registration cleanup.
     *
     * <p><b>Request / Input:</b>
     * 1) {@code GET /api/v1/teams/7650000000001/events};
     * 2) {@code GET /api/v1/teams/7650000000001/events?cursorId={lastEventId}}.</p>
     * <p><b>Expected Output:</b> Page 1 returns {@code 200 OK} with 20 active events (descending,
     * {@code startTime}/{@code endTime}/{@code createAt} as Jackson numeric arrays, no {@code numberAttend},
     * deleted event {@code 358883241635205120} excluded); Page 2 returns the remaining 6 active events.</p>
     */
    @Test
    void readEvents_team1_paginates20Then6DescendingAndExcludesDeletedAndNumberAttend() throws Exception {
        MvcResult page1 = mockMvc.perform(get("/api/v1/teams/{teamId}/events", SeedData.TEAM_PHOENIX_DEV))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(20)))
                .andExpect(jsonPath("$[0].eventId").isNumber())
                .andExpect(jsonPath("$[0].startTime").isArray())
                .andExpect(jsonPath("$[0].numberAttend").doesNotExist())
                .andReturn();

        var p1Arr = objectMapper.readTree(page1.getResponse().getContentAsString());
        long prev = Long.MAX_VALUE;
        for (var node : p1Arr) {
            long id = node.get("eventId").asLong();
            assertThat(id).isLessThan(prev);
            assertThat(id).isNotEqualTo(SeedData.EVENT_T1_DELETED);
            assertThat(node.get("status").asText()).isNotEqualTo("DELETED");
            prev = id;
        }

        mockMvc.perform(get("/api/v1/teams/{teamId}/events", SeedData.TEAM_PHOENIX_DEV)
                        .param("cursorId", String.valueOf(prev)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(6)));
    }

    /**
     * Verifies reading events for a non-existent team returns HTTP 400.
     *
     * <p><b>Request / Input:</b> {@code GET /api/v1/teams/999999999999998/events}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} ({@code "Team does not exist"}).</p>
     */
    @Test
    void readEvents_nonExistentTeam_returns400() throws Exception {
        mockMvc.perform(get("/api/v1/teams/{teamId}/events", SeedData.NON_EXISTENT_TEAM_ID))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"))
                .andExpect(jsonPath("$.message").value("Team does not exist"));
    }

    /**
     * [BUG REPRO] Demonstrates {@code GET /api/v1/teams/{teamId}/events} requires no auth/membership headers
     * and treats soft-deleted teams as existing ({@code TeamProvider.hasTeam} ignores {@code DELETED} status).
     *
     * <p><b>Request / Input:</b>
     * 1) {@code GET /api/v1/teams/7650000000002/events} with zero headers;
     * 2) {@code GET /api/v1/teams/358999327437344768/events} (soft-deleted team).</p>
     * <p><b>Expected Output (Correct Spec):</b> Unauthorized caller rejected; deleted team returns 400/404.</p>
     * <p><b>Actual Output (BUG):</b> Both return {@code 200 OK} (4 items for Team 2, empty list for deleted team).</p>
     */
    @Test
    void bug_readEvents_zeroAuthAndDeletedTeamStillAccessible() throws Exception {
        mockMvc.perform(get("/api/v1/teams/{teamId}/events", SeedData.TEAM_PHOENIX_SALES))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(4)));

        mockMvc.perform(get("/api/v1/teams/{teamId}/events", SeedData.TEAM_DELETED_MASTER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
    }

    /**
     * Verifies creating an event persists to MySQL, updates warm Redis ZSET index, and publishes {@code CREATE_EVENT}.
     *
     * <p><b>Request / Input:</b> Warm Team 1 event ZSET, then call {@code POST /api/v1/teams/7650000000001/events}
     * with {@code X-Idempotency-Key}, {@code X-User-Id: 7650000000002}, and JSON
     * {@code {"title":"Release Sync","content":"Final checklist","startTime":"2027-01-10T09:00:00","endTime":"2027-01-10T10:00:00"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 201 Created}; RabbitMQ receives {@code CREATE_EVENT} on
     * {@code /topic/team.7650000000001}; subsequent GET returns {@code "Release Sync"} at index 0.</p>
     */
    @Test
    void createEvent_validRequest_persistsUpdatesWarmCacheAndEmitsRabbitEvent() throws Exception {
        mockMvc.perform(get("/api/v1/teams/{teamId}/events", SeedData.TEAM_PHOENIX_DEV))
                .andExpect(status().isOk());

        String routingKey = WebsocketDestination.TEAM.getDestination(SeedData.TEAM_PHOENIX_DEV);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(post("/api/v1/teams/{teamId}/events", SeedData.TEAM_PHOENIX_DEV)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(Map.of(
                                        "title", "Release Sync",
                                        "content", "Final checklist",
                                        "startTime", "2027-01-10T09:00:00",
                                        "endTime", "2027-01-10T10:00:00"
                                ))))
                        .andExpect(status().isCreated())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("CREATE_EVENT");

        mockMvc.perform(get("/api/v1/teams/{teamId}/events", SeedData.TEAM_PHOENIX_DEV))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].title").value("Release Sync"));
    }

    /**
     * [BUG REPRO] Demonstrates {@code CreateEventService} performs neither user existence check nor
     * team membership check, allowing a non-existent {@code X-User-Id} to create events in any team.
     *
     * <p><b>Request / Input:</b> {@code POST /api/v1/teams/7650000000002/events} with
     * {@code X-User-Id: 999999999999999} (does not exist in {@code user} table).</p>
     * <p><b>Expected Output (Correct Spec):</b> HTTP {@code 400/403} rejecting unknown user / non-member.</p>
     * <p><b>Actual Output (BUG):</b> HTTP {@code 201 Created} and event persisted with {@code create_by = 999999999999999}.</p>
     */
    @Test
    void bug_createEvent_nonExistentUserId_allowedToCreateEventInAnyTeam() throws Exception {
        mockMvc.perform(post("/api/v1/teams/{teamId}/events", SeedData.TEAM_PHOENIX_SALES)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.NON_EXISTENT_USER_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "Ghost Event",
                                "content", "Created by nonexistent user",
                                "startTime", "2027-02-01T10:00:00",
                                "endTime", "2027-02-01T11:00:00"
                        ))))
                .andExpect(status().isCreated());

        Long creatorId = jdbcTemplate.queryForObject(
                "SELECT create_by FROM `event` WHERE title = 'Ghost Event'", Long.class);
        assertThat(creatorId).isEqualTo(SeedData.NON_EXISTENT_USER_ID);
    }

    /**
     * [BUG REPRO] Demonstrates missing validation on {@code CreateEventRequest}:
     * {@code title: null} hits MySQL {@code NOT NULL} constraint returning HTTP 500 instead of 400.
     *
     * <p><b>Request / Input:</b> {@code POST /api/v1/teams/7650000000001/events} with {@code title: null}.</p>
     * <p><b>Expected Output (Correct Spec):</b> HTTP {@code 400 Bad Request}.</p>
     * <p><b>Actual Output (BUG):</b> HTTP {@code 500 Internal Server Error} ({@code "INTERNAL_SERVER_ERROR"}).</p>
     */
    @Test
    void bug_createEvent_nullTitle_returns500DataIntegrityViolation() throws Exception {
        mockMvc.perform(post("/api/v1/teams/{teamId}/events", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":null,\"content\":\"c\",\"startTime\":\"2027-01-10T09:00:00\",\"endTime\":\"2027-01-10T10:00:00\"}"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("INTERNAL_SERVER_ERROR"));
    }

    /**
     * [BUG REPRO] Demonstrates {@code CreateEventService} accepts inverted time ranges ({@code endTime < startTime})
     * and allows creating events inside soft-deleted teams.
     *
     * <p><b>Request / Input:</b> {@code POST /api/v1/teams/358999327437344768/events} (deleted team) with
     * {@code startTime = "2027-05-10T15:00:00"} and {@code endTime = "2027-05-01T08:00:00"}.</p>
     * <p><b>Expected Output (Correct Spec):</b> HTTP {@code 400 Bad Request}.</p>
     * <p><b>Actual Output (BUG):</b> HTTP {@code 201 Created}.</p>
     */
    @Test
    void bug_createEvent_invertedTimesInDeletedTeam_acceptedWith201() throws Exception {
        mockMvc.perform(post("/api/v1/teams/{teamId}/events", SeedData.TEAM_DELETED_MASTER)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "Time Travel Event",
                                "content", "Ends before it starts",
                                "startTime", "2027-05-10T15:00:00",
                                "endTime", "2027-05-01T08:00:00"
                        ))))
                .andExpect(status().isCreated());
    }

    /**
     * Verifies deleting an event soft-deletes it in MySQL, evicts Redis {@code EVENT_DATA} & ZSET entry,
     * and dispatches {@code DELETE_EVENT} to RabbitMQ.
     *
     * <p><b>Request / Input:</b> Warm Team 1 ZSET, then send
     * {@code DELETE /api/v1/teams/7650000000001/events/7650006000001} with {@code X-User-Id: 7650000000001}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK}; DB {@code status="DELETED"}; Redis ZSET entry removed;
     * RabbitMQ receives {@code DELETE_EVENT}.</p>
     */
    @Test
    void deleteEvent_existingTeamEvent_softDeletesEvictsCacheAndEmitsEvent() throws Exception {
        mockMvc.perform(get("/api/v1/teams/{teamId}/events", SeedData.TEAM_PHOENIX_DEV))
                .andExpect(status().isOk());

        String routingKey = WebsocketDestination.TEAM.getDestination(SeedData.TEAM_PHOENIX_DEV);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(delete("/api/v1/teams/{teamId}/events/{eventId}",
                                SeedData.TEAM_PHOENIX_DEV, SeedData.EVENT_T1_ACTIVE)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                        .andExpect(status().isOk())
        );

        String dbStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM `event` WHERE event_id = ?", String.class, SeedData.EVENT_T1_ACTIVE);
        assertThat(dbStatus).isEqualTo("DELETED");
        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("DELETE_EVENT");
        assertThat(stringRedisTemplate.opsForZSet().score(
                RedisKey.TEAM_EVENT_INDEX.build(SeedData.TEAM_PHOENIX_DEV),
                String.format("%019d", SeedData.EVENT_T1_ACTIVE))).isNull();
    }

    /**
     * Verifies deleting an event belonging to Team 2 via Team 1's path is rejected with HTTP 400.
     *
     * <p><b>Request / Input:</b> {@code DELETE /api/v1/teams/7650000000001/events/7650006000005}
     * (event {@code 7650006000005} belongs to Team 2).</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} ({@code "Event does not exist"}).</p>
     */
    @Test
    void deleteEvent_crossTeamEventId_returns400() throws Exception {
        mockMvc.perform(delete("/api/v1/teams/{teamId}/events/{eventId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.EVENT_T2_ACTIVE)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Event does not exist"));
    }

    /**
     * [BUG REPRO] Demonstrates {@code EventController.deleteEvent} completely ignores {@code X-User-Id}
     * and never checks membership/role, allowing a non-existent userId to delete any team's event.
     *
     * <p><b>Request / Input:</b> {@code DELETE /api/v1/teams/7650000000002/events/7650006000005}
     * with {@code X-User-Id: 999999999999999}.</p>
     * <p><b>Expected Output (Correct Spec):</b> HTTP {@code 403 Forbidden} / {@code 400 Bad Request}.</p>
     * <p><b>Actual Output (BUG):</b> HTTP {@code 200 OK} and Team 2's event is soft-deleted.</p>
     */
    @Test
    void bug_deleteEvent_nonExistentCallerUserId_deletesTeam2Event() throws Exception {
        mockMvc.perform(delete("/api/v1/teams/{teamId}/events/{eventId}",
                        SeedData.TEAM_PHOENIX_SALES, SeedData.EVENT_T2_ACTIVE)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.NON_EXISTENT_USER_ID))
                .andExpect(status().isOk());

        String dbStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM `event` WHERE event_id = ?", String.class, SeedData.EVENT_T2_ACTIVE);
        assertThat(dbStatus).isEqualTo("DELETED");
    }

    /**
     * [BUG REPRO] Demonstrates deleting an already-{@code DELETED} event succeeds again and re-emits {@code DELETE_EVENT}.
     *
     * <p><b>Request / Input:</b> {@code DELETE /api/v1/teams/7650000000001/events/358883241635205120}
     * (already {@code DELETED} in {@code Database.sql}).</p>
     * <p><b>Expected Output (Correct Spec):</b> HTTP {@code 400/404} rejecting double-delete.</p>
     * <p><b>Actual Output (BUG):</b> HTTP {@code 200 OK} and duplicate {@code DELETE_EVENT} emitted.</p>
     */
    @Test
    void bug_deleteEvent_alreadyDeletedEvent_succeedsAgainAndReemitsEvent() throws Exception {
        String routingKey = WebsocketDestination.TEAM.getDestination(SeedData.TEAM_PHOENIX_DEV);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(delete("/api/v1/teams/{teamId}/events/{eventId}",
                                SeedData.TEAM_PHOENIX_DEV, SeedData.EVENT_T1_DELETED)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                        .andExpect(status().isOk())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("DELETE_EVENT");
    }
}
