# Step 3 — Asynchronous communication

[Project](../../README.md) · [Index](../README.md) · [Previous](STEP_02.md) · [Next](STEP_04.md)

## Trace a request

One active account owns one connection. [ChatConnection](../../chat-common/src/main/java/labnet/blocking/ChatConnection.java) maintains the TLS stream, uses one reader and correlates response IDs. [ChatService](../../chat-common/src/main/java/labnet/client/ChatService.java) exposes futures and listeners over a bounded queue. New message events can arrive while a request is pending.

Keep blocking calls and file access off the JavaFX thread. Deliver view updates through `Platform.runLater`. Check the account and connection generation before applying a callback so late events from a closed session cannot change its replacement.

## Exercise recovery

1. Open two accounts and send a message. Confirm that switching accounts remains responsive.
2. On a disposable local installation, interrupt the server briefly. Observe the connection indicator and pending messages.
3. Reconnect and compare the history with the outbox. Distinguish a request rejected locally before transmission from one whose response was lost. Keep the UUID for a retry of the latter.
4. Leave a client idle to exercise heartbeat. Incoming events alone do not prove the client is still sending frames.

## Evidence

`ClientServiceDemo` covered `client01`–`client10`. Baseline lifecycle and TCP write-outcome regressions included a stopped or slow server, rapid reconnects, simultaneous accounts and duplicate login. The Step 8 reconnect check established communication recovery. Durable retry across a client restart came later in the [backlog changes](../STEP_1_8_BACKLOG_FIXES.md).

[Multiple accounts](STEP_06.md) · [Test instructions](../TESTING.md) · [Mixed workload](STEP_12.md)
