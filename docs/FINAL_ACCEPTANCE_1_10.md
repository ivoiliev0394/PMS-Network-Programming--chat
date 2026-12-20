# Local acceptance report for Steps 1–10

> Historical record. For the current revision see the [documentation index](README.md), [test instructions](TESTING.md) and [release evidence](steps/STEP_12.md).

**13 December 2026** · Windows 11 · PowerShell 5.1 · Temurin 21.0.13.1 · Maven 3.9.11 · PostgreSQL 19.0

This report records developer-supplied logs and manual confirmations. The `PMS_Final_1_10` package had 8 replacements and 88 guards. Both DryRun and Apply passed. The schema ended at V8. The next commit was pending when this report was prepared.

## Automated regression

| Command | Environment | Result | Local completion time |
|---|---|---|---|
| `mvn clean install "-DskipTests" "-Dexec.skip=true"` | 78 Java files | 6/6 projects built in 3.758 s | 20:51:03 +02:00 |
| `mvn clean verify` | Isolated `pms_chat_test` owned by `pms_test` | 6/6 projects and 13/13 groups passed in 47.062 s | 20:52:44 +02:00 |

The reset flag applied solely to the disposable test database. Clear that flag and the password after execution.

| Group | Recorded pass |
|---|---|
| Backlog | 98 assertions |
| Password hashing | 7 assertions |
| Original demos | lab01–07 |
| Client service | client01–10 |
| Store pipeline | pipe01–05 |
| Session lifecycle | fix01–03 |
| TCP write | 5 TCP/TLS scenarios |
| Persistence | db01–10 |
| Authentication | TLS and PostgreSQL |
| Multiple accounts | Three independent accounts |
| Upgrade | 697 assertions |
| Files and voice | 137 assertions |
| Presence and notifications | 237 assertions, p01–18 |

Backlog, Upgrade, Files and Presence totalled 1,169 assertions across those four groups, up 119 from 1,050. An assertion count is distinct from a count of independent tests. Case p18 checked 105 notifications across two pages, order, duplicates and total unread. Case f12 rejected a corrupt temporary cache entry and downloaded a verified replacement. Upgrade checked group photo events, membership, permissions and persistence.

Flyway warned about PostgreSQL 19 against its verified version 18. The regression, including deliberate SQL failures, passed in the recorded environment.

## Local load

| Metric | Memory | PostgreSQL |
|---|---:|---:|
| Clients | 20 | 20 |
| Publications | 200 | 200 |
| Deliveries | 4,000/4,000 | 4,000/4,000 |
| Missing / duplicate / rejected | 0 / 0 / 0 | 0 / 0 / 0 |
| Events per second | 14,598.02 | 14,348.84 |
| Sender p95 in ms | 3.112 | 9.146 |

A separate TLS/PostgreSQL case produced 400 events from 20 clients and 20 messages in 0.08 seconds. These single-machine results describe the original environment.

## Manual acceptance

The developer confirmed the following behaviour through screenshots and written observations.

- **Relationships.** Contacts, blocks, pending and duplicate invitations, private-chat permissions, group roles, last-owner safeguards, refresh and transfer confirmation.
- **Photos.** Profile and group visibility, automatic resizing, removal and refresh. The final screenshots showed **Choose PNG/JPEG**, **Remove photo**, **Close** and the group avatar under **Conversations**. Follow-up confirmation covered close and refresh without manual reload.
- **Messages.** Retry after an uncertain result and restart produced one stored message. Checks covered state, quote author and delivery and read timestamps.
- **Attachments.** A PDF matched the original SHA-256. Checks covered extensions, 20 MiB transfers, rejection above 25 MiB, previews, voice, standalone WAV download (F-02), forwarding, quotes and offline history.
- **Presence.** Idle detection, expiring status, per-account settings, DND, Invisible, mute, custom duration (F-06), quiet hours, counters, tooltips, larger fonts, notifications and reconnection without extra system chat rows.
- **Cache and paging.** Images and voice reopened from cache. Fourteen notifications correctly left manual paging inactive. The over-100 case was automated in p18.

## Limits of this record

Manual cancellation was hard to reproduce during a fast transfer. Automated cancellation passed. Exact quiet-hour transitions and a UI with more than 500 unread messages lacked separate manual confirmation. Corruption was simulated with a temporary file. The original UI-01–17 numbering was reconstructed from notes. The observed features are the basis of acceptance.

Steps 1–10 were accepted locally. [Step 11](steps/STEP_11.md) covers public TLS, session recovery, synchronisation and authenticated group media. [Step 12](steps/STEP_12.md) covers later measurements and deployment. Keep dumps, passwords, private keys, `.local`, `target` and temporary files outside the submission.
