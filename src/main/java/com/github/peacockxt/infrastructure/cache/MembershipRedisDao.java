package com.github.peacockxt.infrastructure.cache;

import com.github.peacockxt.infrastructure.cache.models.CacheMembership;
import com.github.peacockxt.infrastructure.constants.RedisKey;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;

import static com.github.peacockxt.infrastructure.cache.RedisCacheUtils.addJitter;
import static com.github.peacockxt.infrastructure.cache.RedisCacheUtils.buildKeys;
import static com.github.peacockxt.infrastructure.cache.RedisCacheUtils.parseLongSet;

@Component
@RequiredArgsConstructor
public class MembershipRedisDao {

    private final RedisTemplate<String, CacheMembership> membershipRedisTemplate;
    private final StringRedisTemplate stringRedisTemplate;
    private final RedisBatch redisBatch;
    private final RedisOperationGuard redisGuard;

    private void replaceSetAtomically(String key, List<Long> ids, Duration baseTtl) {
        var validIds = new ArrayList<String>(ids.size());
        for (Long id : ids) {
            if (id != null) {
                validIds.add(String.valueOf(id));
            }
        }
        if (validIds.isEmpty()) {
            return;
        }

        var args = new Object[validIds.size() + 1];
        args[0] = String.valueOf(addJitter(baseTtl).getSeconds());
        for (int i = 0; i < validIds.size(); i++) {
            args[i + 1] = validIds.get(i);
        }
        stringRedisTemplate.execute(RedisLuaScripts.SET_REPLACE_ATOMIC, List.of(key), args);
    }

    // ================= Entity Cache (USER_TEAM_MBS) =================

    public CacheMembership findMembership(Long userId, Long teamId) {
        if (userId == null || teamId == null) {
            return null;
        }
        return redisGuard.safeRead(
                () -> membershipRedisTemplate.opsForValue().get(RedisKey.USER_TEAM_MBS.build(userId, teamId)),
                null,
                "findMembership: userId=" + userId + ", teamId=" + teamId
        );
    }

    public List<CacheMembership> findMembershipsByUser(Long userId, List<Long> teamIds) {
        if (userId == null || teamIds == null || teamIds.isEmpty()) {
            return List.of();
        }
        return redisGuard.safeRead(() -> {
            var keys = new ArrayList<String>(teamIds.size());
            for (Long teamId : teamIds) {
                if (teamId != null) {
                    keys.add(RedisKey.USER_TEAM_MBS.build(userId, teamId));
                }
            }
            if (keys.isEmpty()) {
                return List.of();
            }
            var result = membershipRedisTemplate.opsForValue().multiGet(keys);
            return (result == null || result.isEmpty()) ? List.of() : result;
        }, List.of(), "findMembershipsByUser: userId=" + userId + ", size=" + teamIds.size());
    }

    public List<CacheMembership> findMembershipsByTeam(Long teamId, List<Long> userIds) {
        if (teamId == null || userIds == null || userIds.isEmpty()) {
            return List.of();
        }
        return redisGuard.safeRead(() -> {
            var keys = new ArrayList<String>(userIds.size());
            for (Long userId : userIds) {
                if (userId != null) {
                    keys.add(RedisKey.USER_TEAM_MBS.build(userId, teamId));
                }
            }
            if (keys.isEmpty()) {
                return List.of();
            }
            var result = membershipRedisTemplate.opsForValue().multiGet(keys);
            return (result == null || result.isEmpty()) ? List.of() : result;
        }, List.of(), "findMembershipsByTeam: teamId=" + teamId + ", size=" + userIds.size());
    }

    public void cacheMembership(CacheMembership membership) {
        if (membership == null || membership.getUserId() == null || membership.getTeamId() == null) {
            return;
        }
        redisGuard.safeWrite(
                () -> membershipRedisTemplate.opsForValue().set(
                        RedisKey.USER_TEAM_MBS.build(membership.getUserId(), membership.getTeamId()),
                        membership,
                        addJitter(RedisKey.USER_TEAM_MBS.getTtl())
                ),
                "cacheMembership: userId=" + membership.getUserId() + ", teamId=" + membership.getTeamId()
        );
    }

    public void cacheMemberships(List<CacheMembership> memberships) {
        if (memberships == null || memberships.isEmpty()) {
            return;
        }
        redisGuard.safeWrite(() -> {
            var membershipMap = HashMap.<String, CacheMembership>newHashMap(memberships.size());
            for (CacheMembership m : memberships) {
                if (m != null && m.getUserId() != null && m.getTeamId() != null) {
                    membershipMap.put(RedisKey.USER_TEAM_MBS.build(m.getUserId(), m.getTeamId()), m);
                }
            }
            redisBatch.multiSetWithTtl(
                    membershipRedisTemplate,
                    membershipMap,
                    addJitter(RedisKey.USER_TEAM_MBS.getTtl())
            );
        }, "cacheMemberships: size=" + memberships.size());
    }

    public void evictMembership(Long userId, Long teamId) {
        if (userId == null || teamId == null) {
            return;
        }
        redisGuard.safeInvalidate(
                () -> membershipRedisTemplate.delete(RedisKey.USER_TEAM_MBS.build(userId, teamId)),
                "evictMembership: userId=" + userId + ", teamId=" + teamId
        );
    }

    public void evictMembershipsByTeam(Long teamId, List<Long> userIds) {
        if (teamId == null || userIds == null || userIds.isEmpty()) {
            return;
        }
        redisGuard.safeInvalidate(() -> {
            var keys = new ArrayList<String>(userIds.size());
            for (Long userId : userIds) {
                if (userId != null) {
                    keys.add(RedisKey.USER_TEAM_MBS.build(userId, teamId));
                }
            }
            if (!keys.isEmpty()) {
                membershipRedisTemplate.delete(keys);
            }
        }, "evictMembershipsByTeam: teamId=" + teamId + ", size=" + userIds.size());
    }

    // ================= Index Sets (owner key always first) =================

    public void indexTeamMember(Long teamId, Long userId) {
        if (teamId == null || userId == null) {
            return;
        }
        redisGuard.safeWrite(
                () -> stringRedisTemplate.execute(
                        RedisLuaScripts.SET_ADD_IF_EXISTS,
                        List.of(RedisKey.MBS_IN_TEAMS.build(teamId)),
                        String.valueOf(userId),
                        String.valueOf(addJitter(RedisKey.MBS_IN_TEAMS.getTtl()).getSeconds())
                ),
                "indexTeamMember: teamId=" + teamId + ", userId=" + userId
        );
    }

    public void indexUserTeam(Long userId, Long teamId) {
        if (userId == null || teamId == null) {
            return;
        }
        redisGuard.safeWrite(
                () -> stringRedisTemplate.execute(
                        RedisLuaScripts.SET_ADD_IF_EXISTS,
                        List.of(RedisKey.USER_MBS.build(userId)),
                        String.valueOf(teamId),
                        String.valueOf(addJitter(RedisKey.USER_MBS.getTtl()).getSeconds())
                ),
                "indexUserTeam: userId=" + userId + ", teamId=" + teamId
        );
    }

    public Set<Long> findTeamMemberIds(Long teamId) {
        if (teamId == null) {
            return Set.of();
        }
        return redisGuard.safeRead(
                () -> parseLongSet(stringRedisTemplate.opsForSet().members(RedisKey.MBS_IN_TEAMS.build(teamId))),
                Set.of(),
                "findTeamMemberIds: teamId=" + teamId
        );
    }

    public Set<Long> findUserTeamIds(Long userId) {
        if (userId == null) {
            return Set.of();
        }
        return redisGuard.safeRead(
                () -> parseLongSet(stringRedisTemplate.opsForSet().members(RedisKey.USER_MBS.build(userId))),
                Set.of(),
                "findUserTeamIds: userId=" + userId
        );
    }

    public void removeTeamMemberFromIndex(Long teamId, Long userId) {
        if (teamId == null || userId == null) {
            return;
        }
        redisGuard.safeInvalidate(
                () -> stringRedisTemplate.opsForSet().remove(RedisKey.MBS_IN_TEAMS.build(teamId), String.valueOf(userId)),
                "removeTeamMemberFromIndex: teamId=" + teamId + ", userId=" + userId
        );
    }

    public void removeUserTeamFromIndex(Long userId, Long teamId) {
        if (userId == null || teamId == null) {
            return;
        }
        redisGuard.safeInvalidate(
                () -> stringRedisTemplate.opsForSet().remove(RedisKey.USER_MBS.build(userId), String.valueOf(teamId)),
                "removeUserTeamFromIndex: userId=" + userId + ", teamId=" + teamId
        );
    }

    public void removeTeamFromUserIndexes(Long teamId, List<Long> userIds) {
        if (teamId == null || userIds == null || userIds.isEmpty()) {
            return;
        }
        redisGuard.safeInvalidate(() -> {
            var keys = buildKeys(RedisKey.USER_MBS, userIds);
            if (!keys.isEmpty()) {
                redisBatch.multiSetRemove(stringRedisTemplate, keys, String.valueOf(teamId));
            }
        }, "removeTeamFromUserIndexes: teamId=" + teamId + ", size=" + userIds.size());
    }

    public void replaceTeamMemberIndex(Long teamId, List<Long> userIds) {
        if (teamId == null || userIds == null || userIds.isEmpty()) {
            return;
        }
        redisGuard.safeWrite(
                () -> replaceSetAtomically(RedisKey.MBS_IN_TEAMS.build(teamId), userIds, RedisKey.MBS_IN_TEAMS.getTtl()),
                "replaceTeamMemberIndex: teamId=" + teamId + ", size=" + userIds.size()
        );
    }

    public void replaceUserTeamIndex(Long userId, List<Long> teamIds) {
        if (userId == null || teamIds == null || teamIds.isEmpty()) {
            return;
        }
        redisGuard.safeWrite(
                () -> replaceSetAtomically(RedisKey.USER_MBS.build(userId), teamIds, RedisKey.USER_MBS.getTtl()),
                "replaceUserTeamIndex: userId=" + userId + ", size=" + teamIds.size()
        );
    }

    public void evictTeamMemberIndex(Long teamId) {
        if (teamId == null) {
            return;
        }
        redisGuard.safeInvalidate(
                () -> stringRedisTemplate.delete(RedisKey.MBS_IN_TEAMS.build(teamId)),
                "evictTeamMemberIndex: teamId=" + teamId
        );
    }
}
