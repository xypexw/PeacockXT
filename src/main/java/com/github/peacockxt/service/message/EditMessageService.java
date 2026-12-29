package com.github.peacockxt.service.message;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.dto.event.MessagePayload;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.MessageRedisStore;
import com.github.peacockxt.infrastructure.constants.LoggingStandard;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Field;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Outcome;
import com.github.peacockxt.infrastructure.constants.RealtimeEvent;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.Message;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.repository.implementation.MessageRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.Objects;

@Service
@RequiredArgsConstructor
@Slf4j
public class EditMessageService {

    private final MessageRepository messageRepository;
    private final MessageRedisStore messageRedisStore;
    private final AccessGuard accessGuard;
    private final LocalEventDispatcher localEventDispatcher;

    @Transactional
    public void editMessage(Long messageId, String content, Long channelId, Long userId) {
        accessGuard.requireChannelAccess(userId, channelId, null, true);

        Message message = messageRepository.findById(messageId).orElse(null);
        if (message == null || !Objects.equals(channelId, message.getChannelId())) {
            throw AppException.notFound("Message not found in this channel");
        }
        if (!Objects.equals(userId, message.getSenderId())) {
            throw AppException.forbidden("Only the sender can edit this message");
        }
        if (EntityStatus.DELETED.matches(message.getStatus())) {
            throw AppException.conflict("Cannot edit a deleted message");
        }

        message.setStatus(EntityStatus.EDITED.getValue());
        message.setUpdateAt(LocalDateTime.now());
        message.setContent(content);
        messageRepository.save(message);

        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(message, channelId));

        if (log.isDebugEnabled()) {
            LoggingStandard.MESSAGE_PERSISTED
                    .apply(log.atDebug(), Outcome.SUCCESS)
                    .addKeyValue(Field.LABEL_MESSAGE_ID, message.getMessageId())
                    .addKeyValue(Field.LABEL_OPERATION, "edit")
                    .log("Message edit persisted to database");
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                messageRedisStore.evictMessage(message.getMessageId());
            }
        });
    }

    InternalEvent<MessagePayload> internalEventBuilder(Message message, long channelId) {
        MessagePayload messagePayload = MessagePayload.builder()
                .messageId(message.getMessageId())
                .status(message.getStatus())
                .updateAt(message.getUpdateAt())
                .content(message.getContent())
                .channelId(channelId)
                .build();
        return InternalEvent.<MessagePayload>builder()
                .eventType(RealtimeEvent.UPDATE_MESSAGE.getEventName())
                .payload(messagePayload)
                .destination(WebsocketDestination.CHANNEL.getDestination(channelId))
                .build();
    }
}
