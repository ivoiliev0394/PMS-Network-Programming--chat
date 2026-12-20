# Leafgram

**Leafgram is a multi-user desktop messenger built with Java 21 and JavaFX.** It supports private and group conversations, offline history, attachments, voice messages and live audio and video calls. It began as a Network Programming course project (PMS). The original name survives in Maven coordinates, environment variables and database names.

[Run Leafgram](#choose-how-to-run-leafgram) · [Architecture](#architecture) · [All guides](docs/README.md) · [Host a server](docs/HOSTING.md) · [Tests](docs/TESTING.md) · [Deployment record](docs/steps/STEP_12.md)

## What the project demonstrates

The same application handles three different delivery problems. A text message must survive a reconnect. A large file must arrive intact without blocking chat. In a live call, playing a late frame can be worse than dropping it. Leafgram uses persistent message IDs, verified file chunks and a separate real-time media channel to handle those cases.

| Area | What you can do |
|---|---|
| Accounts | Register, log in, switch between independent accounts in one window and reconnect. A server can also enable multiple devices per account. |
| People and groups | Find people, exchange invitations, organise contacts, manage group membership and roles, block users and control profile visibility. |
| Conversations | Send text, quote, forward, mention, edit, react, search paginated history, inspect delivery and read receipts and retry an uncertain send. |
| Attachments | Transfer files up to 25 MiB, preview images, monitor progress, cancel transfers and verify SHA-256. Record, play and save WAV voice messages. |
| Presence | Set a status, go away automatically, use Do Not Disturb or Invisible, mute a conversation and manage unread counts and notifications. |
| Live calls | Start private or group calls, select devices, mute audio, switch video and inspect media quality. Call signalling and media use separate transports. |

## Architecture

Leafgram uses an **event-driven client–server architecture**. The JavaFX desktop client and Java server run in separate processes. The server is a **modular monolith** with one deployment and specialised services. PostgreSQL runs separately. Only the server connects to the database.

```mermaid
flowchart TD
    View["JavaFX views and MainController"] --> Account["AccountContext per account"]
    Account --> Client["ChatService and ChatConnection"]
    Client <-->|"TCP 9000 · TLS 1.3"| Server["ChatServer and Room"]
    Server --> Store["StoreGateway and repositories"]
    Server --> Files["FileService"]
    Files --> Store
    Files --> Disk[("Attachment storage")]
    Store --> DB[("PostgreSQL")]
    Server --> Calls["CallService"]
    Calls --> Relay["SecureMediaRelay"]
    View --> Media["MediaClient"]
    Media <-->|"UDP 9002"| Relay
```

**Where does business logic live?** FXML and CSS describe the views. `MainController` handles user actions and some request construction. `AccountContext` holds observable state and coordinates sends and retries. `ChatService` handles client communication. The server owns access decisions. `Room` dispatches operations, `FileService`, `CallService` and `PresenceService` coordinate their respective features, and repositories enforce some rules inside SQL transactions.

For example, pressing **Send** creates a pending message with a client UUID. The server checks membership and permissions, stores the message and distributes an event. A retry with the same UUID and payload can recover the original result. A separate receipt records that a recipient read it. See [the complete architecture and message sequence](docs/ARCHITECTURE.md).

### Modules and technologies

The [parent POM](pom.xml) builds five modules. Open the root directory in an IDE to import all five together.

| Module | Responsibility | Start reading |
|---|---|---|
| [chat-client-javafx](chat-client-javafx) | JavaFX 21, FXML, CSS, accounts, dialogs, device controls | [MainController](chat-client-javafx/src/main/java/labnet/fx/MainController.java) |
| [chat-common](chat-common) | Framing, Jackson JSON, TLS client, asynchronous requests, shared media types | [ChatService](chat-common/src/main/java/labnet/client/ChatService.java) |
| [chat-server](chat-server) | Java NIO, sessions, routing, authorisation, file storage and media relay | [ChatServer](chat-server/src/main/java/labnet/ChatServer.java) |
| [chat-client-console](chat-client-console) | Console exercises and measurements for the teaching protocol | [Console sources](chat-client-console/src/main/java) |
| [chat-tests](chat-tests) | Executable protocol, database, regression and optional load scenarios | [Maven executions](chat-tests/pom.xml) |

- **Networking.** Length-delimited frames over TLS carry requests, replies, events and binary chunks. An NIO selector handles socket readiness. The [TCP protocol](docs/PROTOCOL.md) distinguishes a request ID from a durable message ID.
- **Concurrency.** Network work runs outside the JavaFX application thread. Bounded server queues protect the database. A full queue can produce `BUSY` and an expired wait can produce `EXPIRED`.
- **Persistence.** JDBC and HikariCP connect to PostgreSQL. Flyway applies versioned migrations on startup. The database holds message and attachment metadata. Private directories hold attachment bytes and call recordings. See [database setup and backups](docs/DATABASE.md).
- **Security.** TLS protects chat and call setup. The [UDP v2 relay](docs/UDP_MEDIA_PROTOCOL.md) authenticates media with per-direction keys and replay checks. The server is a trusted participant. It can process message content and media.

## Choose how to run Leafgram

| Goal | What runs on your computer | Follow |
|---|---|---|
| Connect to an existing server | JavaFX client only | [Install](#1-install-the-tools), [build](#2-get-the-code-and-build), then [connect](#3-connect-to-a-hosted-server) |
| Run all main features without hosting | PostgreSQL, local Java server and JavaFX client | Steps 1, 2 and [4](#4-run-locally-with-postgresql) |
| Try the networking demo without a database | In-memory server and demo client | Steps 1, 2 and [5](#5-run-the-in-memory-demo) |
| Host for other people | Ubuntu VM or reachable Linux machine, DNS, trusted certificate and PostgreSQL | [Azure and self-hosting guide](docs/HOSTING.md) |

Choose one server for both participants. A local database has separate accounts and history from the hosted service. The address goes into the desktop client. Opening it in a browser will not start Leafgram.

## 1. Install the tools

Start with **JDK 21** and **Apache Maven 3.9.x**. Maven downloads JavaFX and the other libraries during the first build, so allow internet access. You can use a Git checkout or a source ZIP. An IDE and a standalone JavaFX SDK are optional. Webcam capture requires FFmpeg.

### Windows 10 or 11 with PowerShell 5.1

1. Install [Git for Windows](https://git-scm.com/downloads/win) with command-line access, or use the ZIP option in step 2.
2. On the [Temurin download page](https://adoptium.net/temurin/releases/?version=21) choose Windows, your CPU architecture, **JDK 21** and MSI. Enable **Set JAVA_HOME** and **Add to PATH**. `JAVA_HOME` points to the JDK directory containing `bin`.
3. Download the **Binary zip archive** for Maven 3.9.x from [Apache Maven](https://maven.apache.org/download.cgi). Extract it under `C:\Tools`. Rename the extracted version directory to `maven` so that `C:\Tools\maven\bin\mvn.cmd` exists.
4. In Start, search for **Edit environment variables for your account**. Select the user **Path → Edit → New**. Add `C:\Tools\maven\bin` and, if missing, `%JAVA_HOME%\bin`.
5. For video, choose a Windows build from [FFmpeg](https://ffmpeg.org/download.html). Extract it and add the folder containing `ffmpeg.exe` to Path. Alternatively set `$env:PMS_FFMPEG = 'C:\Tools\ffmpeg\bin\ffmpeg.exe'` in the client terminal if that is its location. Allow desktop apps to use your camera and microphone in Windows privacy settings.
6. Close old terminals. Open a new PowerShell window and run the checks for the tools you installed.

```powershell
git --version
java -version
javac -version
mvn -version
Get-Command keytool
# Only for webcam capture
ffmpeg -version
```

`java`, `javac` and Maven's `Java version` should all report 21. If they disagree, inspect `where.exe java`, `where.exe javac` and `$env:JAVA_HOME`.

#### If PowerShell says that mvn is not recognized

An IDE can use its bundled Maven while the terminal cannot find `mvn.cmd`. For the current window, point to the two actual installation folders. To use IntelliJ IDEA's bundled Maven, replace the Maven path with the folder containing its `bin\mvn.cmd`, typically `plugins\maven\lib\maven3` under the IDE installation.

```powershell
$env:JAVA_HOME = 'C:\Tools\jdk-21'
$env:MAVEN_HOME = 'C:\Tools\maven'
if (!(Test-Path "$env:JAVA_HOME\bin\javac.exe")) { throw 'Check the JDK directory' }
if (!(Test-Path "$env:MAVEN_HOME\bin\mvn.cmd")) { throw 'Check the Maven directory' }
$env:Path = "$env:JAVA_HOME\bin;$env:MAVEN_HOME\bin;$env:Path"
Get-Command mvn
mvn -version
```

Repeat in each new window or save the correct user environment variables permanently. See the [worked example with IntelliJ IDEA and Temurin](docs/STEP_5_8_UPGRADE.md#build-environment). A failed command lookup means the build has not started yet.

### Ubuntu 24.04 desktop

```bash
sudo apt update
sudo apt install git openjdk-21-jdk maven libgtk-3-0t64 libasound2t64 ffmpeg
git --version
java -version
javac -version
mvn -version
ffmpeg -version
```

Use a graphical desktop for JavaFX. Camera discovery uses DirectShow on Windows and `/dev/video*` on Linux. For a headless server, follow [the Linux deployment instructions](docs/HOSTING.md).

## 2. Get the code and build

**First checkout.** Open a terminal in the parent directory where you want the new folder. Use an account with repository access if prompted.

```shell
git clone https://github.com/ivoiliev0394/PMS-Network-Programming--chat.git leafgram
cd leafgram
```

**Source ZIP.** Extract the archive fully. Open the directory containing the parent `pom.xml`, `chat-common` and `chat-server`. Skip Git commands.

**Existing checkout.** Run `git status -sb`. On a clean branch with an upstream, use `git pull --ff-only` to update that branch. Keep using the branch you intend to build. The optional stress commands require a revision containing `StressSuite.java`.

Run the following command **from the root** before launching individual modules and again after source changes. Open each later terminal in that same directory.

```shell
mvn -B -ntp clean install "-DskipTests" "-Dexec.skip=true"
```

Wait for `BUILD SUCCESS` for the parent and five modules. This installs the artifacts in the local Maven cache. Both automatic tests and executable demos are skipped. A build does not deploy a service. If it fails, address the first Maven `[ERROR]` before continuing.

### Optional — open the project in IntelliJ IDEA

1. Choose **File → Open** and select the top-level `pom.xml`. Open it as a project and allow Maven to import all five modules.
2. Set **Project SDK** to JDK 21 under **Project Structure**. In the Maven settings, select JDK 21 for the importer and runner. Reload the Maven projects.
3. Use the IDE terminal at the project root for the commands in this guide. Check `mvn -version` there too. To build using the bundled Maven directly, select the parent project in the Maven tool window, choose **Execute Maven Goal** and enter `clean install -DskipTests -Dexec.skip=true`.
4. For local development keep server and client in separate tabs. Set database credentials only in the server tab. An IDE run configuration should use the repository root as its working directory so both processes find the same local TLS files.

## 3. Connect to a hosted server

The deployment verified on **20 December 2026** used an Ubuntu virtual machine in **Microsoft Azure, Germany West Central**. A long-running Java process managed by `systemd` serves TLS on TCP 9000 and relays media on UDP 9002. Availability depends on the VM and its certificate.

```shell
mvn -pl chat-client-javafx javafx:run "-Djavafx.args=--host leafgram-server.germanywestcentral.cloudapp.azure.com --port 9000"
```

For another host, replace the DNS name with the name on its certificate. Omit any URL scheme. Continue to [your first conversation](#6-start-a-conversation). If the hosted service is unavailable, you can run your own local server.

## 4. Run locally with PostgreSQL

### Create the database once

On Windows, install [PostgreSQL](https://www.postgresql.org/download/windows/) with **Server** and **Command Line Tools**. PostgreSQL 16 is one working choice. Keep port `5432`. Save the administrator password securely. Open **SQL Shell (psql)** and connect to `localhost`, database `postgres`, port `5432`, user `postgres`.

On Ubuntu, open Bash and run the following commands.

```bash
sudo apt install postgresql postgresql-client
sudo systemctl enable --now postgresql
sudo -u postgres psql -X -d postgres
```

In **psql** on either system, use `\du` and `\l` to inspect existing roles and databases. For a new installation, run the following lines. Enter a new application database password twice when prompted. Backslash commands belong in psql.

```sql
CREATE ROLE pms LOGIN;
\password pms
CREATE DATABASE pms_chat OWNER pms;
\q
```

If you already have data, [back it up](docs/DATABASE.md) before upgrading. Flyway creates missing tables and applies pending migrations at server startup. You only need the separate test database for automated integration tests.

### Terminal 1 — start the server

Use the block for your shell. Enter the password for the PostgreSQL role `pms`.

**Windows PowerShell**

```powershell
Remove-Item Env:PMS_TEST_DB_RESET -ErrorAction SilentlyContinue
$env:PMS_DB_URL = "jdbc:postgresql://127.0.0.1:5432/pms_chat"
$env:PMS_DB_USER = "pms"
$secret = Read-Host "Password for pms" -AsSecureString
$env:PMS_DB_PASSWORD = [System.Net.NetworkCredential]::new("", $secret).Password
try {
    mvn -pl chat-server exec:java "-Dexec.mainClass=labnet.ChatServer"
} finally {
    Remove-Item Env:PMS_DB_PASSWORD -ErrorAction SilentlyContinue
    $secret.Dispose()
}
```

**Bash**

```bash
(
  unset PMS_TEST_DB_RESET
  export PMS_DB_URL=jdbc:postgresql://127.0.0.1:5432/pms_chat
  export PMS_DB_USER=pms
  read -rsp 'Password for pms: ' PMS_DB_PASSWORD
  echo
  export PMS_DB_PASSWORD
  mvn -pl chat-server exec:java -Dexec.mainClass=labnet.ChatServer
)
```

On first start, `keytool` prepares local TLS material under `.local/tls`. Wait for `ChatServer ready`, `Storage: PostgreSQL` and `Secure media relay: UDP 9002`. If storage is in memory, check `PMS_DB_URL` in the server terminal. Leave this process running.

### Terminal 2 — open the desktop client

```shell
mvn -pl chat-client-javafx javafx:run
```

The default destination is `localhost:9000`. Use a third terminal for a second window or add a second account in the first window. When finished, close the clients and type `/quit` in the local server console.

## 5. Run the in-memory demo

Use two new terminals with the same working directory. Stop any previous local server using these ports. In the first terminal, clear `PMS_DB_URL` with `Remove-Item Env:PMS_DB_URL -ErrorAction SilentlyContinue` in PowerShell or `unset PMS_DB_URL` in Bash. Start the server.

```shell
mvn -pl chat-server exec:java "-Dexec.mainClass=labnet.ChatServer"
```

After `ChatServer ready`, run the demo client in the second terminal.

```shell
mvn -pl chat-client-javafx javafx:run "-Djavafx.args=--demo true"
```

Choose **Login** and use a demo name such as `ana` or `boris`. In-memory data disappears when the server stops. For a terminal-only alternative, follow the [console exercise](docs/steps/STEP_01.md#try-two-console-clients). Use step 3 or 4 for registered accounts, durable history, files and live calls.

## 6. Start a conversation

1. In hosted or local PostgreSQL mode choose **Register**. Pick an unused name of 1–24 ASCII letters, digits, hyphens or underscores. Use a unique password of 12–128 characters. See the [password rules](docs/steps/STEP_05.md#credential-handling). Returning users choose **Login**.
2. Add another account in the same window or open another client pointing to the same host.
3. From account A use **Find people** to invite B. Switch to B and accept the invitation under **Contacts**.
4. Open the private conversation, type a message and choose **Send**. Check it from B, sign out and back in, then open the history.
5. Try **Attach file** with a small file and **Record voice** with a working microphone. Use **Groups** to create a conversation with several people.
6. For a live call, use two devices if possible. Choose **Audio call** or **Video call**, accept on the other client and check both directions. Use headphones to prevent feedback. Two clients on one machine may compete for camera access.

## Troubleshooting

| Symptom | First check |
|---|---|
| `mvn` or `javac` is missing | [Check PATH and the JDK](#if-powershell-says-that-mvn-is-not-recognized) in a fresh terminal. |
| PowerShell 5.1 displays garbled text in a guide | Read the file as UTF-8, for example `Get-Content .\docs\TESTING.md -Encoding UTF8`. |
| Missing `chat-common` or another `SNAPSHOT` | Repeat the root install before launching one module. |
| Address in use | Stop the previous local server. Only one process can own each listening socket. |
| Connection refused | Check host, port and server log. In PowerShell, `Test-NetConnection leafgram-server.germanywestcentral.cloudapp.azure.com -Port 9000` tests TCP reachability only. |
| TLS or PKIX failure | Check the clock, DNS name, trust chain and working directory. Keep certificate validation enabled. |
| Registration or history unavailable | Check the server's storage line. The database role password and chat account password serve different purposes. |
| Text works but calls have no sound or picture | Check UDP 9002, device permissions, selected inputs and outputs, and FFmpeg for video. |
| `BUSY` or `EXPIRED` | Allow the queue to drain. Use **Retry sending** on an uncertain text when available. File finalisation retries qualifying database failures automatically. |

## Tests and results

Use the [testing guide](docs/TESTING.md) to create a disposable `pms_chat_test` before running database tests. **A test reset can erase the configured test schema.** Keep normal accounts, files and recording paths separate. The optional workloads are `steady`, `spike`, `files` and `mixed`.

| Recorded check | Observation |
|---|---|
| File and voice regression | 178 assertions passed. The dedicated finalisation suite passed 130 assertions across five recovery scenarios. |
| Paced group traffic | 32 clients sent 3,200 messages with 102,400 delivery events including the senders. |
| Concurrent files | 15 of 15 transfers matched their SHA-256 and content. |
| Hosted release `901403e` | The operator reported 8/8 smoke checks and 8/8 checks at 5% UDP loss with recovery. |

These are [recorded runs and their limits](docs/steps/STEP_12.md). The traffic measurements used loopback on a single VM. Under a burst, 422 of 1,600 requests expired. Use the measured pacing and hardware when interpreting throughput.

## Scope and limitations

- **Availability.** One running server coordinates sessions and calls. A restart interrupts active connections and media. Session recovery depends on the saved state and the validity of the resume token.
- **Privacy.** The server handles plaintext after transport decryption. Keep the host, database, attachments and any consented recordings under access control.
- **Connectivity.** Chat can work while a firewall blocks UDP calls. Test media in both directions. The recorded group and cross-network checks covered separate scenarios.
- **Capacity.** The queues have limits. Review [the measured overload and recovery cases](docs/steps/STEP_12.md) before choosing a workload for a deployment.

## Development history

| Stage | Guides |
|---|---|
| Network and desktop foundations | [01 Transport](docs/steps/STEP_01.md) · [02 JavaFX](docs/steps/STEP_02.md) · [03 Async client](docs/steps/STEP_03.md) · [04 PostgreSQL](docs/steps/STEP_04.md) |
| Accounts and conversations | [05 Authentication](docs/steps/STEP_05.md) · [06 Accounts](docs/steps/STEP_06.md) · [07 Privacy and groups](docs/steps/STEP_07.md) · [08 Messages](docs/steps/STEP_08.md) |
| Files, presence and calls | [09 Files and voice](docs/steps/STEP_09.md) · [10 Notifications](docs/steps/STEP_10.md) · [11 Live media](docs/steps/STEP_11.md) |
| Reliability and deployment | [12 Load, recovery and release](docs/steps/STEP_12.md) · [Handoff](docs/HANDOFF.md) · [Full documentation index](docs/README.md) |

### Contributing safely

Check the branch and working tree before changing files. Coordinate changes to the protocol, tests and migrations. Keep release evidence tied to the revision that produced it. Never commit `.local`, passwords, private keys, session tokens, database dumps, attachments or recordings. Updating a checkout leaves the deployed server unchanged until an operator installs a new build.
