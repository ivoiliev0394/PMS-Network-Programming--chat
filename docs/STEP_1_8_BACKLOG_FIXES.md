# Steps 1–8 follow-up fixes accepted with Steps 9–10

> Historical record. For the current revision see the [documentation index](README.md), [test instructions](TESTING.md) and [release evidence](steps/STEP_12.md).

The backlog package drew on `PMS_Steps_1-8_Backlog.pdf`, `NEP.pdf` and the Step 8 and 9–10 archives. It preceded the live-call work.

| Area | Change |
|---|---|
| Private chat | `ConversationRepository` requires mutually ACCEPTED contacts regardless of profile visibility. UI copy and `UpgradeDemo` follow the same rule. |
| Photos | V8 added `photo_data`, PHOTO operations and dialogs. The server validates PNG/JPEG, 24 KiB and 512 × 512 limits, visibility and roles. The client scales and compresses photos. The account and group avatars have dedicated views. |
| Group roles | **Make owner** and last-owner protection accompany the separate ownership transfer operation. |
| Retry | `LocalOutbox` atomically persists the original `MESSAGE_SEND` and UUID before sending, up to 100 pending entries per authenticated scope. Success and permanent rejection clear the entry. Manual retry survives restart and clears the previous error row. |
| Receipts | `PauseTransition` schedules bounded 250 ms to 8 s backoff. Temporary ACK failures requeue. Permanent refusals terminate. Login rechecks scope and history. |
| Authentication | The server-wide in-memory `LoginLimiter` counts well-formed PASSWORD_AUTH attempts including successes, eight per account and 60 per IP in a fixed 60-second window. Restart clears these counters. Registration retains its connection limit. |
| Regression | `BacklogDemo`, `UpgradeDemo`, `FileTransferDemo`, `PresenceDemo`, Maven verification and a 20-client run were included. |

## Storage and failure boundaries

`.local/outbox/<scope>/<clientMessageId>.json` contains the request and its message text. Passwords and tokens stay outside it. Protect the directory with OS permissions and exclude it from Git. A random database-specific user scope prevents another account or a recreated database from loading unrelated drafts.

If the local write fails, the request stays unsent. A crash before persistence completes can lose the draft. An uploaded but unpublished attachment can expire and require uploading again. Preserve corrupt files for diagnosis rather than overwriting unreadable JSON. Keep local TLS material private.

The follow-up also covered standalone WAV saving, custom mute, per-chunk download access, SHA-256 and cache cleanup, and reconciliation of unread counts.

## Recorded outcome

The [local acceptance report](FINAL_ACCEPTANCE_1_10.md) records 13/13 Maven groups. Counts were 98 for Backlog, 697 for Upgrade, 137 for Files and 237 for Presence.
