# Steps 1–4 integration checkpoint

> Historical record. For the current revision see the [documentation index](README.md), [test instructions](TESTING.md) and [release evidence](steps/STEP_12.md).

The original foundation is already part of the repository. This record replaces the initial ZIP integration instructions. Keep later account and conversation changes when working from a new checkout.

| Stage | Implementation |
|---|---|
| [Step 1](steps/STEP_01.md) | Maven, TCP, NIO, TLS, UDP and teaching demos |
| [Step 2](steps/STEP_02.md) | JavaFX, FXML, CSS and the green theme |
| [Step 3](steps/STEP_03.md) | Asynchronous ChatService, session isolation and lifecycle |
| [Step 4](steps/STEP_04.md) | PostgreSQL, HikariCP, Flyway, transactions and history |

The project history reported checkpoint `1c95227` and tag `backup-steps-1-4`. The checkpoint preserved fixes for authentication after persistence, session cleanup and uncertain TCP writes.

The 36 reported successful scenarios comprised seven network, ten asynchronous, five storage, four regression and ten PostgreSQL cases. The [Step 4 benchmark](archive/BENCHMARK_STEP_04.md) measured up to 32 local clients on that earlier version.

For a new checkout, use the [project setup](../README.md) and [current schema](DATABASE.md). There is no separate archive to merge or old database to restore.
