package com.github.peacockxt.infrastructure.messagequeue;

import com.github.peacockxt.configuration.RabbitMQDirectConfig;
import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.infrastructure.constants.LoggingStandard;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Field;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Outcome;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
@RequiredArgsConstructor
@Slf4j
public class LocalEventDispatcher {

    private final RabbitTemplate rabbitTemplate;

    public void dispatchToRabbitMQ(InternalEvent<?> event) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    sendToRabbit(event);
                }
            });
        } else {
            sendToRabbit(event);
        }
    }

    private void sendToRabbit(InternalEvent<?> event) {
        if (log.isDebugEnabled()) {
            LoggingStandard.MQ_EVENT_PUBLISHED
                    .apply(log.atDebug(), Outcome.SUCCESS)
                    .addKeyValue(Field.LABEL_EVENT_TYPE, event.getEventType())
                    .addKeyValue(Field.LABEL_ROUTING_KEY, event.getDestination())
                    .log("Published internal event to RabbitMQ");
        }
        rabbitTemplate.convertAndSend(
                RabbitMQDirectConfig.DIRECT_EXCHANGE_NAME,
                event.getDestination(),
                event
        );
    }
}