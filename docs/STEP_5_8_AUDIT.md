# Architecture review through Step 8

> Historical record. For the current revision see the [documentation index](README.md), [test instructions](TESTING.md) and [release evidence](steps/STEP_12.md).

[Project](../README.md) · [Current architecture](ARCHITECTURE.md) · [Protocol](PROTOCOL.md) · [Database](DATABASE.md)

## Component responsibilities at this checkpoint

| Components | Responsibility |
|---|---|
| `Frame`, `ChatConnection`, `DemoKeys` | Framing, request correlation, TLS and local trust |
| `ChatService` | Asynchronous network access, bounded outbox, futures, JSON commands and callbacks |
| `ChatApplication`, `MainController`, `ConversationActions`, `UiText` | Startup, English interface, user actions and dialogs |
| `AccountManager`, `AccountContext`, `ChatLine` | Independent accounts, local history, retry state and presentation |
| `ChatServer`, `Room`, `SelectorSession`, `BlockingSession` | Listener, dispatch, session validation and network queues |
| `Database`, `DbConfig`, `StoreGateway`, `PostgresChatStore` | Pooling, migrations, asynchronous database work and transactions |
| `AccountRepository`, `ConversationRepository` and peers | Credentials, profile data, permissions, contacts, groups, messages and sessions |
| `chat-tests` | Networking, async, persistence, authentication, account and upgrade scenarios |

## Invariants

- The FX thread handles callbacks. Blocking storage work runs elsewhere. Each active account owns a separate context and connection.
- Real accounts require TLS and password authentication. Legacy operations must respect permissions. Passwords use PBKDF2-HMAC-SHA256 with a random salt and stay out of preferences.
- A serial writer submits transactional changes. Repositories bind SQL parameters. The server accepts a message after commit.
- Membership and visibility govern message access. The early public-chat policy was subsequently tightened to mutual contacts. A block always takes priority.
- Sender, UUID and SHA-256 fingerprint identify an identical retry. It recovers the first result without publishing another event.

## Changes and residual risks

Step 7 added profile summaries and clearing, contact and group actions, offline messages, individual deletion and V5. Step 8 added quotes, forwarding, mentions, history pages, delivery details and styling for menus, dialogs and bubbles. The Mention label avoids FXML resource syntax. `AccountContext` retained FAILED, BUSY and EXPIRED for retry and removed definitive refusals. The temporary simulation was removed before commit.

At this checkpoint retry was process-local and a stale red error row could remain. Production-wide throttling, public deployment and later load runs were outside the review. JVM heap copies of passwords could not be guaranteed erased. Deleting a message could leave quotes or forwards. Account deletion was unavailable. The verified schema covered V1–V5. Early media tables alone demonstrated no working call flow.

[Later fixes](STEP_1_8_BACKLOG_FIXES.md) · [Handoff](HANDOFF.md)
