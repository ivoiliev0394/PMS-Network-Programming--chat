# Leafgram architecture

[Project overview](../README.md) · [Documentation](README.md) · [TCP protocol](PROTOCOL.md) · [UDP media](UDP_MEDIA_PROTOCOL.md) · [Database](DATABASE.md)

Leafgram is an asynchronous, event-driven client–server application. The desktop uses an MVC-style JavaFX interface. A single Java server process hosts chat, file, presence and call services. This **modular monolith** shares session state and a lifecycle. PostgreSQL runs as another process. Clients have no database credentials.

## Runtime boundaries

```mermaid
flowchart TD
    subgraph Desktop
        View["FXML and CSS"] --- Controller["MainController"]
        Controller --> Account["AccountContext"]
        Manager["AccountManager"] --> Account
        Account --> Client["ChatService"]
        Client --> Connection["ChatConnection"]
        Controller --> Media["MediaClient"]
    end
    subgraph Server
        Session["ChatServer and SelectorSession"] --> Room["Room"]
        Room --> Files["FileService"]
        Room --> Calls["CallService"]
        Room --> Presence["PresenceService"]
        Room --> Gateway["StoreGateway"]
        Files --> Gateway
        Presence --> Gateway
        Calls --> Relay["SecureMediaRelay"]
        Gateway --> Data["PostgresChatStore and repositories"]
    end
    Connection <-->|"TLS 1.3"| Session
    Media <-->|"UDP v2"| Relay
    Files --> Bytes[("Files")]
    Data --> PG[("PostgreSQL")]
    Relay --> Rec[("Consented recordings")]
```

The diagram shows the main runtime paths. Call control travels over TLS. Captured audio and video use a second socket. A voice message follows the attachment path, so a recipient can play it after the sender disconnects.

## Where the logic lives

**There are separate services, with partial separation of business logic from the controller.** The controller knows some application operations, including JSON requests for edits and reactions. Account state includes workflow logic. Server-side repositories combine SQL and domain checks where both need to observe the same transaction. There is no single `MessageService` handling all use cases.

| Component | Responsibility and example |
|---|---|
| [main.fxml](../chat-client-javafx/src/main/resources/labnet/fx/main.fxml) and [style.css](../chat-client-javafx/src/main/resources/labnet/fx/style.css) | Define controls, layout and presentation. |
| [MainController](../chat-client-javafx/src/main/java/labnet/fx/MainController.java) | Responds to UI actions, checks the selected conversation and user input, opens dialogs and updates the view. |
| [AccountManager](../chat-client-javafx/src/main/java/labnet/fx/service/AccountManager.java) | Creates and switches account contexts. The other accounts can stay online. |
| [AccountContext](../chat-client-javafx/src/main/java/labnet/fx/model/AccountContext.java) | Owns per-account observable state, history, unread counts, outgoing UUIDs, pending items and retry decisions. |
| [ChatService](../chat-common/src/main/java/labnet/client/ChatService.java) | Provides the asynchronous client API, connection lifecycle, outbound scheduling, heartbeat and timeouts. |
| [ChatConnection](../chat-common/src/main/java/labnet/blocking/ChatConnection.java) | Reads TLS frames, matches replies to pending requests by ID and passes unsolicited events to listeners. |
| [ChatServer](../chat-server/src/main/java/labnet/ChatServer.java) and [SelectorSession](../chat-server/src/main/java/labnet/transport/SelectorSession.java) | Own listening sockets, readiness events, TLS state and partial I/O. |
| [Room](../chat-server/src/main/java/labnet/Room.java) | Tracks peers and account sessions, dispatches requests and distributes committed changes to eligible clients. |
| [FileService](../chat-server/src/main/java/labnet/files/FileService.java) | Manages slots, chunks, disk verification, completion and cleanup. |
| [CallService](../chat-server/src/main/java/labnet/calls/CallService.java) and [PresenceService](../chat-server/src/main/java/labnet/presence/PresenceService.java) | Coordinate call invitations, participation, media endpoints and presence updates with visibility rules. |
| [StoreGateway](../chat-server/src/main/java/labnet/store/StoreGateway.java) | Sends reads and writes to bounded executors and reports overload. |
| [PostgresChatStore](../chat-server/src/main/java/labnet/store/PostgresChatStore.java) and [repositories](../chat-server/src/main/java/labnet/db) | Perform transactional work, enforce access and idempotency, and map SQL results to application data. |

The distinction matters when extending the app. A new button belongs in JavaFX. A new permission must also be enforced on the server, where a different client cannot bypass it by sending a hand-built frame.

## Follow one message from Send to history

```mermaid
sequenceDiagram
    participant A as Sender
    participant C as Account and client
    participant S as Room
    participant D as Store and SQL
    participant B as Recipient
    A->>C: Send text in selected chat
    C->>C: Create pending item and UUID
    C->>S: MESSAGE_SEND over TLS
    S->>D: Submit write
    D->>D: Check access and UUID
    alt New message
        D-->>S: Committed message ID
        S-->>C: MESSAGE_ACCEPTED
        S-->>B: Message event if connected
        B->>S: Delivery or read acknowledgement
    else Identical retry
        D-->>S: Existing message ID
        S-->>C: Original result
    else Changed payload under same UUID
        D-->>S: Conflict
        S-->>C: CLIENT_ID_CONFLICT
    end
```

1. `MainController` checks for a current chat, non-blank input, the real-mode limit of 4,096 UTF-8 bytes and outbox space. `AccountContext` retains the identity of the outgoing operation across a retry.
2. `ChatService` queues the request and returns a future. `ChatConnection` handles replies while new events can arrive independently. UI callbacks use `Platform.runLater`.
3. `Room` associates the request with its authenticated peer. [ConversationRepository](../chat-server/src/main/java/labnet/db/ConversationRepository.java) checks membership and sending rights, including contact or block rules where applicable. A database write establishes the durable result.
4. The sender reconciles the acceptance and event by identity. The diagram shows the logical outcomes. A client must tolerate different arrival orders. An offline recipient retrieves missing messages through history. Acceptance, delivery and reading are three distinct milestones.

| Identifier | Lifetime | Why it exists |
|---|---|---|
| Frame request ID | One request on a connection | Route its reply to the right future. |
| `clientMessageId` | One logical send, including retries | Recover a previously committed result if the response was lost. |
| Server message ID | Persisted message | Page history, refer to a message and update receipts. |

Other supported mutations use [OperationJournal](../chat-server/src/main/java/labnet/db/OperationJournal.java) and a request fingerprint. Check the [protocol](PROTOCOL.md) before assuming that any particular operation can be replayed.

## Threads and overload

- **Desktop.** Each connected account has its own service and connection. The client schedules up to four requests in flight, uses a 32-entry outbound queue, a 10-second reply deadline and a 15-second heartbeat interval. Timeouts after a possible write can leave the outcome unknown.
- **Server.** The NIO selector handles accept, read and write readiness. Slow sockets retain pending data within limits. The teaching modes also demonstrate blocking sessions with thread and pool dispatch.
- **Database.** One writer serialises mutations. Four workers handle reads. Each queue holds 64 waiting jobs. A rejected submission yields `BUSY`. A job that has waited beyond 500 ms can return `EXPIRED` before executing. This threshold concerns admission, not SQL execution time.
- **Files.** A separate two-thread disk executor has 64 queue slots. After file verification, only the database transition to `READY` is retried on `BUSY` or `EXPIRED`. See the [five recovery cases](steps/STEP_12.md).

## Storage and trust

The `ChatStore` interface allows a small in-memory teaching mode and a PostgreSQL-backed application. Real accounts, messages, memberships, presence preferences and attachment metadata require PostgreSQL. Restoring those rows alone cannot restore the file bytes. Back up the [data and storage paths](DATABASE.md) together.

The client uses local teaching trust material on loopback and validates the server name and chain for hosted connections. [MediaClient](../chat-common/src/main/java/labnet/media/live/MediaClient.java) uses the TLS-negotiated session to reach [SecureMediaRelay](../chat-server/src/main/java/labnet/calls/SecureMediaRelay.java). Each client initiates its own UDP traffic. The relay can authenticate, decrypt and forward media using recipient-specific keys. This trust model does not provide end-to-end encryption between callers.

## Design choices

| Technique | Concrete use | Trade-off |
|---|---|---|
| MVC-style UI and observable state | FXML, controller and account model | Fast UI changes, with some workflow knowledge still in the controller. |
| Futures and listeners | Request results and unsolicited events | Keeps the UI responsive. Callbacks must check the active account and connection generation. |
| Repository and store interfaces | SQL repositories and interchangeable teaching storage | Access checks can share a transaction with the change. Features vary by storage mode. |
| Bounded producer and consumer queues | Client outbox, database and disk work | Limits memory growth. Callers need an explicit overload and retry policy. |
| Central relay | Group media through a single reachable host | Simplifies client connectivity. Server capacity and trust matter for every call. |

For a practical walkthrough, run [two local accounts](../README.md#4-run-locally-with-postgresql), compare their histories and inspect the [test scenarios](TESTING.md).
