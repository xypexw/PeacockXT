package com.github.peacockxt.infrastructure.cache;

import com.github.peacockxt.infrastructure.constants.LoggingStandard;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Field;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Outcome;
import com.github.peacockxt.service.RedisRetryManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

@Component
@Slf4j
@RequiredArgsConstructor
public class RedisOperationGuard {

    private static final int FAILURE_THRESHOLD = 5;
    private static final long OPEN_WINDOW_MS = 15_000L;

    private final RedisRetryManager redisRetryManager;
    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);
    private final AtomicLong circuitOpenUntil = new AtomicLong(0L);

    private boolean isCircuitOpen() {
        return System.currentTimeMillis() < circuitOpenUntil.get();
    }

    private void recordSuccess() {
        if (consecutiveFailures.get() != 0) {
            consecutiveFailures.set(0);
        }
        if (circuitOpenUntil.get() != 0L) {
            circuitOpenUntil.set(0L);
        }
    }

    private void recordFailure(String actionName, Exception e) {
        int failures = consecutiveFailures.incrementAndGet();
        if (failures >= FAILURE_THRESHOLD) {
            long until = System.currentTimeMillis() + OPEN_WINDOW_MS;
            circuitOpenUntil.set(until);
            LoggingStandard.REDIS_CIRCUIT_OPENED
                    .apply(log.atError(), Outcome.FAILURE)
                    .addKeyValue(Field.LABEL_OPEN_WINDOW_MS, OPEN_WINDOW_MS)
                    .addKeyValue(Field.LABEL_FAILURE_COUNT, failures)
                    .addKeyValue(Field.LABEL_REDIS_ACTION, actionName)
                    .setCause(e)
                    .log("Redis circuit breaker opened");
        }
    }

    /**
     * Guard for READ operations (Get, Members, HasKey, etc.)
     */
    public <T> T safeRead(Supplier<T> action, T fallbackValue, String actionName) {
        if (isCircuitOpen()) {
            if (log.isDebugEnabled()) {
                LoggingStandard.REDIS_CIRCUIT_SHORT_CIRCUIT
                        .apply(log.atDebug(), Outcome.FAILURE)
                        .addKeyValue(Field.LABEL_OPERATION, "read")
                        .addKeyValue(Field.LABEL_REDIS_ACTION, actionName)
                        .log("Redis circuit open, fast-failing read");
            }
            return fallbackValue;
        }
        try {
            T result = action.get();
            recordSuccess();
            return result;
        } catch (Exception e) {
            recordFailure(actionName, e);
            LoggingStandard.REDIS_READ_FAILED
                    .apply(log.atError(), Outcome.FAILURE)
                    .addKeyValue(Field.LABEL_REDIS_ACTION, actionName)
                    .setCause(e)
                    .log("Redis read failed");
            return fallbackValue;
        }
    }

    /**
     * Guard for cache-population / update WRITE operations.
     * Failures are NOT queued to RetryManager to prevent stale cache overwrite or resurrection.
     */
    public void safeWrite(Runnable action, String actionName) {
        if (isCircuitOpen()) {
            if (log.isDebugEnabled()) {
                LoggingStandard.REDIS_CIRCUIT_SHORT_CIRCUIT
                        .apply(log.atDebug(), Outcome.FAILURE)
                        .addKeyValue(Field.LABEL_OPERATION, "write")
                        .addKeyValue(Field.LABEL_REDIS_ACTION, actionName)
                        .log("Redis circuit open, skipping cache write");
            }
            return;
        }
        try {
            action.run();
            recordSuccess();
            if (log.isDebugEnabled()) {
                LoggingStandard.REDIS_WRITE_SUCCEEDED
                        .apply(log.atDebug(), Outcome.SUCCESS)
                        .addKeyValue(Field.LABEL_REDIS_ACTION, actionName)
                        .log("Redis write succeeded");
            }
        } catch (Exception e) {
            recordFailure(actionName, e);
            LoggingStandard.REDIS_WRITE_FAILED
                    .apply(log.atWarn(), Outcome.FAILURE)
                    .addKeyValue(Field.LABEL_REDIS_ACTION, actionName)
                    .addKeyValue(Field.LABEL_REASON, e.getMessage())
                    .log("Redis write failed, skipping stale retry");
        }
    }

    /**
     * Guard for cache INVALIDATION / DELETE operations (DEL, SREM, ZREM, HDEL).
     * Delegated to RetryManager on failure or open circuit so stale keys are evicted upon recovery.
     */
    public void safeInvalidate(Runnable action, String actionName) {
        if (isCircuitOpen()) {
            LoggingStandard.REDIS_INVALIDATE_FAILED
                    .apply(log.atWarn(), Outcome.FAILURE)
                    .addKeyValue(Field.LABEL_REDIS_ACTION, actionName)
                    .addKeyValue(Field.LABEL_REASON, "circuit_open")
                    .log("Redis circuit open during invalidation, delegating to retry manager");
            redisRetryManager.execute(action);
            return;
        }
        try {
            action.run();
            recordSuccess();
            if (log.isDebugEnabled()) {
                LoggingStandard.REDIS_INVALIDATE_SUCCEEDED
                        .apply(log.atDebug(), Outcome.SUCCESS)
                        .addKeyValue(Field.LABEL_REDIS_ACTION, actionName)
                        .log("Redis invalidation succeeded");
            }
        } catch (Exception e) {
            recordFailure(actionName, e);
            LoggingStandard.REDIS_INVALIDATE_FAILED
                    .apply(log.atWarn(), Outcome.FAILURE)
                    .addKeyValue(Field.LABEL_REDIS_ACTION, actionName)
                    .addKeyValue(Field.LABEL_REASON, e.getMessage())
                    .log("Redis invalidation failed, delegating to retry manager");
            redisRetryManager.execute(action);
        }
    }
}
