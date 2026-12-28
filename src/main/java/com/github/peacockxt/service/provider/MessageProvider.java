package com.github.peacockxt.service.provider;

import com.github.peacockxt.infrastructure.cache.MessageRedisStore;
import com.github.peacockxt.infrastructure.cache.models.CacheMessage;
import com.github.peacockxt.models.Message;
import com.github.peacockxt.repository.implementation.MessageRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class MessageProvider {

    private final MessageRepository messageRepository;
    private final MessageRedisStore messageRedisStore;

    public Optional<CacheMessage> findById(Long messageId) {
        if (messageId == null) {
            return Optional.empty();
        }
        CacheMessage cached = messageRedisStore.findMessage(messageId);
        if (cached != null) {
            return Optional.of(cached);
        }

        Message entity = messageRepository.findById(messageId).orElse(null);
        if (entity == null) {
            return Optional.empty();
        }

        CacheMessage cacheMessage = toCacheMessage(entity);
        messageRedisStore.cacheMessages(List.of(cacheMessage));
        return Optional.of(cacheMessage);
    }

    public static CacheMessage toCacheMessage(Message entity) {
        if (entity == null) {
            return null;
        }
        return CacheMessage.builder()
                .messageId(entity.getMessageId())
                .content(entity.getContent())
                .senderId(entity.getSenderId())
                .createAt(entity.getCreateAt())
                .updateAt(entity.getUpdateAt())
                .status(entity.getStatus())
                .replyToId(entity.getReplyToId())
                .channelId(entity.getChannelId())
                .build();
    }
}
