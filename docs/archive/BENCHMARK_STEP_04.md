# Step 4 benchmark — memory and PostgreSQL

> Historical record. For the current revision see the [documentation index](../README.md), [test instructions](../TESTING.md) and [release evidence](../steps/STEP_12.md).

[Database guide](../DATABASE.md) · [Current tests](../TESTING.md)

This exercise used the original compatible console and server on a single machine. Keep the legacy benchmark away from the application database. Use [the current workloads](../TESTING.md#4-run-an-optional-workload) for today's protocol.

## Method for exercise 7

1. Vary only the storage mode between memory (no `PMS_DB_*`) and PostgreSQL using an isolated `pms_chat_test`.
2. Run the server and `labnet.ChatClient` in separate processes from the project root. Issue `/bench N 10` three times per client count and storage mode. The console appends rows to `results/chat.csv`.
3. Reverse the storage order for the second round. Report the median of `publications_s` and each run's `p95_own_ms` separately. Avoid averaging percentiles.

The Windows 11 machine used Java 21.0.6 and PostgreSQL 17.12 with installer defaults. Commands were submitted automatically. `DemoKeys.BENCH_CLIENTS` allows `bench1` through `bench32`. Each round puts one event per sender into every connection queue. At 32 senders that consumes half of a 64-frame queue.

## 24 November 2026 — 3 and 16 clients

| Round | Storage | Clients × sends | Median publications/s | Sender p95 in ms for each run |
|---|---|---|---:|---|
| 1 | Memory | 3 × 10 | 103.41 | 58.6 / 3.7 / 47.3 |
| 1 | Memory | 16 × 10 | 358.63 | 106.9 / 73.6 / 83.2 |
| 1 | PostgreSQL | 3 × 10 | 108.45 | 23.8 / 11.5 / 9.6 |
| 1 | PostgreSQL | 16 × 10 | 457.52 | 46.8 / 50.6 / 78.6 |
| 2 | PostgreSQL | 3 × 10 | 103.36 | 32.1 / 17.0 / 20.2 |
| 2 | PostgreSQL | 16 × 10 | 557.85 | 42.7 / 15.8 / 11.2 |
| 2 | Memory | 3 × 10 | 105.53 | 48.5 / 3.2 / 8.7 |
| 2 | Memory | 16 × 10 | 562.47 | 17.5 / 15.1 / 5.3 |

All 24 runs delivered every event once, 90 for 3 clients and 2,560 for 16. No rejection or timeout occurred. Server `/stats` reported zero for `dbRejected`, `dbExpired` and `dbFailed`.

The 30 ms send interval makes ten sends span at least 0.27 s. Offered-load ceilings are approximately 111 and 593 publications/s. Both storage modes approached those ceilings at three clients and during round two at 16. Differences between runs and ordering effects were large enough to prevent ranking the storage modes. Under this load the commit before delivery showed no evident throughput bottleneck.

## 25 November 2026 — 20 and 32 clients

NEP 8.1 called for at least 20 simultaneous text clients. The same machine and reversed-order procedure were used.

| Round | Storage | Clients × sends | Median publications/s | Sender p95 in ms for each run |
|---|---|---|---:|---|
| 1 | Memory | 20 × 10 | 609.45 | 66.4 / 61.5 / 34.6 |
| 1 | Memory | 32 × 10 | 535.28 | 64.1 / 76.6 / 89.6 |
| 1 | PostgreSQL | 20 × 10 | 665.48 | 59.4 / 20.6 / 75.6 |
| 1 | PostgreSQL | 32 × 10 | 578.25 | 58.6 / 76.6 / 72.1 |
| 2 | PostgreSQL | 20 × 10 | 670.82 | 70.3 / 22.9 / 165.3 |
| 2 | PostgreSQL | 32 × 10 | 634.59 | 57.2 / 52.1 / 90.8 |
| 2 | Memory | 20 × 10 | 689.77 | 90.6 / 9.9 / 5.5 |
| 2 | Memory | 32 × 10 | 871.45 | 61.8 / 48.2 / 94.3 |

All 24 runs delivered every event once, 4,000 at 20 clients and 10,240 at 32. No rejections, errors or timeouts were reported. `rejected`, `dbRejected`, `dbExpired` and `dbFailed` remained zero. No connection was closed as a slow client.

- The 20-client target was met locally in both modes. External network performance was outside this exercise.
- At 20 clients the pacing ceiling was about 741/s with medians of 609–690/s. At 32 the ceiling was about 1,185/s with medians of 535–871/s. Each publication then generated 32 events. The server, all clients and the database shared the machine.
- The memory runs alone varied from 535 to 871/s at 32 clients. The measurements did not isolate database overhead as the cause.
- The third repetition was slowest in all four 32-client series, around 472–513/s in both storage modes. The cause was not isolated.
