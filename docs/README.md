# Leafgram documentation

[Project and installation](../README.md) · [Architecture](ARCHITECTURE.md) · [Hosting](HOSTING.md) · [Testing](TESTING.md) · [Handoff](HANDOFF.md)

## Choose a guide

| What you want to do | Read |
|---|---|
| Start with a clean computer | [Install the tools](../README.md#1-install-the-tools), [build](../README.md#2-get-the-code-and-build) and [choose a server](../README.md#choose-how-to-run-leafgram) |
| Trace a message from JavaFX to PostgreSQL | [Components and sequence diagram](ARCHITECTURE.md) |
| Operate an Ubuntu server on Azure or another host | [DNS, ports, certificates and systemd](HOSTING.md) |
| Inspect or recover stored data | [Schema, Flyway and backups](DATABASE.md) |
| Implement a compatible client | [TCP frames and operations](PROTOCOL.md) and [UDP media v2](UDP_MEDIA_PROTOCOL.md) |
| Reproduce a scenario or interpret results | [Test setup](TESTING.md), [load and release evidence](steps/STEP_12.md) and [handoff](HANDOFF.md) |
| Check local file permissions on Windows | [Security audit script](../scripts/audit-local-security.ps1) |

## Development steps

All five Maven modules build together. The following chapters explain how the current project evolved. You can run today's version directly from one checkout.

| Step | Topic | Starting point in the code |
|---|---|---|
| [01](steps/STEP_01.md) | TCP, TLS, NIO and UDP exercises | `Frame`, `ChatServer`, `SelectorSession` |
| [02](steps/STEP_02.md) | JavaFX layout and interactions | `ChatApplication`, `MainController` |
| [03](steps/STEP_03.md) | Asynchronous requests and events | `ChatService`, `ChatConnection` |
| [04](steps/STEP_04.md) | PostgreSQL, queues, transactions and migrations | `StoreGateway`, `PostgresChatStore` |
| [05](steps/STEP_05.md) | Registration, authentication and sessions | `AccountRepository`, `PasswordHasher` |
| [06](steps/STEP_06.md) | Independent accounts and devices | `AccountManager`, `AccountContext` |
| [07](steps/STEP_07.md) | Contacts, groups, permissions and privacy | `Room`, `labnet.db` |
| [08](steps/STEP_08.md) | Message identity, edits, delivery, history and retries | `ConversationRepository`, `OperationJournal` |
| [09](steps/STEP_09.md) | Attachments and voice messages | `FileService`, `FileTransfer` |
| [10](steps/STEP_10.md) | Presence, notifications, settings and heartbeat | `PresenceService`, `AccountDialogs` |
| [11](steps/STEP_11.md) | Internet connectivity, recovery and live calls | `CallService`, `SecureMediaRelay`, `MediaClient` |
| [12](steps/STEP_12.md) | Load, recovery and Azure deployment | `StressSuite`, `FileFinishRecoveryDemo` |

## Historical records

Read historical limits, commands and counts in the context of the revision named on each page. The current setup and protocol guides take precedence for a new installation.

- **Transport and persistence** — [Steps 3–4 upgrade](STEP34_UPGRADE.md), [early wire protocol](archive/PROTOCOL_1_4.md) and [Step 4 measurements](archive/BENCHMARK_STEP_04.md).
- **Account and message changes** — [Steps 5–8 upgrade](STEP_5_8_UPGRADE.md), [audit](STEP_5_8_AUDIT.md) and [Steps 1–8 follow-up fixes](STEP_1_8_BACKLOG_FIXES.md).
- **Steps 1–10** — [acceptance report](FINAL_ACCEPTANCE_1_10.md), [test history](archive/TESTING_1_10.md) and [handoff](archive/HANDOFF_1_10.md).
- **Media and requirements** — [initial media design](archive/STEP_11_INITIAL.md), [NEP audit register](NEP_AUDIT_BACKLOG.md), [candidate checks](steps/STEP_11_NEP_AUDIT_CANDIDATE.md) and [V10–V15 extension](steps/STEP_11_NEP_LOCAL_COMPLETION.md).
