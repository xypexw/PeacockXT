package com.github.peacockxt.service.provider;

import com.github.peacockxt.infrastructure.cache.PrivateSessionRedisStore;
import com.github.peacockxt.infrastructure.cache.models.CachePrivateSession;
import com.github.peacockxt.models.PrivateSession;
import com.github.peacockxt.repository.implementation.PrivateSessionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@RequiredArgsConstructor
public class PrivateSessionProvider {

    private final PrivateSessionRepository privateSessionRepository;
    private final PrivateSessionRedisStore privateSessionRedisStore;

    public Optional<CachePrivateSession> findById(Long sessionId) {
        if (sessionId == null) {
            return Optional.empty();
        }
        CachePrivateSession cached = privateSessionRedisStore.findSession(sessionId);
        if (cached != null) {
            return Optional.of(cached);
        }

        PrivateSession entity = privateSessionRepository.findById(sessionId).orElse(null);
        if (entity == null) {
            return Optional.empty();
        }

        CachePrivateSession cacheSession = toCachePrivateSession(entity);
        privateSessionRedisStore.cacheSession(cacheSession);
        return Optional.of(cacheSession);
    }

    public Map<Long, CachePrivateSession> findByIds(Collection<Long> sessionIds) {
        if (sessionIds == null || sessionIds.isEmpty()) {
            return Collections.emptyMap();
        }

        List<Long> uniqueIds = sessionIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (uniqueIds.isEmpty()) {
            return Collections.emptyMap();
        }

        List<CachePrivateSession> cached = privateSessionRedisStore.findSessions(uniqueIds);
        Map<Long, CachePrivateSession> pool = new HashMap<>(uniqueIds.size());
        if (cached != null) {
            for (CachePrivateSession s : cached) {
                if (s != null && s.id() != null) {
                    pool.put(s.id(), s);
                }
            }
        }

        List<Long> missingIds = new ArrayList<>();
        for (Long id : uniqueIds) {
            if (!pool.containsKey(id)) {
                missingIds.add(id);
            }
        }

        if (!missingIds.isEmpty()) {
            List<PrivateSession> fromDb = privateSessionRepository.findAllById(missingIds);
            List<CachePrivateSession> toCache = new ArrayList<>(fromDb.size());
            for (PrivateSession entity : fromDb) {
                CachePrivateSession cacheSession = toCachePrivateSession(entity);
                pool.put(cacheSession.id(), cacheSession);
                toCache.add(cacheSession);
            }
            if (!toCache.isEmpty()) {
                privateSessionRedisStore.cacheSessions(toCache);
            }
        }

        return pool;
    }

    public static CachePrivateSession toCachePrivateSession(PrivateSession entity) {
        if (entity == null) {
            return null;
        }
        return CachePrivateSession.builder()
                .id(entity.getId())
                .connectorId(entity.getConnectorId())
                .receiverId(entity.getReceiverId())
                .createAt(entity.getCreateAt())
                .status(entity.getStatus())
                .createBy(entity.getCreateBy())
                .build();
    }
}
