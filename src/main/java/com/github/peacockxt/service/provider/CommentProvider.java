package com.github.peacockxt.service.provider;

import com.github.peacockxt.infrastructure.cache.CommentRedisStore;
import com.github.peacockxt.infrastructure.cache.models.CacheComment;
import com.github.peacockxt.models.Comment;
import com.github.peacockxt.repository.implementation.CommentRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Optional;

@Service
@RequiredArgsConstructor
public class CommentProvider {

    private final CommentRepository commentRepository;
    private final CommentRedisStore commentRedisStore;

    public Optional<CacheComment> findById(Long commentId) {
        if (commentId == null) {
            return Optional.empty();
        }
        CacheComment cached = commentRedisStore.findComment(commentId);
        if (cached != null) {
            return Optional.of(cached);
        }

        Comment comment = commentRepository.findById(commentId).orElse(null);
        if (comment == null) {
            return Optional.empty();
        }

        CacheComment cacheComment = toCacheComment(comment);
        commentRedisStore.cacheComment(cacheComment);
        return Optional.of(cacheComment);
    }

    public static CacheComment toCacheComment(Comment comment) {
        if (comment == null) {
            return null;
        }
        return CacheComment.builder()
                .commentId(comment.getCommentId())
                .content(comment.getContent())
                .status(comment.getStatus())
                .createBy(comment.getCreateBy())
                .updateBy(comment.getUpdateBy())
                .createAt(comment.getCreateAt())
                .updateAt(comment.getUpdateAt())
                .replyToId(comment.getReplyToId())
                .postId(comment.getPostId())
                .build();
    }
}
