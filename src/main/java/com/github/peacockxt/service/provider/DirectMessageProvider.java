package com.github.peacockxt.service.provider;

import com.github.peacockxt.infrastructure.cache.DirectMessageRedisStore;
import com.github.peacockxt.infrastructure.cache.models.CacheDirectMessage;
import com.github.peacockxt.models.DirectMessage;
import com.github.peacockxt.repository.implementation.DirectMessageRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class DirectMessageProvider {

    private final DirectMessageRepository directMessageRepository;
    private final DirectMessageRedisStore directMessageRedisStore;

    public Optional<CacheDirectMessage> findById(Long messageId) {
        if (messageId == null) {
            return Optional.empty();
        }
        CacheDirectMessage cached = directMessageRedisStore.findDirectMessage(messageId);
        if (cached != null) {
            return Optional.of(cached);
        }

        DirectMessage entity = directMessageRepository.findById(messageId).orElse(null);
        if (entity == null) {
            return Optional.empty();
        }

        CacheDirectMessage cacheDm = toCacheDirectMessage(entity);
        directMessageRedisStore.cacheDirectMessages(List.of(cacheDm));
        return Optional.of(cacheDm);
    }

    public static CacheDirectMessage toCacheDirectMessage(DirectMessage entity) {
        if (entity == null) {
            return null;
        }
        return CacheDirectMessage.builder()
                .messageId(entity.getMessageId())
                .content(entity.getContent())
                .senderId(entity.getSenderId())
                .status(entity.getStatus())
                .updatedAt(entity.getUpdatedAt())
                .createAt(entity.getCreateAt())
                .sendAt(entity.getSendAt())
                .replyToId(entity.getReplyToId())
                .sessionId(entity.getSessionId())
                .build();
    }
}
