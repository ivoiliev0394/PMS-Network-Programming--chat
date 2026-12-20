# Step 8 — Reliable messaging and history

[Project](../../README.md) · [Index](../README.md) · [Previous](STEP_07.md) · [Next](STEP_09.md)

## Message actions

Open the context menu on a message. Try an edit, reaction, pin and forward. Use **History** to search with filters. V11 added revisions and reactions. V13 added operation receipts and account events for synchronisation.

| Action | Behaviour |
|---|---|
| Quote selected | Quote up to five visible messages from the current chat, with excerpts of up to 500 characters. |
| Forward | Copy into an allowed destination and retain a reference to the original. |
| Mention | Insert `@username`. The server verifies membership and records the mention and eligible notification. |
| Message details | Inspect individual delivery and read receipts. A group can have partial results. |
| History | The default page contains 20 messages. Use **Older messages** and **Newest messages**. |
| Retry sending | Replay the original payload with its original client UUID after a temporary failure. |

## Why the UUID matters

**Accepted** means the server committed a row. **Delivered** means a recipient client acknowledged it. **Read** records the reading action. The same sender, UUID and payload recover the original ID without a second publication. A changed fingerprint gives `CLIENT_ID_CONFLICT`.

`AccountContext` keeps `FAILED`, `BUSY` and `EXPIRED` available for retry while dropping permanent refusals. The later local outbox scopes retries to the database, clears the stale error row on confirmation and backs off acknowledgement retries.

The original Step 8 UI built on Step 7 server support without adding a migration. `ConversationRepository` stores the UUID and fingerprint in `messages`. Related tables are `message_quotes`, `message_forwards`, `message_mentions`, `message_receipts` and `notifications`. Follow `ChatMessage`, `ChatService`, `AccountContext`, `MainController`, `ConversationActions` and `ChatLine` in the [message sequence](../ARCHITECTURE.md).

## Acceptance record

Revision `229515d` recorded **12/12 manual checks** on 1 December 2026. The 130 automatic assertions preceded the final UI and retry adjustments.

| Check | Result |
|---|---|
| 01 | UI, menus, history and dialogs passed after visual adjustments. |
| 02–03 | Private and group quotes passed. |
| 04–05 | Forwarding to a private chat and to a group passed. |
| 06–08 | Mentions, notifications, receipt transitions and pagination passed. |
| 09 | Reconnect passed. |
| 10 | Retry and deduplication passed under controlled simulation. |
| 11 | Removal and readmission of a participant met the manual access check. |
| 12 | Restart and persistence passed. |

The first simulation left Retry disabled and created no row. The revised check simulated a lost acceptance after a successful commit. `Idempotency retry test 002` remained one row, ID 99 with the original UUID, before and after retry. The recipient saw one message marked Read. The temporary simulation was removed and the final build succeeded. Use an isolated test database for fault injection.

The initial retry state was volatile and could leave an old error row. [Later acceptance](../FINAL_ACCEPTANCE_1_10.md) covered retry after restart, a single stored row, removal of the error, timestamps and quote authorship. Separate mention highlighting was outside that record. [Step 10](STEP_10.md) added the notification centre.
