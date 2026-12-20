# Step 1 — Transport and the Maven project

[Project](../../README.md) · [Index](../README.md) · [Next](STEP_02.md)

## Run the network exercises

Build the [five modules](../../pom.xml) and choose [the in-memory demo](../../README.md#5-run-the-in-memory-demo) for the original console exercises. Use PostgreSQL and JavaFX for registered accounts. The hosted service accepts TLS on TCP 9000 and live media on UDP 9002. The local UDP acknowledgement counter uses port 9001. A startup value of `UDP demo -1` means the teaching counter is disabled. See [network settings](../HOSTING.md).

## Try two console clients

Start the in-memory server in the first terminal. Leave the desktop client closed so its account names remain available. In a second terminal at the project root, launch [ChatClient](../../chat-client-console/src/main/java/labnet/ChatClient.java).

```shell
mvn -pl chat-client-console exec:java "-Dexec.mainClass=labnet.ChatClient"
```

Enter these lines in the running client, one at a time.

```text
/new ana
/new boris
/clients
/use ana
/ping
/users
/send boris Hello from Ana
/use boris
Hello everyone
/exit
```

The console manages two independent connections. Look for both names in the user list, the private event for Boris and a broadcast for both users. Type `/quit` in the server terminal when finished.

## Design

`ChatServer` accepts TCP connections and `Room` dispatches frames. `SelectorSession` handles non-blocking NIO with partial reads and writes. `BlockingSession` supports the comparative THREAD and POOL modes. Bounded outbound queues prevent slow clients from holding unlimited buffers. TLS 1.3 protects the stream. Local exercises use teaching certificates and a trust store.

| Module | Key pieces |
|---|---|
| `chat-common` | `Frame` for framing, `DemoKeys` for local TLS and `Counter` for datagram acknowledgements |
| `chat-server` | `ChatServer`, `Room` and transport sessions |
| `chat-client-console` | `ChatClient` and `Benchmark` for teaching mode |
| `chat-client-javafx` | Desktop UI introduced in [Step 2](STEP_02.md) |
| `chat-tests` | `Demo` runs the networking checks |

## Baseline evidence

Revision `1c95227` recorded 7/7 checks, `lab01`–`lab07`. They cover TCP/ECHO, peer exchange, UDP ACK, partial NIO writes, slow clients, TLS and THREAD/POOL/NIO. The [original wire format](../archive/PROTOCOL_1_4.md) explains the exercises. Later versions use password authentication and JSON for real accounts. Keep legacy tokens confined to teaching mode.

[Current protocol](../PROTOCOL.md) · [Deployment evidence](STEP_12.md)
