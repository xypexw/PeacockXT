package com.github.peacockxt.service.provider;

import com.github.peacockxt.infrastructure.cache.TeamChannelRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheTeam;
import com.github.peacockxt.models.Team;
import com.github.peacockxt.repository.implementation.TeamRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Optional;

@Service
@RequiredArgsConstructor
public class TeamProvider {

    private final TeamRepository teamRepository;
    private final TeamChannelRedisDao teamChannelRedisDao;

    public Optional<CacheTeam> findById(Long teamId) {
        if (teamId == null) {
            return Optional.empty();
        }
        CacheTeam cached = teamChannelRedisDao.getTeamInfo(teamId);
        if (cached != null) {
            return Optional.of(cached);
        }

        Team team = teamRepository.getTeamByTeamId(teamId);
        if (team == null) {
            return Optional.empty();
        }

        CacheTeam cacheTeam = toCacheTeam(team);
        teamChannelRedisDao.saveTeamInfo(cacheTeam);
        return Optional.of(cacheTeam);
    }

    public static CacheTeam toCacheTeam(Team team) {
        if (team == null) {
            return null;
        }
        return CacheTeam.builder()
                .teamId(team.getTeamId())
                .name(team.getName())
                .description(team.getDescription())
                .status(team.getStatus())
                .type(team.getType())
                .createAt(team.getCreateAt())
                .updateAt(team.getUpdateAt())
                .createBy(team.getCreateBy())
                .updateBy(team.getUpdateBy())
                .build();
    }
}
