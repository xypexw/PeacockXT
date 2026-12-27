package com.github.peacockxt.repository.implementation;

import com.github.peacockxt.models.Post;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface PostRepository extends JpaRepository<Post, Long> {

    @Query("""
            SELECT p.postId
            FROM Post p
            WHERE p.teamId = :teamId
              AND p.postId < :cursorId
              AND p.status <> 'DELETED'
            ORDER BY p.postId DESC
            """)
    List<Long> findActivePostIdsByTeamIdBeforeCursor(
            @Param("teamId") Long teamId,
            @Param("cursorId") Long cursorId,
            Pageable pageable
    );
}
