package com.github.peacockxt.repository.implementation;

import com.github.peacockxt.models.Team;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface TeamRepository extends JpaRepository<Team, Long> {

    @Query("""
            SELECT t
            FROM Team t
            WHERE t.name = :name
              AND t.type = :publicType
              AND (t.status IS NULL OR t.status <> :deletedStatus)
            ORDER BY t.teamId DESC
            """)
    List<Team> findPublicTeamsByExactName(
            @Param("name") String name,
            @Param("publicType") String publicType,
            @Param("deletedStatus") String deletedStatus,
            Pageable pageable
    );
}
