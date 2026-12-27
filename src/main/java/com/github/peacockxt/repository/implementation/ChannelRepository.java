package com.github.peacockxt.repository.implementation;

import com.github.peacockxt.models.Channel;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface ChannelRepository extends JpaRepository<Channel, Long> {

    @Query("""
            SELECT c.channelId
            FROM Channel c
            WHERE c.teamId = :teamId
              AND c.channelId < :cursorId
              AND c.status <> 'DELETED'
            ORDER BY c.channelId DESC
            """)
    List<Long> findActiveChannelIdsByTeamIdBeforeCursor(
            @Param("teamId") Long teamId,
            @Param("cursorId") Long cursorId,
            Pageable pageable
    );
}
