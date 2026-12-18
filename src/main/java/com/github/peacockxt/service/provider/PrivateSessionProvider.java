package com.github.peacockxt.service.provider;

import com.github.peacockxt.infrastructure.cache.PrivateSessionRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CachePrivateSession;
import com.github.peacockxt.models.PrivateSession;
import com.github.peacockxt.repository.implementation.PrivateSessionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.List;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class PrivateSessionProvider {

    private final PrivateSessionRepository privateSessionRepository;
    private final PrivateSessionRedisDao privateSessionRedisDao;

    public Optional<CachePrivateSession> findById(Long sessionId) {
        if (sessionId == null) {
            return Optional.empty();
        }
        List<CachePrivateSession> cached = privateSessionRedisDao.getSessionBatch(Collections.singletonList(sessionId));
        if (cached != null && !cached.isEmpty() && cached.get(0) != null) {
            return Optional.of(cached.get(0));
        }

        PrivateSession entity = privateSessionRepository.getPrivateSessionById(sessionId);
        if (entity == null) {
            return Optional.empty();
        }

        CachePrivateSession cacheSession = toCachePrivateSession(entity);
        privateSessionRedisDao.saveSessionInfo(sessionId, cacheSession);
        return Optional.of(cacheSession);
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
