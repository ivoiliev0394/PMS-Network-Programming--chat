# Step 11 — Internet access, recovery and live media

[Project](../../README.md) · [Index](../README.md) · [Previous](STEP_10.md) · [Next](STEP_12.md)

## Set up the clients

For one machine, use [PostgreSQL and JavaFX](../../README.md#4-run-locally-with-postgresql). For different computers, follow the [hosting guide](../HOSTING.md). `--public true` requires PostgreSQL and an external PKCS12 keystore. `--bind 0.0.0.0` selects IPv4 interfaces. The UDP 9001 teaching counter is disabled in this mode.

## Place a call

1. Choose a private or group chat. Select **Audio call** or **Video call**. Invitations, join and leave operations use TCP 9000 over TLS.
2. On acceptance the client receives endpoint-specific credentials through TLS. Each client contacts `SecureMediaRelay` over UDP 9002. The participants do not need a direct path to each other.
3. Select output, microphone and camera. Enable the desired inputs. For webcam video, make FFmpeg available to the client. Check that switching devices releases the previous device.
4. Inspect the participant list, two-way audio, picture and statistics. Try reduced quality on a constrained connection. Recording requires explicit consent from every joined participant. Keep the resulting files private.
5. Leave and verify device release. A voice note is a file in chat. A live call uses UDP. A consented recording is a server-side archive.

[UDP v2](../UDP_MEDIA_PROTOCOL.md) authenticates and encrypts each client-to-relay leg independently. It includes replay checks, video fragment handling and key rotation. The relay can process the contents. Use compatible server and client versions.

## Session recovery

After authentication, a client can request a temporary resume token over TLS. A short outage triggers bounded reconnect attempts with backoff. An expired or revoked token requires another login. `PENDING_HISTORY` pages missing messages. A send with an unknown outcome keeps its ID on retry. Account synchronisation refreshes authorised state while transient activity indicators expire.

`PMS_MULTI_DEVICE=true` enables additional devices for the same username. Multiple different accounts in one window work independently of this flag.

## Evidence and limits

`Step11MediaDemo` exercises the media protocol and device lifecycle. `Step11AcceptanceDemo` uses disposable storage for sessions, limits and history. `RecordingAndRotationDemo` and `VoiceAndMetricsDemo` cover recordings, rotation and statistics. The [manual checks](../TESTING.md#5-check-the-user-experience) cover real devices and network paths. See [Step 12](STEP_12.md) for what was observed on Azure.

[Initial design](../archive/STEP_11_INITIAL.md) · [Audit candidate](STEP_11_NEP_AUDIT_CANDIDATE.md) · [V10–V15 checks](STEP_11_NEP_LOCAL_COMPLETION.md)
