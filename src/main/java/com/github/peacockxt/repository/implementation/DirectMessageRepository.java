package com.github.peacockxt.repository.implementation;

import com.github.peacockxt.models.DirectMessage;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface DirectMessageRepository extends JpaRepository<DirectMessage, Long> {

    @Query("""
            SELECT dm.messageId
            FROM DirectMessage dm
            WHERE dm.sessionId = :sessionId
              AND dm.messageId < :cursorId
            ORDER BY dm.messageId DESC
            """)
    List<Long> findMessageIdsBySessionIdBeforeCursor(
            @Param("sessionId") Long sessionId,
            @Param("cursorId") Long cursorId,
            Pageable pageable
    );
}
