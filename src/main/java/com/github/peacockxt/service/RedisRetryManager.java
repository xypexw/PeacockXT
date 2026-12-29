package com.github.peacockxt.service;

import com.github.peacockxt.infrastructure.constants.LoggingStandard;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Field;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Outcome;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

@Component
@Slf4j
public class RedisRetryManager {

    private static final int MAX_QUEUE_SIZE = 5_000;
    private static final int MAX_RETRIES = 3;
    private static final int BATCH_SIZE = 100;

    private final BlockingQueue<RetryTask> retryQueue = new LinkedBlockingQueue<>(MAX_QUEUE_SIZE);
    private final AtomicLong threadCounter = new AtomicLong(0);

    public void executeAsync(Runnable command) {
        Objects.requireNonNull(command, "command must not be null");
        Thread.ofVirtual().name("redis-backfill-", threadCounter.getAndIncrement()).start(() -> {
            try {
                command.run();
            } catch (Exception e) {
                LoggingStandard.REDIS_RETRY_ENQUEUED
                        .apply(log.atWarn(), Outcome.FAILURE)
                        .addKeyValue(Field.LABEL_REASON, e.getMessage())
                        .log("Async Redis task failed, enqueuing for retry");
                enqueue(new RetryTask(command));
            }
        });
    }

    public void execute(Runnable command) {
        Objects.requireNonNull(command, "command must not be null");
        enqueue(new RetryTask(command));
    }

    @Scheduled(fixedDelay = 5_000)
    public void process() {
        for (int i = 0; i < BATCH_SIZE; i++) {
            RetryTask task = retryQueue.poll();
            if (task == null) {
                break;
            }
            runWithRetry(task);
        }
    }

    private void runWithRetry(RetryTask task) {
        try {
            task.command.run();
            if (log.isDebugEnabled()) {
                LoggingStandard.REDIS_RETRY_SUCCEEDED
                        .apply(log.atDebug(), Outcome.SUCCESS)
                        .addKeyValue(Field.LABEL_RETRY_COUNT, task.retryCount)
                        .log("Redis retry task succeeded");
            }
        } catch (Exception e) {
            task.retryCount++;
            if (task.retryCount < MAX_RETRIES) {
                enqueue(task);
            } else {
                LoggingStandard.REDIS_RETRY_EXHAUSTED
                        .apply(log.atError(), Outcome.FAILURE)
                        .addKeyValue(Field.LABEL_RETRY_COUNT, MAX_RETRIES)
                        .setCause(e)
                        .log("Redis retry exhausted max attempts, dropping task");
            }
        }
    }

    private void enqueue(RetryTask task) {
        if (!retryQueue.offer(task)) {
            LoggingStandard.REDIS_RETRY_QUEUE_FULL
                    .apply(log.atError(), Outcome.FAILURE)
                    .addKeyValue(Field.LABEL_QUEUE_CAPACITY, MAX_QUEUE_SIZE)
                    .log("Redis retry queue full, dropping task to protect heap");
        }
    }

    private static final class RetryTask {
        final Runnable command;
        int retryCount = 0;

        RetryTask(Runnable command) {
            this.command = command;
        }
    }
}