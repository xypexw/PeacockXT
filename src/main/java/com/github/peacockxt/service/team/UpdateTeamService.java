package com.github.peacockxt.service.team;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.dto.event.TeamPayload;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.TeamChannelRedisStore;
import com.github.peacockxt.infrastructure.cache.models.CacheTeam;
import com.github.peacockxt.infrastructure.constants.RealtimeEvent;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.Team;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.models.constant.TeamType;
import com.github.peacockxt.repository.implementation.TeamRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.provider.TeamProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.Locale;

@Service
@Slf4j
@RequiredArgsConstructor
public class UpdateTeamService {

    private final TeamRepository teamRepository;
    private final TeamChannelRedisStore teamChannelRedisStore;
    private final AccessGuard accessGuard;
    private final LocalEventDispatcher localEventDispatcher;

    @Transactional
    public void updateTeamService(Long teamId, Long userId, String name, String description, String type) {
        accessGuard.requireTeamAdmin(userId, teamId);

        if (name == null && description == null && type == null) {
            throw AppException.badRequest("At least one team field must be provided");
        }
        if (name != null && name.isBlank()) {
            throw AppException.badRequest("Team name must not be blank");
        }
        if (description != null && description.isBlank()) {
            throw AppException.badRequest("Team description must not be blank");
        }
        String resolvedType = null;
        if (type != null) {
            if (type.isBlank()) {
                throw AppException.badRequest("Team type must be PUBLIC or PRIVATE");
            }
            TeamType parsed = TeamType.parse(type);
            if (parsed == null) {
                throw AppException.badRequest("Team type must be PUBLIC or PRIVATE");
            }
            resolvedType = parsed.getValue();
        }

        Team team = teamRepository.findById(teamId).orElse(null);
        if (team == null || EntityStatus.DELETED.matches(team.getStatus())) {
            throw AppException.notFound("Team not found");
        }

        String oldNormalizedName = team.getName() != null ? team.getName().trim().toLowerCase(Locale.ROOT) : null;

        if (name != null) {
            team.setName(name.trim());
        }
        if (description != null) {
            team.setDescription(description.trim());
        }
        if (resolvedType != null) {
            team.setType(resolvedType);
        }

        team.setStatus(EntityStatus.UPDATED.getValue());
        team.setUpdateBy(userId);
        team.setUpdateAt(LocalDateTime.now());

        teamRepository.save(team);
        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(team));

        CacheTeam cacheTeam = TeamProvider.toCacheTeam(team);
        String newNormalizedName = team.getName() != null ? team.getName().trim().toLowerCase(Locale.ROOT) : null;
        Runnable syncCaches = () -> {
            teamChannelRedisStore.cacheTeam(cacheTeam);
            if (oldNormalizedName != null && !oldNormalizedName.isBlank()) {
                teamChannelRedisStore.evictTeamSearchResult(oldNormalizedName);
            }
            if (newNormalizedName != null && !newNormalizedName.isBlank() && !newNormalizedName.equals(oldNormalizedName)) {
                teamChannelRedisStore.evictTeamSearchResult(newNormalizedName);
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    syncCaches.run();
                }
            });
        } else {
            syncCaches.run();
        }
    }

    InternalEvent<TeamPayload> internalEventBuilder(Team team) {
        TeamPayload payload = TeamPayload.builder()
                .teamId(team.getTeamId())
                .name(team.getName())
                .description(team.getDescription())
                .type(team.getType())
                .status(team.getStatus())
                .build();
        return InternalEvent.<TeamPayload>builder()
                .payload(payload)
                .eventType(RealtimeEvent.UPDATE_TEAM.getEventName())
                .destination(WebsocketDestination.TEAM.getDestination(team.getTeamId()))
                .build();
    }
}
