package com.github.peacockxt.service.post;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.dto.event.PostPayload;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.CommentRedisStore;
import com.github.peacockxt.infrastructure.cache.PostRedisStore;
import com.github.peacockxt.infrastructure.cache.models.CacheMembership;
import com.github.peacockxt.infrastructure.constants.RealtimeEvent;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.Post;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.models.constant.TeamRole;
import com.github.peacockxt.repository.implementation.PostRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;

@Service
@Slf4j
@RequiredArgsConstructor
public class DeletePostService {

    private final PostRepository postRepository;
    private final PostRedisStore postRedisStore;
    private final CommentRedisStore commentRedisStore;
    private final AccessGuard accessGuard;
    private final LocalEventDispatcher localEventDispatcher;

    @Transactional
    public void deletePost(Long postId, Long updaterId, Long teamId) {
        CacheMembership membership = accessGuard.requireTeamWriter(updaterId, teamId);

        Post post = postRepository.findById(postId).orElse(null);
        if (post == null || !teamId.equals(post.getTeamId())) {
            throw AppException.notFound("Post not found in this team");
        }
        if (EntityStatus.DELETED.matches(post.getStatus())) {
            throw AppException.conflict("Post is already deleted");
        }

        boolean isCreator = updaterId.equals(post.getCreateBy());
        if (!isCreator && !TeamRole.isTeamAdmin(membership.role())) {
            throw AppException.forbidden("Only the post creator or team admin can delete this post");
        }

        post.setStatus(EntityStatus.DELETED.getValue());
        post.setUpdateBy(updaterId);
        post.setUpdateAt(LocalDateTime.now());
        postRepository.save(post);
        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(post, teamId));

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                postRedisStore.evictPost(postId);
                postRedisStore.removePostFromIndex(teamId, postId);
                commentRedisStore.evictPostCommentIndex(postId);
            }
        });
    }

    private InternalEvent<PostPayload> internalEventBuilder(Post post, long teamId) {
        PostPayload postPayload = PostPayload.builder()
                .postId(post.getPostId())
                .teamId(teamId)
                .build();
        return InternalEvent.<PostPayload>builder()
                .eventType(RealtimeEvent.DELETE_POST.getEventName())
                .payload(postPayload)
                .destination(WebsocketDestination.TEAM.getDestination(teamId))
                .build();
    }
}
