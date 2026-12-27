package com.github.peacockxt.repository.implementation;

import com.github.peacockxt.models.Comment;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface CommentRepository extends JpaRepository<Comment, Long> {

    @Query("""
            SELECT c.commentId
            FROM Comment c
            WHERE c.postId = :postId
              AND c.commentId < :cursorId
              AND c.status <> 'DELETED'
            ORDER BY c.commentId DESC
            """)
    List<Long> findActiveCommentIdsByPostIdBeforeCursor(
            @Param("postId") Long postId,
            @Param("cursorId") Long cursorId,
            Pageable pageable
    );
}
