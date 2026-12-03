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
 * Full-stack Testcontainers integration tests for {@code CommentController}
 * ({@code /api/v1/posts/{postId}/comments}).
 */
class CommentControllerTest extends AbstractIntegrationTest {

    /**
     * Verifies cursor-paginated listing of Post 1's 63 active seeded comments (67 total minus 4 DELETED),
     * reply resolution, and documents {@code CommentResponse.createdAt == null} bug.
     *
     * <p><b>Request / Input:</b>
     * 1) {@code GET /api/v1/posts/7650004000001/comments} with Team 1 Marcus headers;
     * 2) {@code GET /api/v1/posts/7650004000001/comments?cursorId={lastIdFromPage1}}.</p>
     * <p><b>Expected Output:</b> Page 1 returns {@code 200 OK} with 50 active comments descending;
     * Page 2 returns 13 active comments including {@code COMMENT_P1_REPLY} resolving {@code replyToId = 7650005000001}.
     * BUG confirmed: {@code createdAt} is always {@code null} because {@code ReadCommentService} never sets it.</p>
     */
    @Test
    void getComments_post1_paginates50Then13ResolvesReplyAndExposesNullCreatedAtBug() throws Exception {
        MvcResult page1 = mockMvc.perform(get("/api/v1/posts/{postId}/comments", SeedData.POST_T1_MAIN)
                        .header("X-Team-Id", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(50)))
                .andExpect(jsonPath("$[0].createdAt").value(nullValue()))
                .andReturn();

        var p1Arr = objectMapper.readTree(page1.getResponse().getContentAsString());
        long prev = Long.MAX_VALUE;
        for (var node : p1Arr) {
            long id = Long.parseLong(node.get("commentId").asText());
            assertThat(id).isLessThan(prev);
            assertThat(id).isNotEqualTo(SeedData.COMMENT_P1_DELETED);
            prev = id;
        }

        MvcResult page2 = mockMvc.perform(get("/api/v1/posts/{postId}/comments", SeedData.POST_T1_MAIN)
                        .header("X-Team-Id", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN)
                        .param("cursorId", String.valueOf(prev)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(13)))
                .andReturn();

        var p2Arr = objectMapper.readTree(page2.getResponse().getContentAsString());
        boolean foundReply = false;
        for (var node : p2Arr) {
            if (String.valueOf(SeedData.COMMENT_P1_REPLY).equals(node.get("commentId").asText())) {
                foundReply = true;
                assertThat(node.get("replyToId").asText()).isEqualTo(String.valueOf(SeedData.COMMENT_P1_BY_JAMES));
                assertThat(node.get("replyContent").asText()).isNotBlank();
                assertThat(node.get("replierId").asText()).isEqualTo(String.valueOf(SeedData.USER_JAMES_MEMBER_T1));
            }
        }
        assertThat(foundReply).isTrue();
    }

    /**
     * Verifies reading comments on a soft-deleted post or with mismatched {@code X-Team-Id} returns HTTP 400.
     *
     * <p><b>Request / Input:</b>
     * 1) {@code GET /api/v1/posts/7650004000056/comments} (deleted post);
     * 2) {@code GET /api/v1/posts/7650004000001/comments} with Team 2 headers ({@code X-Team-Id: 7650000000002}).</p>
     * <p><b>Expected Output:</b> Both return HTTP {@code 400 Bad Request}.</p>
     */
    @Test
    void getComments_deletedPostOrWrongTeam_returns400() throws Exception {
        mockMvc.perform(get("/api/v1/posts/{postId}/comments", SeedData.POST_T1_DELETED)
                        .header("X-Team-Id", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get("/api/v1/posts/{postId}/comments", SeedData.POST_T1_MAIN)
                        .header("X-Team-Id", SeedData.TEAM_PHOENIX_SALES)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM2_ADMIN))
                .andExpect(status().isBadRequest());
    }

    /**
     * Verifies creating a comment persists to MySQL, updates warm Redis ZSET, and dispatches {@code CREATE_COMMENT}.
     *
     * <p><b>Request / Input:</b> Warm Post 1 comment ZSET, then send {@code POST /api/v1/posts/7650004000001/comments}
     * as Sarah with JSON {@code {"content":"{\"type\":\"text\",\"contentPayload\":\"Looks solid!\"}","replyToId":7650005000001}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 201 Created}; RabbitMQ topic {@code /topic/post.7650004000001} receives
     * {@code CREATE_COMMENT}; subsequent GET returns the new comment at index 0 with reply metadata.</p>
     */
    @Test
    void createComment_validMember_persistsUpdatesWarmCacheAndEmitsEvent() throws Exception {
        mockMvc.perform(get("/api/v1/posts/{postId}/comments", SeedData.POST_T1_MAIN)
                        .header("X-Team-Id", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                .andExpect(status().isOk());

        String content = "{\"type\":\"text\",\"contentPayload\":\"Looks solid!\"}";
        String routingKey = WebsocketDestination.POST.getDestination(SeedData.POST_T1_MAIN);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(post("/api/v1/posts/{postId}/comments", SeedData.POST_T1_MAIN)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                                .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(Map.of(
                                        "content", content,
                                        "replyToId", SeedData.COMMENT_P1_BY_JAMES
                                ))))
                        .andExpect(status().isCreated())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("CREATE_COMMENT");

        mockMvc.perform(get("/api/v1/posts/{postId}/comments", SeedData.POST_T1_MAIN)
                        .header("X-Team-Id", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].content").value(content))
                .andExpect(jsonPath("$[0].replyToId").value(String.valueOf(SeedData.COMMENT_P1_BY_JAMES)));
    }

    /**
     * Verifies READER, foreign-team member, and commenting on a deleted post are all rejected with HTTP 400.
     *
     * <p><b>Request / Input:</b>
     * 1) Maya ({@code READER}) on Post 1;
     * 2) Michael (Team 2 membership) on Team 1 Post 1;
     * 3) Sarah on deleted Post {@code 7650004000056}.</p>
     * <p><b>Expected Output:</b> All 3 requests return HTTP {@code 400 Bad Request}.</p>
     */
    @Test
    void createComment_readerOrForeignMemberOrDeletedPost_returns400() throws Exception {
        String body = "{\"content\":\"hello\",\"replyToId\":null}";

        mockMvc.perform(post("/api/v1/posts/{postId}/comments", SeedData.POST_T1_MAIN)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MAYA_READER)
                        .header("X-Membership-Id", SeedData.MBS_MAYA_TEAM1_READER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/posts/{postId}/comments", SeedData.POST_T1_MAIN)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MICHAEL_LEADER_T2)
                        .header("X-Membership-Id", SeedData.MBS_MICHAEL_TEAM2_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/posts/{postId}/comments", SeedData.POST_T1_DELETED)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest());
    }

    /**
     * [BUG REPRO] Demonstrates critical cross-team {@code replyToId} data-leak IDOR:
     * a Team 1 member who does NOT belong to Team 2 can reply to a Team 2 comment ID on a Team 1 post
     * and read Team 2's confidential comment text via {@code replyContent}.
     *
     * <p><b>Request / Input:</b>
     * 1) Michael (Team 2) posts a secret comment on Team 2 post {@code 7650004000006};
     * 2) Sarah (Team 1 only) posts a comment on Team 1 post {@code 7650004000001} with {@code replyToId = secretCommentId};
     * 3) Sarah calls {@code GET /api/v1/posts/7650004000001/comments}.</p>
     * <p><b>Expected Output (Correct Spec):</b> {@code POST} rejects cross-post {@code replyToId}, or {@code GET} filters by {@code postId}.</p>
     * <p><b>Actual Output (BUG):</b> {@code GET} returns Team 2's secret comment content in {@code $[0].replyContent}.</p>
     */
    @Test
    void bug_createComment_crossTeamReplyToId_leaksForeignTeamCommentContent() throws Exception {
        String secretText = "{\"type\":\"text\",\"contentPayload\":\"TOP_SECRET_SALES_DEAL_5M\"}";
        mockMvc.perform(post("/api/v1/posts/{postId}/comments", SeedData.POST_T2_SALES)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MICHAEL_LEADER_T2)
                        .header("X-Membership-Id", SeedData.MBS_MICHAEL_TEAM2_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("content", secretText))))
                .andExpect(status().isCreated());

        Long secretCommentId = jdbcTemplate.queryForObject(
                "SELECT comment_id FROM `comment` WHERE post_id = ? AND content = ?",
                Long.class, SeedData.POST_T2_SALES, secretText);
        assertThat(secretCommentId).isNotNull();

        mockMvc.perform(post("/api/v1/posts/{postId}/comments", SeedData.POST_T1_MAIN)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "content", "Probe reply",
                                "replyToId", secretCommentId
                        ))))
                .andExpect(status().isCreated());

        mockMvc.perform(get("/api/v1/posts/{postId}/comments", SeedData.POST_T1_MAIN)
                        .header("X-Team-Id", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].replyToId").value(String.valueOf(secretCommentId)))
                .andExpect(jsonPath("$[0].replyContent").value(secretText));
    }

    /**
     * Verifies comment creator can update their comment, evicting {@code COMMENT_DATA} and emitting {@code UPDATE_COMMENT}.
     *
     * <p><b>Request / Input:</b> {@code PUT /api/v1/posts/7650004000001/comments/7650005000001}
     * by James (creator) with {@code {"content":"Edited comment body"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK}; DB {@code status="EDITED"}; {@code COMMENT_DATA} deleted;
     * RabbitMQ receives {@code UPDATE_COMMENT}.</p>
     */
    @Test
    void updateComment_byCreator_updatesDbEvictsCacheAndEmitsEvent() throws Exception {
        stringRedisTemplate.opsForValue().set(RedisKey.COMMENT_DATA.build(SeedData.COMMENT_P1_BY_JAMES), "{}");

        String routingKey = WebsocketDestination.POST.getDestination(SeedData.POST_T1_MAIN);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(put("/api/v1/posts/{postId}/comments/{commentId}",
                                SeedData.POST_T1_MAIN, SeedData.COMMENT_P1_BY_JAMES)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_JAMES_MEMBER_T1)
                                .header("X-Membership-Id", SeedData.MBS_JAMES_TEAM1_MEMBER)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(Map.of("content", "Edited comment body"))))
                        .andExpect(status().isOk())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("UPDATE_COMMENT");
        assertThat(stringRedisTemplate.hasKey(RedisKey.COMMENT_DATA.build(SeedData.COMMENT_P1_BY_JAMES))).isFalse();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM `comment` WHERE comment_id = ?", String.class, SeedData.COMMENT_P1_BY_JAMES))
                .isEqualTo("EDITED");
    }

    /**
     * Verifies non-creator cannot edit another user's comment and deleted comments cannot be edited.
     *
     * <p><b>Request / Input:</b>
     * 1) Sarah attempts to PUT James's comment {@code 7650005000001};
     * 2) Marcus attempts to PUT deleted comment {@code 7650005000036}.</p>
     * <p><b>Expected Output:</b> Both return HTTP {@code 400 Bad Request}.</p>
     */
    @Test
    void updateComment_nonCreatorOrDeletedComment_returns400() throws Exception {
        mockMvc.perform(put("/api/v1/posts/{postId}/comments/{commentId}",
                        SeedData.POST_T1_MAIN, SeedData.COMMENT_P1_BY_JAMES)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"not mine\"}"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(put("/api/v1/posts/{postId}/comments/{commentId}",
                        SeedData.POST_T1_MAIN, SeedData.COMMENT_P1_DELETED)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"revive\"}"))
                .andExpect(status().isBadRequest());
    }

    /**
     * [BUG REPRO] Demonstrates {@code CommentPolicy.validateUpdateComment} omits
     * {@code comment.getPostId().equals(post.getPostId())}: calling PUT with a DIFFERENT active {@code postId}
     * still edits the comment and broadcasts {@code UPDATE_COMMENT} to the wrong post's WebSocket topic.
     *
     * <p><b>Request / Input:</b> {@code PUT /api/v1/posts/7650004000002/comments/7650005000001}
     * (comment belongs to Post 1, path specifies Post 2) by James.</p>
     * <p><b>Expected Output (Correct Spec):</b> HTTP {@code 400 Bad Request} for postId/commentId mismatch.</p>
     * <p><b>Actual Output (BUG):</b> HTTP {@code 200 OK}, Post 1's comment is modified, and {@code UPDATE_COMMENT}
     * is sent to {@code /topic/post.7650004000002}.</p>
     */
    @Test
    void bug_updateComment_wrongPostIdInPath_editsCommentAndBroadcastsToWrongPostTopic() throws Exception {
        String wrongPostTopic = WebsocketDestination.POST.getDestination(SeedData.POST_T1_BY_JAMES);
        InternalEvent<?> event = captureRabbitEvent(wrongPostTopic, () ->
                mockMvc.perform(put("/api/v1/posts/{postId}/comments/{commentId}",
                                SeedData.POST_T1_BY_JAMES, SeedData.COMMENT_P1_BY_JAMES)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_JAMES_MEMBER_T1)
                                .header("X-Membership-Id", SeedData.MBS_JAMES_TEAM1_MEMBER)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"content\":\"Cross-post edited\"}"))
                        .andExpect(status().isOk())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("UPDATE_COMMENT");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT content FROM `comment` WHERE comment_id = ?", String.class, SeedData.COMMENT_P1_BY_JAMES))
                .isEqualTo("Cross-post edited");
    }

    /**
     * Verifies team ADMIN can soft-delete a comment, setting tombstone text, removing from ZSET,
     * emitting {@code DELETE_COMMENT}, and exposing tombstone text on child reply references.
     *
     * <p><b>Request / Input:</b> Warm Post 1 comment ZSET, then send
     * {@code DELETE /api/v1/posts/7650004000001/comments/7650005000001} as Marcus (ADMIN).</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK}; DB {@code status="DELETED"} and
     * {@code content="COMMENT HAS BEEN DELETED"}; removed from {@code POST_COMMENT_INDEX};
     * RabbitMQ receives {@code DELETE_COMMENT}.</p>
     */
    @Test
    void deleteComment_byAdmin_writesTombstoneRemovesFromZsetAndEmitsEvent() throws Exception {
        mockMvc.perform(get("/api/v1/posts/{postId}/comments", SeedData.POST_T1_MAIN)
                        .header("X-Team-Id", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isOk());

        String routingKey = WebsocketDestination.POST.getDestination(SeedData.POST_T1_MAIN);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(delete("/api/v1/posts/{postId}/comments/{commentId}",
                                SeedData.POST_T1_MAIN, SeedData.COMMENT_P1_BY_JAMES)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                                .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                        .andExpect(status().isOk())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("DELETE_COMMENT");
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, content FROM `comment` WHERE comment_id = ?", SeedData.COMMENT_P1_BY_JAMES);
        assertThat(row.get("status")).isEqualTo("DELETED");
        assertThat(row.get("content")).isEqualTo("COMMENT HAS BEEN DELETED");
        assertThat(stringRedisTemplate.opsForZSet().score(
                RedisKey.POST_COMMENT_INDEX.build(SeedData.POST_T1_MAIN),
                String.format("%019d", SeedData.COMMENT_P1_BY_JAMES))).isNull();
    }

    /**
     * [BUG REPRO] Demonstrates {@code CommentController.deleteComment} ignores the {@code {postId}} path variable:
     * supplying a completely non-existent {@code postId} still deletes the comment with HTTP 200.
     *
     * <p><b>Request / Input:</b> {@code DELETE /api/v1/posts/999999999999994/comments/7650005000001} by James.</p>
     * <p><b>Expected Output (Correct Spec):</b> HTTP {@code 400/404} because path {@code postId} does not exist.</p>
     * <p><b>Actual Output (BUG):</b> HTTP {@code 200 OK} and comment {@code 7650005000001} is soft-deleted.</p>
     */
    @Test
    void bug_deleteComment_ignoresNonExistentPostIdPathVariable() throws Exception {
        mockMvc.perform(delete("/api/v1/posts/{postId}/comments/{commentId}",
                        SeedData.NON_EXISTENT_POST_ID, SeedData.COMMENT_P1_BY_JAMES)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_JAMES_MEMBER_T1)
                        .header("X-Membership-Id", SeedData.MBS_JAMES_TEAM1_MEMBER))
                .andExpect(status().isOk());

        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM `comment` WHERE comment_id = ?", String.class, SeedData.COMMENT_P1_BY_JAMES))
                .isEqualTo("DELETED");
    }

    /**
     * [BUG REPRO] Demonstrates missing validation on {@code CreateCommentRequest.content}:
     * {@code content: null} hits MySQL {@code NOT NULL} constraint returning HTTP 500 instead of 400.
     *
     * <p><b>Request / Input:</b> {@code POST /api/v1/posts/7650004000001/comments} with {@code {"content":null}}.</p>
     * <p><b>Expected Output (Correct Spec):</b> HTTP {@code 400 Bad Request}.</p>
     * <p><b>Actual Output (BUG):</b> HTTP {@code 500 Internal Server Error}.</p>
     */
    @Test
    void bug_createComment_nullContent_returns500DataIntegrityViolation() throws Exception {
        mockMvc.perform(post("/api/v1/posts/{postId}/comments", SeedData.POST_T1_MAIN)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":null,\"replyToId\":null}"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("INTERNAL_SERVER_ERROR"));
    }
}
