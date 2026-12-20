# NEP audit candidate after ReceiptFix

> Historical record. For the current revision see the [documentation index](../README.md), [test instructions](../TESTING.md) and [release evidence](../steps/STEP_12.md).

## Scope and provenance

The consolidated candidate superseded Candidate 1. Its base was `f1645ba` plus Step11, MediaFix, FinalFix and ReceiptFix. Preparation reconstructed the original archive and verified SHA-256 for changed files and payloads. The [27-item audit](../NEP_AUDIT_BACKLOG.md) covers the broader requirements.

| ID | Candidate work |
|---|---|
| C02 | Search the selected chat by author, date and content, respecting membership, visibility and cursor. Search itself sends no ACK. |
| C13 | Checkbox forwarding to several destinations with independent acceptance, errors and retries. The UI preflights its 100-item pending capacity. |
| E01 | V10 GROUP_CREATE receipts use authenticated user and operation UUID. Identical replay returns the original result. Changed data conflicts. Legacy requests still work. |
| D01–D02 | Combined TCP operation reference and binary UDP specification. |
| D03 | Jitter and reassembly checks, inactive endpoint reclamation and rejection of expired or superseded video frames. |
| F01 | Text between WAV parts, delivery, deduplication, ACK, byte and hash verification. Separate UI timing and true parallelism require their own scenarios. |
| F02 | Read-only Windows ACL and Git hygiene audit. No automatic ACL changes or disk encryption. |

The Groups view kept pending creation while open. Retain the original UUID if the response is uncertain. Refresh groups before explicitly forgetting a request that could already have succeeded. A deliberate new operation may reuse a title under a new ID.

## Evidence at preparation time

OpenJDK 21 compiled selected live-media classes, `ResumeSecret`, `SecureMediaRelay`, `LoginLimiter` and two media demos with `javac --release 21`. The first `Step11MediaDemo` run reported 33 buffer and loss assertions plus 57 existing media/security assertions. Maven dependencies, PostgreSQL and JavaFX execution were unavailable in that preparation environment. The original package required a separate dry run on Windows. It performed no deployment, Git update or production migration.

The expanded candidate added V10–V12 and retained V1–V9, expecting 27 application tables excluding Flyway history. New extras included revision, optional edit timestamp, pinned state and reactions. Media HELLO and AUDIO payloads also changed, requiring compatible peers.

The later independent subset reported **121 assertions** (33 + 65 + 23). C01, C03, C08, C12 and the earlier C02, C13, E01 and F01 integration cases were written but awaited execution there. C07, C09 and C10 were outside that candidate. C03, C06, C11 and E01 remained partial. See the [subsequent V10–V15 plan](STEP_11_NEP_LOCAL_COMPLETION.md).

## Original acceptance sequence

1. Review the manifest and SHA-256 dry run against the intended historical checkout. Preserve backups and stop applications before applying a matching package. A current clone already contains the integrated changes.
2. With Java 21 run `mvn clean install "-DskipTests" "-Dexec.skip=true"`, then `mvn clean verify` against disposable `pms_chat_test` only. The then-current db01 expected V1–V12, 27 tables and a no-op second migration. Check the buffering, F01, C02, C13 and E01 results and prior regression groups.
3. Before any application migration back up PostgreSQL and attachment storage. Inspect Flyway history, login, reconnect, messages, ACKs, files, voice and calls.
4. For C02, filter by exact username, literal percent and underscore, UTC range and combinations. Preserve filters across pages. Clear them to restore history. Check hidden items, reversed dates and absence of search-triggered reads.
5. For C13, choose stored text, file and voice examples, forward to two allowed chats, cancel a selection and retry one failed target independently. Check duplicates and account isolation.
6. For E01, replay the same operation across restart and test changed content. Use disposable fixtures. Check manual retry while Groups remains open and deliberate creation with a new UUID.
7. For F01, send text from the same or another account during voice upload. Observe receipt and responsiveness. For F02, inspect ACLs and tracked secrets locally. For D03, follow with cross-network delay, loss and rejoining from changed endpoints.
8. Keep package review, source publication and public deployment as distinct decisions.

## Additional acceptance cases

| ID | Expected observation |
|---|---|
| C01 | Own edit, refusal for another author, revision conflict, unchanged retry and refreshed offline history. Inspect notifications, mentions and snapshot quotes. |
| C03 | Disconnect after part one, resume as owner with key and received indexes, refuse foreign access, send missing parts, match SHA and cover expiry, cancellation and restart. Download recovery was pending. |
| C04, C05, C11 | 320/640-byte audio, HELLO feedback, relay RTT, loss, RX/TX, quality hysteresis and disabling and restoring incoming video while audio continues. |
| C06 | Local `/admin` on a non-headless server, clean dashboard close and no public management port. |
| C08 | Save invitation restrictions, deny calls and group additions, allow again and verify persistence after restart. |
| C12 | Add and remove reactions without duplication. Check pin rights, ordinary group members, outsiders, refresh and restart. |
| C14 | Maintain interactive ordering and bulk progress under upload, download, saturation, timeout, shutdown and reconnect. |
| C15 | Active WAV waveform, pause, progress, 0.5×–2× speed, account changes and Clip release. |
| B01 | Disconnect a recipient while contacts, groups, settings, notifications, text, voice, edits, reactions and pins change. Resume and reconcile pending items and history without duplicate events. |
| D04 | Demonstrate ten message states, a blocked direct invitation, evidence for NEP 1–8 and JavaFX responsiveness while media and files are active. |
