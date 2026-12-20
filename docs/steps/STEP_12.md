# Step 12 — Load, recovery and deployment

[Project](../../README.md) · [Index](../README.md) · [Previous](STEP_11.md)

[Run the checks](../TESTING.md) · [Azure operations](../HOSTING.md) · [Installed version](../HANDOFF.md)

## Measurement conditions

The December 2026 measurements used a separate test server and clients on one Azure VM with 2 vCPUs, 3.8 GiB RAM, Java 21, PostgreSQL 16, `pms_chat_test` and TLS over loopback. The production process ran separately. These figures describe the original scenarios before consolidation into [StressSuite](../../chat-tests/src/main/java/labnet/demo/StressSuite.java). They do not establish an internet client limit.

A delivery below means a client event, including the sender's own event. The 95th percentile (p95) measures request-to-reply latency. It does not measure when a human read the message.

## 12.2–12.6 Traffic, data integrity and files

| Run | Accepted publications | Delivery events | Observation |
|---|---:|---:|---|
| 12.2 · 20 sessions | 20 | 400 | 0.39 seconds |
| 12.3 · 20 × 10 | 200 | 4,000 | p95 371.794 ms |
| 12.3 · 20 × 50 | 1,000 | 20,000 | p95 358.265 ms |
| 12.3 · 20 × 100 | 2,000 | 40,000 | p95 397.027 ms |
| 12.3 · paced 32 × 100 | 3,200 | 102,400 | p95 76.541 ms, 50 ms stagger and one second after each reply |

Aggressive 32-client runs, including the 250 ms pause, produced `EXPIRED`. Pacing changed the offered load. Comparing the two p95 values without accounting for the send rate would be misleading.

- **12.4 Database.** PostgreSQL reported 15 migrations, 29 application tables, 65 valid indexes and 10/10 integrity checks.
- **12.5 Spike.** 32 clients produced 320/320 acceptances before the burst, 1,178/1,600 during it and 320/320 after it. The 422 burst refusals were `EXPIRED`. Accepted sends produced 58,176 events.
- **12.6 Transfers.** Five 5 MiB files and ten 20 MiB files matched SHA-256 and exact bytes, 15/15. Upload and download together moved 450 MiB. Aggregate rates were 28.522 and 26.720 MiB/s for the first batch and 56.768 and 54.119 MiB/s for the second.

## 12.7 Mixed load and file finalisation

The early mixed test hit `MESSAGE_SEND: EXPIRED` even after slowing the text senders. A client with bounded retries then kept sending text while ten clients that finished transferring files stopped sending frames. The server recorded ten heartbeat timeouts. Periodic `PING` kept all 20 clients connected. The next run exposed a separate failure. `FILE_UPLOAD_FINISH` expired and a fully transferred file was marked `FAILED`.

### What changed in 901403e

[FileService](../../chat-server/src/main/java/labnet/files/FileService.java) verifies the file once. It retries only the database write to `READY` on `BUSY` or `EXPIRED`. The first attempt is immediate. The remaining four attempts wait 250, 500, 1,000 and 2,000 ms respectively. The 3.75 seconds of scheduled delay exclude queue and processing time. A first-attempt success incurs no retry delay.

| Regression | Observed result |
|---|---|
| Queue wait expires | Before the fix the attachment became `FAILED`. With the fix it reached `READY`. |
| Queue is temporarily full | Admission returned `BUSY`. The file became `READY` after capacity returned. |
| Voice metadata | 2,000 ms PCM, 16 kHz, with duration preserved on repeated FINISH. |
| Attempts exhausted | A controlled error freed the slot. Rejected cleanup could leave `UPLOADING` until startup marked the abandoned row `FAILED`. |
| Shutdown during retry | Retries stopped. Startup reconciled the database and deleted the abandoned physical file. |

`FileTransferDemo` passed 178 assertions. `FileFinishRecoveryDemo` passed 130 assertions across five scenarios. Running the latter in a separate JVM removed the observed lingering scheduler warning.

### Recorded mixed run after the fix

Ten senders produced 1,000 text messages, 20,000 delivery events and 1,000 distinct client UUIDs in SQL. Five uploads and five downloads of 20 MiB moved 200 MiB excluding the download fixtures. All 140 heartbeat requests succeeded. Overall text p95 was 28.171 ms. For the 41 requests overlapping transfers it was 811.180 ms. The test client recovered three requests through retry. This automation belongs to the workload driver. The desktop has its own retry workflow.

## Deployment and 12.8 media

On **20 December 2026** the operator installed `901403e` in Azure. The deployment checks covered the JAR digest, unchanged dependencies and configuration, service startup, TLS 1.3 and certificate hostname, PostgreSQL and both application sockets. The controlled restart was followed by zero automatic restarts at the time of inspection.

| Check | Evidence |
|---|---|
| 12.7.24.7.5 · Production smoke test | Operator reported 8/8 successful checks. |
| 12.8.3 · PL-01 | Operator reported 8/8 with 5% UDP loss for 60 seconds and 30 seconds of recovery. |
| Group and cross-network calling | Accepted as separate scenarios. A three-party call behind three distinct NAT devices was not independently measured. |

Higher loss rates, other delays and more clients require separate evidence. See [release handoff](../HANDOFF.md) for the exact artifact identity.

## Windows build after consolidation

The 20 December Windows build on `docs/leafgram-setup-stress` used Temurin 21.0.13.1 and Maven 3.9.11. All six reactor projects succeeded in 7.146 seconds. The five modules compiled 113 Java source files. The command used both `-DskipTests` and `-Dexec.skip=true`. This confirms compilation only. See [the isolated test procedure](../TESTING.md#4-run-an-optional-workload) for running each consolidated scenario.
