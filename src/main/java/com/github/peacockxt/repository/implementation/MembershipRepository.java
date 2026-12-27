package com.github.peacockxt.repository.implementation;

import com.github.peacockxt.models.Membership;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface MembershipRepository extends JpaRepository<Membership, Long> {

    // --- Projections ---

    @Query("""
            SELECT m.teamId
            FROM Membership m
            WHERE m.userId = :userId
              AND m.status = 'ACTIVE'
            """)
    List<Long> findActiveTeamIdsByUserId(@Param("userId") Long userId);

    @Query("""
            SELECT m.userId
            FROM Membership m
            WHERE m.teamId = :teamId
              AND m.status = 'ACTIVE'
            """)
    List<Long> findActiveUserIdsByTeamId(@Param("teamId") Long teamId);

    // --- Lookups ---

    Optional<Membership> findByUserIdAndTeamId(Long userId, Long teamId);

    List<Membership> findByUserIdAndTeamIdIn(Long userId, Collection<Long> teamIds);

    List<Membership> findByTeamIdAndUserIdIn(Long teamId, Collection<Long> userIds);

    List<Membership> findByTeamIdAndStatusOrderByJoinedAtAsc(Long teamId, String status);

    @Query("""
            SELECT m
            FROM Membership m
            WHERE m.teamId = :teamId
              AND m.status <> 'DELETED'
            """)
    List<Membership> findNonDeletedByTeamId(@Param("teamId") Long teamId);

    // --- Aggregations ---

    long countByTeamIdAndRoleAndStatus(Long teamId, String role, String status);

    // --- Updates ---

    @Modifying
    @Query("""
            UPDATE Membership m
            SET m.status = 'DELETED',
                m.updatedAt = :updatedAt
            WHERE m.teamId = :teamId
              AND m.status <> 'DELETED'
            """)
    int softDeleteAllByTeamId(
            @Param("teamId") Long teamId,
            @Param("updatedAt") LocalDateTime updatedAt
    );
}
