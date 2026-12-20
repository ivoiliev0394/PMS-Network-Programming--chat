# Leafgram UDP media protocol v2

[Call controls](PROTOCOL.md#calls-and-recording) · [Client walkthrough](steps/STEP_11.md) · [Network setup](HOSTING.md)

This specification describes live media between [MediaClient](../chat-common/src/main/java/labnet/media/live/MediaClient.java) and [SecureMediaRelay](../chat-server/src/main/java/labnet/calls/SecureMediaRelay.java). Voice messages travel as files over TLS. The application version determines the compatible UDP format. Deploy both sides together. Older static-key implementations are incompatible with v2.

## Datagram layout

[MediaPacket](../chat-common/src/main/java/labnet/media/live/MediaPacket.java) uses big-endian integers. UUIDs encode the most significant 8 bytes followed by the least significant 8. PCM samples are little-endian.

| Offset | Bytes | Field | Rule |
|---:|---:|---|---|
| 0 | 16 | call | Call UUID |
| 16 | 16 | endpoint | Key owner's UUID, sender upstream and recipient downstream |
| 32 | 8 | counter | Positive long increasing per endpoint and direction |
| 40 | 16 | source | Actual source UUID, equal to endpoint upstream |
| 56 | 8 | frame | Nonnegative long, separate audio and video sequences |
| 64 | 8 | timestamp | Nonnegative client capture time in Unix milliseconds. The server cannot attest to this clock. |
| 72 | 1 | kind | 0 HELLO, 1 AUDIO, 2 VIDEO |
| 73 | 2 | part | Unsigned zero-based fragment index |
| 75 | 2 | parts | Unsigned count 1–128 with `part < parts` |
| 77 | 0–1,107 | ciphertext | Encrypted payload of length n |
| 77 + n | 16 | tag | 128-bit GCM authentication tag |

The 77-byte header and 16-byte tag leave 1,107 payload bytes in a 1,200-byte datagram. The minimum size is 93 bytes excluding IP/UDP overhead. Datagram size supplies the length. There is no padding.

## Keys and packet authentication

`CALL_JOINED` distributes independent 32-byte upstream and downstream seeds through TLS. For positive counter `c`, the epoch is `floor((c - 1) / 65536)`. The traffic key is HMAC-SHA256 with the corresponding seed over the concatenation of the ASCII domain `PMS/UDP/epoch-key/v2`, call UUID, endpoint UUID and eight-byte big-endian epoch.

AES-256-GCM authenticates all 77 header bytes as additional data. The 12-byte nonce consists of four zero bytes and the eight-byte big-endian counter. Never reset or reuse counters under the same key. Epoch selection permits reordered packets within the replay window. Rotation bounds traffic-key usage. A compromised seed can still expose derived keys.

The relay authenticates and decrypts upstream traffic and protects each forwarded packet separately for its recipient. The server is trusted with media. Keep seeds and tokens out of logs. Reject invalid headers, lengths, authentication tags, call/source identities, replayed counters and revoked endpoints. Update the 64-counter replay window only after authentication. The relay limits each known endpoint to 350 inbound packets per second, including failed attempts.

## HELLO and network address changes

HELLO uses part 0 of 1. The client sends a probe roughly once per second with a monotonically increasing probe ID in `frame`. The current uplink carries one byte. Older empty HELLOs used 93-byte packets.

| Mode | Video forwarding |
|---:|---|
| 0 | Suppress incoming video |
| 1 | Forward all video |
| 2 | Forward every other frame, preserving all fragments of a selected frame |

Audio continues in all modes. The downstream HELLO echoes the probe ID under its own counter and key. Its 16-byte body carries received and lost uplink counts as two big-endian longs. The client measures relay RTT using its own monotonic clock.

Only an authenticated HELLO can bind or replace the endpoint's observed NAT address. Reject ordinary media from a different socket address. Forward only to registered endpoints in the same call with an address and recent activity within 15 seconds. Membership changes travel over TLS. Media datagrams have no retransmission.

## AUDIO

Signed 16-bit mono PCM is sent in 20 ms frames, part 0 of 1. Normal 16 kHz audio carries 640 bytes in a 733-byte packet. Reduced 8 kHz audio carries 320 bytes in a 413-byte packet. Convert reduced input to 16 kHz for mixing. Device sample rates may differ from the wire rate.

The receiver prebuffers three frames, nominally 60 ms, and keeps up to twelve ordered frames per source. Duplicates and stale frames are ignored. Missing audio contributes silence. A gap over one second clears stale data. An empty queue for over 200 ms triggers prebuffering. Large discontinuities skip obsolete frame numbers. Up to eight sources are tracked, with inactive slots reclaimable after 15 seconds.

## VIDEO

[VideoFrames](../chat-common/src/main/java/labnet/media/live/VideoFrames.java) splits a JPEG into `ceil(bytes / 1107)` fragments with the same frame number. The limit is 128 parts or 141,696 bytes. A 2,000-byte image uses payloads of 1,107 and 893 bytes, producing 1,200- and 986-byte packets.

The receiver assembles by index, ignores duplicates and abandons incomplete older frames when a newer frame arrives. Incomplete frames expire after two seconds. Late fragments cannot revive an expired frame while the source remains active. The eight-source limit uses a 15-second inactivity threshold. Validate JPEG format, compressed length and dimensions up to 640 × 480 before presentation.

Capture profiles include 320 × 240 at 8 fps and 160 × 120 at 5 fps. Optional source adaptation uses hysteresis over estimated loss and RTT to adjust sample rate, image dimensions and frame rate. The receiving mode filters frames independently. There is no per-recipient bitrate negotiation.

## Reading measurements

Only authenticated counters passing replay checks contribute to estimates. Missing counters outside the 64-packet window become final losses. Reported loss is an estimate on a relay leg. RTT measures the relay round trip. Throughput averages the session and excludes UDP/IP headers.

`Step11MediaDemo` used a real UDP relay and three endpoints. `MediaBufferDemo` exercised deterministic loss, delay, reordering, incomplete frames and expiry. `RecordingAndRotationDemo` recorded 30 assertions for forwarding, rotation, recording and consent. Real device and cross-network observations belong in the [release record](steps/STEP_12.md).
