package com.github.peacockxt.repository.implementation;

import com.github.peacockxt.models.PrivateSession;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface PrivateSessionRepository extends JpaRepository<PrivateSession, Long> {

    @Query("""
            SELECT ps.id
            FROM PrivateSession ps
            WHERE ps.connectorId = :userId
               OR ps.receiverId = :userId
            ORDER BY ps.id DESC
            """)
    List<Long> findSessionIdsByUserId(@Param("userId") Long userId);

    Optional<PrivateSession> findByConnectorIdAndReceiverId(Long connectorId, Long receiverId);
}
