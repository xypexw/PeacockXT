# Module: WebSocket Gateway & Realtime Data Flow (`websocket`)

> **Scope:** Read-only STOMP-over-WebSocket realtime delivery architecture, single-use 30s ticket issuance (`POST /api/v1/ws-ticket`), 4-step HTTP upgrade handshake authorization (`GETDEL` + `AccessGuard`), strict single-destination session pinning, lock-free CAS GCRA inbound rate limiting (`1 frame / 3s`, burst `6`), dynamic reference-counted RabbitMQ backplane bindings (`the.direct.exchange` -> per-node `AnonymousQueue`), multi-node server-pub fan-out, and AsyncAPI 3.0.0 contract ([Docs/asyncapi.yaml](../asyncapi.yaml)).

| Layer | Class | Responsibility |
| :--- | :--- | :--- |
| Ticket Controller | `controller/WsTicketController.java` | Validates active caller via `AccessGuard.requireActiveCaller(userId)` and issues single-use UUID tickets (`POST /api/v1/ws-ticket`, 30s TTL) |
| WebSocket Config | `configuration/WebSocketConfig.java` | Exposes `/ws` & `/ws-sockjs`, enables SimpleBroker (`/topic`, `/queue`) with symmetric 15s heartbeats (`wsHeartbeatTaskScheduler`), configures transport caps & inbound interceptor |
| Handshake Gatekeeper | `filter/websocket/WsTicketHandshakeInterceptor.java` | Executes 4-step HTTP upgrade pipeline: fail-fast query validation -> atomic `GETDEL` ticket consumption -> RBAC/ABAC check -> session attribute seeding (`WS_USER_ID`, `WS_DESTINATION`, `WS_RATE_LIMIT`) |
| Security Adapter | `filter/websocket/WebSocketSecurityService.java` | Maps `USER`, `TEAM`, `CHANNEL`, `POST`, and `PRIVATE_SESSION` checks onto `AccessGuard` (converting any `AppException` to `false` -> `403 Forbidden`) |
| STOMP Interceptor | `filter/websocket/WebSocketBindingInterceptor.java` | Enforces read-only command whitelist, lock-free CAS GCRA rate limiter (frames & heartbeats), destination pinning check, `activeBindings` tracking, and `SessionDisconnectEvent` cleanup |
| RabbitMQ Config | `configuration/RabbitMQDirectConfig.java` | Declares `DirectExchange("the.direct.exchange")`, per-node ephemeral `AnonymousQueue` (`nodeQueue`), and `Jackson2JsonMessageConverter` |
| Event Dispatcher | `infrastructure/messagequeue/LocalEventDispatcher.java` | Publishes `InternalEvent<T>` to `the.direct.exchange` strictly inside `TransactionSynchronization.afterCommit()` when a DB transaction is active |
| Dynamic Binder | `infrastructure/messagequeue/DynamicBindingInstaller.java` | Maintains thread-safe ref-counted `ConcurrentHashMap<String, Integer> subscriptionCounts` to `declareBinding` on `0 -> 1` and `removeBinding` on `1 -> 0` |
| Backplane Listener | `infrastructure/messagequeue/DirectMessageListener.java` | Consumes `#{nodeQueue.name}` (`@RabbitListener`), wraps `InternalEvent` in `SocketEvent(eventType, Instant.now(), payload)`, pushes via `SimpMessagingTemplate` |
| Ticket Store | `infrastructure/cache/TicketRedisStore.java` | Fail-closed Redis store implementing `saveWsTicket` (`SETEX` 30s) and atomic `consumeWsTicket` (`GETDEL`) |
| Constants & Envelopes | `WebsocketDestination.java`, `RealtimeEvent.java`, `InternalEvent.java`, `SocketEvent.java` | Canonical destination/routing-key patterns, 23 event names, internal MQ envelope, and outbound STOMP wire envelope |
| AsyncAPI Spec | [Docs/asyncapi.yaml](../asyncapi.yaml) *(mirrored in `resources/static/asyncapi.yaml`)* | Authoritative AsyncAPI `3.0.0` contract documenting all 5 channels, 23 active events, payload DTO schemas, and Jackson quirks |

---

## 1. Overview & Actors

The WebSocket Gateway provides horizontally scalable, low-latency realtime event delivery across all PeacockXTR backend nodes using a **strictly read-only Server-Pub** model: clients never transmit business mutations over WebSocket (`SEND`, `ACK`, and transactions are hard-blocked). Every state mutation enters through REST APIs, commits in MySQL, broadcasts through a RabbitMQ `DirectExchange` (`the.direct.exchange`) to every node with at least one active local subscriber for that routing key, and pushes down to subscribed STOMP clients wrapped in `SocketEvent<T>`.

**Allowed Actors:**
- **Active Authenticated Users (`UserStatus` NOT blocked):** May request single-use WebSocket tickets via `POST /api/v1/ws-ticket` and establish `USER` connections to their own `/topic/user.{userId}` channel.
- **Active Team Members (all roles `OWNER`, `ADMIN`, `LEADER`, `MEMBER`, `READER` with `ACTIVE` membership):** May upgrade WebSocket connections targeting `TEAM`, `CHANNEL`, or `POST` destinations belonging to their active team (`READER` is permitted because WebSocket channels are strictly read-only).
- **Active Private Session Participants (`connectorId` or `receiverId`):** May upgrade WebSocket connections targeting `PRIVATE_SESSION` (`/topic/session.{sessionId}`).
- **Automated System Actors:**
  - **Spring `wsHeartbeatTaskScheduler` (`poolSize = 2`):** Sends and monitors symmetric `15,000 ms` STOMP broker heartbeats.
  - **RabbitMQ Broker & `DirectMessageListener` (`prefetch = 10`, `acknowledge-mode = auto`):** Routes committed `InternalEvent`s from publishing nodes to every node whose ephemeral `AnonymousQueue` holds an active binding for the destination routing key.
  - **APISIX API Gateway:** Authenticates `POST /api/v1/ws-ticket` (injecting trusted `X-User-Id`) and proxies `/ws` and `/ws-sockjs` with `enable_websocket: true` and `chash` affinity.

### REST, WebSocket & STOMP Entry-Point Inventory

| Method / Protocol | Path / Frame | `@Idempotent` | Required Headers / Query Params | Allowed Actors | Request & Constraints | Success Response |
| :--- | :--- | :---: | :--- | :--- | :--- | :--- |
| `POST` (REST) | `/api/v1/ws-ticket` | No | `X-User-Id` (`Long`, injected by APISIX after Bearer JWT check) | Active Caller (`AccessGuard.requireActiveCaller`) | Empty body | `200 OK` -> `{ "ticket": "<uuid>", "expiresInSeconds": 30 }` |
| `GET` (WS Upgrade) | `/ws` | No *(single-use `GETDEL`)* | Query: `ticket` (required), `destination` (`TEAM`/`CHANNEL`/`POST`/`PRIVATE_SESSION`/`USER`), `targetId` (required `Long` unless `destination=USER`) | Ticket owner authorized for `(destination, targetId)` | `allowedOriginPatterns = "*"`; fail-fast param check runs **before** consuming ticket | `101 Switching Protocols` |
| `GET` (SockJS) | `/ws-sockjs` | No *(single-use `GETDEL`)* | Same query params as `/ws` | Same as `/ws` | SockJS fallback with `heartbeatTime = 15,000 ms`, `allowedOriginPatterns = "*"` | `101 Switching Protocols` / SockJS transport |
| `STOMP` (Inbound) | `CONNECT` / `STOMP` | — | Must arrive within `15,000 ms` (`timeToFirstMessage`) | Upgraded WebSocket Session | Max frame `4 KB`; consumes 1 GCRA token | STOMP `CONNECTED` (heartbeat `15000,15000`) |
| `STOMP` (Inbound) | `SUBSCRIBE` | Idempotent per `sessionId` | Header `destination` MUST exactly equal handshake `WS_DESTINATION` | Connected STOMP Session | Max frame `4 KB`; consumes 1 GCRA token; installs dynamic RabbitMQ binding | Subscription registered (receives `MESSAGE` frames) |
| `STOMP` (Inbound) | `UNSUBSCRIBE` / `DISCONNECT` / `HEARTBEAT` | — | Standard STOMP headers (or `\n` for heartbeat) | Connected STOMP Session | `HEARTBEAT` is GCRA rate-limited; `DISCONNECT` is **always** allowed unconditionally | Cleanly decrements/unbinds RabbitMQ routing key |

---

## 2. States, Roles & Glossary

### Destinations, Authorization Rules & STOMP Command Matrix

| Category | Value | Resolved Pattern / Behavior | Enforcement Class |
| :--- | :--- | :--- | :--- |
| Destination `TEAM` | `WebsocketDestination.TEAM` | `/topic/team.{teamId}` (`targetId` required) — Team, Channel, Post, Event, and Custom Emoji events | `WebSocketSecurityService.teamAuthorized` -> `AccessGuard.requireTeamMember` |
| Destination `CHANNEL` | `WebsocketDestination.CHANNEL` | `/topic/channel.{channelId}` (`targetId` required) — Channel Message events (`CREATE`/`UPDATE`/`DELETE_MESSAGE`) | `WebSocketSecurityService.channelAuthorized` -> `AccessGuard.requireChannelAccess(..., requireWrite=false)` |
| Destination `POST` | `WebsocketDestination.POST` | `/topic/post.{postId}` (`targetId` required) — Post Comment events (`CREATE`/`UPDATE`/`DELETE_COMMENT`) | `WebSocketSecurityService.postAuthorized` -> `AccessGuard.requirePostAccess(..., requireWrite=false)` |
| Destination `PRIVATE_SESSION` | `WebsocketDestination.PRIVATE_SESSION` | `/topic/session.{sessionId}` (`targetId` required) — Direct Message events (`CREATE`/`UPDATE`/`DELETED_PRIVATE_MESSAGE`) | `WebSocketSecurityService.privateSessionAuthorized` -> `AccessGuard.requireSessionParticipant` |
| Destination `USER` | `WebsocketDestination.USER` | `/topic/user.{userId}` (`targetId` ignored; bound to authenticated `WS_USER_ID`) — Reserved personal notification topic *(no active backend publisher yet)* | `WebSocketSecurityService.userAuthorized` -> `AccessGuard.requireActiveCaller` |
| Allowed STOMP Commands | `CONNECT`, `STOMP`, `SUBSCRIBE`, `UNSUBSCRIBE`, `DISCONNECT` | Permitted on `clientInboundChannel` (all except `DISCONNECT` pass through GCRA) | `WebSocketBindingInterceptor.ALLOWED_COMMANDS` |
| Blocked STOMP Commands | `SEND`, `ACK`, `NACK`, `BEGIN`, `COMMIT`, `ABORT`, etc. | Hard-rejected with `MessageDeliveryException("Read-only WebSocket: command not allowed")` -> STOMP `ERROR` + disconnect | `WebSocketBindingInterceptor.preSend` |

### WebSocket Connection, STOMP Subscription & RabbitMQ Ref-Count Lifecycle

```mermaid
stateDiagram-v2
    [*] --> Unauthenticated: Client has Bearer JWT
    Unauthenticated --> TicketIssued: POST /api/v1/ws-ticket (SET WS_TICKET TTL 30s)
    TicketIssued --> TicketExpired: 30s TTL elapses without upgrade
    TicketExpired --> [*]

    TicketIssued --> HandshakeRejected: Bad params (400/401, ticket kept) OR invalid ticket (401) OR RBAC fail (403)
    HandshakeRejected --> [*]

    TicketIssued --> Upgraded_AwaitingConnect: 4-step handshake passes -> 101 Switching Protocols
    note right of Upgraded_AwaitingConnect
        Session attributes seeded:
        WS_USER_ID, WS_DESTINATION, WS_RATE_LIMIT = AtomicLong(0)
        Must send CONNECT/STOMP within 15s (timeToFirstMessage).
    end note

    Upgraded_AwaitingConnect --> Disconnected_Closed: 15s idle zombie timeout expires
    Upgraded_AwaitingConnect --> Connected_Unbound: CONNECT / STOMP accepted (GCRA OK) -> CONNECTED

    Connected_Unbound --> Subscribed_Bound: SUBSCRIBE matches WS_DESTINATION
    note right of Subscribed_Bound
        activeBindings.putIfAbsent(sessionId, dest)
        DynamicBindingInstaller ref-count:
        0 -> 1 calls amqpAdmin.declareBinding(nodeQueue -> the.direct.exchange, dest)
        n -> n+1 increments in-memory count only
    end note

    Subscribed_Bound --> Connected_Unbound: UNSUBSCRIBE -> unbind(sessionId) (ref-count n -> n-1; 1 -> 0 removes AMQP binding)
    Subscribed_Bound --> Terminated_Error: Disallowed command, wrong destination, GCRA flood, >4KB frame, >512KB buffer, or >10s send timeout
    Connected_Unbound --> Terminated_Error: Disallowed command, wrong SUBSCRIBE destination, or GCRA flood

    Subscribed_Bound --> Disconnected_Closed: DISCONNECT or TCP drop -> SessionDisconnectEvent -> unbind(sessionId)
    Connected_Unbound --> Disconnected_Closed: DISCONNECT or TCP drop
    Terminated_Error --> Disconnected_Closed: STOMP ERROR sent -> socket closed -> SessionDisconnectEvent -> unbind(sessionId)
    Disconnected_Closed --> [*]
```

### Redis Keyspace, RabbitMQ Topology, Wire Envelopes & Event Glossary

| Artifact / Component | Exact Pattern / Name | Type / Format | TTL / Configuration / Notes | Owner / Class |
| :--- | :--- | :--- | :--- | :--- |
| `RedisKey.WS_TICKET` | `peacockxt:ws_ticket:{ticket}` | Redis `VALUE` (plain string `"{userId}"`) | `30 seconds` TTL (no jitter); fail-closed (`stringRedisTemplate`), consumed atomically via `GETDEL` | `TicketRedisStore` |
| Session Attribute `WS_USER_ID` | `"WS_USER_ID"` | `Long` in `WebSocketSession.attributes` | Authenticated user ID resolved from `WS_TICKET` | `WsTicketHandshakeInterceptor` |
| Session Attribute `WS_DESTINATION` | `"WS_DESTINATION"` | `String` in `WebSocketSession.attributes` | Single permitted STOMP destination (e.g., `/topic/channel.765...`) | `WsTicketHandshakeInterceptor` |
| Session Attribute `WS_RATE_LIMIT` | `"WS_RATE_LIMIT"` | `AtomicLong` in `WebSocketSession.attributes` | GCRA `nextAllowed` epoch-ms timestamp; GC'd automatically on disconnect | `WsTicketHandshakeInterceptor`, `WebSocketBindingInterceptor` |
| RabbitMQ Exchange | `the.direct.exchange` | `DirectExchange` | Exact routing-key match against STOMP destination string | `RabbitMQDirectConfig` |
| RabbitMQ Node Queue | `nodeQueue` (`#{nodeQueue.name}`) | `AnonymousQueue` (non-durable, exclusive, auto-delete) | One ephemeral queue per backend node; auto-deleted on node shutdown; listener `acknowledge-mode=auto`, `prefetch=10` | `RabbitMQDirectConfig`, `DirectMessageListener` |
| `InternalEvent<T>` | MQ Payload DTO | `{ "eventType": String, "payload": T, "destination": String }` | Serialized via `Jackson2JsonMessageConverter` (`BlackbirdModule`, `JavaTimeModule`, ISO-8601 dates) | `dto/event/InternalEvent.java` |
| `SocketEvent<T>` | Outbound STOMP Frame Body | `{ "eventType": String, "timestamp": Instant (ISO-8601 UTC), "data": T }` | Full AsyncAPI `3.0.0` schema in [Docs/asyncapi.yaml](../asyncapi.yaml) | `dto/event/SocketEvent.java` |
| `RealtimeEvent` (23 Active Events) | `TEAM`: `CREATE/UPDATE/DELETE_TEAM`, `CREATE/UPDATE/DELETE_CHANNEL`, `CREATE/UPDATE/DELETE_POST`, `CREATE/DELETE_EVENT`, `CREATE/DELETE_EMOJI` (13); `CHANNEL`: `CREATE/UPDATE/DELETE_MESSAGE` (3); `POST`: `CREATE/UPDATE/DELETE_COMMENT` (3); `PRIVATE_SESSION`: `CREATE/UPDATE/DELETED_PRIVATE_MESSAGE` (3) | Enum strings (`RealtimeEvent.getEventName()`) | All payload DTOs use `@JsonInclude(NON_NULL)` and `ToStringSerializer` for Snowflake IDs **except `EventPayload`**, which emits raw `int64` IDs and explicit `null` fields | `RealtimeEvent.java`, [Docs/asyncapi.yaml](../asyncapi.yaml) |

---

## 3. Main Flows (Happy Paths)

### 3.1 Phase 1 — Single-Use Ticket Issuance & 4-Step HTTP Upgrade Handshake

```mermaid
sequenceDiagram
    participant C as Client
    participant GW as APISIX Gateway
    participant TC as WsTicketController
    participant AG as AccessGuard
    participant TR as TicketRedisStore (Redis)
    participant HI as WsTicketHandshakeInterceptor
    participant SEC as WebSocketSecurityService
    participant WS as WebSocket Transport

    C->>GW: 1. POST /api/v1/ws-ticket (+ Authorization: Bearer JWT)
    GW->>GW: Validate peacockxt:session:token:{jwt} -> inject X-User-Id
    GW->>TC: Forward POST /api/v1/ws-ticket (Header: X-User-Id)
    TC->>AG: requireActiveCaller(userId) [401 if invalid/missing, 403 if blocked]
    TC->>TR: saveWsTicket(uuid, userId) -> SET peacockxt:ws_ticket:{uuid} "{userId}" EX 30
    TC-->>C: 200 OK { ticket: "{uuid}", expiresInSeconds: 30 }

    C->>GW: 2. GET /ws?ticket={uuid}&destination=CHANNEL&targetId=765... (Upgrade: websocket)
    GW->>HI: Proxy upgrade (Route 2, enable_websocket: true) -> beforeHandshake()
    HI->>HI: Step 1 (Fail-Fast): Validate ticket non-blank, destination enum valid, targetId Long (if != USER)
    Note over HI,TR: Malformed query rejects 400/401 BEFORE calling Redis so ticket is not burned
    HI->>TR: Step 2: consumeWsTicket(ticket) -> Atomic GETDEL peacockxt:ws_ticket:{uuid}
    alt Null (expired, missing, replayed, or malformed value)
        HI-->>C: 401 Unauthorized (abort HTTP upgrade)
    end
    HI->>SEC: Step 3: isAuthorized(destType, userId, targetId) -> AccessGuard
    alt Returns false (AppException caught)
        HI-->>C: 403 Forbidden (abort HTTP upgrade)
    end
    HI->>HI: Step 4: Seed WS_USER_ID=userId, WS_DESTINATION=destType.getDestination(resolvedId), WS_RATE_LIMIT=AtomicLong(0)
    HI-->>WS: Return true -> 101 Switching Protocols
```

1. The client calls `POST /api/v1/ws-ticket` with its Bearer JWT; APISIX resolves the session and injects `X-User-Id`. `WsTicketController` verifies caller liveness via `AccessGuard.requireActiveCaller(userId)` and writes `WS_TICKET` (`30s` TTL) via `TicketRedisStore.saveWsTicket`.
2. Within `30` seconds, the client initiates an HTTP WebSocket upgrade to `/ws` (or `/ws-sockjs`) supplying `ticket`, `destination`, and `targetId` (omitted/ignored when `destination=USER`).
3. **Step 1 (Fail-Fast):** `WsTicketHandshakeInterceptor.beforeHandshake` validates query parameter syntax *before* contacting Redis so malformed client calls never burn a valid ticket.
4. **Step 2 (Atomic `GETDEL`):** `TicketRedisStore.consumeWsTicket` atomically reads and deletes `peacockxt:ws_ticket:{uuid}` in a single Redis round-trip, making replay attacks and concurrent races impossible.
5. **Step 3 (RBAC/ABAC):** `WebSocketSecurityService` delegates to `AccessGuard` (`requireTeamMember`, `requireChannelAccess(..., false)`, `requirePostAccess(..., false)`, `requireSessionParticipant`, or `requireActiveCaller`).
6. **Step 4 (Context Seeding):** The interceptor pins `WS_USER_ID`, the single permitted `WS_DESTINATION` string, and a fresh `AtomicLong(0)` GCRA clock into `WebSocketSession` attributes and completes `101 Switching Protocols`.

### 3.2 Phase 2 — STOMP Command Whitelist, Lock-Free GCRA & Dynamic RabbitMQ Binding

```mermaid
sequenceDiagram
    participant C as WebSocket Client
    participant INT as WebSocketBindingInterceptor
    participant DYN as DynamicBindingInstaller
    participant RMQ as RabbitMQ (the.direct.exchange)
    participant SB as Spring SimpleBroker (/topic, /queue)

    C->>INT: 1. CONNECT / STOMP (within 15s timeToFirstMessage, <= 4 KB)
    INT->>INT: Check ALLOWED_COMMANDS -> CAS GCRA (interval 3000ms, burst 18000ms)
    INT->>SB: Forward CONNECT
    SB-->>C: CONNECTED (heart-beat: 15000,15000)

    C->>INT: 2. SUBSCRIBE destination=/topic/channel.765...
    INT->>INT: Check ALLOWED_COMMANDS -> CAS GCRA
    INT->>INT: Verify destination.equals(attrs[WS_DESTINATION])
    alt activeBindings.putIfAbsent(sessionId, destination) == null
        INT->>DYN: subscribeToRoutingKey("/topic/channel.765...")
        opt ConcurrentHashMap subscriptionCounts 0 -> 1
            DYN->>RMQ: amqpAdmin.declareBinding(nodeQueue -> the.direct.exchange, key="/topic/channel.765...")
        end
    end
    INT->>SB: Forward SUBSCRIBE

    loop Periodic keepalive (every 15s)
        C->>INT: HEARTBEAT ("\n")
        INT->>INT: enforceRateLimit(accessor) [CAS GCRA] -> allow
    end

    C->>INT: 3. UNSUBSCRIBE or DISCONNECT (or abrupt TCP drop -> SessionDisconnectEvent)
    Note over INT: DISCONNECT always bypasses GCRA so cleanup never fails
    INT->>DYN: unbind(sessionId) -> activeBindings.remove -> unsubscribeFromRoutingKey(destination)
    opt ConcurrentHashMap subscriptionCounts 1 -> 0
        DYN->>RMQ: amqpAdmin.removeBinding(nodeQueue -> the.direct.exchange, key=destination)
    end
```

1. Within `15` seconds of HTTP upgrade (`timeToFirstMessage`), the client sends STOMP `CONNECT` or `STOMP`. `WebSocketBindingInterceptor.preSend` verifies the command against `ALLOWED_COMMANDS` and advances the lock-free `AtomicLong` GCRA state.
2. The client sends `SUBSCRIBE` targeting the exact `WS_DESTINATION` pinned during handshake. Any mismatch throws `MessageDeliveryException("Unauthorized destination")`.
3. `activeBindings.putIfAbsent(sessionId, destination)` makes repeated `SUBSCRIBE` frames on the same session idempotent. On the first subscription for `sessionId`, `DynamicBindingInstaller.subscribeToRoutingKey` atomically increments `subscriptionCounts`; only the `0 -> 1` transition issues `amqpAdmin.declareBinding` to RabbitMQ.
4. If `declareBinding` throws an exception, `handleSubscribe` rolls back `activeBindings.remove(sessionId, destination)` so no leaked binding entry remains.
5. Client heartbeats (`\n` -> `SimpMessageType.HEARTBEAT`) are also throttled through GCRA (`15s` nominal interval stays far below the `3s` GCRA floor), while `DISCONNECT` bypasses rate limiting unconditionally.
6. On `UNSUBSCRIBE` or Spring's `SessionDisconnectEvent`, `unbind(sessionId)` removes the session from `activeBindings` and decrements `subscriptionCounts`; when the last local subscriber leaves (`1 -> 0`), `amqpAdmin.removeBinding` detaches the routing key from `nodeQueue`.

### 3.3 Phase 3 — Multi-Node Server-Pub Event Fan-Out

```mermaid
flowchart LR
    REST["REST Mutation on Node A (@Transactional)"] --> MYSQL["MySQL Commit"]
    MYSQL -->|"TransactionSynchronization.afterCommit()"| DISP["LocalEventDispatcher.dispatchToRabbitMQ(InternalEvent)"]
    DISP -->|"routingKey = event.destination"| EX["RabbitMQ DirectExchange: the.direct.exchange"]
    EX -->|"Exact routingKey match (Node A ref-count > 0)"| QA["Node A AnonymousQueue (nodeQueue)"]
    EX -->|"Exact routingKey match (Node B ref-count > 0)"| QB["Node B AnonymousQueue (nodeQueue)"]
    EX -.->|"No binding (Node C ref-count == 0 -> Zero Traffic)"| QC["Node C (Silent)"]
    QA --> LA["Node A DirectMessageListener (@RabbitListener)"]
    QB --> LB["Node B DirectMessageListener (@RabbitListener)"]
    LA -->|"Wrap in SocketEvent(eventType, Instant.now(), data)"| SA["Node A SimpMessagingTemplate -> SimpleBroker -> Clients"]
    LB -->|"Wrap in SocketEvent(eventType, Instant.now(), data)"| SB["Node B SimpMessagingTemplate -> SimpleBroker -> Clients"]
```

1. A domain service on Node A mutates MySQL inside `@Transactional` and calls `localEventDispatcher.dispatchToRabbitMQ(internalEvent)`.
2. Because a transaction synchronization is active, `LocalEventDispatcher` defers publishing until `afterCommit()` (guaranteeing rolled-back transactions never leak phantom realtime events).
3. After commit, `RabbitTemplate.convertAndSend("the.direct.exchange", event.getDestination(), event)` publishes JSON-serialized `InternalEvent` to RabbitMQ.
4. RabbitMQ fans the message out exclusively to `AnonymousQueue` instances on nodes currently bound to `event.getDestination()` (nodes with zero local subscribers receive zero backplane traffic).
5. Each receiving node's `DirectMessageListener` (`@RabbitListener(queues = "#{nodeQueue.name}")`) wraps the payload into `SocketEvent` with a fresh UTC `Instant.now()` timestamp and dispatches it via `SimpMessagingTemplate.convertAndSend(event.getDestination(), socketEvent)`.
6. Spring's in-memory `SimpleBroker` delivers the STOMP `MESSAGE` frame to all locally connected clients subscribed to that destination.

### 3.4 Defense-in-Depth Thresholds & Quotas

| Mechanism | Component | Exact Configured Value | Behavior on Violation |
| :--- | :--- | :--- | :--- |
| **WS Ticket TTL & Single-Use** | `WsTicketController`, `TicketRedisStore`, `WsTicketHandshakeInterceptor` | `RedisKey.WS_TICKET` = `30s` TTL; atomic `GETDEL` | `401 Unauthorized` before upgrade |
| **Max Inbound Frame Size** | `WebSocketConfig.configureWebSocketTransport` | `4 * 1024` bytes (`4 KB`) | Transport aborts and closes WebSocket session |
| **Slow Consumer Send Buffer** | `WebSocketConfig.configureWebSocketTransport` | `512 * 1024` bytes (`512 KB`) | Transport drops slow consumer connection to protect JVM heap |
| **Slow Consumer Send Timeout** | `WebSocketConfig.configureWebSocketTransport` | `10_000 ms` (`10 seconds`) | Transport closes stalled socket |
| **Idle Zombie Timeout** | `WebSocketConfig.configureWebSocketTransport` | `15_000 ms` (`15 seconds` `timeToFirstMessage`) | Closes upgraded TCP socket if no `CONNECT`/`STOMP` arrives within `15s` |
| **Symmetric Heartbeat** | `WebSocketConfig.configureMessageBroker` + `registerStompEndpoints` | `[15_000L, 15_000L]` (`15s` client & server); `wsHeartbeatTaskScheduler` pool size `2` | Detects half-open dead TCP connections symmetrically |
| **Inbound Command Whitelist** | `WebSocketBindingInterceptor` | `CONNECT`, `STOMP`, `SUBSCRIBE`, `UNSUBSCRIBE`, `DISCONNECT` | `MessageDeliveryException("Read-only WebSocket: command not allowed")` -> STOMP `ERROR` + close |
| **Lock-Free CAS GCRA Rate Limit** | `WebSocketBindingInterceptor.enforceRateLimit` | `FRAME_INTERVAL_MS = 3_000 ms`, `MAX_BURST_MS = 18_000 ms` (`6` frames burst; covers frames & heartbeats) | `MessageDeliveryException("Too many frames")` -> STOMP `ERROR` + close |
| **RabbitMQ Listener Prefetch & Ack** | `application.properties`, `DirectMessageListener` | `prefetch = 10`, `acknowledge-mode = auto` | Caps in-flight broker deliveries per node consumer |

---

## 4. Business Rules

| Rule ID | Category | Rule Specification (Verified Directly from Source) | Enforcing Class |
| :--- | :--- | :--- | :--- |
| `BR-WS-01` | Ticket Issuance | `POST /api/v1/ws-ticket` MUST verify the caller is authenticated and non-blocked via `AccessGuard.requireActiveCaller(userId)` (`401`/`403`) before generating a `UUID` and persisting `WS_TICKET` (`30s` TTL) in fail-closed `TicketRedisStore`. | `WsTicketController`, `TicketRedisStore`, `AccessGuard` |
| `BR-WS-02` | Fail-Fast Pre-Check | During HTTP upgrade, `WsTicketHandshakeInterceptor.beforeHandshake` MUST validate `ticket` (non-blank -> `401`), `destination` (valid case-insensitive `WebsocketDestination` enum -> `400`), and `targetId` (parseable `Long` whenever `destination != USER` -> `400`) **before** querying Redis, ensuring malformed requests never consume a valid ticket. | `WsTicketHandshakeInterceptor` |
| `BR-WS-03` | Atomic Single-Use Ticket | Ticket verification MUST use atomic Redis `GETDEL` (`TicketRedisStore.consumeWsTicket`), guaranteeing each ticket can authorize at most one handshake attempt and preventing concurrent race or replay attacks. | `WsTicketHandshakeInterceptor`, `TicketRedisStore` |
| `BR-WS-04` | Resource Authorization | After consuming the ticket, `WebSocketSecurityService` MUST authorize `(userId, targetId)` via `AccessGuard` (`TEAM` -> `requireTeamMember`, `CHANNEL` -> `requireChannelAccess(..., false)`, `POST` -> `requirePostAccess(..., false)`, `PRIVATE_SESSION` -> `requireSessionParticipant`, `USER` -> `requireActiveCaller`). Any `AppException` (`400`/`401`/`403`/`404`) maps to HTTP `403 Forbidden` and aborts upgrade. | `WsTicketHandshakeInterceptor`, `WebSocketSecurityService`, `AccessGuard` |
| `BR-WS-05` | Single-Destination Pinning | Every WebSocket session MUST be pinned at handshake to exactly one `WS_DESTINATION` (`resolvedId = (destType == USER) ? userId : targetId`). On `SUBSCRIBE`, if `sessionId == null`, `allowedDestination == null`, or `!allowedDestination.equals(destination)`, `WebSocketBindingInterceptor` MUST throw `MessageDeliveryException("Unauthorized destination")`. | `WsTicketHandshakeInterceptor`, `WebSocketBindingInterceptor` |
| `BR-WS-06` | Read-Only STOMP Whitelist | Only `CONNECT`, `STOMP`, `SUBSCRIBE`, `UNSUBSCRIBE`, and `DISCONNECT` commands (plus `HEARTBEAT` and internal Spring messages with `command == null`) are allowed on `clientInboundChannel`. Any other command (`SEND`, `ACK`, `NACK`, transactions) MUST throw `MessageDeliveryException("Read-only WebSocket: command not allowed")`. | `WebSocketBindingInterceptor` |
| `BR-WS-07` | Unconditional Disconnect | Inbound `DISCONNECT` frames (`SimpMessageType.DISCONNECT` or `StompCommand.DISCONNECT`) MUST bypass rate limiting and command checks so session teardown and RabbitMQ unbinding always execute cleanly. | `WebSocketBindingInterceptor` |
| `BR-WS-08` | Lock-Free CAS GCRA Math | Every non-`DISCONNECT` STOMP command and every `SimpMessageType.HEARTBEAT` MUST update `AtomicLong nextAllowed` via a lock-free CAS loop: `updated = Math.max(now, current) + 3_000`. If `updated - now > 18_000` (more than `6` burst frames ahead of sustained `1 frame / 3s`), the frame MUST be rejected with `MessageDeliveryException("Too many frames")`. Zero synchronized locks are used to remain Java 21 virtual-thread safe. | `WebSocketBindingInterceptor` |
| `BR-WS-09` | Ref-Counted Dynamic MQ Binding | `WebSocketBindingInterceptor.activeBindings` (`ConcurrentHashMap<sessionId, destination>`) ensures at most one binding increment per session (`putIfAbsent`) and rolls back on AMQP failure. `DynamicBindingInstaller.subscriptionCounts` uses atomic `ConcurrentHashMap.compute` / `computeIfPresent` to call `amqpAdmin.declareBinding` strictly on `0 -> 1` and `amqpAdmin.removeBinding` strictly on `1 -> 0` (removing the key on `<= 0`). | `WebSocketBindingInterceptor`, `DynamicBindingInstaller` |
| `BR-WS-10` | Guaranteed Leak-Free Cleanup | Both STOMP `UNSUBSCRIBE` and Spring `SessionDisconnectEvent` MUST invoke `unbind(sessionId)` to atomically remove `activeBindings` and decrement the RabbitMQ routing-key ref-count. | `WebSocketBindingInterceptor` |
| `BR-WS-11` | Transactional `afterCommit()` Publishing | `LocalEventDispatcher.dispatchToRabbitMQ` MUST check `TransactionSynchronizationManager.isSynchronizationActive()` and defer `rabbitTemplate.convertAndSend` to `TransactionSynchronization.afterCommit()` so rolled-back MySQL transactions never publish events to RabbitMQ. | `LocalEventDispatcher` |
| `BR-WS-12` | Transport Hardening | `WebSocketConfig` MUST cap inbound frames at `4 KB`, drop slow consumers exceeding `512 KB` send buffer or `10,000 ms` send timeout, close zombie upgrades without `CONNECT` after `15,000 ms`, and run symmetric `15,000 ms` heartbeats on a dedicated `wsHeartbeatTaskScheduler` (`poolSize = 2`). | `WebSocketConfig` |
| `BR-WS-13` | Wire Envelope & Serialization Contract | `DirectMessageListener` wraps all consumed `InternalEvent`s into `SocketEvent(eventType, Instant.now(), payload)`. Because `JacksonConfig` disables `WRITE_DATES_AS_TIMESTAMPS`, `Instant` and `LocalDateTime` serialize as ISO-8601 strings. All payload DTOs serialize Snowflake IDs as strings and omit nulls (`@JsonInclude(NON_NULL)`), **except `EventPayload`** (which emits raw 64-bit JSON integers and explicit nulls). | `DirectMessageListener`, `JacksonConfig`, [Docs/asyncapi.yaml](../asyncapi.yaml) |

### Decision Tree: Handshake & Inbound STOMP Frame Guardrails

```mermaid
flowchart TD
    FRAME["Inbound Event (HTTP Upgrade OR STOMP Frame)"] --> PHASE{"Phase?"}

    PHASE -->|"HTTP Upgrade (/ws or /ws-sockjs)"| P1{"ticket non-blank?"}
    P1 -->|"No"| H401A["HTTP 401: Missing ticket (Redis untouched)"]
    P1 -->|"Yes"| P2{"destination valid enum AND (USER or targetId is Long)?"}
    P2 -->|"No"| H400["HTTP 400: Invalid destination / Invalid or missing targetId (ticket NOT consumed)"]
    P2 -->|"Yes"| P3{"TicketRedisStore.consumeWsTicket (Atomic GETDEL)"}
    P3 -->|"Null"| H401B["HTTP 401: Invalid or expired ticket"]
    P3 -->|"userId"| P4{"WebSocketSecurityService -> AccessGuard"}
    P4 -->|"False (any AppException)"| H403["HTTP 403: Unauthorized resource"]
    P4 -->|"True"| H101["Seed WS_USER_ID, WS_DESTINATION, WS_RATE_LIMIT -> 101 Switching Protocols"]

    PHASE -->|"STOMP Inbound Frame"| S1{"DISCONNECT?"}
    S1 -->|"Yes"| SALLOW["Allow unconditionally -> cleanup on SessionDisconnectEvent"]
    S1 -->|"No"| S2{"HEARTBEAT?"}
    S2 -->|"Yes"| SGCRA1{"CAS GCRA: (max(now, next) + 3000) - now <= 18000?"}
    SGCRA1 -->|"No"| SERR_RATE["Throw MessageDeliveryException: Too many frames -> ERROR + Close"]
    SGCRA1 -->|"Yes"| SALLOW2["Forward heartbeat"]
    S2 -->|"No"| S3{"command in ALLOWED_COMMANDS?"}
    S3 -->|"No (SEND/ACK/etc.)"| SERR_CMD["Throw MessageDeliveryException: Read-only WebSocket: command not allowed -> ERROR + Close"]
    S3 -->|"Yes"| SGCRA2{"CAS GCRA check"}
    SGCRA2 -->|"Exceeds burst"| SERR_RATE
    SGCRA2 -->|"Pass"| S4{"Command == SUBSCRIBE?"}
    S4 -->|"No (CONNECT/STOMP/UNSUBSCRIBE)"| SPROC["Forward (UNSUBSCRIBE calls unbind)"]
    S4 -->|"Yes"| S5{"destination == attrs[WS_DESTINATION]?"}
    S5 -->|"No"| SERR_DEST["Throw MessageDeliveryException: Unauthorized destination -> ERROR + Close"]
    S5 -->|"Yes"| SBIND["activeBindings.putIfAbsent -> DynamicBindingInstaller.subscribeToRoutingKey (0->1 declareBinding)"]
```

---

## 5. Edge Cases & Error Handling

| Scenario | Trigger / Condition | Rule Ref | HTTP / WS Status | Error Code / Exception | Exact Message & System Behavior |
| :--- | :--- | :---: | :---: | :--- | :--- |
| Invalid or missing `X-User-Id` on ticket issue | `POST /api/v1/ws-ticket` with missing header, `userId <= 0`, or unknown user | `BR-WS-01` | `400` / `401` | `VALIDATION_ERROR` / `UNAUTHORIZED` | Missing header: `400`; `<= 0`: `401` `"User authentication is required"`; missing DB user: `401` `"User does not exist"` |
| Blocked user requests WS ticket | Caller `status` in `{BANNED, DELETED, SUSPENDED, INACTIVE}` | `BR-WS-01` | `403 Forbidden` | `FORBIDDEN` | `"User account is blocked or deleted"` (no ticket written to Redis) |
| Missing `ticket` query parameter on upgrade | `/ws?destination=TEAM&targetId=1` | `BR-WS-02` | `401 Unauthorized` | Handshake abort | Logged `"Missing ticket"`; HTTP `401` returned before touching Redis |
| Blank or unknown `destination` query param | `/ws?ticket=abc&destination=UNKNOWN&targetId=1` | `BR-WS-02` | `400 Bad Request` | Handshake abort | Logged `"Invalid destination"`; HTTP `400` returned **without consuming** `WS_TICKET` in Redis |
| Missing or non-numeric `targetId` (non-`USER`) | `/ws?ticket=abc&destination=CHANNEL&targetId=xyz` | `BR-WS-02` | `400 Bad Request` | Handshake abort | Logged `"Invalid or missing targetId"`; HTTP `400` returned **without consuming** `WS_TICKET` |
| Non-positive `targetId <= 0` (numeric) | `/ws?ticket=abc&destination=CHANNEL&targetId=-5` | `BR-WS-02`, `BR-WS-04` | `403 Forbidden` | Handshake abort | Parses as `Long` in Step 1 -> consumes ticket in Step 2 -> `AccessGuard` throws `400` caught by `WebSocketSecurityService` -> HTTP `403` |
| Expired, unknown, or replayed WS ticket | Ticket older than `30s`, forged, or reused in a second/concurrent handshake | `BR-WS-03` | `401 Unauthorized` | Handshake abort | Atomic `GETDEL` returns `null` -> logged `"Invalid or expired ticket"` -> HTTP `401` |
| Corrupted non-numeric `userId` in Redis `WS_TICKET` | `Long.parseLong` fails inside `TicketRedisStore.consumeWsTicket` | `BR-WS-03` | `401 Unauthorized` | Handshake abort | Logged warning, returns `null` -> HTTP `401` `"Invalid or expired ticket"` |
| Unauthorized WS resource (`PENDING`/non-member/`DELETED`/non-participant) | User lacks access to `TEAM`/`CHANNEL`/`POST`/`PRIVATE_SESSION`, or account blocked on `USER` | `BR-WS-04` | `403 Forbidden` | Handshake abort | `WebSocketSecurityService` catches `AppException` and returns `false` -> HTTP `403` (`"userId=... cannot access ..."`) |
| `USER` handshake passes arbitrary `targetId` | Client passes `/ws?ticket=...&destination=USER&targetId=999999` | `BR-WS-05` | `101 Switching Protocols` | — | `targetId` is completely ignored for `USER`; `resolvedId` is forced to authenticated `WS_USER_ID` (`/topic/user.{userId}`), preventing cross-user eavesdropping |
| Client attempts `SUBSCRIBE` to another topic | Connected to `/topic/channel.1`, sends `SUBSCRIBE /topic/channel.2` | `BR-WS-05` | STOMP `ERROR` + Disconnect | `MessageDeliveryException` | `"Unauthorized destination"` -> `StompSubProtocolHandler` sends `ERROR` frame and closes socket immediately |
| Client sends `SEND`, `ACK`, `NACK`, or transaction frame | Any STOMP command outside `ALLOWED_COMMANDS` | `BR-WS-06` | STOMP `ERROR` + Disconnect | `MessageDeliveryException` | `"Read-only WebSocket: command not allowed"` -> STOMP `ERROR` frame + immediate close |
| Inbound frame or heartbeat flood | Burst `> 6` frames or sustained rate faster than `1 frame / 3s` (`updated - now > 18,000 ms`) | `BR-WS-08` | STOMP `ERROR` + Disconnect | `MessageDeliveryException` | `"Too many frames"` -> STOMP `ERROR` frame + immediate close (also triggers `SessionDisconnectEvent` cleanup) |
| Duplicate `SUBSCRIBE` to same valid destination on same session | Client sends `SUBSCRIBE` twice for its own `WS_DESTINATION` | `BR-WS-09` | Allowed (if within GCRA) | — | `activeBindings.putIfAbsent(sessionId, destination)` returns non-null on second call -> `DynamicBindingInstaller` ref-count is **not** double-incremented |
| RabbitMQ failure during `declareBinding` on `SUBSCRIBE` | AMQP broker temporarily unreachable during `0 -> 1` binding | `BR-WS-09` | STOMP `ERROR` + Disconnect | `AmqpException` | `handleSubscribe` rolls back `activeBindings.remove(sessionId, destination)` in `catch` block before rethrowing so state stays consistent |
| RabbitMQ failure during `removeBinding` on `UNSUBSCRIBE`/disconnect | AMQP error when ref-count drops `1 -> 0` | `BR-WS-09` | Closed cleanly | Logged error | `DynamicBindingInstaller.unsubscribeFromRoutingKey` catches and logs the exception, still returning `null` to clear `subscriptionCounts` |
| Oversized inbound WebSocket frame (`> 4 KB`) | Client sends payload `> 4,096` bytes | `BR-WS-12` | Transport Close | WebSocket transport limit | Spring WebSocket transport closes connection immediately before STOMP decoding |
| Slow consumer backpressure (`> 512 KB` buffer or `> 10s` write) | Client stops reading TCP socket while receiving burst events | `BR-WS-12` | Transport Close | WebSocket transport limit | Spring drops the slow session (`512 KB` / `10s`) to prevent unbounded JVM memory growth; `SessionDisconnectEvent` unbinds routing key |
| Idle zombie TCP connection after upgrade | Client completes HTTP `101` upgrade but never sends STOMP `CONNECT` | `BR-WS-12` | Transport Close | `timeToFirstMessage` (`15s`) | Transport automatically closes socket after `15,000 ms` |
| Redis unavailable during ticket issue or handshake | Redis down or connection timeout (`500 ms` Lettuce timeout) | `BR-WS-01`, `BR-WS-03` | `500 Internal Server Error` | `DataAccessException` (`INTERNAL_ERROR`) | `TicketRedisStore` intentionally bypasses `RedisOperationGuard` (**fail-closed**): neither ticket issuance nor unverified WebSocket upgrades can proceed without Redis |
| Multi-node sticky routing behind APISIX / Cloudflare | `peacock-app` scaled `> 1` node with SockJS fallback behind `cloudflared` | Operational Caveat | — | — | APISIX Route 2 uses `type: chash` on `remote_addr`; behind a single tunnel IP, prefer native WebSocket `/ws` (single HTTP upgrade) over multi-request SockJS HTTP polling |
