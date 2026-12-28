package com.github.peacockxt.service.comment;

import com.github.peacockxt.dto.event.CommentPayload;
import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.CommentRedisStore;
import com.github.peacockxt.infrastructure.cache.models.CacheMembership;
import com.github.peacockxt.infrastructure.constants.RealtimeEvent;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.Comment;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.models.constant.TeamRole;
import com.github.peacockxt.repository.implementation.CommentRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;

@Service
@RequiredArgsConstructor
public class DeleteCommentService {

    private static final String DELETED_CONTENT = "COMMENT HAS BEEN DELETED";

    private final CommentRepository commentRepository;
    private final CommentRedisStore commentRedisStore;
    private final AccessGuard accessGuard;
    private final LocalEventDispatcher localEventDispatcher;

    @Transactional
    public void deleteComment(Long userId, Long postId, Long commentId) {
        CacheMembership membership = accessGuard.requirePostAccess(userId, postId, null, true).membership();

        Comment comment = commentRepository.findById(commentId).orElse(null);
        if (comment == null || !postId.equals(comment.getPostId())) {
            throw AppException.notFound("Comment not found in this post");
        }
        if (EntityStatus.DELETED.matches(comment.getStatus())) {
            throw AppException.conflict("Comment is already deleted");
        }

        boolean isCreator = userId.equals(comment.getCreateBy());
        if (!isCreator && !TeamRole.isTeamAdmin(membership.role())) {
            throw AppException.forbidden("User must be Creator or Team Admin to delete this comment");
        }

        comment.setContent(DELETED_CONTENT);
        comment.setStatus(EntityStatus.DELETED.getValue());
        comment.setUpdateAt(LocalDateTime.now());
        comment.setUpdateBy(userId);

        commentRepository.save(comment);

        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(comment, postId));

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                commentRedisStore.evictComment(commentId);
                commentRedisStore.removeCommentFromIndex(postId, commentId);
            }
        });
    }

    private InternalEvent<CommentPayload> internalEventBuilder(Comment comment, Long postId) {
        CommentPayload payload = CommentPayload.builder()
                .commentId(comment.getCommentId())
                .postId(postId)
                .status(comment.getStatus())
                .content(comment.getContent())
                .build();

        return InternalEvent.<CommentPayload>builder()
                .eventType(RealtimeEvent.DELETE_COMMENT.getEventName())
                .payload(payload)
                .destination(WebsocketDestination.POST.getDestination(postId))
                .build();
    }
}
