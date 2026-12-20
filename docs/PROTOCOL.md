# LabNet application protocol

[Architecture](ARCHITECTURE.md) · [Transport](steps/STEP_01.md) · [Messaging](steps/STEP_08.md) · [Files](steps/STEP_09.md) · [Presence](steps/STEP_10.md) · [UDP v2](UDP_MEDIA_PROTOCOL.md)

Three version numbers describe different things. The binary frame header is version **1**. The JSON application protocol negotiated by HELLO is **2**. Flyway migrations through **V15** describe the database that backs durable operations.

## Transport and framing

The desktop connects over TCP 9000 with TLS 1.3. Local `DemoKeys` material stays in `.local/tls`. A [public deployment](HOSTING.md) uses PostgreSQL, a trusted external PKCS12 keystore and hostname verification. Public mode disables teaching diagnostics and the UDP 9001 counter. Live media uses UDP 9002.

[Frame](../chat-common/src/main/java/labnet/Frame.java) uses big-endian integers.

```text
version (1 B) | type (1 B) | length (4 B) | requestId (8 B) | body
```

The six-byte prefix contains version, type and length. `length = 8 + body.length` ranges from 8 to 65,536, so the body holds at most 65,528 bytes. Read the entire declared payload even when TCP splits it across reads. Positive request IDs correlate replies. Server events use zero. `Named` is one unsigned name-length byte, the ASCII name matching `[A-Za-z0-9_-]{1,24}` and the remaining value bytes.

On each connection, start with a positive request ID and increase it strictly for each new request. For example, retry a logical send with the same `clientMessageId` and a **new** frame ID. [Session](../chat-server/src/main/java/labnet/transport/Session.java) closes the connection if an ID fails to increase, a client sends an event frame or a fifth request arrives while four are outstanding. Wait for other replies before sending `QUIT` to avoid `IN_FLIGHT`.

| Frame | Code | Purpose |
|---|---|---|
| PING / QUIT | `0x01` / `0x03` | Empty-body keepalive and orderly exit |
| LOGIN | `0x10` | Select the authenticated username |
| PASSWORD_AUTH / REGISTER / RESUME_AUTH | `0x16` / `0x17` / `0x18` | Named credential operations |
| JSON | `0x30` | UTF-8 object with a `type` field |
| FILE_PART / FILE_CHUNK | `0x31` / `0x32` | Binary upload data and download range request |
| OK / DATA | `0x80` / `0x81` | Acknowledgement or result bytes |
| EVENT / EVENT_JSON | `0x82` / `0x83` | Unsolicited legacy or JSON event |
| ERROR | `0xff` | Error code for the request |

`DATA` for a JSON operation normally contains a JSON result, including results whose inner type is `OK`. `FILE_CHUNK` returns raw bytes. The [historical protocol](archive/PROTOCOL_1_4.md) covers the teaching commands and byte examples.

## Authenticate and negotiate

1. Establish TLS. To register, send `REGISTER` with `Named(username, UTF-8 password)`. Registration and authentication are separate requests.
2. Send `PASSWORD_AUTH` using the same structure. For a resumed connection use `RESUME_AUTH` with the username and 32 raw token bytes. Wait for `OK`.
3. Send `LOGIN` with the username and wait for `OK`. Send JSON `{"type":"HELLO","protocol":2}`.
4. Read `HELLO_OK` with `protocol`, `user`, `generalChatId`, `serverTime` and `heartbeatTimeoutMs`. Check advertised file limits and `mediaPort` when available. Start processing events as well as replies.
5. A password-authenticated real session that has negotiated v2 and has not resumed can request `RESUME_TOKEN`. The response carries `token` as 64 hex characters. Decode it to 32 bytes for the next resume. Keep it only in RAM, away from logs, preferences and outbox files.

The database stores a token hash with a 12-hour lifetime. Connected logout revokes the device credential. Reconnect uses bounded backoff with jitter. Expired credentials require login. In ordinary single-session operation a new password login replaces the previous credential. With `PMS_MULTI_DEVICE=true`, V14 supports independent tokens for up to four sessions per account. Concurrent reuse of one token is rejected. First and last connected devices control online presence.

Without database configuration the teaching `MemoryChatStore` is available. The client never silently downgrades a real login to legacy `AUTH`. Legacy `SEND`, `BROADCAST` and `USERS` cannot bypass real-account permissions.

## JSON operations

[Room](../chat-server/src/main/java/labnet/Room.java) dispatches requests. [ConversationRepository](../chat-server/src/main/java/labnet/db/ConversationRepository.java) and the specialised services validate authentication, allowed fields, types and rights. Tables omit `type`. A trailing `?` marks an optional field. See [retry identity](#retry-identity-and-synchronisation) for operation IDs.

### Profiles, contacts and groups

| Operation | Fields and behaviour |
|---|---|
| `PROFILE_GET` / `PROFILE_SUMMARY` | `username` optional for GET, required for SUMMARY |
| `PROFILE_UPDATE` | `firstName`, `lastName`, `email`, `birthDate`, `about`, `visibility`. Omitting personal data allows clearing fields while retaining visibility. |
| `PROFILE_PHOTO_GET` / `PROFILE_PHOTO_SET` | `username?` for GET, `photo` for SET |
| `GROUP_PHOTO_GET` / `GROUP_PHOTO_SET` | `chatId`, plus `photo` for SET |
| `PRIVACY_GET` / `PRIVACY_SET` | GET has no arguments. SET takes booleans `allowCalls` and `allowGroupAdd`. Returns `PRIVACY`. Restrictions apply to new invitations. |
| `OUTBOX_SCOPE` | No fields. Returns `scope` for the authenticated database account. |
| `SEARCH_USERS` | `prefix` |
| `CONTACTS` / `BLOCKS` | `afterName?` |
| `CONTACT_REQUEST` / `CONTACT_ACCEPT` / `CONTACT_DECLINE` / `CONTACT_REMOVE` | `username`. REMOVE can also cancel an outgoing request. |
| `BLOCK` / `UNBLOCK` / `PRIVATE_OPEN` | `username`. Private messaging requires mutual acceptance and no block. |
| `CATEGORIES` / `CATEGORY_CREATE` | `afterId?` for the list, `name` for creation |
| `CATEGORY_RENAME` / `CATEGORY_DELETE` | `categoryId`, plus `name` for rename |
| `CATEGORY_MOVE` | `username`, `categoryId` or null to unassign |
| `CHAT_LIST` | `beforeId?`. Includes `peer` for private chats, `unread` and `muted_until`. |
| `GROUP_CREATE` / `GROUP_EDIT` | `title`, `description?`. EDIT requires `chatId`. CREATE supports `operationId`. |
| `GROUP_MEMBERS` | `chatId`, `afterName?` |
| `GROUP_LEAVE` / `GROUP_DELETE` | `chatId` |
| `GROUP_ADD` / `GROUP_REMOVE` / `GROUP_TRANSFER` | `chatId`, `username` |
| `GROUP_ROLE` | `chatId`, `username`, `role` |

Photos use Base64 PNG/JPEG or null, up to 24 KiB and 512 × 512 pixels. `PhotoPreparation` prepares the image before SET. `PHOTO` responses include `photo`. Profile visibility and group membership gate reads. Writes require ownership of a profile or owner/admin privileges for a group. `GROUP_PHOTO_CHANGED` contains `chatId` only. Current group members refetch the image with a new permission check.

CONTACTS, BLOCKS, GROUP_MEMBERS and MESSAGE_DETAILS page by ascending username with `afterName`. CATEGORIES uses ascending `afterId` and CHAT_LIST descending `beforeId`. Follow `hasMore` and `nextCursor` for pages of up to 50. MESSAGE_DETAILS pages receipts without marking messages read.

### Messages and history

Example request body with illustrative IDs.

```json
{"type":"MESSAGE_SEND","chatId":42,"clientMessageId":"6e0bf875-64c1-43b0-b598-cdbaed3df312","content":"@test_maria Hello"}
```

| Operation | Fields and result |
|---|---|
| `MESSAGE_SEND` | `chatId`, `clientMessageId`, one of `content`, `forwardId` or `attachmentId`, and permitted `quotes?`. Returns `MESSAGE_ACCEPTED` with the client UUID and persisted message. |
| `MESSAGE_ACK` | `messageId` and boolean `read`. Reading also implies delivery. |
| `MESSAGE_DETAILS` | `messageId`, `afterName?`. Individual delivery and read timestamps, quotes, mentions and forwarding metadata. |
| `MESSAGE_HIDE` / `MESSAGE_DELETE` / `CHAT_CLEAR` | `messageId` for a single item, `chatId` for a personal history cutoff |
| `CHAT_HISTORY` | `chatId`, `beforeMessageId?`, `limit?`. Returns `HISTORY_PAGE` with `messages` and `hasMore`. |
| `CHAT_SEARCH` | Same paging plus at least one of `author`, `content`, `dateFrom` or `dateTo` |
| `PENDING_HISTORY` | `afterMessageId` starts at 0. Up to 50 pending messages by increasing ID within the byte budget. Advance to the last ID. |
| `MENTION_SUGGEST` | `chatId`, `prefix` of 0–24 allowed ASCII characters. Up to ten eligible usernames after membership and send checks. |
| `CHAT_ACTIVITY` | `chatId`, `activity` of `TYPING`, `RECORDING` or `STOP`. Transient event for peers. Throttle 500 ms with an immediate STOP for the current activity. |
| `MESSAGE_EDIT` | `messageId`, `content`, `revision`. Author's TEXT only. An unchanged edit is harmless. Stale changed edits return `EDIT_CONFLICT`. |
| `MESSAGE_REACTION` | `messageId`, `emoji` (👍, ❤️, 😂, 😮, 😢, 🎉), `active` boolean. Unique per user, message and emoji. |
| `MESSAGE_PIN` / `CHAT_PINNED` | Set `messageId` and `active`, or retrieve by `chatId`. One live pin per chat, managed by group owners/admins or private members. The returned snapshot is visibility-filtered. |

Text is limited to 4,096 UTF-8 bytes. Up to five visible messages from the same chat can be quoted with excerpts up to 500 characters. `@username` must match an eligible member at a valid boundary. Self-mentions do not notify the author. A forward requires a visible source. The UI preflights capacity and sends a separate UUID per target, allowing independent acceptance and retry.

History pages use 20 messages by default, up to 100 and a JSON byte budget. Items are chronological within a page. For older results use the smallest previous message ID as the exclusive cursor. Search has the same access checks. Author comparison is exact and case-insensitive. Content is a literal case-insensitive substring up to 256 characters. Inclusive UTC dates use `YYYY-MM-DD`. Filters combine with AND. Searching the selected chat does not trigger a read acknowledgement.

`MESSAGE` carries the message and available extras. `RECEIPT` reports aggregate status to the author. `CHAT_CHANGED`, `MESSAGE_DELETED` and `CHAT_CLEARED` prompt view updates. `MESSAGE_UPDATED` includes the visible message with revision, optional `editedAt`, pin and reaction counts. Existing quotes and forwards retain their snapshots. An edit refreshes an existing preview without generating a new mention notification.

An existing receipt updates idempotently. A verified visible pre-join message with no receipt can return OK without creating a row or event. A sender's own ACK, an invisible item and a missing post-join receipt remain subject to rejection.

## Retry identity and synchronisation

| Identity | Scope and behaviour |
|---|---|
| `clientMessageId` | A logical send. Same sender and identical request return the original message ID without another publication. Reusing the ID with different parameters returns `CLIENT_ID_CONFLICT`. New rows can retain a raw request fingerprint. |
| `operationId` on GROUP_CREATE | V10 stores the original chat ID and title/description fingerprint with the owner membership. Retrying after deletion cannot recreate the group. A new ID is a new intent. The UI keeps pending creation in the open Groups view. |
| `operationId` on [durable mutations](../chat-common/src/main/java/labnet/protocol/OperationPolicy.java) | V13 stores the canonical hash and owner-scoped response in the same transaction. Retain the UUID across uncertain outcomes within the logical login. Different data conflicts. Legacy requests lacking IDs have no general replay guarantee. |
| `operationId` on FILE_UPLOAD_START or CALL_START | V15 applies resource-specific replay rules. Access to an abandoned transfer or ended call is never recreated by a retry. |

`SYNC_EVENTS` accepts `checkpoint:true` or a nonnegative `afterEventId`. The response has `items`, `latestEventId`, `nextEventId`, `hasMore` and `snapshotRequired`. The account journal retains up to 4,096 invalidations per account, without message bodies, keys or tokens. The cursor is session-local. A gap requires an authorised snapshot refresh. `ACCOUNT_SYNC` invalidates sibling-device state. Refresh history and pending items on reconnect. Transient typing and obsolete call events are not replayed.

## Files and voice messages

After HELLO in real mode, `maxFileBytes` is 26,214,400 and `filePartBytes` is 32,768. Demo mode omits these fields and returns `BAD_TYPE` for transfers.

| Request | Body | Result |
|---|---|---|
| `FILE_UPLOAD_START` | `fileName`, `contentType`, `size` from 1 to max, `sha256` as 64 lowercase hex characters, `voice?`, `resumable?`, `operationId?` | `FILE_UPLOAD_READY` with `uploadId`, `partBytes` and `parts`. Resumable grants add `resumeKey` and `received` part indexes. |
| `FILE_UPLOAD_RESUME` | `uploadId`, `resumeKey`, `sha256` | `FILE_UPLOAD_READY` for the authorised owner of a recoverable upload |
| `FILE_PART` | Upload ID (8 bytes), zero-based part (4 bytes), raw bytes | `OK` |
| `FILE_UPLOAD_FINISH` | `uploadId` | `FILE_UPLOAD_DONE` with `attachmentId`, `fileName`, `size`, `sha256` and optional `durationMs` |
| `FILE_UPLOAD_CANCEL` | `uploadId` | `OK`, including an already absent upload |
| `MESSAGE_SEND` | `chatId`, `clientMessageId`, `attachmentId` without content | `MESSAGE_ACCEPTED` with kind FILE or VOICE |
| `FILE_DOWNLOAD_OPEN` | `attachmentId` | `FILE_DOWNLOAD_READY` with `attachmentId`, `fileName`, `contentType`, `size`, `sha256` and `partBytes` |
| `FILE_CHUNK` | Attachment ID (8 bytes), offset (8 bytes), length (4 bytes, 1 to partBytes) | Raw bytes in `DATA` |

The part count is `ceil(size / partBytes)`. All except the final part have full length. Repeated parts overwrite the same offset. A connection has two upload slots and 16 download grants with oldest eviction. The server allows 32 active uploads. A non-resumable disconnect aborts an unfinished upload. Resumable state can survive disconnection for up to 120 seconds of inactivity within the running server. Reopening an identical start can recover a live grant or a completed result. Resend only missing parts.

FINISH verifies size and SHA-256 on disk. Voice requires PCM WAV, 8/16 bits, one or two channels, 8–192 kHz and up to 15 minutes. A valid `.part` becomes `.bin`. A repeated FINISH after success can retrieve the same metadata. In `901403e`, `FileService.persistReady` retries the final database transition on `BUSY` and `EXPIRED` for up to five total attempts. Shutdown stops retries. Exhaustion releases the slot and requests cleanup. A rejected cleanup leaves startup to reconcile the row. [Recovery results](steps/STEP_12.md).

Only the uploader can first publish the attachment. The message shows the name or `Voice message (m:ss)`. Metadata includes ID, filename, content type, size, hash and applicable duration, codec and sample rate. Forwards share the original attachment. Downloads require at least one visible reference. Unknown IDs also return `FORBIDDEN`. Every chunk rechecks access. Reopen after reconnect and verify size and hash before reuse. Partial transfers do not survive a server restart. Client bulk requests run at lower priority with a fairness opportunity after four interactive tasks.

## Presence and notifications

Real accounts negotiate `heartbeatTimeoutMs=45000`. Any client frame refreshes liveness. After 15 seconds of outbound silence the client sends PING, bounded by one third of the advertised timeout. A PING unanswered for ten seconds closes the connection. Server expiry reports `HEARTBEAT_TIMEOUT`. Protocol 1 has no heartbeat.

| Request | Fields and response |
|---|---|
| `PRESENCE_LIST` | Returns `self` and visible related users in `items`. |
| `PRESENCE_SET` | `state` of ONLINE, AWAY, BUSY, DO_NOT_DISTURB or INVISIBLE. Optional `auto:true` only moves Online to Away or automatic Away to Online. Returns `PRESENCE`. |
| `STATUS_SET` / `STATUS_CLEAR` | SET takes visible `text` of 1–140 characters without controls and optional `expiresInMinutes` from 1 to 10,080. Both return `PRESENCE`. |
| `SETTINGS_GET` / `SETTINGS_SET` | SET takes `awayAfterMinutes` (0–240), `showPreview`, `quietFrom` and `quietTo` (distinct HH:mm or both null), `fontSize` (11–20) and `notifications` entries containing type, enabled, sound and visual. Both return `SETTINGS`. |
| `NOTIFICATIONS` | `limit?` of 1–100, default 50, and `beforeId?`. Returns unread and newest-first items. |
| `NOTIFICATIONS_READ` | Optional `ids`, otherwise all. Returns `OK` with unread count. |
| `CHAT_MUTE` / `CHAT_UNMUTE` | `chatId`. Mute also needs either `minutes` (1–527,040) or `forever:true`. Returns `OK` with chat ID and `mutedUntil` as an ISO timestamp, `forever` or null. |

A `PRESENCE` event carries username, state and optional `statusText`, `statusExpiresAt` and `lastSeenAt`. Only Offline can expose last seen. Invisible appears Offline to other people. Blocks and `profile_visibility` filter related contacts and private partners. Visibility changes refresh the affected peers.

`NOTIFICATION` carries `notification`, `sound` and `visual`. The notification includes type, creation time, read state and applicable ID, chat ID, message ID, actor and text. Types include CONTACT_ONLINE, CONTACT_OFFLINE, MESSAGE, VOICE_MESSAGE, FILE, MENTION, CONTACT_REQUEST, CALL_INVITE and GROUP_CHANGE. The last four are persisted with IDs. Disabled types are suppressed. A disabled mention falls back to ordinary message policy. Muting allows enabled mentions through, while DND suppresses sound and pop-ups. Disabling previews omits message text. Deletion removes related alerts for everyone, hiding and clearing only for the user. The client applies quiet hours. See [Step 10](steps/STEP_10.md).

## Calls and recording

| Request | Fields | Result |
|---|---|---|
| `CALL_START` | `chatId`, `media` AUDIO or VIDEO, `operationId?` | `CALL_JOINED` for the initiating device, `CALL_INVITE` for invitees and `CALL_STATE` |
| `CALL_JOIN` | UUID `callId` | `CALL_JOINED` and state update |
| `CALL_LEAVE` | `callId` | Leave or decline an invitation |
| `CALL_END` | `callId` | Initiator ends the call and peers receive `CALL_ENDED` |
| `CALL_RECORD_REQUEST` | `callId` | Consent request including `consentId` and `requester` |
| `CALL_RECORD_CONSENT` | `callId`, `consentId`, boolean `allow` | Record a participant's choice |
| `CALL_RECORD_STOP` | `callId` | Stop or withdraw consent |

`CALL_JOINED` carries `callId`, `chatId`, `media`, `initiator`, UUID `endpoint`, hex-encoded 32-byte `up` and `down` seeds and UDP `port`. Keep credentials inside TLS. Invitations and ended events share the first four fields. State includes the username-to-endpoint participant mapping. The invite window is 60 seconds. Limits are one joined call per account, 2–8 participants, 16 simultaneous calls and 64 relay endpoints.

The joining device controls its media endpoint. Identical starts can recover a live grant on that device. Changed or ended starts are rejected. Authorised repeated leave/end can be harmless. A change of permission or disconnect may end a call.

Recording requires unanimous explicit consent of the joined roster before capture. Refusal, withdrawal, timeout, a roster change, disconnect or limits stop or cancel recording. `CALL_RECORD_STATE` reports `active` and `reason`. `CALL_RECORD_SAVED` reports `recordingId` and `saved`. The trusted server stores per-source WAV, complete JPEG frames and a timing index in a private archive. There is no public recording download or automatic MP4 export.

## Error handling

| Code | Interpretation |
|---|---|
| `BAD_PAYLOAD` / `BAD_TYPE` | Invalid data, unexpected fields or unsupported operation |
| `FORBIDDEN` / `CONTACT_REQUIRED` / `NO_SUCH_USER` | Permission, contact or user eligibility failure |
| `CLIENT_ID_CONFLICT` / `EDIT_CONFLICT` | Changed intent under an existing UUID or stale edit revision |
| `MESSAGE_DELETED` | Referenced item was deleted |
| `FAILED` / `BUSY` / `EXPIRED` | General failure, rejected admission or expired queue wait |
| `FILE_TOO_LARGE` / `UPLOAD_LIMIT` / `FILE_DISK_SPACE` | Size, connection slot or storage constraint |
| `UPLOAD_NOT_FOUND` / `FILE_NOT_READY` | Upload unavailable or attachment cannot be published |
| `FILE_PART_INVALID` / `FILE_INCOMPLETE` | Invalid part index or length, or missing parts at FINISH |
| `FILE_INTEGRITY` / `BAD_VOICE` | Size or digest mismatch, or invalid voice format |

For an uncertain send, `LocalOutbox` preserves the original request and UUID within the authenticated database scope. `AccountContext` retains temporary failures for explicit retry and removes final refusals. Check the operation's identity rules before retrying. Keep tokens, credentials and private content out of logs.
