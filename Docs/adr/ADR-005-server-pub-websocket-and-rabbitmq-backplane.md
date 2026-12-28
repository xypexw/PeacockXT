# ADR-005: Server-Pub WebSocket Architecture & RabbitMQ Backplane

- **Status:** Accepted *(Full handshake ticket auth, GCRA rate limiting, and dynamic MQ bindings live — see [websocket/README.md](../websocket/README.md))*
- **Date:** 2026-12-02 (Updated 2026-12-28)
- **Components:** `configuration/RabbitMQDirectConfig.java`, `configuration/WebSocketConfig.java`, `controller/WsTicketController.java`, `infrastructure/cache/TicketRedisStore.java`, `filter/websocket/WsTicketHandshakeInterceptor.java`, `filter/websocket/WebSocketBindingInterceptor.java`, `filter/websocket/WebSocketSecurityService.java`, `infrastructure/constants/WebsocketDestination.java`, `infrastructure/messagequeue/LocalEventDispatcher.java`, `infrastructure/messagequeue/DynamicBindingInstaller.java`, `infrastructure/messagequeue/DirectMessageListener.java`

---

## Context

PeacockXTR scales horizontally across stateless application instances. Clients hold persistent WebSocket/STOMP sessions on whichever instance accepted their upgrade, while REST mutations can hit any instance. Allowing clients to publish mutations directly over STOMP frames would bypass MySQL transactional consistency, `@Idempotent` deduplication, and `AccessGuard` RBAC.

## Decision

### 1. Hardened Read-Only Server-Pub STOMP Gateway
- **Ticket Issuance & Handshake (`POST /api/v1/ws-ticket` -> `/ws` or `/ws-sockjs`):**
  1. `WsTicketController` checks `AccessGuard.requireActiveCaller(userId)` and writes a 30-second single-use ticket (`RedisKey.WS_TICKET`) via fail-closed `TicketRedisStore.saveWsTicket(ticket, userId)`.
  2. `WsTicketHandshakeInterceptor` validates query parameters (`ticket`, `destination`, `targetId`) **before** touching Redis, atomically consumes the ticket via `GETDEL` (`TicketRedisStore.consumeWsTicket`), enforces fine-grained resource authorization via `WebSocketSecurityService` -> `AccessGuard`, and pins exactly one `ATTR_DESTINATION` plus an `AtomicLong` GCRA bucket into session attributes.
- **Inbound STOMP Defense (`WebSocketConfig` + `WebSocketBindingInterceptor`):**
  - Transport caps: `4 KB` max inbound frame, `512 KB` send buffer limit, `10s` send timeout, `15s` time-to-first-message (`CONNECT`), symmetric `15s` STOMP/SockJS heartbeats (`wsHeartbeatTaskScheduler`, pool size `2`).
  - Command whitelist: Only `CONNECT`, `STOMP`, `SUBSCRIBE`, `UNSUBSCRIBE`, `DISCONNECT` (plus `HEARTBEAT`). `SEND`, `ACK`, `BEGIN`, etc. immediately throw `MessageDeliveryException` and terminate the session.
  - Lock-free CAS GCRA rate limiter: Sustained `1 frame / 3s`, burst tolerance `6 frames` (`18s` window) covering both control frames and heartbeats.
  - Strict destination lock: `SUBSCRIBE` must match `ATTR_DESTINATION` identically; mismatches throw `MessageDeliveryException`.

### 2. RabbitMQ Direct Exchange & Ref-Counted Dynamic Bindings

```mermaid
stateDiagram-v2
    [*] --> UNBOUND : subscriptionCounts(routingKey) == 0
    UNBOUND --> BOUND_ACTIVE : First SUBSCRIBE (0 -> 1) -> amqpAdmin.declareBinding(nodeQueue, the.direct.exchange, routingKey)
    BOUND_ACTIVE --> BOUND_ACTIVE : Additional SUBSCRIBE (N -> N+1) -> Increment count only (0 AMQP calls)
    BOUND_ACTIVE --> BOUND_ACTIVE : UNSUBSCRIBE / Disconnect (N -> N-1, N > 1) -> Decrement count only
    BOUND_ACTIVE --> UNBOUND : Last UNSUBSCRIBE / SessionDisconnectEvent (1 -> 0) -> amqpAdmin.removeBinding(...)
```

- **Exchange:** `DirectExchange("the.direct.exchange")` (`RabbitMQDirectConfig.DIRECT_EXCHANGE_NAME`).
- **Node Queue:** Ephemeral per-node `AnonymousQueue()` auto-deleted when the instance stops.
- **Serialization:** `Jackson2JsonMessageConverter` sharing the global `ObjectMapper`.

### 3. Topic / Routing Key Topology (`WebsocketDestination`)

| Enum Constant | Pattern (STOMP Destination & RabbitMQ Routing Key) | Events Routed |
| :--- | :--- | :--- |
| `TEAM` | `/topic/team.%s` | `CREATE_TEAM`, `UPDATE_TEAM`, `DELETE_TEAM`, `CREATE_CHANNEL`, `UPDATE_CHANNEL`, `DELETE_CHANNEL`, `CREATE_POST`, `UPDATE_POST`, `DELETE_POST`, `CREATE_EVENT`, `DELETE_EVENT`, `CREATE_EMOJI`, `DELETE_EMOJI` |
| `CHANNEL` | `/topic/channel.%s` | `CREATE_MESSAGE`, `UPDATE_MESSAGE`, `DELETE_MESSAGE` |
| `POST` | `/topic/post.%s` | `CREATE_COMMENT`, `UPDATE_COMMENT`, `DELETE_COMMENT` |
| `PRIVATE_SESSION` | `/topic/session.%s` | `CREATE_PRIVATE_MESSAGE`, `UPDATE_PRIVATE_MESSAGE`, `DELETED_PRIVATE_MESSAGE` |
| `USER` | `/topic/user.%s` | Reserved for user-scoped realtime notifications |

### 4. End-to-End Cross-Node Delivery Sequence

```mermaid
sequenceDiagram
    participant Client as Client (Connected to Node B)
    participant Svc as Domain Write Service (Node A)
    participant DB as MySQL 8
    participant Disp as LocalEventDispatcher (Node A)
    participant RMQ as RabbitMQ (the.direct.exchange)
    participant List as DirectMessageListener (Node B)
    participant WS as SimpMessagingTemplate (Node B)

    Svc->>DB: Persist entity inside @Transactional
    Svc->>Disp: dispatchToRabbitMQ(InternalEvent{eventType, payload, destination})
    Note over DB,Disp: Deferred via TransactionSynchronization.afterCommit()
    DB-->>Svc: COMMIT OK
    Disp->>RMQ: convertAndSend("the.direct.exchange", destination, InternalEvent)
    RMQ-->>List: Deliver to Node B's AnonymousQueue (if ref-count > 0)
    List->>WS: convertAndSend(destination, SocketEvent{eventType, timestamp, data})
    WS-->>Client: STOMP MESSAGE frame
```

## Invariants

- `LocalEventDispatcher.dispatchToRabbitMQ()` **must** defer RabbitMQ publication to `TransactionSynchronization.afterCommit()` when a transaction is active so rolled-back DB writes emit zero events.
- RabbitMQ routing keys **must** equal `WebsocketDestination.getDestination(id)` verbatim.
- `WebSocketBindingInterceptor` **must** roll back `activeBindings` if `dynamicBindingInstaller.subscribeToRoutingKey` throws, and always release bindings on `UNSUBSCRIBE` or `SessionDisconnectEvent`.

## Consequences

- **Pros:** Horizontal multi-node fan-out with zero cross-node noise on idle topics, strong DoS resistance (4KB frames + GCRA + single-destination lock), and zero phantom broadcasts on rollback.
- **Cons:** Best-effort delivery after DB commit (no transactional outbox table if RabbitMQ is unreachable at `afterCommit()`).
