package com.github.peacockxt;

import com.github.peacockxt.infrastructure.constants.RedisKey;
import com.github.peacockxt.service.user.UserLoginService;
import com.google.api.client.googleapis.auth.oauth2.GoogleIdToken;
import com.google.api.client.googleapis.auth.oauth2.GoogleIdTokenVerifier;
import com.google.api.client.json.webtoken.JsonWebSignature;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MvcResult;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Full-stack Testcontainers integration tests for {@code AuthController} ({@code /api/auth}).
 * Uses seeded users from {@code Database.sql} against real MySQL 8.4, Redis, RabbitMQ, and MinIO.
 */
class AuthControllerTest extends AbstractIntegrationTest {

    private static final String KNOWN_PASSWORD = "SeedUserPass123!";

    @Autowired
    private PasswordEncoder passwordEncoder;

    @MockitoBean
    private GoogleIdTokenVerifier googleIdTokenVerifier;

    @BeforeEach
    void setKnownPasswordForSeedMarcus() {
        String encoded = passwordEncoder.encode(KNOWN_PASSWORD);
        jdbcTemplate.update(
                "UPDATE `user` SET password = ? WHERE user_id = ?",
                encoded, SeedData.USER_MARCUS_ADMIN
        );
    }

    /**
     * Verifies successful login issues JWT access/refresh tokens and caches both in Redis.
     *
     * <p><b>Request / Input:</b> {@code POST /api/auth/login} with JSON body
     * {@code {"username": "marcus.chen", "password": "SeedUserPass123!"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK} with non-blank {@code accessToken} and
     * {@code refreshToken}; Redis keys {@code peacockxt:session:token:{accessToken}} and
     * {@code peacockxt:session:refresh_token:{refreshToken}} store {@code "7650000000001"}.</p>
     */
    @Test
    void login_withValidCredentials_returnsJwtTokensAndStoresInRedis() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", SeedData.USERNAME_MARCUS,
                                "password", KNOWN_PASSWORD
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.refreshToken").isNotEmpty())
                .andReturn();

        var body = objectMapper.readTree(result.getResponse().getContentAsString());
        String accessToken = body.get("accessToken").asText();
        String refreshToken = body.get("refreshToken").asText();

        assertThat(accessToken.split("\\.")).hasSize(3);
        assertThat(refreshToken.split("\\.")).hasSize(3);
        assertThat(stringRedisTemplate.opsForValue().get(RedisKey.SESSION_TOKEN.build(accessToken)))
                .isEqualTo(String.valueOf(SeedData.USER_MARCUS_ADMIN));
        assertThat(stringRedisTemplate.opsForValue().get(RedisKey.REFRESH_TOKEN.build(refreshToken)))
                .isEqualTo(String.valueOf(SeedData.USER_MARCUS_ADMIN));
    }

    /**
     * Verifies login rejects an incorrect password for an existing seeded user.
     *
     * <p><b>Request / Input:</b> {@code POST /api/auth/login} with JSON body
     * {@code {"username": "marcus.chen", "password": "WrongPassword!"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 401 Unauthorized}.</p>
     */
    @Test
    void login_withWrongPassword_returns401Unauthorized() throws Exception {
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", SeedData.USERNAME_MARCUS,
                                "password", "WrongPassword!"
                        ))))
                .andExpect(status().isUnauthorized());
    }

    /**
     * Verifies login rejects an unknown username.
     *
     * <p><b>Request / Input:</b> {@code POST /api/auth/login} with JSON body
     * {@code {"username": "nonexistent.user", "password": "SeedUserPass123!"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 401 Unauthorized}.</p>
     */
    @Test
    void login_withNonExistentUsername_returns401Unauthorized() throws Exception {
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", "nonexistent.user",
                                "password", KNOWN_PASSWORD
                        ))))
                .andExpect(status().isUnauthorized());
    }

    /**
     * Verifies null or blank {@code password} returns HTTP {@code 401 Unauthorized} consistently
     * for both unknown and existing usernames (no NPE crash or username-enumeration oracle).
     *
     * <p><b>Request / Input:</b>
     * 1) {@code POST /api/auth/login} with {@code {"username": "nonexistent.user", "password": null}};
     * 2) {@code POST /api/auth/login} with {@code {"username": "marcus.chen", "password": null}};
     * 3) {@code POST /api/auth/login} with {@code {"username": "marcus.chen", "password": "   "}}.</p>
     * <p><b>Expected Output:</b> All three requests return HTTP {@code 401 Unauthorized}.</p>
     */
    @Test
    void login_nullOrBlankPassword_returns401ConsistentlyWithoutOracle() throws Exception {
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"nonexistent.user\",\"password\":null}"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + SeedData.USERNAME_MARCUS + "\",\"password\":null}"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + SeedData.USERNAME_MARCUS + "\",\"password\":\"   \"}"))
                .andExpect(status().isUnauthorized());
    }

    /**
     * Verifies {@code BANNED} accounts are rejected with HTTP {@code 403 Forbidden}
     * on both {@code POST /api/auth/login} and {@code POST /api/auth/refresh}.
     *
     * <p><b>Request / Input:</b> Login as {@code marcus.chen} while active to obtain a valid {@code refreshToken},
     * update {@code user.status = 'BANNED'}, then call {@code POST /api/auth/login} with valid credentials
     * and {@code POST /api/auth/refresh} with the previously issued {@code refreshToken}.</p>
     * <p><b>Expected Output:</b> Both {@code /api/auth/login} and {@code /api/auth/refresh} return
     * HTTP {@code 403 Forbidden}.</p>
     */
    @Test
    void loginAndRefresh_bannedUserAccount_returns403Forbidden() throws Exception {
        // 1) Issue a valid refresh token while the user is still active
        MvcResult loginRes = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", SeedData.USERNAME_MARCUS,
                                "password", KNOWN_PASSWORD
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        String refreshToken = objectMapper.readTree(loginRes.getResponse().getContentAsString())
                .get("refreshToken").asText();

        // 2) Ban the user in MySQL
        jdbcTemplate.update("UPDATE `user` SET status = 'BANNED' WHERE user_id = ?", SeedData.USER_MARCUS_ADMIN);

        // 3) Re-login with valid credentials -> 403 Forbidden
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", SeedData.USERNAME_MARCUS,
                                "password", KNOWN_PASSWORD
                        ))))
                .andExpect(status().isForbidden());

        // 4) Refreshing with previously issued token -> 403 Forbidden
        mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("refreshToken", refreshToken))))
                .andExpect(status().isForbidden());
    }

    /**
     * Verifies refreshing an access token using a valid refresh token persisted in Redis.
     *
     * <p><b>Request / Input:</b> Login as {@code marcus.chen}, then send {@code POST /api/auth/refresh}
     * with JSON body {@code {"refreshToken": "<issuedRefreshToken>"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK} with a valid {@code accessToken} cached in Redis
     * and the exact same {@code refreshToken} returned (no token rotation).</p>
     */
    @Test
    void refresh_withValidRefreshToken_returnsAccessTokenAndReusesSameRefreshToken() throws Exception {
        MvcResult loginRes = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", SeedData.USERNAME_MARCUS,
                                "password", KNOWN_PASSWORD
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        String refreshToken = objectMapper.readTree(loginRes.getResponse().getContentAsString())
                .get("refreshToken").asText();

        MvcResult refreshRes = mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("refreshToken", refreshToken))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.refreshToken").value(refreshToken))
                .andReturn();

        String newAccessToken = objectMapper.readTree(refreshRes.getResponse().getContentAsString())
                .get("accessToken").asText();
        assertThat(stringRedisTemplate.opsForValue().get(RedisKey.SESSION_TOKEN.build(newAccessToken)))
                .isEqualTo(String.valueOf(SeedData.USER_MARCUS_ADMIN));
    }

    /**
     * Verifies refresh rejects an unknown or expired refresh token.
     *
     * <p><b>Request / Input:</b> {@code POST /api/auth/refresh} with JSON body
     * {@code {"refreshToken": "not-a-real-refresh-token"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 403 Forbidden}.</p>
     */
    @Test
    void refresh_withUnknownToken_returns403Forbidden() throws Exception {
        mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("refreshToken", "not-a-real-refresh-token"))))
                .andExpect(status().isForbidden());
    }

    /**
     * Verifies null or blank {@code refreshToken} is rejected with HTTP {@code 403 Forbidden}
     * without querying the literal Redis key {@code peacockxt:session:refresh_token:null}.
     *
     * <p><b>Request / Input:</b> Seed Redis key {@code peacockxt:session:refresh_token:null = "7650000000001"},
     * then call {@code POST /api/auth/refresh} with {@code {"refreshToken": null}} and
     * {@code {"refreshToken": "   "}}.</p>
     * <p><b>Expected Output:</b> Both requests return HTTP {@code 403 Forbidden}.</p>
     */
    @Test
    void refresh_nullOrBlankRefreshToken_returns403AndIgnoresLiteralNullRedisKey() throws Exception {
        stringRedisTemplate.opsForValue().set(
                "peacockxt:session:refresh_token:null",
                String.valueOf(SeedData.USER_MARCUS_ADMIN)
        );

        mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refreshToken\":null}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refreshToken\":\"   \"}"))
                .andExpect(status().isForbidden());
    }

    /**
     * Verifies deleting a user's custom avatar clears the DB column, evicts Redis user profile cache,
     * and deletes the old {@code avatars/...} object from MinIO public bucket.
     *
     * <p><b>Request / Input:</b> Put object {@code avatars/7650000000001/old.webp} in MinIO public bucket,
     * set {@code user.avatar_url} to that key, warm Redis profile cache, then send
     * {@code DELETE /api/auth/delete-avatar} with headers {@code X-Idempotency-Key} and {@code X-User-Id: 7650000000001}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK} (empty body); DB {@code avatar_url} set to {@code ""};
     * Redis key {@code peacockxt:user:7650000000001:profile} deleted; MinIO object removed.</p>
     */
    @Test
    void deleteAvatar_existingUserWithUploadedAvatar_clearsDbEvictsCacheAndDeletesMinioObject() throws Exception {
        String avatarKey = "avatars/" + SeedData.USER_MARCUS_ADMIN + "/old.webp";
        putMinioTextObject(PUBLIC_BUCKET, avatarKey, "fake-webp-bytes", "image/webp");
        jdbcTemplate.update("UPDATE `user` SET avatar_url = ? WHERE user_id = ?", avatarKey, SeedData.USER_MARCUS_ADMIN);
        String profileKey = RedisKey.USER_PROFILE.build(SeedData.USER_MARCUS_ADMIN);
        stringRedisTemplate.opsForValue().set(profileKey, "{\"cached\":true}");

        assertThat(minioObjectExists(PUBLIC_BUCKET, avatarKey)).isTrue();

        mockMvc.perform(delete("/api/auth/delete-avatar")
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isOk())
                .andExpect(content().string(""));

        String dbAvatar = jdbcTemplate.queryForObject(
                "SELECT avatar_url FROM `user` WHERE user_id = ?",
                String.class, SeedData.USER_MARCUS_ADMIN
        );
        assertThat(dbAvatar).isEmpty();
        assertThat(stringRedisTemplate.hasKey(profileKey)).isFalse();
        assertThat(minioObjectExists(PUBLIC_BUCKET, avatarKey)).isFalse();
    }

    /**
     * Verifies deleting an avatar for a non-existent user fails with 404 and cleans up the idempotency key.
     *
     * <p><b>Request / Input:</b> {@code DELETE /api/auth/delete-avatar} with {@code X-Idempotency-Key}
     * and {@code X-User-Id: 999999999999999}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 404 Not Found} with JSON
     * {@code {"error": "NOT_FOUND", "message": "User does not exist"}} and idempotency key removed.</p>
     */
    @Test
    void deleteAvatar_nonExistentUser_returns404AndDeletesIdempotencyKey() throws Exception {
        String ik = newIdempotencyKey();
        mockMvc.perform(delete("/api/auth/delete-avatar")
                        .header("X-Idempotency-Key", ik)
                        .header("X-User-Id", SeedData.NON_EXISTENT_USER_ID))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"))
                .andExpect(jsonPath("$.message").value("User does not exist"));

        String redisIk = RedisKey.IK_LOG.build(
                SeedData.NON_EXISTENT_USER_ID, "DELETE", "/api/auth/delete-avatar", ik
        );
        assertThat(stringRedisTemplate.hasKey(redisIk)).isFalse();
    }

    /**
     * Verifies {@code @Idempotent} enforcement on {@code DELETE /api/auth/delete-avatar}
     * (missing header rejection and duplicate replay).
     *
     * <p><b>Request / Input:</b>
     * 1) {@code DELETE /api/auth/delete-avatar} missing {@code X-Idempotency-Key};
     * 2) Two consecutive requests with the same {@code X-Idempotency-Key} and {@code X-User-Id: 7650000000002}.</p>
     * <p><b>Expected Output:</b> First returns {@code 400 Bad Request} ({@code "Missing X-Idempotency-Key header"});
     * both duplicate requests return {@code 200 OK} with second replayed from Redis {@code IK::...}.</p>
     */
    @Test
    void deleteAvatar_missingHeaderAndDuplicateReplay_enforcesIdempotency() throws Exception {
        mockMvc.perform(delete("/api/auth/delete-avatar")
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isBadRequest())
                .andExpect(content().string("Missing X-Idempotency-Key header"));

        String ik = newIdempotencyKey();
        mockMvc.perform(delete("/api/auth/delete-avatar")
                        .header("X-Idempotency-Key", ik)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isOk());

        // Second request replays cached status 200 even if we mutate DB back to detect re-execution
        jdbcTemplate.update("UPDATE `user` SET avatar_url = 'avatars/sentinel.webp' WHERE user_id = ?",
                SeedData.USER_SARAH_LEADER_T1);

        mockMvc.perform(delete("/api/auth/delete-avatar")
                        .header("X-Idempotency-Key", ik)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isOk());

        String sentinel = jdbcTemplate.queryForObject(
                "SELECT avatar_url FROM `user` WHERE user_id = ?",
                String.class, SeedData.USER_SARAH_LEADER_T1
        );
        assertThat(sentinel).isEqualTo("avatars/sentinel.webp");
    }

    @Test
    void register_validRequest_createsUserWarmsCacheIssuesTokensAndAllowsLogin() throws Exception {
        MvcResult registerRes = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", "New.Dev_01",
                                "email", "New.Dev01@Peacock.Test",
                                "password", "StrongPass123!",
                                "firstName", "  Linh  ",
                                "lastName", "  Tran  "
                        ))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.refreshToken").isNotEmpty())
                .andReturn();

        var body = objectMapper.readTree(registerRes.getResponse().getContentAsString());
        String accessToken = body.get("accessToken").asText();
        String refreshToken = body.get("refreshToken").asText();

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT user_id, user_name, email, first_name, last_name, password, avatar_url, status, system_role " +
                        "FROM `user` WHERE user_name = 'new.dev_01'"
        );
        Long newUserId = ((Number) row.get("user_id")).longValue();
        assertThat(row.get("email")).isEqualTo("new.dev01@peacock.test");
        assertThat(row.get("first_name")).isEqualTo("Linh");
        assertThat(row.get("last_name")).isEqualTo("Tran");
        assertThat(row.get("avatar_url")).isEqualTo("default_avatar");
        assertThat(row.get("status")).isEqualTo("ACTIVE");
        assertThat(row.get("system_role")).isEqualTo("MEMBER");
        assertThat(passwordEncoder.matches("StrongPass123!", (String) row.get("password"))).isTrue();

        assertThat(stringRedisTemplate.hasKey(RedisKey.USER_PROFILE.build(newUserId))).isTrue();
        assertThat(stringRedisTemplate.hasKey(RedisKey.USER_MAPPING_USERNAME.build("new.dev_01"))).isTrue();
        assertThat(stringRedisTemplate.opsForValue().get(RedisKey.SESSION_TOKEN.build(accessToken)))
                .isEqualTo(String.valueOf(newUserId));
        assertThat(stringRedisTemplate.opsForValue().get(RedisKey.REFRESH_TOKEN.build(refreshToken)))
                .isEqualTo(String.valueOf(newUserId));

        // Newly registered user can immediately log in with the same credentials
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", "new.dev_01",
                                "password", "StrongPass123!"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty());
    }

    @Test
    void register_duplicateUsernameOrEmailAndInvalidInputs_returns409And400() throws Exception {
        // Duplicate username -> 409 CONFLICT
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", SeedData.USERNAME_MARCUS,
                                "email", "unique.email@peacock.test",
                                "password", "StrongPass123!",
                                "firstName", "Test",
                                "lastName", "User"
                        ))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONFLICT"))
                .andExpect(jsonPath("$.message").value("Username already exists"));

        // Duplicate email -> 409 CONFLICT
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", "unique.user",
                                "email", "marcus.chen@phoenixdigital.io",
                                "password", "StrongPass123!",
                                "firstName", "Test",
                                "lastName", "User"
                        ))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONFLICT"))
                .andExpect(jsonPath("$.message").value("Email already exists"));

        // Blank fields / weak password / invalid email -> 400 VALIDATION_ERROR
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", "   ",
                                "email", "not-an-email",
                                "password", "123",
                                "firstName", " ",
                                "lastName", " "
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
    }

    @Test
    void oauth2Login_googleNewUserAndReturningUser_provisionsIdentityWarmsCacheAndBlocksLocalPassword() throws Exception {
        GoogleIdToken firstToken = buildGoogleIdToken(
                "google-sub-001", "Alice.OAuth@Gmail.com", true, "Alice", "Nguyen"
        );
        when(googleIdTokenVerifier.verify("valid-google-new-token")).thenReturn(firstToken);

        // 1) First-time OAuth2 login -> JIT creates user + user_oauth_identity and returns JWT pair
        MvcResult firstRes = mockMvc.perform(post("/api/auth/oauth2/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "provider", "google",
                                "token", "valid-google-new-token"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.refreshToken").isNotEmpty())
                .andReturn();

        var firstBody = objectMapper.readTree(firstRes.getResponse().getContentAsString());
        String accessToken = firstBody.get("accessToken").asText();
        String refreshToken = firstBody.get("refreshToken").asText();

        Map<String, Object> userRow = jdbcTemplate.queryForMap(
                "SELECT user_id, user_name, email, first_name, last_name, password, avatar_url, status, system_role " +
                        "FROM `user` WHERE email = 'alice.oauth@gmail.com'"
        );
        Long newUserId = ((Number) userRow.get("user_id")).longValue();
        assertThat(userRow.get("user_name")).isEqualTo("alice.oauth");
        assertThat(userRow.get("first_name")).isEqualTo("Alice");
        assertThat(userRow.get("last_name")).isEqualTo("Nguyen");
        assertThat(userRow.get("password")).isEqualTo(UserLoginService.OAUTH2_NO_LOCAL_PASSWORD);
        assertThat(userRow.get("avatar_url")).isEqualTo("default_avatar");
        assertThat(userRow.get("status")).isEqualTo("ACTIVE");
        assertThat(userRow.get("system_role")).isEqualTo("MEMBER");

        Map<String, Object> identityRow = jdbcTemplate.queryForMap(
                "SELECT user_id, provider, provider_user_id, provider_email " +
                        "FROM `user_oauth_identity` WHERE provider = 'GOOGLE' AND provider_user_id = 'google-sub-001'"
        );
        assertThat(((Number) identityRow.get("user_id")).longValue()).isEqualTo(newUserId);
        assertThat(identityRow.get("provider_email")).isEqualTo("alice.oauth@gmail.com");

        assertThat(stringRedisTemplate.hasKey(RedisKey.USER_PROFILE.build(newUserId))).isTrue();
        assertThat(stringRedisTemplate.hasKey(RedisKey.USER_MAPPING_USERNAME.build("alice.oauth"))).isTrue();
        assertThat(stringRedisTemplate.opsForValue().get(RedisKey.SESSION_TOKEN.build(accessToken)))
                .isEqualTo(String.valueOf(newUserId));
        assertThat(stringRedisTemplate.opsForValue().get(RedisKey.REFRESH_TOKEN.build(refreshToken)))
                .isEqualTo(String.valueOf(newUserId));

        // 2) OAuth-only account must reject local password login even if sentinel string is submitted
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", "alice.oauth",
                                "password", UserLoginService.OAUTH2_NO_LOCAL_PASSWORD
                        ))))
                .andExpect(status().isUnauthorized());

        // 3) Returning user resolves by immutable (GOOGLE, sub) without creating duplicate accounts
        GoogleIdToken returningToken = buildGoogleIdToken(
                "google-sub-001", "alice.new.email@gmail.com", true, "Alice", "Nguyen"
        );
        when(googleIdTokenVerifier.verify("valid-google-return-token")).thenReturn(returningToken);

        MvcResult returnRes = mockMvc.perform(post("/api/auth/oauth2/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "provider", "GOOGLE",
                                "token", "valid-google-return-token"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andReturn();

        String returnAccessToken = objectMapper.readTree(returnRes.getResponse().getContentAsString())
                .get("accessToken").asText();
        assertThat(stringRedisTemplate.opsForValue().get(RedisKey.SESSION_TOKEN.build(returnAccessToken)))
                .isEqualTo(String.valueOf(newUserId));

        Integer identityCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM `user_oauth_identity` WHERE user_id = ?", Integer.class, newUserId
        );
        assertThat(identityCount).isEqualTo(1);
    }

    @Test
    void oauth2Login_googleVerifiedExistingEmail_autoLinksToExistingUser() throws Exception {
        GoogleIdToken marcusToken = buildGoogleIdToken(
                "google-sub-marcus", "marcus.chen@phoenixdigital.io", true, "Marcus", "Chen"
        );
        when(googleIdTokenVerifier.verify("valid-google-marcus-token")).thenReturn(marcusToken);

        MvcResult res = mockMvc.perform(post("/api/auth/oauth2/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "provider", "GOOGLE",
                                "token", "valid-google-marcus-token"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andReturn();

        String accessToken = objectMapper.readTree(res.getResponse().getContentAsString()).get("accessToken").asText();
        assertThat(stringRedisTemplate.opsForValue().get(RedisKey.SESSION_TOKEN.build(accessToken)))
                .isEqualTo(String.valueOf(SeedData.USER_MARCUS_ADMIN));

        Long linkedUserId = jdbcTemplate.queryForObject(
                "SELECT user_id FROM `user_oauth_identity` WHERE provider = 'GOOGLE' AND provider_user_id = 'google-sub-marcus'",
                Long.class
        );
        assertThat(linkedUserId).isEqualTo(SeedData.USER_MARCUS_ADMIN);

        // Local password login continues to work alongside linked Google identity
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", SeedData.USERNAME_MARCUS,
                                "password", KNOWN_PASSWORD
                        ))))
                .andExpect(status().isOk());
    }

    @Test
    void oauth2Login_securityAndValidationGuards_rejectsUnverifiedBannedInvalidAndUnsupported() throws Exception {
        // 1) Unverified email -> 403 FORBIDDEN (prevents account takeover on existing email)
        GoogleIdToken unverifiedToken = buildGoogleIdToken(
                "google-sub-unverified", "marcus.chen@phoenixdigital.io", false, "Attacker", "Test"
        );
        when(googleIdTokenVerifier.verify("unverified-google-token")).thenReturn(unverifiedToken);

        mockMvc.perform(post("/api/auth/oauth2/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "provider", "GOOGLE",
                                "token", "unverified-google-token"
                        ))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));

        Integer linkedCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM `user_oauth_identity` WHERE provider_user_id = 'google-sub-unverified'",
                Integer.class
        );
        assertThat(linkedCount).isZero();

        // 2) Banned existing user -> 403 FORBIDDEN even with valid verified Google token
        jdbcTemplate.update("UPDATE `user` SET status = 'BANNED' WHERE user_id = ?", SeedData.USER_MARCUS_ADMIN);
        GoogleIdToken bannedToken = buildGoogleIdToken(
                "google-sub-banned", "marcus.chen@phoenixdigital.io", true, "Marcus", "Chen"
        );
        when(googleIdTokenVerifier.verify("banned-google-token")).thenReturn(bannedToken);

        mockMvc.perform(post("/api/auth/oauth2/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "provider", "GOOGLE",
                                "token", "banned-google-token"
                        ))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));

        // 3) Invalid / malformed Google token -> 401 UNAUTHORIZED
        when(googleIdTokenVerifier.verify("expired-token")).thenReturn(null);
        when(googleIdTokenVerifier.verify("malformed-token")).thenThrow(new IllegalArgumentException("bad jwt"));

        mockMvc.perform(post("/api/auth/oauth2/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "provider", "GOOGLE",
                                "token", "expired-token"
                        ))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"));

        mockMvc.perform(post("/api/auth/oauth2/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "provider", "GOOGLE",
                                "token", "malformed-token"
                        ))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"));

        // 4) Unsupported provider & blank inputs -> 400 VALIDATION_ERROR
        mockMvc.perform(post("/api/auth/oauth2/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "provider", "GITHUB",
                                "token", "some-token"
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(post("/api/auth/oauth2/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"provider\":\" \",\"token\":\" \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
    }

    private GoogleIdToken buildGoogleIdToken(
            String subject,
            String email,
            boolean emailVerified,
            String givenName,
            String familyName
    ) {
        GoogleIdToken.Payload payload = new GoogleIdToken.Payload();
        payload.setSubject(subject);
        payload.setEmail(email);
        payload.setEmailVerified(emailVerified);
        payload.set("given_name", givenName);
        payload.set("family_name", familyName);
        return new GoogleIdToken(new JsonWebSignature.Header(), payload, new byte[0], new byte[0]);
    }
}