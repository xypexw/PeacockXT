package com.github.peacockxt.service.comment;

import com.github.peacockxt.dto.response.CommentResponse;
import com.github.peacockxt.infrastructure.cache.CommentRedisStore;
import com.github.peacockxt.infrastructure.cache.models.CacheComment;
import com.github.peacockxt.models.Comment;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.repository.implementation.CommentRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.provider.CommentProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@RequiredArgsConstructor
public class ReadCommentService {

    private static final int CACHE_INDEX_LIMIT = 500;
    private static final int DEFAULT_LIMIT = 50;

    private final CommentRepository commentRepository;
    private final CommentRedisStore commentRedisStore;
    private final AccessGuard accessGuard;

    public List<CommentResponse> readComment(Long postId, Long teamId, Long userId, Long cursorId) {
        accessGuard.requirePostAccess(userId, postId, teamId, false);

        List<Long> commentIds = getCommentIds(postId, cursorId);
        if (commentIds.isEmpty()) {
            return Collections.emptyList();
        }
        List<CacheComment> commentList = getCommentInfo(commentIds);
        List<Long> replyIds = replyIdsOfCommentList(commentList);
        Map<Long, CacheComment> replyComment = Collections.emptyMap();
        if (!replyIds.isEmpty()) {
            replyComment = commentMapConverter(getCommentInfo(replyIds));
        }
        return commentResponseListBuilder(postId, commentList, replyComment);
    }

    private List<Long> getCommentIds(Long postId, Long cursorId) {
        Set<Long> cacheCommentIds = commentRedisStore.findCommentIdsBefore(postId, cursorId, DEFAULT_LIMIT);
        if (cacheCommentIds != null && !cacheCommentIds.isEmpty()) {
            return new ArrayList<>(cacheCommentIds);
        }

        if (cursorId == null) {
            Pageable pageable = PageRequest.of(0, CACHE_INDEX_LIMIT);
            List<Long> commentIds = commentRepository.findActiveCommentIdsByPostIdBeforeCursor(postId, Long.MAX_VALUE, pageable);
            if (commentIds == null || commentIds.isEmpty()) {
                return Collections.emptyList();
            }
            commentRedisStore.cacheCommentIndex(postId, commentIds);
            return commentIds.subList(0, Math.min(DEFAULT_LIMIT, commentIds.size()));
        } else {
            Pageable pageable = PageRequest.of(0, DEFAULT_LIMIT);
            List<Long> commentIds = commentRepository.findActiveCommentIdsByPostIdBeforeCursor(postId, cursorId, pageable);
            return (commentIds == null) ? Collections.emptyList() : commentIds;
        }
    }

    private List<CacheComment> getCommentInfo(List<Long> commentIds) {
        if (commentIds == null || commentIds.isEmpty()) {
            return Collections.emptyList();
        }

        List<CacheComment> cached = commentRedisStore.findComments(commentIds);
        Map<Long, CacheComment> commentMap = new HashMap<>(commentIds.size());
        if (cached != null) {
            for (CacheComment c : cached) {
                if (c != null) {
                    commentMap.put(c.commentId(), c);
                }
            }
        }

        List<Long> missingIds = new ArrayList<>();
        for (Long id : commentIds) {
            if (!commentMap.containsKey(id)) {
                missingIds.add(id);
            }
        }

        if (!missingIds.isEmpty()) {
            List<Comment> missingComments = commentRepository.findAllById(missingIds);
            List<CacheComment> toCache = new ArrayList<>(missingComments.size());
            for (Comment entity : missingComments) {
                CacheComment cacheComment = CommentProvider.toCacheComment(entity);
                commentMap.put(cacheComment.commentId(), cacheComment);
                toCache.add(cacheComment);
            }
            if (!toCache.isEmpty()) {
                commentRedisStore.cacheComments(toCache);
            }
        }

        List<CacheComment> result = new ArrayList<>(commentIds.size());
        for (Long id : commentIds) {
            CacheComment comment = commentMap.get(id);
            if (comment != null) {
                result.add(comment);
            }
        }
        return result;
    }

    private List<Long> replyIdsOfCommentList(List<CacheComment> comments) {
        List<Long> replyToIds = new ArrayList<>();
        Set<Long> seenIds = new HashSet<>();
        for (CacheComment comment : comments) {
            if (comment != null) {
                Long replyToId = comment.replyToId();
                if (replyToId != null && seenIds.add(replyToId)) {
                    replyToIds.add(replyToId);
                }
            }
        }
        return replyToIds;
    }

    private Map<Long, CacheComment> commentMapConverter(List<CacheComment> comments) {
        Map<Long, CacheComment> commentMap = new HashMap<>(comments.size());
        for (CacheComment comment : comments) {
            commentMap.put(comment.commentId(), comment);
        }
        return commentMap;
    }

    private List<CommentResponse> commentResponseListBuilder(Long postId,
                                                             List<CacheComment> comments,
                                                             Map<Long, CacheComment> replyMap) {
        List<CommentResponse> commentResponseList = new ArrayList<>();
        for (CacheComment comment : comments) {
            if (comment == null || EntityStatus.DELETED.matches(comment.status())) continue;
            CommentResponse response = new CommentResponse();
            response.setCommentId(comment.commentId().toString());
            response.setContent(comment.content());
            response.setStatus(comment.status());
            response.setCreatedAt(comment.createAt());

            if (comment.createBy() != null) {
                response.setSenderId(comment.createBy().toString());
            }

            if (comment.replyToId() != null && replyMap.containsKey(comment.replyToId())) {
                CacheComment replyComment = replyMap.get(comment.replyToId());
                if (postId.equals(replyComment.postId())) {
                    response.setReplyToId(replyComment.commentId().toString());
                    response.setReplyContent(replyComment.content());
                    if (replyComment.createBy() != null) {
                        response.setReplierId(replyComment.createBy().toString());
                    }
                }
            }
            commentResponseList.add(response);
        }
        return commentResponseList;
    }
}
