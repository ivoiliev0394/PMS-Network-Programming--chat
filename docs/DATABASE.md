# PostgreSQL and Flyway migrations V1–V15

[Installation](../README.md) · [Step 4](steps/STEP_04.md) · [Isolated tests](TESTING.md) · [Migration files](../chat-server/src/main/resources/db/migration)

## Roles and configuration

Use PostgreSQL 15 or newer for the SQL syntax in this project. The recorded Azure installation used PostgreSQL 16 on loopback. The earlier Windows 11 installation used 19.0 on port 5432. Flyway warned that 18 was its last verified version in that run. The local `db01` check passed on 13 December 2026.

The [parent POM](../pom.xml) pins JDBC 42.7.10, HikariCP 5.1.0, Flyway 11.20.3 and Jackson 2.19.1.

| Database | Owner | Environment | Use |
|---|---|---|---|
| `pms_chat` | `pms` | `PMS_DB_URL`, `PMS_DB_USER`, `PMS_DB_PASSWORD` | Real accounts and manual checks |
| `pms_chat_test` | `pms_test` | `PMS_TEST_DB_URL`, `PMS_TEST_DB_USER`, `PMS_TEST_DB_PASSWORD` | Disposable automated checks that may reset the schema |

Use psql as an administrator for initial setup. Inspect `\du` and `\l` first. Create only missing roles and databases. Execute each `CREATE DATABASE` outside a transaction. The final three lines are optional for development.

```sql
CREATE ROLE pms LOGIN;
\password pms
CREATE DATABASE pms_chat OWNER pms;
CREATE ROLE pms_test LOGIN;
\password pms_test
CREATE DATABASE pms_chat_test OWNER pms_test;
```

Choose separate passwords at the prompts. In pgAdmin use **Login/Group Roles → Definition** for passwords and run the SQL statements separately without psql's backslash commands. Keep the application role unprivileged outside its database. Never point `PMS_TEST_DB_RESET=YES`, Flyway clean, DROP or TRUNCATE at application data.

## Migration history

The server runs Flyway at startup. Keep applied migrations intact and add new numbered migrations for schema changes. The development step number and migration version are independent.

| Migration | Schema change |
|---|---|
| V1–V2 | Core and supporting tables, 22 application tables in the initial schema. |
| V3 | Password hash format constraint. Legacy users may have a null hash. |
| V4 | `messages.request_hash` for idempotent sends. |
| V5 | `message_hidden` and `chat_settings.cleared_through_id` for personal deletion. |
| V6 | `messages.attachment_id` and attachment-based voice metadata. Step 9 reuses existing tables. |
| V7 | `user_presence.preferred_state`, `user_settings` and notification and expiring-status indexes. |
| V8 | Profile and group `photo_data` with a 32,768-character Base64 limit, plus a unique random `users.retry_scope` UUID. |
| V9 | `session_resume_tokens` stores token hashes. The resume lifetime is 12 hours. |
| V10 | `group_create_requests` records the creator, operation ID, fingerprint and original chat ID. |
| V11 | Message revisions, edit and pin timestamps, a partial unique index for a live pin and `message_reactions`. |
| V12 | `user_profiles.allow_calls` and `allow_group_add` default to true for existing accounts. |
| V13 | `operation_receipts`, `account_events` and `messages.request_identity` support replay and synchronisation. |
| V14 | Resume token primary key becomes `(user_id, token_hash)` to support independent devices. |
| V15 | Durable upload and call initiation IDs, plus attachment start request hashes. |

**Why keep the original chat ID after deletion?** V10 records the operation, group and OWNER membership in one transaction. The key is `(user_id, operation_id)`. The user FK cascades on deletion. The chat ID deliberately has no FK to `chats` so a retry after group deletion cannot recreate it. The receipt stores a SHA-256 fingerprint without the raw request. V11 keys reactions by `(message_id, user_id, emoji)` with cascading references.

## Table map

The V15 check reported **29 application tables** plus `flyway_schema_history`. Earlier totals were 23 after V5, 24 after V7–V8, 26 after V10 and 27 after V11–V12.

| Domain | Tables |
|---|---|
| Accounts and sessions | `users`, `user_profiles`, `sessions`, `session_resume_tokens` |
| Contacts | `contacts`, `contact_categories`, `contact_blocks` |
| Conversations | `chats`, `chat_members`, `chat_settings`, `group_create_requests` |
| Messages | `messages`, `message_quotes`, `message_forwards`, `message_mentions`, `message_receipts`, `message_hidden`, `message_reactions` |
| Presence and notifications | `user_presence`, `user_status_messages`, `notifications`, `notification_settings`, `user_settings` |
| Files and voice | `attachments`, `voice_messages` |
| Live calls | `calls`, `call_participants` |
| Reconciliation | `operation_receipts`, `account_events` |

## Access and consistency

[DbConfig](../chat-server/src/main/java/labnet/db/DbConfig.java) reads settings. [Database](../chat-server/src/main/java/labnet/db/Database.java) owns the pool and migrations. HikariCP allows eight connections, with three seconds to acquire a connection and five seconds per SQL statement. `StoreGateway` serialises writes and separates reads from network processing. `PostgresChatStore` delegates to the [repositories](../chat-server/src/main/java/labnet/db). Prepared statements parameterise values.

- Membership and privacy are checked server-side. The visibility options are `EVERYONE`, `CONTACTS` and `NOBODY`. A block in either direction takes priority.
- Publication follows commit. Offline recipients retrieve persisted history. A matching sender, UUID and payload recover the same message ID. A changed request can conflict. The request fingerprint covers operation parameters and content.
- `message_receipts.delivered_at` and `read_at` are separate from acceptance. `chat_settings.muted_until` controls a chat's mute period.
- **Delete for me** hides one message. **Delete conversation for me** saves a history cutoff. **Delete for everyone** marks an owned text, file or voice message with `deleted_at`. Quotes and forwarded copies can survive. Only an owner can delete a group.

## Read-only checks

Use a permitted connection to the chosen database. The second query excludes Flyway history.

```sql
SELECT version, description, success FROM flyway_schema_history
WHERE version IS NOT NULL ORDER BY installed_rank;
SELECT count(*) FROM information_schema.tables
WHERE table_schema = 'public' AND table_type = 'BASE TABLE'
  AND table_name <> 'flyway_schema_history';
```

For a disposable fixture, inspect related rows in psql or pgAdmin. The first count here includes Flyway. The Step 8 retry example had one row with ID 99. A fresh database will assign different IDs.

```sql
SELECT version, description, success
FROM flyway_schema_history ORDER BY installed_rank;

SELECT count(*) AS tables_in_public
FROM information_schema.tables
WHERE table_schema = 'public' AND table_type = 'BASE TABLE';

SELECT id, chat_id, sender_id, client_message_id, created_at
FROM messages
WHERE content = 'Idempotency retry test 002';

SELECT * FROM message_hidden;
SELECT * FROM message_receipts;
SELECT * FROM message_mentions;
SELECT * FROM message_quotes;
SELECT * FROM message_forwards;

SELECT id, file_name, content_type, size_bytes, status, message_id, created_at
FROM attachments ORDER BY id DESC LIMIT 20;
SELECT * FROM voice_messages;
```

Keep account contents and hashes private. For password checks inspect format or presence without printing stored values.

## Back up before changing the schema

Stop writers and clients during a coordinated backup. With `pg_dump` and `pg_restore` in PATH, the following PowerShell block creates a custom-format dump outside the project. Choose a private destination if the desktop is shared or synced.

```powershell
$backup = Join-Path $env:USERPROFILE ("Desktop\pms_chat_" + (Get-Date -Format yyyyMMdd_HHmmss) + ".backup")
pg_dump -h localhost -p 5432 -U pms -Fc -f $backup pms_chat
if ($LASTEXITCODE -ne 0) { throw "Backup failed" }
pg_restore -l $backup
if ($LASTEXITCODE -ne 0) { throw "Backup validation failed" }
```

Back up `PMS_FILES_DIR` (default `.local/files`) and `PMS_RECORDINGS_DIR` (default `.local/recordings`) at the same point. Attachments are stored as `<storage_path>.bin` on disk. A database dump contains the metadata only. Protect all copies, including the service configuration and TLS files.

`pg_restore -l` checks that the archive catalog is readable. Validate a recovery by restoring into an isolated empty database with separate copies of the files. Check migration history, message counts, attachment access and checksums before relying on the backup. Rolling back Java files leaves SQL migrations in place.

[Step 4 measurements](archive/BENCHMARK_STEP_04.md) · [Server upgrades](HOSTING.md#7-upgrades-and-rollback)
