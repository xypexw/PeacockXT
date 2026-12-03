package com.github.peacockxt;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.infrastructure.constants.RedisKey;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Full-stack Testcontainers integration tests for {@code TeamController} ({@code /api/v1/teams}).
 */
class TeamControllerTest extends AbstractIntegrationTest {

    /**
     * Verifies batch team retrieval returns active seeded teams and populates Redis {@code TEAM_INFO}.
     *
     * <p><b>Request / Input:</b> {@code GET /api/v1/teams?teamIds=7650000000001,7650000000002}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK} with 2 items ({@code "Phoenix Dev"}, {@code "Phoenix Sales"});
     * Redis keys {@code peacockxt:team:7650000000001:info} and {@code peacockxt:team:7650000000002:info} populated.</p>
     */
    @Test
    void getTeams_validActiveIds_returnsTeamsAndWarmsRedisCache() throws Exception {
        mockMvc.perform(get("/api/v1/teams")
                        .param("teamIds", String.valueOf(SeedData.TEAM_PHOENIX_DEV),
                                String.valueOf(SeedData.TEAM_PHOENIX_SALES)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].name").value("Phoenix Dev"))
                .andExpect(jsonPath("$[1].name").value("Phoenix Sales"));

        assertThat(stringRedisTemplate.hasKey(RedisKey.TEAM_INFO.build(SeedData.TEAM_PHOENIX_DEV))).isTrue();
        assertThat(stringRedisTemplate.hasKey(RedisKey.TEAM_INFO.build(SeedData.TEAM_PHOENIX_SALES))).isTrue();
    }

    /**
     * [BUG REPRO] Verifies deleted and non-existent teams are filtered from response, while exposing
     * Redis cache pollution where soft-deleted {@code CacheTeam} is written into Redis for 3 days.
     *
     * <p><b>Request / Input:</b> {@code GET /api/v1/teams?teamIds=7650000000001,358999327437344768,999999999999998}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK} returning only active Team 1 ({@code size = 1}).</p>
     * <p><b>Actual Side-Effect (BUG):</b> {@code ReadTeamService} caches the {@code DELETED} team into Redis key
     * {@code peacockxt:team:358999327437344768:info} before filtering it out.</p>
     */
    @Test
    void bug_getTeams_deletedAndUnknownIds_filtersResponseButPollutesRedisWithDeletedTeam() throws Exception {
        mockMvc.perform(get("/api/v1/teams")
                        .param("teamIds",
                                String.valueOf(SeedData.TEAM_PHOENIX_DEV),
                                String.valueOf(SeedData.TEAM_DELETED_MASTER),
                                String.valueOf(SeedData.NON_EXISTENT_TEAM_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].teamId").value(SeedData.TEAM_PHOENIX_DEV));

        assertThat(stringRedisTemplate.hasKey(RedisKey.TEAM_INFO.build(SeedData.TEAM_DELETED_MASTER))).isTrue();
    }

    /**
     * Verifies passing more than 100 {@code teamIds} is rejected with HTTP 400.
     *
     * <p><b>Request / Input:</b> {@code GET /api/v1/teams?teamIds=1,2,...,101} (101 items).</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} with
     * {@code {"error": "BUSINESS_RULE_VIOLATION", "message": "Maximum 100 teamIds per request"}}.</p>
     */
    @Test
    void getTeams_moreThan100Ids_returns400BusinessRuleViolation() throws Exception {
        String ids = LongStream.rangeClosed(1, 101)
                .mapToObj(String::valueOf)
                .collect(Collectors.joining(","));

        mockMvc.perform(get("/api/v1/teams").param("teamIds", ids))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"))
                .andExpect(jsonPath("$.message").value("Maximum 100 teamIds per request"));
    }

    /**
     * Verifies missing required {@code teamIds} query parameter fails with HTTP 400.
     *
     * <p><b>Request / Input:</b> {@code GET /api/v1/teams} (no query params).</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request}.</p>
     */
    @Test
    void getTeams_missingTeamIdsParam_returns400() throws Exception {
        mockMvc.perform(get("/api/v1/teams"))
                .andExpect(status().isBadRequest());
    }

    /**
     * [BUG REPRO] Demonstrates {@code GET /api/v1/teams} requires no authentication or membership headers (IDOR).
     *
     * <p><b>Request / Input:</b> {@code GET /api/v1/teams?teamIds=7650000000003} with zero headers.</p>
     * <p><b>Expected Output (Correct Spec):</b> Requires caller auth and team membership check.</p>
     * <p><b>Actual Output (BUG):</b> HTTP {@code 200 OK} returning {@code "Phoenix Design"} metadata.</p>
     */
    @Test
    void bug_getTeams_noAuthHeaders_exposesAnyTeamMetadata() throws Exception {
        mockMvc.perform(get("/api/v1/teams")
                        .param("teamIds", String.valueOf(SeedData.TEAM_PHOENIX_DESIGN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].name").value("Phoenix Design"));
    }

    /**
     * Verifies creating a team persists the team + OWNER membership in MySQL and caches team info in Redis.
     *
     * <p><b>Request / Input:</b> {@code POST /api/v1/teams} with headers {@code X-Idempotency-Key},
     * {@code X-User-Id: 7650000000002} and JSON {@code {"name":"QA Guild","description":"QA team","type":"ENGINEERING"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 201 Created} (empty body); DB inserts new {@code team} row
     * ({@code status="DEFAULT"}) and {@code membership} row ({@code role="OWNER"}) for Sarah;
     * Redis {@code TEAM_INFO} populated.</p>
     */
    @Test
    void createTeam_validUser_persistsTeamOwnerMembershipAndCache() throws Exception {
        mockMvc.perform(post("/api/v1/teams")
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "name", "QA Guild",
                                "description", "QA team",
                                "type", "ENGINEERING"
                        ))))
                .andExpect(status().isCreated());

        Long newTeamId = jdbcTemplate.queryForObject(
                "SELECT team_id FROM `team` WHERE name = 'QA Guild'", Long.class);
        assertThat(newTeamId).isNotNull();

        String statusDb = jdbcTemplate.queryForObject(
                "SELECT status FROM `team` WHERE team_id = ?", String.class, newTeamId);
        assertThat(statusDb).isEqualTo("DEFAULT");

        String ownerRole = jdbcTemplate.queryForObject(
                "SELECT role FROM `membership` WHERE team_id = ? AND user_id = ?",
                String.class, newTeamId, SeedData.USER_SARAH_LEADER_T1);
        assertThat(ownerRole).isEqualTo("OWNER");

        assertThat(stringRedisTemplate.hasKey(RedisKey.TEAM_INFO.build(newTeamId))).isTrue();
    }

    /**
     * Verifies creating a team with a non-existent user fails with HTTP 400.
     *
     * <p><b>Request / Input:</b> {@code POST /api/v1/teams} with {@code X-User-Id: 999999999999999}
     * and valid JSON payload.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} ({@code "User not exist"}).</p>
     */
    @Test
    void createTeam_nonExistentUser_returns400() throws Exception {
        mockMvc.perform(post("/api/v1/teams")
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.NON_EXISTENT_USER_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "name", "Ghost Team",
                                "description", "Should fail",
                                "type", "DEV"
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"))
                .andExpect(jsonPath("$.message").value("User not exist"));
    }

    /**
     * [BUG REPRO] Demonstrates missing validation on {@code CreateTeamRequest.name}:
     * sending {@code name: null} hits MySQL {@code NOT NULL} constraint and returns HTTP 500 instead of 400.
     *
     * <p><b>Request / Input:</b> {@code POST /api/v1/teams} with {@code {"name": null, "description": "d", "type": "DEV"}}.</p>
     * <p><b>Expected Output (Correct Spec):</b> HTTP {@code 400 Bad Request}.</p>
     * <p><b>Actual Output (BUG):</b> HTTP {@code 500 Internal Server Error} ({@code "INTERNAL_SERVER_ERROR"}).</p>
     */
    @Test
    void bug_createTeam_nullName_returns500DataIntegrityViolation() throws Exception {
        mockMvc.perform(post("/api/v1/teams")
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":null,\"description\":\"desc\",\"type\":\"DEV\"}"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("INTERNAL_SERVER_ERROR"));
    }

    /**
     * Verifies idempotency replay prevents duplicate team creation when the same {@code X-Idempotency-Key} is reused.
     *
     * <p><b>Request / Input:</b> Two identical {@code POST /api/v1/teams} calls with the same {@code X-Idempotency-Key}.</p>
     * <p><b>Expected Output:</b> Both return HTTP {@code 201 Created}, but only 1 row with name {@code "Idem Team"} exists in MySQL.</p>
     */
    @Test
    void createTeam_duplicateIdempotencyKey_replays201WithoutDuplicateDbRow() throws Exception {
        String ik = newIdempotencyKey();
        String payload = objectMapper.writeValueAsString(Map.of(
                "name", "Idem Team",
                "description", "Once only",
                "type", "DEV"
        ));

        mockMvc.perform(post("/api/v1/teams")
                        .header("X-Idempotency-Key", ik)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/v1/teams")
                        .header("X-Idempotency-Key", ik)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isCreated());

        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM `team` WHERE name = 'Idem Team'", Integer.class);
        assertThat(count).isEqualTo(1);
    }

    /**
     * [BUG REPRO] Verifies updating a team persists {@code description}, {@code type}, and {@code status="UPDATED"},
     * while confirming {@code UpdateTeamService} never dispatches its {@code UPDATE_TEAM} RabbitMQ event.
     *
     * <p><b>Request / Input:</b> {@code PUT /api/v1/teams/7650000000001} with {@code X-User-Id: 7650000000001}
     * and JSON {@code {"description": "New Dev Desc", "type": "PLATFORM"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK}, DB updated to {@code status="UPDATED"};
     * BUG confirmed: no {@code UPDATE_TEAM} event arrives on RabbitMQ topic {@code /topic/team.7650000000001}.</p>
     */
    @Test
    void bug_updateTeam_updatesDbAndCacheButNeverDispatchesRabbitEvent() throws Exception {
        String routingKey = WebsocketDestination.TEAM.getDestination(SeedData.TEAM_PHOENIX_DEV);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(put("/api/v1/teams/{teamId}", SeedData.TEAM_PHOENIX_DEV)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(Map.of(
                                        "description", "New Dev Desc",
                                        "type", "PLATFORM"
                                ))))
                        .andExpect(status().isOk())
        );

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT description, type, status FROM `team` WHERE team_id = ?", SeedData.TEAM_PHOENIX_DEV);
        assertThat(row.get("description")).isEqualTo("New Dev Desc");
        assertThat(row.get("type")).isEqualTo("PLATFORM");
        assertThat(row.get("status")).isEqualTo("UPDATED");
        assertThat(event).isNull();
    }

    /**
     * [BUG REPRO] Demonstrates critical IDOR on {@code PUT /api/v1/teams/{teamId}}: a non-member
     * can overwrite any other team's metadata.
     *
     * <p><b>Request / Input:</b> {@code PUT /api/v1/teams/7650000000002} (Phoenix Sales) with
     * {@code X-User-Id: 7650000000002} (Sarah, NOT a member of Team 2).</p>
     * <p><b>Expected Output (Correct Spec):</b> HTTP {@code 403 Forbidden} or {@code 400 Bad Request}.</p>
     * <p><b>Actual Output (BUG):</b> HTTP {@code 200 OK} and Team 2's description is overwritten.</p>
     */
    @Test
    void bug_updateTeam_nonMemberIdor_overwritesForeignTeam() throws Exception {
        mockMvc.perform(put("/api/v1/teams/{teamId}", SeedData.TEAM_PHOENIX_SALES)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "description", "Hijacked by non-member",
                                "type", "HACKED"
                        ))))
                .andExpect(status().isOk());

        String desc = jdbcTemplate.queryForObject(
                "SELECT description FROM `team` WHERE team_id = ?", String.class, SeedData.TEAM_PHOENIX_SALES);
        assertThat(desc).isEqualTo("Hijacked by non-member");
    }

    /**
     * [BUG REPRO] Demonstrates {@code PUT /api/v1/teams/{teamId}} resurrects a soft-deleted team.
     *
     * <p><b>Request / Input:</b> {@code PUT /api/v1/teams/358999327437344768} ({@code Phoenix Master}, status={@code DELETED})
     * with {@code X-User-Id: 7650000000001} and JSON {@code {"description":"Revived","type":"ZOMBIE"}}.</p>
     * <p><b>Expected Output (Correct Spec):</b> HTTP {@code 400 Bad Request} rejecting updates to deleted teams.</p>
     * <p><b>Actual Output (BUG):</b> HTTP {@code 200 OK}, DB status flips from {@code DELETED} to {@code UPDATED},
     * and the team reappears in {@code GET /api/v1/teams}.</p>
     */
    @Test
    void bug_updateTeam_deletedTeam_resurrectsTeamToUpdated() throws Exception {
        mockMvc.perform(put("/api/v1/teams/{teamId}", SeedData.TEAM_DELETED_MASTER)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "description", "Revived",
                                "type", "ZOMBIE"
                        ))))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/teams")
                        .param("teamIds", String.valueOf(SeedData.TEAM_DELETED_MASTER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].status").value("UPDATED"));
    }

    /**
     * Verifies deleting a team soft-deletes the team row, purges its memberships, and evicts team Redis keys
     * (and proves {@code DELETE_TEAM} RabbitMQ event is never dispatched).
     *
     * <p><b>Request / Input:</b> Warm Team 3 Redis cache, then send {@code DELETE /api/v1/teams/7650000000003}
     * with {@code X-User-Id: 7650000000001} and {@code X-User-Role: ADMIN}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK}; DB {@code status="DELETED"}, Team 3 memberships count is 0,
     * Redis {@code TEAM_INFO} evicted; BUG: no {@code DELETE_TEAM} event emitted to RabbitMQ.</p>
     */
    @Test
    void deleteTeam_validAdmin_softDeletesTeamPurgesMembershipsAndEvictsRedis() throws Exception {
        mockMvc.perform(get("/api/v1/teams").param("teamIds", String.valueOf(SeedData.TEAM_PHOENIX_DESIGN)))
                .andExpect(status().isOk());
        assertThat(stringRedisTemplate.hasKey(RedisKey.TEAM_INFO.build(SeedData.TEAM_PHOENIX_DESIGN))).isTrue();

        String routingKey = WebsocketDestination.TEAM.getDestination(SeedData.TEAM_PHOENIX_DESIGN);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(delete("/api/v1/teams/{teamId}", SeedData.TEAM_PHOENIX_DESIGN)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                                .header("X-User-Role", "ADMIN"))
                        .andExpect(status().isOk())
        );

        String dbStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM `team` WHERE team_id = ?", String.class, SeedData.TEAM_PHOENIX_DESIGN);
        Integer mbCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM `membership` WHERE team_id = ?", Integer.class, SeedData.TEAM_PHOENIX_DESIGN);

        assertThat(dbStatus).isEqualTo("DELETED");
        assertThat(mbCount).isZero();
        assertThat(stringRedisTemplate.hasKey(RedisKey.TEAM_INFO.build(SeedData.TEAM_PHOENIX_DESIGN))).isFalse();
        assertThat(event).isNull();
    }

    /**
     * Verifies {@code DELETE /api/v1/teams/{teamId}} rejects roles other than {@code OWNER} or {@code ADMIN}.
     *
     * <p><b>Request / Input:</b> {@code DELETE /api/v1/teams/7650000000003} with {@code X-User-Role: MEMBER}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} ({@code "Invalid role"}).</p>
     */
    @Test
    void deleteTeam_memberRoleHeader_returns400InvalidRole() throws Exception {
        mockMvc.perform(delete("/api/v1/teams/{teamId}", SeedData.TEAM_PHOENIX_DESIGN)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-User-Role", "MEMBER"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Invalid role"));
    }

    /**
     * [BUG REPRO] Demonstrates critical authorization bypass on {@code DELETE /api/v1/teams/{teamId}}:
     * a non-member supplying a spoofed {@code X-User-Role: OWNER} header can delete any team.
     *
     * <p><b>Request / Input:</b> {@code DELETE /api/v1/teams/7650000000003} with
     * {@code X-User-Id: 7650000000002} (Sarah, NOT in Team 3) and {@code X-User-Role: OWNER}.</p>
     * <p><b>Expected Output (Correct Spec):</b> HTTP {@code 403 Forbidden} / {@code 400 Bad Request}.</p>
     * <p><b>Actual Output (BUG):</b> HTTP {@code 200 OK} and Team 3 is soft-deleted in DB.</p>
     */
    @Test
    void bug_deleteTeam_nonMemberWithSpoofedOwnerHeader_deletesForeignTeam() throws Exception {
        mockMvc.perform(delete("/api/v1/teams/{teamId}", SeedData.TEAM_PHOENIX_DESIGN)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-User-Role", "OWNER"))
                .andExpect(status().isOk());

        String dbStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM `team` WHERE team_id = ?", String.class, SeedData.TEAM_PHOENIX_DESIGN);
        assertThat(dbStatus).isEqualTo("DELETED");
    }

    /**
     * [BUG REPRO] Demonstrates {@code IdempotencyInterceptor} omits HTTP method from its Redis key:
     * calling {@code PUT} and {@code DELETE} on the same URI with the same {@code X-Idempotency-Key}
     * causes {@code DELETE} to replay {@code PUT}'s 200 status without deleting the team.
     *
     * <p><b>Request / Input:</b>
     * 1) {@code PUT /api/v1/teams/7650000000003} with key {@code ik};
     * 2) {@code DELETE /api/v1/teams/7650000000003} with the same key {@code ik}.</p>
     * <p><b>Expected Output (Correct Spec):</b> {@code DELETE} executes because HTTP method differs.</p>
     * <p><b>Actual Output (BUG):</b> {@code DELETE} returns cached {@code 200 OK} without running, leaving Team 3 {@code UPDATED}.</p>
     */
    @Test
    void bug_idempotencyInterceptor_putThenDeleteSameUriSameKey_skipsDelete() throws Exception {
        String sharedIk = newIdempotencyKey();

        mockMvc.perform(put("/api/v1/teams/{teamId}", SeedData.TEAM_PHOENIX_DESIGN)
                        .header("X-Idempotency-Key", sharedIk)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "description", "Before delete",
                                "type", "DESIGN"
                        ))))
                .andExpect(status().isOk());

        mockMvc.perform(delete("/api/v1/teams/{teamId}", SeedData.TEAM_PHOENIX_DESIGN)
                        .header("X-Idempotency-Key", sharedIk)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-User-Role", "ADMIN"))
                .andExpect(status().isOk());

        String dbStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM `team` WHERE team_id = ?", String.class, SeedData.TEAM_PHOENIX_DESIGN);
        assertThat(dbStatus).isEqualTo("UPDATED");
    }
}
