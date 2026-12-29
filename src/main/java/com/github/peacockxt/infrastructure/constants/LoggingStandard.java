package com.github.peacockxt.infrastructure.constants;

import org.slf4j.spi.LoggingEventBuilder;

import java.util.concurrent.TimeUnit;

/**
 * Canonical Elastic Common Schema (ECS 8.11) registry for PeacockXTR logging.
 *
 * <p>Centralizes all MDC keys, {@code event.action}, {@code event.category}, {@code event.outcome},
 * and {@code labels.*} field names so Kibana searches remain consistent and Elasticsearch avoids
 * root-level mapping conflicts on constrained heaps.</p>
 */
public enum LoggingStandard {

    // System lifecycle
    APP_STARTED("app.started", Category.PROCESS, Component.SYSTEM),

    // HTTP & Idempotency
    HTTP_REQUEST_COMPLETED("http.request.completed", Category.WEB, Component.HTTP),
    API_ERROR_APP("api.error.application", Category.WEB, Component.HTTP),
    API_ERROR_VALIDATION("api.error.validation", Category.WEB, Component.HTTP),
    API_ERROR_CONFLICT("api.error.conflict", Category.WEB, Component.HTTP),
    API_ERROR_DATABASE("api.error.database", Category.DATABASE, Component.HTTP),
    API_ERROR_UNEXPECTED("api.error.unexpected", Category.PROCESS, Component.HTTP),
    IDEMPOTENCY_PERSISTED("idempotency.status.persisted", Category.WEB, Component.IDEMPOTENCY),
    IDEMPOTENCY_DELETED("idempotency.key.deleted", Category.WEB, Component.IDEMPOTENCY),

    // Auth & OAuth2
    OAUTH2_TOKEN_REJECTED("oauth2.token.rejected", Category.AUTHENTICATION, Component.OAUTH2),
    OAUTH2_JWKS_ERROR("oauth2.jwks.failed", Category.NETWORK, Component.OAUTH2),
    OAUTH2_PROVISION_RACE("oauth2.provision.race", Category.AUTHENTICATION, Component.OAUTH2),

    // Domain controllers & services
    USER_READ("user.read", Category.WEB, Component.USER),
    USER_BATCH_READ("user.batch_read", Category.WEB, Component.USER),
    PRIVATE_SESSION_READ("private_session.read", Category.WEB, Component.PRIVATE_SESSION),
    PRIVATE_SESSION_CREATED("private_session.created", Category.PROCESS, Component.PRIVATE_SESSION),
    DIRECT_MESSAGE_READ("direct_message.read", Category.WEB, Component.DIRECT_MESSAGE),
    MESSAGE_PERSISTED("message.persisted", Category.DATABASE, Component.MESSAGE),

    // Redis & Retry resilience
    REDIS_CIRCUIT_OPENED("redis.circuit.opened", Category.DATABASE, Component.REDIS),
    REDIS_CIRCUIT_SHORT_CIRCUIT("redis.circuit.short_circuit", Category.DATABASE, Component.REDIS),
    REDIS_READ_FAILED("redis.read.failed", Category.DATABASE, Component.REDIS),
    REDIS_WRITE_SUCCEEDED("redis.write.succeeded", Category.DATABASE, Component.REDIS),
    REDIS_WRITE_FAILED("redis.write.failed", Category.DATABASE, Component.REDIS),
    REDIS_INVALIDATE_SUCCEEDED("redis.invalidate.succeeded", Category.DATABASE, Component.REDIS),
    REDIS_INVALIDATE_FAILED("redis.invalidate.failed", Category.DATABASE, Component.REDIS),
    REDIS_RETRY_ENQUEUED("redis.retry.enqueued", Category.PROCESS, Component.REDIS_RETRY),
    REDIS_RETRY_SUCCEEDED("redis.retry.succeeded", Category.PROCESS, Component.REDIS_RETRY),
    REDIS_RETRY_EXHAUSTED("redis.retry.exhausted", Category.PROCESS, Component.REDIS_RETRY),
    REDIS_RETRY_QUEUE_FULL("redis.retry.queue_full", Category.PROCESS, Component.REDIS_RETRY),

    // Security Tickets (fail-closed)
    TICKET_WS_ISSUED("ticket.ws.issued", Category.AUTHENTICATION, Component.TICKET),
    TICKET_WS_MALFORMED("ticket.ws.malformed", Category.AUTHENTICATION, Component.TICKET),
    TICKET_UPLOAD_CORRUPTED("ticket.upload.corrupted", Category.FILE, Component.TICKET),

    // WebSocket & RabbitMQ
    WS_HANDSHAKE_ACCEPTED("ws.handshake.accepted", Category.NETWORK, Component.WEBSOCKET),
    WS_HANDSHAKE_REJECTED("ws.handshake.rejected", Category.AUTHENTICATION, Component.WEBSOCKET),
    WS_COMMAND_REJECTED("ws.command.rejected", Category.AUTHORIZATION, Component.WEBSOCKET),
    WS_RATE_LIMITED("ws.rate_limit.exceeded", Category.NETWORK, Component.WEBSOCKET),
    WS_SUBSCRIBE_REJECTED("ws.subscribe.rejected", Category.AUTHORIZATION, Component.WEBSOCKET),
    MQ_BINDING_ADDED("mq.binding.added", Category.NETWORK, Component.RABBITMQ),
    MQ_BINDING_REMOVED("mq.binding.removed", Category.NETWORK, Component.RABBITMQ),
    MQ_BINDING_COUNT_UPDATED("mq.binding.count_updated", Category.NETWORK, Component.RABBITMQ),
    MQ_BINDING_REMOVE_FAILED("mq.binding.remove_failed", Category.NETWORK, Component.RABBITMQ),
    MQ_EVENT_PUBLISHED("mq.event.published", Category.NETWORK, Component.RABBITMQ),

    // Object Storage & MinIO Webhook
    STORAGE_WEBHOOK_REJECTED("storage.webhook.rejected", Category.AUTHENTICATION, Component.WEBHOOK),
    STORAGE_WEBHOOK_SKIPPED("storage.webhook.skipped", Category.FILE, Component.WEBHOOK),
    STORAGE_WEBHOOK_DUPLICATE("storage.webhook.duplicate", Category.FILE, Component.WEBHOOK),
    STORAGE_WEBHOOK_COMPENSATED("storage.webhook.compensated", Category.FILE, Component.WEBHOOK),
    STORAGE_DOWNLOAD_URL_FAILED("storage.download_url.failed", Category.FILE, Component.STORAGE),
    STORAGE_OBJECT_DELETED("storage.object.deleted", Category.FILE, Component.STORAGE),
    STORAGE_OBJECT_DELETE_FAILED("storage.object.delete_failed", Category.FILE, Component.STORAGE),
    STORAGE_POST_COMMIT_FAILED("storage.post_commit.failed", Category.PROCESS, Component.STORAGE);

    private final String action;
    private final Category category;
    private final Component component;

    LoggingStandard(String action, Category category, Component component) {
        this.action = action;
        this.category = category;
        this.component = component;
    }

    public String action() {
        return action;
    }

    public Category category() {
        return category;
    }

    public Component component() {
        return component;
    }

    /**
     * Attaches canonical ECS metadata ({@code event.action}, {@code event.category}, {@code event.outcome},
     * {@code labels.component}) to an SLF4J 2.x fluent {@link LoggingEventBuilder}.
     */
    public LoggingEventBuilder apply(LoggingEventBuilder builder, Outcome outcome) {
        return builder
                .addKeyValue(Field.EVENT_ACTION, action)
                .addKeyValue(Field.EVENT_CATEGORY, category.value())
                .addKeyValue(Field.EVENT_OUTCOME, outcome.value())
                .addKeyValue(Field.LABEL_COMPONENT, component.value());
    }

    public static long millisToNanos(long durationMs) {
        return TimeUnit.MILLISECONDS.toNanos(Math.max(0L, durationMs));
    }

    public enum Category {
        AUTHENTICATION("authentication"),
        AUTHORIZATION("authorization"),
        DATABASE("database"),
        FILE("file"),
        NETWORK("network"),
        PROCESS("process"),
        WEB("web");

        private final String value;

        Category(String value) {
            this.value = value;
        }

        public String value() {
            return value;
        }
    }

    public enum Outcome {
        SUCCESS("success"),
        FAILURE("failure"),
        UNKNOWN("unknown");

        private final String value;

        Outcome(String value) {
            this.value = value;
        }

        public String value() {
            return value;
        }
    }

    public enum Component {
        DIRECT_MESSAGE("direct_message"),
        HTTP("http"),
        IDEMPOTENCY("idempotency"),
        MESSAGE("message"),
        OAUTH2("oauth2"),
        PRIVATE_SESSION("private_session"),
        RABBITMQ("rabbitmq"),
        REDIS("redis"),
        REDIS_RETRY("redis_retry"),
        STORAGE("storage"),
        SYSTEM("system"),
        TICKET("ticket"),
        USER("user"),
        WEBHOOK("webhook"),
        WEBSOCKET("websocket");

        private final String value;

        Component(String value) {
            this.value = value;
        }

        public String value() {
            return value;
        }
    }

    public static final class MdcKey {
        private MdcKey() {
        }

        public static final String TRACE_ID = "trace.id";
        public static final String USER_ID = "user.id";
        public static final String HTTP_METHOD = "http.request.method";
        public static final String URL_PATH = "url.path";
    }

    public static final class Field {
        private Field() {
        }

        // Official ECS 8.11 leaf fields
        public static final String EVENT_ACTION = "event.action";
        public static final String EVENT_CATEGORY = "event.category";
        public static final String EVENT_OUTCOME = "event.outcome";
        public static final String EVENT_DURATION = "event.duration";
        public static final String HTTP_STATUS_CODE = "http.response.status_code";

        // Safe application-specific ECS labels namespace (prevents root-level mapping conflicts)
        public static final String LABEL_COMPONENT = "labels.component";
        public static final String LABEL_REASON = "labels.reason";
        public static final String LABEL_ERROR_CODE = "labels.error_code";
        public static final String LABEL_OPERATION = "labels.operation";
        public static final String LABEL_PROVIDER = "labels.provider";
        public static final String LABEL_PROVIDER_USER_ID = "labels.provider_user_id";
        public static final String LABEL_REDIS_ACTION = "labels.redis_action";
        public static final String LABEL_FAILURE_COUNT = "labels.failure_count";
        public static final String LABEL_OPEN_WINDOW_MS = "labels.open_window_ms";
        public static final String LABEL_RETRY_COUNT = "labels.retry_count";
        public static final String LABEL_QUEUE_CAPACITY = "labels.queue_capacity";
        public static final String LABEL_ROUTING_KEY = "labels.routing_key";
        public static final String LABEL_SUBSCRIBER_COUNT = "labels.subscriber_count";
        public static final String LABEL_EVENT_TYPE = "labels.event_type";
        public static final String LABEL_BUCKET = "labels.bucket";
        public static final String LABEL_OBJECT_KEY = "labels.object_key";
        public static final String LABEL_TICKET_ID = "labels.ticket_id";
        public static final String LABEL_TICKET_TYPE = "labels.ticket_type";
        public static final String LABEL_UPLOAD_TYPE = "labels.upload_type";
        public static final String LABEL_EXPECTED_BUCKET = "labels.expected_bucket";
        public static final String LABEL_EXPECTED_KEY = "labels.expected_key";
        public static final String LABEL_EXPECTED_TYPE = "labels.expected_type";
        public static final String LABEL_DESTINATION = "labels.destination";
        public static final String LABEL_EXPECTED_DESTINATION = "labels.expected_destination";
        public static final String LABEL_STOMP_COMMAND = "labels.stomp_command";
        public static final String LABEL_WS_SESSION_ID = "labels.ws_session_id";
        public static final String LABEL_TTL_SECONDS = "labels.ttl_seconds";
        public static final String LABEL_TARGET_USER_ID = "labels.target_user_id";
        public static final String LABEL_PEER_USER_ID = "labels.peer_user_id";
        public static final String LABEL_SESSION_ID = "labels.session_id";
        public static final String LABEL_MESSAGE_ID = "labels.message_id";
        public static final String LABEL_TEAM_ID = "labels.team_id";
        public static final String LABEL_BATCH_SIZE = "labels.batch_size";
        public static final String LABEL_RESULT_COUNT = "labels.result_count";
        public static final String LABEL_IK_KEY = "labels.idempotency_key_ref";
        public static final String LABEL_MINIO_EVENT_NAME = "labels.minio_event_name";
    }
}
