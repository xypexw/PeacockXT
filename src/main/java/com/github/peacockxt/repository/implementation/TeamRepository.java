package com.github.peacockxt.repository.implementation;

import com.github.peacockxt.models.Team;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface TeamRepository extends JpaRepository<Team,Long> {
    Team getTeamByTeamId(Long teamId);

    @Query("select t from Team t where t.teamId in :teamIds")
    List<Team> getTeamsByTeamIds(@Param("teamIds") List<Long> teamIds);

    @Query("""
            select t from Team t
            where t.name = :name
              and t.type = :publicType
              and (t.status is null or t.status <> :deletedStatus)
            order by t.teamId desc
            """)
    List<Team> searchPublicTeamsByExactName(
            @Param("name") String name,
            @Param("publicType") String publicType,
            @Param("deletedStatus") String deletedStatus,
            Pageable pageable
    );
}
