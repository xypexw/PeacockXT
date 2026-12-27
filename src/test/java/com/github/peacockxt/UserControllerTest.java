package com.github.peacockxt;

import com.github.peacockxt.infrastructure.constants.RedisKey;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Full-stack Testcontainers integration tests for {@code UserController} ({@code /api/v1/users}).
 */
class UserControllerTest extends AbstractIntegrationTest {

    /**
     * Verifies single-user lookup returns full self profile (including {@code email}) when querying
     * one's own ID, hides sensitive internal columns, and warms Redis {@code USER_PROFILE}.
     */
    @Test
    void getUserById_selfProfile_returnsSafeProfileWithEmailAndWarmsCache() throws Exception {
        mockMvc.perform(get("/api/v1/users/{userId}", SeedData.USER_MARCUS_ADMIN)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(SeedData.USER_MARCUS_ADMIN))
                .andExpect(jsonPath("$.userName").value(SeedData.USERNAME_MARCUS))
                .andExpect(jsonPath("$.email").exists())
                .andExpect(jsonPath("$.password").doesNotExist())
                .andExpect(jsonPath("$.systemRole").doesNotExist())
                .andExpect(jsonPath("$.config").doesNotExist());

        assertThat(stringRedisTemplate.hasKey(RedisKey.USER_PROFILE.build(SeedData.USER_MARCUS_ADMIN))).isTrue();
    }

    /**
     * Verifies single-user lookup for another user omits private fields such as {@code email} and {@code password}.
     */
    @Test
    void getUserById_otherUser_omitsEmailAndSensitiveFields() throws Exception {
        mockMvc.perform(get("/api/v1/users/{userId}", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(SeedData.USER_SARAH_LEADER_T1))
                .andExpect(jsonPath("$.userName").value(SeedData.USERNAME_SARAH))
                .andExpect(jsonPath("$.email").doesNotExist())
                .andExpect(jsonPath("$.password").doesNotExist())
                .andExpect(jsonPath("$.systemRole").doesNotExist());

        assertThat(stringRedisTemplate.hasKey(RedisKey.USER_PROFILE.build(SeedData.USER_SARAH_LEADER_T1))).isTrue();
    }

    /**
     * Verifies single-user lookup rejects unknown or soft-deleted targets with HTTP 400 and never caches deleted users.
     */
    @Test
    void getUserById_unknownOrDeletedTarget_returns404WithoutCachePollution() throws Exception {
        long deletedUserId = 7650000000999L;
        jdbcTemplate.update(
                "INSERT INTO `user` (user_id, user_name, first_name, last_name, email, password, system_role, status, create_at) " +
                        "VALUES (?, 'deleted.user', 'Deleted', 'User', 'deleted.user@peacock.test', 'hash', 'MEMBER', 'DELETED', NOW())",
                deletedUserId
        );

        mockMvc.perform(get("/api/v1/users/{userId}", SeedData.NON_EXISTENT_USER_ID)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"))
                .andExpect(jsonPath("$.message").value("User does not exist"));

        mockMvc.perform(get("/api/v1/users/{userId}", deletedUserId)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"))
                .andExpect(jsonPath("$.message").value("User does not exist"));

        assertThat(stringRedisTemplate.hasKey(RedisKey.USER_PROFILE.build(deletedUserId))).isFalse();
    }

    /**
     * Verifies batch user lookup deduplicates IDs, preserves request order,
     * omits other users' emails, and warms Redis {@code USER_PROFILE} keys in batch.
     */
    @Test
    void getUsers_validIdsWithDuplicates_returnsDeduplicatedOrderedUsersAndWarmsCache() throws Exception {
        mockMvc.perform(get("/api/v1/users")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .param("userIds",
                                String.valueOf(SeedData.USER_MARCUS_ADMIN),
                                String.valueOf(SeedData.USER_SARAH_LEADER_T1),
                                String.valueOf(SeedData.USER_MARCUS_ADMIN),
                                String.valueOf(SeedData.USER_JAMES_MEMBER_T1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(3)))
                .andExpect(jsonPath("$[0].userId").value(SeedData.USER_MARCUS_ADMIN))
                .andExpect(jsonPath("$[0].email").exists())
                .andExpect(jsonPath("$[1].userId").value(SeedData.USER_SARAH_LEADER_T1))
                .andExpect(jsonPath("$[1].email").doesNotExist())
                .andExpect(jsonPath("$[2].userId").value(SeedData.USER_JAMES_MEMBER_T1))
                .andExpect(jsonPath("$[2].email").doesNotExist());

        assertThat(stringRedisTemplate.hasKey(RedisKey.USER_PROFILE.build(SeedData.USER_MARCUS_ADMIN))).isTrue();
        assertThat(stringRedisTemplate.hasKey(RedisKey.USER_PROFILE.build(SeedData.USER_SARAH_LEADER_T1))).isTrue();
        assertThat(stringRedisTemplate.hasKey(RedisKey.USER_PROFILE.build(SeedData.USER_JAMES_MEMBER_T1))).isTrue();

        // Second lookup served cleanly from warmed Redis MGET cache
        mockMvc.perform(get("/api/v1/users")
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .param("userIds",
                                String.valueOf(SeedData.USER_MARCUS_ADMIN),
                                String.valueOf(SeedData.USER_SARAH_LEADER_T1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].email").doesNotExist())
                .andExpect(jsonPath("$[1].email").exists());
    }

    /**
     * Verifies batch user lookup filters unknown and soft-deleted accounts without failing or polluting Redis.
     */
    @Test
    void getUsers_deletedAndUnknownIds_filtersResponseWithoutPollutingRedis() throws Exception {
        long deletedUserId = 7650000000998L;
        jdbcTemplate.update(
                "INSERT INTO `user` (user_id, user_name, first_name, last_name, email, password, system_role, status, create_at) " +
                        "VALUES (?, 'deleted.batch', 'Deleted', 'Batch', 'deleted.batch@peacock.test', 'hash', 'MEMBER', 'DELETED', NOW())",
                deletedUserId
        );

        mockMvc.perform(get("/api/v1/users")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .param("userIds",
                                String.valueOf(SeedData.USER_SARAH_LEADER_T1),
                                String.valueOf(deletedUserId),
                                String.valueOf(SeedData.NON_EXISTENT_USER_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].userId").value(SeedData.USER_SARAH_LEADER_T1));

        assertThat(stringRedisTemplate.hasKey(RedisKey.USER_PROFILE.build(deletedUserId))).isFalse();
    }

    /**
     * Verifies empty list, missing parameter, exceeding 100 IDs, and unauthenticated requests behave consistently.
     */
    @Test
    void getUsers_boundaryAndAuthValidation_behavesAsExpected() throws Exception {
        mockMvc.perform(get("/api/v1/users")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .param("userIds", ""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        mockMvc.perform(get("/api/v1/users")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isBadRequest());

        String tooManyIds = LongStream.rangeClosed(1, 101)
                .mapToObj(String::valueOf)
                .collect(Collectors.joining(","));

        mockMvc.perform(get("/api/v1/users")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .param("userIds", tooManyIds))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.message").value("Maximum 100 userIds per request"));

        mockMvc.perform(get("/api/v1/users")
                        .param("userIds", String.valueOf(SeedData.USER_SARAH_LEADER_T1)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.message").value("User authentication is required"));

        mockMvc.perform(get("/api/v1/users/{userId}", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.message").value("User authentication is required"));
    }

    @Test
    void getAndUpdateMyProfile_updatesDbEvictsCacheAndRejectsBlankStrings() throws Exception {
        // GET /me returns own profile including email and warms USER_PROFILE
        mockMvc.perform(get("/api/v1/users/me")
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(SeedData.USER_SARAH_LEADER_T1))
                .andExpect(jsonPath("$.email").value("sarah.johnson@phoenixdigital.io"));

        assertThat(stringRedisTemplate.hasKey(RedisKey.USER_PROFILE.build(SeedData.USER_SARAH_LEADER_T1))).isTrue();

        // Whitespace-only values or empty payload -> 400 VALIDATION_ERROR
        mockMvc.perform(put("/api/v1/users/me")
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"firstName\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(put("/api/v1/users/me")
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bio\":\" \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(put("/api/v1/users/me")
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        // Valid partial update -> updates DB, evicts USER_PROFILE, returns updated profile
        mockMvc.perform(put("/api/v1/users/me")
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "firstName", "  Sarah-Updated  ",
                                "bio", "Building E2EE realtime chat"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.firstName").value("Sarah-Updated"))
                .andExpect(jsonPath("$.lastName").value("Johnson"))
                .andExpect(jsonPath("$.fullName").value("Sarah-Updated Johnson"))
                .andExpect(jsonPath("$.bio").value("Building E2EE realtime chat"))
                .andExpect(jsonPath("$.email").value("sarah.johnson@phoenixdigital.io"));

        assertThat(stringRedisTemplate.hasKey(RedisKey.USER_PROFILE.build(SeedData.USER_SARAH_LEADER_T1))).isFalse();

        Map<String, Object> dbRow = jdbcTemplate.queryForMap(
                "SELECT first_name, last_name, bio FROM `user` WHERE user_id = ?",
                SeedData.USER_SARAH_LEADER_T1
        );
        assertThat(dbRow.get("first_name")).isEqualTo("Sarah-Updated");
        assertThat(dbRow.get("last_name")).isEqualTo("Johnson");
        assertThat(dbRow.get("bio")).isEqualTo("Building E2EE realtime chat");
    }

    @Test
    void searchUserByUsername_cacheAsideWarmsMappingAndProfileAndHidesDeletedUsers() throws Exception {
        // 1) Cache miss -> queries DB, hides other user's email, warms USER_MAPPING_USERNAME & USER_PROFILE
        mockMvc.perform(get("/api/v1/users/search")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .param("username", "  SARAH.JOHNSON  "))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(SeedData.USER_SARAH_LEADER_T1))
                .andExpect(jsonPath("$.userName").value(SeedData.USERNAME_SARAH))
                .andExpect(jsonPath("$.email").doesNotExist());

        assertThat(stringRedisTemplate.hasKey(RedisKey.USER_MAPPING_USERNAME.build(SeedData.USERNAME_SARAH))).isTrue();
        assertThat(stringRedisTemplate.hasKey(RedisKey.USER_PROFILE.build(SeedData.USER_SARAH_LEADER_T1))).isTrue();

        // 2) Cache hit for self -> includes own email
        mockMvc.perform(get("/api/v1/users/search")
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .param("username", SeedData.USERNAME_SARAH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(SeedData.USER_SARAH_LEADER_T1))
                .andExpect(jsonPath("$.email").value("sarah.johnson@phoenixdigital.io"));

        // 3) Blank query -> 400 VALIDATION_ERROR; unknown / deleted user -> 404 without cache pollution
        mockMvc.perform(get("/api/v1/users/search")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .param("username", "   "))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(get("/api/v1/users/search")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .param("username", "ghost.account"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"));
        assertThat(stringRedisTemplate.hasKey(RedisKey.USER_MAPPING_USERNAME.build("ghost.account"))).isFalse();
    }
}
