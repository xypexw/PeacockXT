package com.github.peacockxt.service.membership;

import com.github.peacockxt.dto.request.createrequest.CreateInviteRequest;
import com.github.peacockxt.dto.response.InviteTicketResponse;
import com.github.peacockxt.dto.response.MembershipResponse;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.MembershipRedisDao;
import com.github.peacockxt.infrastructure.cache.TicketRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheInviteTicket;
import com.github.peacockxt.infrastructure.cache.models.CacheMembership;
import com.github.peacockxt.infrastructure.cache.models.CacheTeam;
import com.github.peacockxt.models.Membership;
import com.github.peacockxt.models.Team;
import com.github.peacockxt.models.User;
import com.github.peacockxt.models.constant.MembershipStatus;
import com.github.peacockxt.models.constant.TeamRole;
import com.github.peacockxt.models.constant.TeamType;
import com.github.peacockxt.repository.implementation.MembershipRepository;
import com.github.peacockxt.repository.implementation.TeamRepository;
import com.github.peacockxt.repository.implementation.UserRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.SnowflakeIdGenerator;
import com.github.peacockxt.service.provider.MembershipProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Optional;

@Service
@RequiredArgsConstructor
@Slf4j
public class CreateMembershipService {

    private static final int DEFAULT_INVITE_EXPIRES_MINUTES = 1440;
    private static final int MIN_INVITE_EXPIRES_MINUTES = 5;
    private static final int MAX_INVITE_EXPIRES_MINUTES = 10080;
    private static final int INVITE_CODE_BYTES = 9;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final MembershipRepository membershipRepository;
    private final TeamRepository teamRepository;
    private final UserRepository userRepository;
    private final MembershipRedisDao membershipRedisDao;
    private final TicketRedisDao ticketRedisDao;
    private final SnowflakeIdGenerator snowflakeIdGenerator;
    private final AccessGuard accessGuard;

    /**
     * Internal helper used exclusively by {@code CreateTeamService} when minting
     * the initial ACTIVE OWNER membership for a newly created team.
     */
    @Transactional
    public void createOwnerMembership(Long userId, Long teamId) {
        LocalDateTime now = LocalDateTime.now();
        Membership membership = buildMembership(userId, teamId, TeamRole.OWNER.getValue(), MembershipStatus.ACTIVE.getValue(), now);
        membershipRepository.save(membership);

        CacheMembership cacheMembership = MembershipProvider.toCacheMembership(membership);
        afterCommit(() -> saveMembershipToCache(userId, teamId, cacheMembership, true));
    }

    /**
     * Admin/Owner action: directly adds a user to the team as ACTIVE (or reactivates/promotes
     * an existing DELETED/PENDING row for the same (userId, teamId) unique key).
     */
    @Transactional
    public MembershipResponse createMembership(Long adminUserId, Long targetUserId, Long teamId, String role) {
        accessGuard.requireTeamAdmin(adminUserId, teamId);

        String normalizedRole = TeamRole.normalizeAssignable(role);
        if (normalizedRole == null) {
            throw AppException.badRequest("Role must be one of ADMIN, LEADER, MEMBER, READER");
        }
        accessGuard.requireActiveTargetUser(targetUserId);

        LocalDateTime now = LocalDateTime.now();
        Optional<Membership> existingOpt = membershipRepository.findByUserIdAndTeamId(targetUserId, teamId);

        Membership saved;
        if (existingOpt.isPresent()) {
            Membership existing = existingOpt.get();
            if (MembershipStatus.isActive(existing.getStatus())) {
                throw AppException.conflict("User is already an active member of this team");
            }
            // Reactivate DELETED or promote PENDING row without violating uk_membership_user_team
            existing.setRole(normalizedRole);
            existing.setStatus(MembershipStatus.ACTIVE.getValue());
            existing.setJoinedAt(now);
            existing.setUpdatedAt(now);
            saved = membershipRepository.save(existing);
        } else {
            Membership created = buildMembership(targetUserId, teamId, normalizedRole, MembershipStatus.ACTIVE.getValue(), now);
            saved = membershipRepository.save(created);
        }

        CacheMembership cacheMembership = MembershipProvider.toCacheMembership(saved);
        afterCommit(() -> saveMembershipToCache(targetUserId, teamId, cacheMembership, true));
        return toResponse(cacheMembership);
    }

    /**
     * Self-service Join Team action:
     * - PUBLIC team  -> immediately ACTIVE (role = MEMBER)
     * - PRIVATE team -> PENDING approval (role = MEMBER)
     * - If a previous DELETED row exists for (userId, teamId), reactivates that row cleanly.
     */
    @Transactional
    public MembershipResponse joinTeam(Long userId, Long teamId) {
        accessGuard.requireActiveCaller(userId);
        CacheTeam team = accessGuard.requireActiveTeam(teamId);

        MembershipStatus targetStatus = TeamType.PUBLIC.matchesIgnoreCase(team.getType())
                ? MembershipStatus.ACTIVE
                : MembershipStatus.PENDING;

        LocalDateTime now = LocalDateTime.now();
        Optional<Membership> existingOpt = membershipRepository.findByUserIdAndTeamId(userId, teamId);

        Membership saved;
        if (existingOpt.isPresent()) {
            Membership existing = existingOpt.get();
            if (MembershipStatus.isActive(existing.getStatus())) {
                throw AppException.conflict("You are already an active member of this team");
            }
            if (MembershipStatus.isPending(existing.getStatus())) {
                throw AppException.conflict("Your join request is already pending approval");
            }
            // Reactivate DELETED membership to ACTIVE (PUBLIC) or PENDING (PRIVATE)
            existing.setRole(TeamRole.MEMBER.getValue());
            existing.setStatus(targetStatus.getValue());
            existing.setJoinedAt(now);
            existing.setUpdatedAt(now);
            saved = membershipRepository.save(existing);
        } else {
            Membership created = buildMembership(userId, teamId, TeamRole.MEMBER.getValue(), targetStatus.getValue(), now);
            saved = membershipRepository.save(created);
        }

        CacheMembership cacheMembership = MembershipProvider.toCacheMembership(saved);
        boolean isActive = (targetStatus == MembershipStatus.ACTIVE);
        afterCommit(() -> saveMembershipToCache(userId, teamId, cacheMembership, isActive));
        return toResponse(cacheMembership);
    }

    /**
     * Admin/Owner action: creates a temporary Redis-backed invite link for the team.
     */
    public InviteTicketResponse createInvite(Long adminUserId, Long teamId, CreateInviteRequest request) {
        accessGuard.requireTeamAdmin(adminUserId, teamId);
        CacheTeam team = accessGuard.requireActiveTeam(teamId);

        String resolvedRole = TeamRole.MEMBER.getValue();
        if (request != null && request.role() != null) {
            if (request.role().isBlank()) {
                throw AppException.badRequest("Role must be one of ADMIN, LEADER, MEMBER, READER");
            }
            String normalizedRole = TeamRole.normalizeAssignable(request.role());
            if (normalizedRole == null) {
                throw AppException.badRequest("Role must be one of ADMIN, LEADER, MEMBER, READER");
            }
            resolvedRole = normalizedRole;
        }

        int expiresInMinutes = (request != null && request.expiresInMinutes() != null)
                ? request.expiresInMinutes()
                : DEFAULT_INVITE_EXPIRES_MINUTES;
        if (expiresInMinutes < MIN_INVITE_EXPIRES_MINUTES || expiresInMinutes > MAX_INVITE_EXPIRES_MINUTES) {
            throw AppException.badRequest("Invite expiration must be between 5 minutes and 7 days");
        }

        Integer maxUses = (request != null) ? request.maxUses() : null;
        if (maxUses != null && (maxUses < 1 || maxUses > 1000)) {
            throw AppException.badRequest("maxUses must be between 1 and 1000");
        }

        String code = generateInviteCode();
        Duration ttl = Duration.ofMinutes(expiresInMinutes);
        LocalDateTime expiresAt = LocalDateTime.now().plus(ttl);

        CacheInviteTicket ticket = CacheInviteTicket.builder()
                .code(code)
                .teamId(teamId)
                .role(resolvedRole)
                .createdBy(adminUserId)
                .remainingUses(maxUses)
                .expiresAt(expiresAt)
                .build();

        ticketRedisDao.saveInviteTicket(ticket, ttl);
        return toInviteResponse(ticket, team);
    }

    /**
     * Authenticated user preview: inspects an invite link without consuming a use.
     */
    public InviteTicketResponse previewInvite(Long userId, String code) {
        accessGuard.requireActiveCaller(userId);
        String trimmedCode = requireInviteCode(code);

        CacheInviteTicket ticket = ticketRedisDao.getInviteTicket(trimmedCode);
        if (ticket == null) {
            throw AppException.notFound("Invite link is invalid or expired");
        }
        CacheTeam team = accessGuard.requireActiveTeam(ticket.getTeamId());
        return toInviteResponse(ticket, team);
    }

    /**
     * Authenticated user action: redeems an invite link to join directly as ACTIVE (even for PRIVATE teams).
     * Verifies caller is not already ACTIVE before atomically decrementing {@code remainingUses}.
     */
    @Transactional
    public MembershipResponse acceptInvite(Long userId, String code) {
        accessGuard.requireActiveCaller(userId);
        String trimmedCode = requireInviteCode(code);

        CacheInviteTicket preview = ticketRedisDao.getInviteTicket(trimmedCode);
        if (preview == null) {
            throw AppException.notFound("Invite link is invalid or expired");
        }
        Long teamId = preview.getTeamId();
        accessGuard.requireActiveTeam(teamId);

        Optional<Membership> existingOpt = membershipRepository.findByUserIdAndTeamId(userId, teamId);
        if (existingOpt.isPresent() && MembershipStatus.isActive(existingOpt.get().getStatus())) {
            throw AppException.conflict("You are already an active member of this team");
        }

        CacheInviteTicket consumed = ticketRedisDao.consumeInviteTicket(trimmedCode);
        if (consumed == null) {
            throw AppException.notFound("Invite link is invalid or expired");
        }

        String resolvedRole = TeamRole.normalizeAssignable(consumed.getRole());
        if (resolvedRole == null) {
            resolvedRole = TeamRole.MEMBER.getValue();
        }

        LocalDateTime now = LocalDateTime.now();
        Membership saved;
        if (existingOpt.isPresent()) {
            Membership existing = existingOpt.get();
            existing.setRole(resolvedRole);
            existing.setStatus(MembershipStatus.ACTIVE.getValue());
            existing.setJoinedAt(now);
            existing.setUpdatedAt(now);
            saved = membershipRepository.save(existing);
        } else {
            Membership created = buildMembership(userId, teamId, resolvedRole, MembershipStatus.ACTIVE.getValue(), now);
            saved = membershipRepository.save(created);
        }

        CacheMembership cacheMembership = MembershipProvider.toCacheMembership(saved);
        afterCommit(() -> saveMembershipToCache(userId, teamId, cacheMembership, true));
        return toResponse(cacheMembership);
    }

    /**
     * Admin/Owner action: revokes an active invite link belonging to the specified team.
     */
    public void revokeInvite(Long adminUserId, Long teamId, String code) {
        accessGuard.requireTeamAdmin(adminUserId, teamId);
        String trimmedCode = requireInviteCode(code);

        CacheInviteTicket ticket = ticketRedisDao.getInviteTicket(trimmedCode);
        if (ticket == null || !teamId.equals(ticket.getTeamId())) {
            throw AppException.notFound("Invite link not found in this team");
        }
        ticketRedisDao.deleteInviteTicket(trimmedCode);
    }

    private String requireInviteCode(String code) {
        if (code == null || code.isBlank()) {
            throw AppException.badRequest("Invite code is required");
        }
        return code.trim();
    }

    private String generateInviteCode() {
        byte[] bytes = new byte[INVITE_CODE_BYTES];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private InviteTicketResponse toInviteResponse(CacheInviteTicket ticket, CacheTeam team) {
        return InviteTicketResponse.builder()
                .code(ticket.getCode())
                .teamId(team.getTeamId())
                .teamName(team.getName())
                .teamDescription(team.getDescription())
                .role(ticket.getRole())
                .remainingUses(ticket.getRemainingUses())
                .expiresAt(ticket.getExpiresAt())
                .build();
    }

    private void saveMembershipToCache(Long userId, Long teamId, CacheMembership membership, boolean addToActiveSets) {
        membershipRedisDao.saveMembershipByUserAndTeam(membership);
        if (addToActiveSets) {
            membershipRedisDao.addUserToTeamIndex(userId, teamId);
            membershipRedisDao.addTeamToUserIndex(teamId, userId);
        }
    }

    private void afterCommit(Runnable task) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    private Membership buildMembership(Long userId, Long teamId, String role, String status, LocalDateTime now) {
        Team team = teamRepository.getReferenceById(teamId);
        User user = userRepository.getReferenceById(userId);

        return Membership.builder()
                .membershipId(snowflakeIdGenerator.nextId())
                .userId(userId)
                .teamId(teamId)
                .user(user)
                .team(team)
                .role(role)
                .status(status)
                .joinedAt(now)
                .updatedAt(now)
                .build();
    }

    private MembershipResponse toResponse(CacheMembership m) {
        return MembershipResponse.builder()
                .membershipId(m.getMembershipId())
                .userId(m.getUserId())
                .teamId(m.getTeamId())
                .role(m.getRole())
                .status(m.getStatus())
                .build();
    }
}
