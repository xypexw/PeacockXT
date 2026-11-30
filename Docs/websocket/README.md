# Module: WebSocket Gateway & Realtime Subscription Layer (`websocket`)

> **Status: Update Soon**
> The WebSocket handshake, session registry, ticket authentication, and subscription guard subsystem (`configuration/WebSocketConfig.java`, `controller/WsTicketController.java`, `filter/websocket/*`) is currently scheduled for redesign and rewrite. Detailed internal flow documentation will be added here once the new implementation lands.

---

## High-Level Architecture Contract (Active Today)

PeacockXTR uses a **Server-Pub Only** realtime model across **all domain modules**, backed by **RabbitMQ** as the multi-node fan-out backplane:

```mermaid
flowchart LR
    REST["REST Write API (Any Node)"] --> DB["MySQL Commit"]
    DB -->|"TransactionSynchronization.afterCommit()"| DISP["LocalEventDispatcher"]
    DISP -->|"Direct Exchange: the.direct.exchange\nRouting Key = WebsocketDestination"| RMQ["RabbitMQ Backplane"]
    RMQ -->|"Dynamic Binding per Active Topic"| NQ["Per-Node AnonymousQueue"]
    NQ --> LIST["DirectMessageListener"]
    LIST -->|"SocketEvent{eventType, timestamp, data}"| WS["WebSocket / STOMP Clients"]
```

- **Server-Pub Rule:** Clients never write state via WebSocket frames; all mutations go through REST controllers and are pushed outward after MySQL commit.
- **Backplane Primitives:** See [ADR-005: Server-Pub WebSocket & RabbitMQ Backplane](../adr/ADR-005-server-pub-websocket-and-rabbitmq-backplane.md) for the exact RabbitMQ exchange (`the.direct.exchange`), dynamic binding reference counting (`DynamicBindingInstaller`), `WebsocketDestination` topic patterns (`/topic/team.{id}`, `/topic/channel.{id}`, `/topic/post.{id}`, `/topic/session.{id}`, `/topic/user.{id}`), and `InternalEvent` -> `SocketEvent` envelope mapping.
- **Per-Domain Events:** Each module's `Docs/modules/<domain>/README.md` documents the exact `eventType`, routing destination, and payload DTO it publishes to the backplane.
