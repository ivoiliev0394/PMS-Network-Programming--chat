# Step 11 integration candidate for internet access and live media

> Historical record. For the current revision see the [documentation index](../README.md), [test instructions](../TESTING.md) and [release evidence](../steps/STEP_12.md).

The initial candidate was based on `f1645ba`. Its acceptance plan required Maven, PostgreSQL, JavaFX and cross-network checks. For the later implementation use [Step 11](../steps/STEP_11.md), the [current packet specification](../UDP_MEDIA_PROTOCOL.md) and [hosting guide](../HOSTING.md).

## Recovery design at V9

Flyway V1–V8 remained intact. V9 added `session_resume_tokens` with one hashed token per user expiring after 12 hours. Real GUI sessions requested a random secret over TLS and kept it in RAM. Connected logout revoked it. A new password login replaced the old token. Reconnect used bounded backoff with jitter. Expiry or exhausted retries required login.

`RESUME_AUTH` (0x18) used Named(username, 32 random bytes), then LOGIN and HELLO. `RESUME_TOKEN` returned a hexadecimal token to a password-authenticated real session only. `PENDING_HISTORY` used `afterMessageId`, pages of at most 50 and a response byte limit. Advance by the last ID and acknowledge receipt. Older history remained separately pageable. Uncertain sends kept their original UUID for explicit retry.

## Hosting design

Local mode was the default. Public startup used `--public true --bind 0.0.0.0 --port 9000 --media-port 9002` with PostgreSQL, an external PKCS12 keystore, `PMS_TLS_KEYSTORE`, `PMS_TLS_PASSWORD` and a DNS certificate trusted by the remote JVM. The teaching UDP counter and diagnostics were disabled.

A dedicated OS identity and service supervisor managed the server. Client networks needed TCP 9000 and UDP 9002. PostgreSQL remained private. `PMS_FILES_DIR` required a coordinated backup with the database. The quota was 1 GiB per uploader with 100 MiB free-space reserve. POSIX files used private permissions. Windows inherited ACLs needed separate checks. Local keys, passwords and caches stayed outside distributions.

## Signalling and media

`MENTION_SUGGEST` accepted a chat and prefix. `CHAT_ACTIVITY` was transient and membership-scoped. Lists used keyset pagination. `CALL_START` took the chat and media type. `CALL_JOIN`, `CALL_LEAVE` and `CALL_END` used a call ID. The server published `CALL_INVITE`, `CALL_STATE` and `CALL_ENDED`. `CALL_JOINED` returned endpoint credentials over TLS. Tables `calls` and `call_participants` tracked lifecycle.

Invitations expired after 60 seconds. Limits were one joined call per account, 2–8 participants and 16 concurrent calls. The system room was excluded. Permission changes could end a call. Disconnect revoked the endpoint.

The initial relay used separate upstream and downstream AES-GCM keys per endpoint. Its authenticated header held call, endpoint and source IDs, counter, frame, timestamp, kind and fragment coordinates. The 1,200-byte datagram limit, replay window and authenticated HELLO binding protected each leg. The server could read media. The subsequent [UDP v2](../UDP_MEDIA_PROTOCOL.md) replaced these original static traffic keys with derived epoch keys.

Java Sound used 16 kHz PCM in 20 ms frames with bounded reordering, jitter buffering and mixing. FFmpeg supplied MJPEG camera input at 320 × 240 and 8 fps or 160 × 120 and 5 fps. Use headphones because the initial client lacked acoustic echo cancellation. `PMS_FFMPEG` overrides the executable on PATH. DirectShow on Windows and `/dev/video*` on Linux provided camera discovery. `PMS_CAMERA_DEVICE` was an optional initial preference.

## MediaFix and device lifecycle

Each account retained its input, output and camera choices in memory across calls. A worker released its current line or FFmpeg process before opening another. A new request could recover from failure. The UI separated network, microphone, playback and camera status. Capture was opt-in and a failed request reset its checkbox.

Java Sound negotiated 16, 32, 44.1 or 48 kHz mono/stereo PCM and converted to the wire format. Drivers could restrict simultaneous use. Discovery ran at call opening and refocus after ten seconds. Users could also refresh after connecting hardware. Video tiles displayed a local preview and named participants. Remote frames expired after approximately 2.5–3 seconds without valid data. This expiry alone could not identify a remote mute.

Quality, rotation and mirroring affected outgoing video and restarted capture. Camera discovery and capture ran off the FX thread. This fix introduced no schema, wire or server changes.

`Step11MediaDemo` passed 57 pure-JDK assertions during package preparation. Coverage included local UDP with three participants, tampering and replay rejection, isolation and revocation, fragment headers, JPEG bounds, simulated device lifecycle, DirectShow output parsing, PCM conversion and FFmpeg filter construction. A synthetic FFmpeg run checked changing frames, preview, delivery to two receivers, failure recovery, quality switching and release/restart. Real hardware, full reactor, database, GUI and public deployment were outside this evidence. Recording, automatic adaptation and transfer resume were later extensions.

## FinalFix

Voice-note capture stayed tied to the selected account and conversation. Changing either, losing permission, logout or disconnect cancelled capture, discarded the PCM, invalidated late opens and asynchronously released the device. Recording became available after release. Explicit send used the original account and chat. Live calls survived navigation.

A single STOP for the current chat could bypass the 500 ms activity throttle. `/stats` reported bounded `errorCodes=CODE:count,...` for Room responses without private payloads. These counters covered only part of the server. Viewport-sized tiles, full device-name tooltips, compact camera errors and a separate diagnostics dialog improved the call window. The quota check locked the uploader row before summing reservations to avoid a race. No migration was needed.

`Step11AcceptanceDemo` became the fifteenth Maven execution. It used `PMS_TEST_DB_*`, `PMS_TEST_DB_RESET=YES`, the actual `pms_chat_test` and a separate test directory. Disposable fixtures exercised large member, contact, category and chat lists, 1,105 pending receipts over TLS, public command restrictions, registration limits, restart recovery, expiry, logout and the 1 GiB quota boundary.

That quota test used metadata. Public mode ran on loopback with a test TLS context. These checks did not measure a physical 1 GiB upload, a public route, certificate issuance, NAT, firewalls or JavaFX rendering of 1,105 items. The fixture rows were removed during teardown.

## ReceiptFix

A current member may see a message created before joining without an original receipt. An ACK for a verified visible historical message in this case becomes an idempotent no-op. No receipt or delivery event is created. Existing receipts still update. Membership and visibility checks still reject the sender, nonmembers, hidden messages and missing post-join receipts. `Step11AcceptanceDemo` covers the valid and forbidden cases without a schema migration.
