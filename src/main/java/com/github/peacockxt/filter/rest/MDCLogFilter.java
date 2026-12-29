package com.github.peacockxt.filter.rest;

import com.github.peacockxt.infrastructure.constants.LoggingStandard;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Field;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.MdcKey;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Outcome;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

@Component
@Order(1)
@Slf4j
public class MDCLogFilter extends OncePerRequestFilter {

    private static final String TRACE_ID_HEADER = "X-Trace-Id";
    private static final String USER_ID_HEADER = "X-User-Id";
    private static final long SLOW_REQUEST_THRESHOLD_NANOS = 500_000_000L; // 500 ms

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {

        String uri = request.getRequestURI();
        if (isExcludedFromAccessLog(uri)) {
            filterChain.doFilter(request, response);
            return;
        }

        // 1. Reuse trace ID from APISIX/BFF or generate a new UUID
        String traceId = request.getHeader(TRACE_ID_HEADER);
        if (traceId == null || traceId.isBlank()) {
            traceId = UUID.randomUUID().toString();
        }
        String userId = request.getHeader(USER_ID_HEADER);
        String method = request.getMethod();
        long startNanos = System.nanoTime();

        try {
            // 2. Populate canonical ECS MDC keys
            MDC.put(MdcKey.TRACE_ID, traceId);
            if (userId != null && !userId.isBlank()) {
                MDC.put(MdcKey.USER_ID, userId);
            }
            MDC.put(MdcKey.HTTP_METHOD, method);
            MDC.put(MdcKey.URL_PATH, uri);

            // 3. Echo trace ID back to clients for error correlation
            response.addHeader(TRACE_ID_HEADER, traceId);

            // 4. Proceed down the filter chain
            filterChain.doFilter(request, response);

        } finally {
            // 5. Log lean HTTP completion summary before clearing MDC
            logRequestCompletion(method, response.getStatus(), System.nanoTime() - startNanos);

            // 6. CRITICAL: Clear MDC so pooled servlet/virtual threads never leak stale context
            MDC.clear();
        }
    }

    private void logRequestCompletion(String method, int status, long durationNanos) {
        if (status >= 400) {
            emitCompletion(log.atWarn(), Outcome.FAILURE, status, durationNanos);
        } else if (durationNanos >= SLOW_REQUEST_THRESHOLD_NANOS || isMutatingMethod(method)) {
            emitCompletion(log.atInfo(), Outcome.SUCCESS, status, durationNanos);
        } else if (log.isDebugEnabled()) {
            emitCompletion(log.atDebug(), Outcome.SUCCESS, status, durationNanos);
        }
    }

    private void emitCompletion(LoggingEventBuilder builder, Outcome outcome, int status, long durationNanos) {
        LoggingStandard.HTTP_REQUEST_COMPLETED
                .apply(builder, outcome)
                .addKeyValue(Field.HTTP_STATUS_CODE, status)
                .addKeyValue(Field.EVENT_DURATION, durationNanos)
                .log("HTTP request completed");
    }

    private static boolean isExcludedFromAccessLog(String uri) {
        return uri.startsWith("/actuator/")
                || uri.startsWith("/swagger-ui")
                || uri.startsWith("/v3/api-docs");
    }

    private static boolean isMutatingMethod(String method) {
        return "POST".equals(method)
                || "PUT".equals(method)
                || "DELETE".equals(method)
                || "PATCH".equals(method);
    }
}
