package com.github.peacockxt.service.provider;

import com.github.peacockxt.infrastructure.cache.MembershipRedisStore;
import com.github.peacockxt.infrastructure.cache.models.CacheMembership;
import com.github.peacockxt.models.Membership;
import com.github.peacockxt.repository.implementation.MembershipRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@RequiredArgsConstructor
public class MembershipProvider {

    private final MembershipRepository membershipRepository;
    private final MembershipRedisStore membershipRedisStore;

    public Optional<CacheMembership> findById(Long membershipId) {
        if (membershipId == null) {
            return Optional.empty();
        }
        Membership membership = membershipRepository.findById(membershipId).orElse(null);
        if (membership == null) {
            return Optional.empty();
        }
        CacheMembership cacheMembership = toCacheMembership(membership);
        membershipRedisStore.cacheMembership(cacheMembership);
        return Optional.of(cacheMembership);
    }

    public Optional<CacheMembership> findByUserAndTeam(Long userId, Long teamId) {
        if (userId == null || teamId == null) {
            return Optional.empty();
        }
        CacheMembership cached = membershipRedisStore.findMembership(userId, teamId);
        if (cached != null) {
            return Optional.of(cached);
        }

        Membership membership = membershipRepository.findByUserIdAndTeamId(userId, teamId).orElse(null);
        if (membership == null) {
            return Optional.empty();
        }

        CacheMembership cacheMembership = toCacheMembership(membership);
        membershipRedisStore.cacheMembership(cacheMembership);
        return Optional.of(cacheMembership);
    }

    public Set<Long> getActiveTeamIdsOfUser(Long userId) {
        if (userId == null) {
            return Collections.emptySet();
        }
        Set<Long> cachedIds = membershipRedisStore.findUserTeamIds(userId);
        if (cachedIds != null && !cachedIds.isEmpty()) {
            return cachedIds;
        }
        List<Long> dbIds = membershipRepository.findActiveTeamIdsByUserId(userId);
        if (dbIds != null && !dbIds.isEmpty()) {
            membershipRedisStore.replaceUserTeamIndex(userId, dbIds);
            return new HashSet<>(dbIds);
        }
        return Collections.emptySet();
    }

    public static CacheMembership toCacheMembership(Membership membership) {
        if (membership == null) {
            return null;
        }
        return CacheMembership.builder()
                .membershipId(membership.getMembershipId())
                .userId(membership.getUserId())
                .teamId(membership.getTeamId())
                .role(membership.getRole())
                .status(membership.getStatus())
                .joinedAt(membership.getJoinedAt())
                .build();
    }
}