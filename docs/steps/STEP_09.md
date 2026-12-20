# Step 9 — Files and voice messages

[Project](../../README.md) · [Index](../README.md) · [Previous](STEP_08.md) · [Next](STEP_10.md)

## Try a transfer

Choose **Attach file** in a private chat, send a small document, download it from the second account and compare SHA-256. Repeat in a group and with an offline recipient. **Record voice** starts the microphone. Press again to send or use **Discard**. The second account can play, pause, seek and save a WAV copy.

| Feature | Behaviour |
|---|---|
| Upload | Accepts 1 byte to 25 MiB. The desktop reports the name, size and limit for invalid files. Progress and Cancel remain available during transfer. |
| Download | The file card displays its type, name and size. Choose a destination and verify all bytes before accepting the download. |
| Voice | The desktop records uncompressed mono 16 kHz, 16-bit WAV for up to ten minutes, approximately 32 KB/s or 19 MB for ten minutes. |
| Reuse | A forwarded message references the same attachment. A recipient can retrieve it from history after reconnecting. Cleanup accounts for remaining references. |

## From a file to a message

| Request | Payload | Successful result |
|---|---|---|
| `FILE_UPLOAD_START` | Name, content type, size, SHA-256 and optional voice, resume and operation fields | `FILE_UPLOAD_READY` with upload ID, part size and count |
| `FILE_PART` (0x31) | 8-byte upload ID, 4-byte part index and raw bytes | `OK`, with up to two parts in flight |
| `FILE_UPLOAD_FINISH` | Upload ID | `FILE_UPLOAD_DONE` with attachment ID and optional voice duration |
| `MESSAGE_SEND` | Chat ID, client UUID and attachment ID | `MESSAGE_ACCEPTED` with kind `FILE` or `VOICE` |
| `FILE_DOWNLOAD_OPEN` | Attachment ID | Authorised connection grant and metadata |
| `FILE_CHUNK` (0x32) | 8-byte attachment ID, 8-byte offset and 4-byte length | `DATA` containing raw bytes after a fresh access check |

See the [wire reference](../PROTOCOL.md#files-and-voice-messages). The 32 KiB part fits the 65,528-byte frame body and avoids Base64 expansion. The server checks declared size before accepting data. Part `i` always goes to offset `i × 32768`. Retrying an uncertain part overwrites the same range. Pull-based downloads let slow clients request data when ready, keeping the session within its 64-frame and 256 KiB output limits.

`FileService` writes a private temporary file, verifies its size and digest once and reads WAV metadata when appropriate. The server accepts valid PCM WAV with one or two channels, 8 or 16 bits, 8–192 kHz and up to 15 minutes within the file size limit. Java Sound handles recording and playback. File publication then uses the normal message UUID and access checks.

## Recovery and storage

- Ordinary unfinished uploads are cancelled on disconnect. An opt-in resumable upload can be reclaimed by the same authorised owner using the resume key and hash while the server process retains it. Send only missing parts. A restart or expiry requires a new upload.
- In `901403e`, `BUSY` and `EXPIRED` during the database transition to `READY` allow up to five total attempts. The file stays verified during these retries. See [the finalisation regression](STEP_12.md).
- V6 introduced `messages.attachment_id` for FILE and VOICE. A forward shares the same ID. `voice_messages` uses the attachment key and a unique `message_id` assigned on first send. A partial status index supports cleanup.
- `attachments.status` normally moves from `UPLOADING` to `READY` and eventually `DELETED`. Cancellation, invalid data or a failed non-resumable transfer can lead to `FAILED`. Startup reconciles abandoned uploads if immediate cleanup failed.
- PostgreSQL stores metadata. Disk names under `PMS_FILES_DIR` default to `.local/files/<random-uuid>.bin`. The client-supplied filename is display data. Server-side storage has no built-in disk encryption or malware scanner.

## Image previews and caches

PNG, JPEG and BMP have previews. Images up to 5 MiB load automatically. **Show image** fetches a larger original on demand. Open the viewer to save a copy or press Escape to close it. The server generates no thumbnails.

The client reads dimensions before decoding and declines previews above 40 megapixels. Renaming text or a GIF to PNG does not change its detected format. Animated GIF, WebP, HEIC, SVG and video remain ordinary downloads. A missing network response can expose **Try again**. An invalid image cannot be repaired by downloading the same bytes again.

Background decoding targets up to 640 × 520 and displays up to 320 × 260 without enlarging small images. The thumbnail set retains the latest 60. The viewer limits decoding to twice the screen size. Account-specific images and voice data live under `.local/cache/images` and `.local/cache/voice`. Sent images can be cached directly. Check size and SHA-256 before reuse and replace corrupt copies. V8 profile and group photos use separate PHOTO operations.

## Execution and code

| Worker | Work |
|---|---|
| `chat-selector` | Frame parsing and dispatch without waiting for disk or JDBC |
| `file-io-1/2` | Writes, reads and verification, with a 64-job queue and `BUSY` on saturation |
| `store-writer` and read pool | Attachment rows and download permissions |
| `file-sweeper` | Idle checks every 30 seconds. Periodic cleanup roughly every five minutes covers deleted and unsent uploads older than 60 minutes. |
| `file-upload-*` and `file-download-*` | Virtual threads share two of four per-account request slots, preserving room for interactive work. |
| `voice-recorder` and `voice-open` | Microphone access and audio opening away from the FX thread |

Trace [FileTransfer](../../chat-common/src/main/java/labnet/client/FileTransfer.java), [FileService](../../chat-server/src/main/java/labnet/files/FileService.java), [AttachmentRepository](../../chat-server/src/main/java/labnet/db/AttachmentRepository.java) and [Wav](../../chat-common/src/main/java/labnet/media/Wav.java). `Room` and `ConversationRepository` connect transfers to messages. JavaFX uses `AccountContext`, `Transfer`, `MainController`, `ImageViewer`, `VoiceRecorder` and `VoicePlayer`.

## Regression matrix

Run `file-transfer-checks` with a [disposable database](../TESTING.md). `FileTransferDemo` passed 137 assertions on 13 December 2026 and 178 in the later release run. These figures describe successive revisions.

| ID | Scenario |
|---|---|
| f01 | Reordered and repeated parts, repeated FINISH and sanitising `../../secret/report.pdf` to `report.pdf` |
| f02 | File delivery, idempotent send, verified download and invalid byte ranges |
| f03 | Outsider, unknown ID, chunk before OPEN and another user's attachment |
| f04 | Oversize, empty, malformed hash, MIME type, unexpected fields and invalid voice declaration |
| f05 | Bad index or length, different peer, incomplete file, upload limits, repeated cancellation and UUID conflict |
| f06 | Wrong digest produces `FILE_INTEGRITY`, a failed row, cleanup and refusal to publish |
| f07 | Disconnect aborts an ordinary upload and removes the partial file |
| f08 | Verified 1,500 ms PCM at 16 kHz, invalid WAV rejection and no outsider event |
| f09 | Forward, delete original and keep bytes until the last reference is removed |
| f10 | Unsent upload expiry |
| f11 | Offline recipient, server restart, history and download |
| f12 | 20 MiB transfer, progress, cache validation, temporary cleanup, cancellation and voice API |
| f13 | In-memory mode refuses file operations with `BAD_TYPE` |

Manual scenarios include oversized files, interrupting a transfer, invalid and large image previews, voice playback on both accounts, forwarding and access denial. WAV download with automatic extension passed. Fast uploads made manual cancellation hard to reproduce. Automated cancellation passed. See the [acceptance report](../FINAL_ACCEPTANCE_1_10.md).
