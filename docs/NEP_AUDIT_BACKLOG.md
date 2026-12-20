# NEP audit register and subsequent implementation notes

> Historical record. For the current revision see the [documentation index](README.md), [test instructions](TESTING.md) and [release evidence](steps/STEP_12.md).

**Audit date: 14 December 2026.** The baseline was `f1645ba` with Step11, MediaFix, FinalFix and ReceiptFix. The review covered NEP sections 2–8. Section 1 described the overall goal. This is a working engineering record. Only the course assessor can determine formal acceptance.

The **27 entries** comprised 4 network tasks, 1 synchronisation question, 15 Level III items, 4 documentation items, 1 persistence item and 2 non-functional checks. Some entries sought evidence or clarification for existing features. The original checkboxes below preserve the open scope **on the audit date**. Read the [candidate matrix](#local-completion-candidate) and [December deployment evidence](steps/STEP_12.md) for subsequent developments.

## A. Internet access and NEP 3.4

- [ ] **A01** Find a reachable host. Evaluate university, free or existing public infrastructure before incurring personal costs.
- [ ] **A02** Provide a trusted certificate for the public address, separate keys, firewall rules and private PostgreSQL.
- [ ] **A03** Exercise TCP/TLS across separate networks.
- [ ] **A04** Exercise UDP relay and NAT, group audio and video with at least three participants, controlled loss and delay. The local group scenario had already been accepted. It did not require buying three microphones.

## B. Synchronisation and NEP 4.2.3

- [ ] **B01** Verify recovery of current state, messages and notifications after disconnection. Clarify whether the assignment expects full chronological replay. The audit found no explicit requirement to replay every transient event.

## C. Level III features in NEP 4.3

The assessment scope for these 15 items had yet to be clarified.

- [ ] **C01** Edit messages. Deletion already existed.
- [ ] **C02** Search history by author, date and text.
- [ ] **C03** Resume file transfers after a connection loss.
- [ ] **C04** Adapt live audio and video quality.
- [ ] **C05** Measure relay latency, packet loss and throughput during calls alongside the existing benchmark and `/stats`.
- [ ] **C06** Add an administration panel alongside the server console.
- [ ] **C07** Allow multiple devices for one account. The baseline rejected a second login.
- [ ] **C08** Extend privacy settings and identify the gap beyond the original controls.
- [ ] **C09** Record a call only with explicit consent.
- [ ] **C10** Expand media key management and rotation.
- [ ] **C11** Optimise group media streams.
- [ ] **C12** Add reactions and pinning.
- [ ] **C13** Forward to multiple chats.
- [ ] **C14** Prioritise queued operations and expand delivery diagnostics.
- [ ] **C15** Show an audio waveform and control playback speed.

## D. Protocol and documentation in NEP 5

- [ ] **D01** Extend the [TCP specification](PROTOCOL.md) with RESUME_AUTH, RESUME_TOKEN, PENDING_HISTORY, MENTION_SUGGEST, CHAT_ACTIVITY, call control and events, pagination, historical ACK behaviour and public mode.
- [ ] **D02** Document the [UDP wire format](UDP_MEDIA_PROTOCOL.md), including byte order, 77-byte header, 16-byte tag, 1,200-byte maximum, 1,107-byte payload, units, fragmentation, replay, key use, examples and rejection rules.
- [ ] **D03** Target jitter buffering and incomplete frame assembly under loss and delay. Existing tests covered the relay, replay, authentication and fragment metadata. Local synthetic tests can precede A04.
- [ ] **D04** Demonstrate ten message states, a blocked direct invitation and the evidence for claimed features. Observe JavaFX responsiveness under slow connections, file transfers and group calls. Keep the final revision tied to reviewed results.

## E. PostgreSQL and repeatable operations in NEP 6

- [ ] **E01** Audit mutations with durable side effects. MESSAGE_SEND already used `(sender_id, client_message_id)` and `request_hash`. ACK retained original times. Repeated FILE_PART, FINISH and CANCEL had tests. At the baseline GROUP_CREATE only took a title and description, so a lost response could lead to a duplicate group. Distinguish deliberate new operations from retries using durable operation IDs, reject changed content under an existing identity and cover lost responses for groups, status, call and upload creation. Coordinate with D01 and C14. Transfer resumption in C03 is a different concern.

## F. Non-functional acceptance in NEP 8

- [ ] **F01** Send text during an active WAV upload from the same or another account. Check responsiveness, delivery, ACK, SHA-256 and duplicates with an automated scenario and a short JavaFX demonstration. Separate text and voice tests cannot establish their interaction.
- [ ] **F02** Inspect effective Windows ACLs, other OS users' access, separation of application accounts, outbox, caches, settings and the submission archive. `PrivateFiles` applies owner-only POSIX access. Windows inherits ACLs. The JSON outbox contains plaintext. A02 covers public keys and network configuration. The audit did not establish a breach or a mandatory disk-encryption requirement.

## Evidence available on 14 December

| Section | Finding |
|---|---|
| 2.3 | pgAdmin showed current state in `user_presence`, status history in `user_status_messages`, session history in `sessions` and recipient times in `message_receipts`. Section 4.1.3 did not clearly request a separate history of every presence transition. |
| 3.3 | The selector used OP_ACCEPT, OP_READ and OP_WRITE. The client used Socket and SSLSocket outside the UI thread, so OP_CONNECT was inapplicable to that path. |
| 4.1 and 4.2 | The audit identified implementation for 22/22 core items. Five of six local items were accepted. Section 4.2.3 needed clarification and internet testing remained separate. |
| 5.1–5.3 | Application framing, event families and media loss handling were present. Consolidated documentation, direct client buffer tests and external evidence remained open. |
| 6 | Nine SQL migrations and 25 application tables included the 22 required tables. Keys, constraints, indexes, transactions and metadata-backed files were present. The GROUP_CREATE finding was based on source inspection. |
| 7 | The review covered main.fxml, MainController, ConversationActions, VoicePlayer, AccountContext, AccountManager, ChatApplication, ChatService and CallWindows. Requested controls were present. MESSAGE_DETAILS paged recipient timestamps. Created/Queued shared a presentation and Accepted could be brief. Service tests client01–03 did not measure JavaFX rendering. Decoding in `CallWindows.paint()` still needed multi-stream UI observation. |
| 8.1 | Four of five observed requirements were confirmed. Three accounts and a local three-person call were accepted. The TLS fixture fetched 1,105 pending items without measuring their full rendering. F01 remained open. |
| 8.2 | Framing, validation, disconnect, unavailable server/database, transfer, heartbeat and send deduplication checks passed. ReceiptFix added 19 assertions and a run of 157 real requests without errors. D03 and E01 remained distinct. |
| 8.3 | PBKDF2-HMAC-SHA256 at 600,000 iterations, TLS hostname verification, per-endpoint AES-GCM, replay checks, access controls and limits were present. There were 57 media/security assertions and certificate, hostname, permission and file checks. The trusted relay terminates encryption. Public-mode fixtures ran on loopback with test TLS. The 1 GiB quota check used metadata. Flyway warned about PostgreSQL 19 relative to verified 18. |

The supplied Maven log showed **15/15 groups**, 4,483 explicitly reported assertions, 6/6 projects and BUILD SUCCESS. The audit itself added no new runtime test or database changes.

| Local NIO mode | Clients | Publications | Events | Events/s | Sender p95 |
|---|---:|---:|---:|---:|---:|
| Memory | 20 | 200 | 4,000/4,000 | 14,616.70 | 3.273 ms |
| PostgreSQL | 20 | 200 | 4,000/4,000 | 14,388.50 | 8.820 ms |

No missing or duplicate events were reported. A separate TLS/PostgreSQL run produced 400 events from 20 clients and 20 publications in 0.07 s.

## Local completion candidate

The [later candidate](steps/STEP_11_NEP_LOCAL_COMPLETION.md) addressed 23 local positions in code, tests or documentation. That count describes coverage of work items. It does not certify 23 successful acceptance runs.

| ID | Candidate work | Remaining evidence or boundary at the time |
|---|---|---|
| A01 | Deferred | Public server |
| A02 | Deferred | Public TLS certificate |
| A03 | Deferred | Cross-network TCP/TLS |
| A04 | Deferred | UDP, NAT and multi-network calls |
| B01 | Account events, cursor and snapshot refresh | PostgreSQL reconnect, transient events expire |
| C01 | Revision-based edits | Database/UI rights and concurrent changes |
| C02 | Filtered history | Database/UI checks within one chat |
| C03 | Upload and download resume | Live process and TLS reconnect only |
| C04 | Adaptive PCM, JPEG size and frame rate | Real devices and loss |
| C05 | RTT, loss and throughput | Relay estimates and real measurements |
| C06 | Local dashboard, disconnect and revoke | UI checks, limited user administration |
| C07 | Independent tokens and fan-out to four devices | Opt-in `PMS_MULTI_DEVICE=true`, PostgreSQL, TLS and UI |
| C08 | Call and group invitation privacy | Database and UI permissions |
| C09 | Unanimous consent and WAV/JPEG archive | Signalling and UI, local archive only |
| C10 | Media key epochs | Independent subset, no forward secrecy against seed compromise |
| C11 | Receiver selects off, all or alternate frames | UDP check passed, real group calls separate |
| C12 | Reactions and pin | Database and UI |
| C13 | Multiple forward destinations | Separate writes, database and UI |
| C14 | Bounded priority outbox | Independent check passed, real load separate |
| C15 | Waveform and playback speed | Independent check passed, JavaFX player separate |
| D01 | TCP reference | Review against integrated code |
| D02 | UDP reference | Review against integrated code |
| D03 | Jitter, loss, media and relay checks | 33 buffer, 65 media and 30 recording/rotation assertions passed. Hardware separate. |
| D04 | Acceptance instructions | Real screenshots, presentation and final results |
| E01 | Operation receipts and start IDs | Database/TLS checks, limited legacy and transient replay guarantees |
| F01 | Text during voice transfer | Maven, PostgreSQL and live UI |
| F02 | POSIX and Windows audit/hardening tools | Effective access in Windows, local JSON remains plaintext |

During preparation, Java 21 parsed 105 Java sources and the selected subset passed 151 assertions (33 + 65 + 23 + 30). That preparation lacked a full Maven run, PostgreSQL, JavaFX and PowerShell 5.1. V10–V15 were yet to be applied to the application database there.

## Later evidence

The [deployment record](steps/STEP_12.md) covers the Azure VM, trusted TLS, PostgreSQL 16, load and PL-01. It distinguishes separate group-call and cross-network observations from a combined three-NAT experiment. Use [the current hosting guide](HOSTING.md) to reproduce the server configuration.
