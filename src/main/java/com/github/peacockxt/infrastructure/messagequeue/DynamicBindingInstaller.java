package com.github.peacockxt.infrastructure.messagequeue;

import com.github.peacockxt.infrastructure.constants.LoggingStandard;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Field;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Outcome;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;

@Component
@Slf4j
@RequiredArgsConstructor
public class DynamicBindingInstaller {

    private final AmqpAdmin amqpAdmin;
    private final Queue nodeQueue;
    private final DirectExchange directExchange;

    private final ConcurrentHashMap<String, Integer> subscriptionCounts = new ConcurrentHashMap<>();

    public void subscribeToRoutingKey(String routingKey) {
        subscriptionCounts.compute(routingKey, (key, currentCount) -> {
            if (currentCount == null || currentCount == 0) {
                Binding dynamicBinding = createBinding(key);
                amqpAdmin.declareBinding(dynamicBinding);
                LoggingStandard.MQ_BINDING_ADDED
                        .apply(log.atInfo(), Outcome.SUCCESS)
                        .addKeyValue(Field.LABEL_ROUTING_KEY, key)
                        .addKeyValue(Field.LABEL_SUBSCRIBER_COUNT, 1)
                        .log("Bound node queue to routing key");
                return 1;
            }
            int nextCount = currentCount + 1;
            if (log.isDebugEnabled()) {
                LoggingStandard.MQ_BINDING_COUNT_UPDATED
                        .apply(log.atDebug(), Outcome.SUCCESS)
                        .addKeyValue(Field.LABEL_ROUTING_KEY, key)
                        .addKeyValue(Field.LABEL_SUBSCRIBER_COUNT, nextCount)
                        .addKeyValue(Field.LABEL_OPERATION, "increment")
                        .log("Incremented routing key subscriber count");
            }
            return nextCount;
        });
    }

    public void unsubscribeFromRoutingKey(String routingKey) {
        subscriptionCounts.computeIfPresent(routingKey, (key, currentCount) -> {
            int nextCount = currentCount - 1;
            if (nextCount <= 0) {
                try {
                    Binding dynamicBinding = createBinding(key);
                    amqpAdmin.removeBinding(dynamicBinding);
                    LoggingStandard.MQ_BINDING_REMOVED
                            .apply(log.atInfo(), Outcome.SUCCESS)
                            .addKeyValue(Field.LABEL_ROUTING_KEY, key)
                            .addKeyValue(Field.LABEL_SUBSCRIBER_COUNT, 0)
                            .log("Unbound node queue from routing key");
                } catch (Exception e) {
                    LoggingStandard.MQ_BINDING_REMOVE_FAILED
                            .apply(log.atError(), Outcome.FAILURE)
                            .addKeyValue(Field.LABEL_ROUTING_KEY, key)
                            .setCause(e)
                            .log("Failed to remove routing key binding");
                }
                return null;
            }
            if (log.isDebugEnabled()) {
                LoggingStandard.MQ_BINDING_COUNT_UPDATED
                        .apply(log.atDebug(), Outcome.SUCCESS)
                        .addKeyValue(Field.LABEL_ROUTING_KEY, key)
                        .addKeyValue(Field.LABEL_SUBSCRIBER_COUNT, nextCount)
                        .addKeyValue(Field.LABEL_OPERATION, "decrement")
                        .log("Decremented routing key subscriber count");
            }
            return nextCount;
        });
    }

    public int getSubscriberCount(String routingKey) {
        return subscriptionCounts.getOrDefault(routingKey, 0);
    }

    private Binding createBinding(String routingKey) {
        return BindingBuilder
                .bind(nodeQueue)
                .to(directExchange)
                .with(routingKey);
    }
}