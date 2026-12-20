# Step 4 — PostgreSQL and storage

[Project](../../README.md) · [Index](../README.md) · [Previous](STEP_03.md) · [Next](STEP_05.md)

## Inspect the current schema

Use the [database guide](../DATABASE.md) to create the role and database. Start the server and compare successful entries in `flyway_schema_history` with the [migration directory](../../chat-server/src/main/resources/db/migration). Flyway applies V1–V15. The PostgreSQL 16 check found 29 application tables plus Flyway history. Let Flyway apply migrations in order.

## Storage design

`DbConfig` supplies JDBC settings. `Database` configures HikariCP and Flyway. `StoreGateway` limits pending database work and serialises writes. `PostgresChatStore` and repositories run transactions. A committed message can then generate a live event and appear in history. `MemoryChatStore` remains available for the teaching demo.

The original V1 and V2 scripts created 22 project tables. V3 constrained password hashes, V4 added the request fingerprint and V5 added `message_hidden` and a per-user history cutoff. The Step 8 snapshot had 23 application tables plus migration history. Application protocol v2 added JSON models and history while preserving the binary Frame version.

## Baseline tests

Steps 1–4 reported 36 scenarios across seven networking, ten asynchronous, five storage, four regression and ten database cases. `db01`–`db10` included slow and unavailable storage, session cleanup and a local run with 20 clients, 200 publications and 4,000 events. The [original measurements](../archive/BENCHMARK_STEP_04.md) reached 32 clients on one machine. Later internet and release tests have their own [record](STEP_12.md).

[Testing](../TESTING.md) · [Storage architecture](../ARCHITECTURE.md)
