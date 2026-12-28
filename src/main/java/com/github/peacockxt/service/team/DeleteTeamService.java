package com.github.peacockxt.service.team;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.dto.event.TeamPayload;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.EmojiRedisStore;
import com.github.peacockxt.infrastructure.cache.EventRedisStore;
import com.github.peacockxt.infrastructure.cache.PostRedisStore;
import com.github.peacockxt.infrastructure.cache.TeamChannelRedisStore;
import com.github.peacockxt.infrastructure.constants.RealtimeEvent;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.Team;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.repository.implementation.TeamRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.membership.DeleteMembershipService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.Locale;

@Service
@RequiredArgsConstructor
@Slf4j
public class DeleteTeamService {

    private final AccessGuard accessGuard;
    private final DeleteMembershipService deleteMembershipService;
    private final TeamRepository teamRepository;
    private final TeamChannelRedisStore teamChannelRedisStore;
    private final PostRedisStore postRedisStore;
    private final EventRedisStore eventRedisStore;
    private final EmojiRedisStore emojiRedisStore;
    private final LocalEventDispatcher localEventDispatcher;

    @Transactional
    public void deleteTeam(Long userId, Long teamId) {
        accessGuard.requireTeamAdmin(userId, teamId);

        Team team = teamRepository.findById(teamId).orElse(null);
        if (team == null || EntityStatus.DELETED.matches(team.getStatus())) {
            throw AppException.notFound("Team not found");
        }

        String normalizedName = team.getName() != null ? team.getName().trim().toLowerCase(Locale.ROOT) : null;

        team.setStatus(EntityStatus.DELETED.getValue());
        team.setUpdateBy(userId);
        team.setUpdateAt(LocalDateTime.now());

        teamRepository.save(team);
        deleteMembershipService.softDeleteTeamMemberships(teamId);
        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(team));

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evictTeamCaches(teamId, normalizedName);
                }
            });
        } else {
            evictTeamCaches(teamId, normalizedName);
        }
    }

    private void evictTeamCaches(Long teamId, String normalizedName) {
        teamChannelRedisStore.evictTeam(teamId);
        if (normalizedName != null && !normalizedName.isBlank()) {
            teamChannelRedisStore.evictTeamSearchResult(normalizedName);
        }
        teamChannelRedisStore.evictTeamChannelIndex(teamId);
        postRedisStore.evictTeamPostIndex(teamId);
        eventRedisStore.evictTeamEventIndex(teamId);
        emojiRedisStore.evictTeamEmojis(teamId);
    }

    InternalEvent<TeamPayload> internalEventBuilder(Team team) {
        TeamPayload payload = TeamPayload.builder()
                .teamId(team.getTeamId())
                .status(team.getStatus())
                .build();
        return InternalEvent.<TeamPayload>builder()
                .payload(payload)
                .eventType(RealtimeEvent.DELETE_TEAM.getEventName())
                .destination(WebsocketDestination.TEAM.getDestination(team.getTeamId()))
                .build();
    }
}
