package com.github.peacockxt.filter.rest;

import com.github.peacockxt.annotation.Idempotent;
import com.github.peacockxt.infrastructure.cache.TicketRedisStore;
import com.github.peacockxt.infrastructure.constants.LoggingStandard;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Field;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Outcome;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

@Component
@RequiredArgsConstructor
@Slf4j
public class IdempotencyInterceptor implements HandlerInterceptor {

    private static final String IDEMPOTENCY_HEADER = "X-Idempotency-Key";
    private static final String USER_ID_HEADER = "X-User-Id";
    private static final String STATUS_STARTED = "STARTED";
    private static final String REDIS_IK_ATTRIBUTE = "REDIS_IK_KEY";

    private final TicketRedisStore ticketRedisStore;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        if (!(handler instanceof HandlerMethod handlerMethod)) {
            return true;
        }

        if (!handlerMethod.getMethod().isAnnotationPresent(Idempotent.class)) {
            return true;
        }

        String idempotencyKey = request.getHeader(IDEMPOTENCY_HEADER);
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            response.getWriter().write("Missing X-Idempotency-Key header");
            return false;
        }

        String userId = request.getHeader(USER_ID_HEADER);
        if (userId == null || userId.isBlank()) {
            response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            response.getWriter().write("Missing X-UserId header");
            return false;
        }

        String url = request.getRequestURI();
        String method = request.getMethod();
        String ikKey = ticketRedisStore.buildIdempotencyKey(userId, method, url, idempotencyKey);

        boolean acquired = ticketRedisStore.acquireIdempotencyLock(ikKey, STATUS_STARTED);

        if (!acquired) {
            String cachedStatus = ticketRedisStore.findIdempotencyStatus(ikKey);

            if (STATUS_STARTED.equals(cachedStatus)) {
                response.setStatus(HttpServletResponse.SC_CONFLICT);
                response.getWriter().write("Request is already in progress");
                return false;
            } else if (cachedStatus != null) {
                response.setStatus(Integer.parseInt(cachedStatus));
                return false;
            }
        }

        request.setAttribute(REDIS_IK_ATTRIBUTE, ikKey);
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        String ikKey = (String) request.getAttribute(REDIS_IK_ATTRIBUTE);
        if (ikKey != null) {
            if (ex != null || response.getStatus() >= 400) {
                ticketRedisStore.deleteIdempotencyLog(ikKey);
                if (log.isDebugEnabled()) {
                    LoggingStandard.IDEMPOTENCY_DELETED
                            .apply(log.atDebug(), Outcome.SUCCESS)
                            .addKeyValue(Field.LABEL_IK_KEY, ikKey)
                            .addKeyValue(Field.LABEL_REASON, ex != null ? "exception" : "http_error")
                            .log("Deleted idempotency key after request failure");
                }
            } else {
                String finalStatus = String.valueOf(response.getStatus());
                ticketRedisStore.saveIdempotencyStatus(ikKey, finalStatus);
                if (log.isDebugEnabled()) {
                    LoggingStandard.IDEMPOTENCY_PERSISTED
                            .apply(log.atDebug(), Outcome.SUCCESS)
                            .addKeyValue(Field.LABEL_IK_KEY, ikKey)
                            .addKeyValue(Field.HTTP_STATUS_CODE, response.getStatus())
                            .log("Persisted idempotency key status");
                }
            }
        }
    }
}
