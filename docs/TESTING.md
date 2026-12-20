# Running the Leafgram checks

[Project setup](../README.md) · [Recorded Step 12 runs](steps/STEP_12.md) · [Earlier results](archive/TESTING_1_10.md)

## 1. Choose a scope

Run Maven from the parent directory containing all five modules. Use JDK 21. The test module runs executable Java scenarios through the [exec plugin](../chat-tests/pom.xml).

| Goal | Command | Evidence |
|---|---|---|
| Build and install only | `mvn clean install "-DskipTests" "-Dexec.skip=true"` | Artifacts available locally. No test result. |
| Basic checks without DB variables | `mvn clean verify` in a clean environment | PostgreSQL scenarios may report `SKIP`. |
| Full automated regression | `mvn clean install` inside the isolated environment below | Check for `BUILD SUCCESS`, all 20 test-phase executions and no skipped DB scenarios. |
| File finalisation only | `mvn -pl chat-tests compile exec:exec@file-finish-recovery-checks` | Five scenarios in a separate JVM. |
| Optional load | `mvn -pl chat-tests compile exec:exec@stress "-Dstress=mixed"` | Dedicated local server and clients. Look for `PASS stress mixed`. |

Run the build-only command before single-module invocations and after server changes. Otherwise Maven can resolve an older local `SNAPSHOT`. The `-DskipTests` flag alone leaves exec-plugin demos enabled. The `stress` execution has no lifecycle phase.

## 2. Create an isolated environment

**Database tests can reset a schema.** Use a disposable checkout with no important data in `.local`. Use a separate local test database and role. Keep production credentials and storage paths out of the environment. Avoid parallel runs against the same database. Starting test servers can change session and attachment state.

As a PostgreSQL administrator, open psql as described in the [installation guide](../README.md#4-run-locally-with-postgresql). Create only missing objects.

```sql
CREATE ROLE pms_test LOGIN;
\password pms_test
CREATE DATABASE pms_chat_test OWNER pms_test;
\q
```

Verify with `psql -h 127.0.0.1 -U pms_test -d pms_chat_test -W -c "SELECT current_database(), current_user;"`. Expect exactly `pms_chat_test` and `pms_test`. On Windows you can use SQL Shell or the full path to `psql.exe`.

## 3. Run a regression

Use a fresh terminal in the test checkout. Each block below runs the **full regression**. For one scenario, replace only the Maven line inside the block with the chosen command. The password prompt is for the disposable test role.

### Windows PowerShell 5.1

```powershell
& {
    $ErrorActionPreference = 'Stop'
    if (Get-ChildItem Env: | Where-Object { $_.Name -like 'PMS_*' }) {
        throw 'Use a fresh terminal without PMS_* variables.'
    }
    $secret = Read-Host "Password for pms_test" -AsSecureString
    try {
        $env:PMS_TEST_DB_URL = 'jdbc:postgresql://127.0.0.1:5432/pms_chat_test'
        $env:PMS_TEST_DB_USER = 'pms_test'
        $env:PMS_TEST_DB_PASSWORD = [System.Net.NetworkCredential]::new('', $secret).Password
        $env:PMS_TEST_DB_RESET = 'YES'
        mvn -B -ntp clean install
        if ($LASTEXITCODE -ne 0) { throw 'Maven failed' }
    } finally {
        Remove-Item Env:PMS_TEST_DB_* -ErrorAction SilentlyContinue
        $secret.Dispose()
    }
}
```

### Bash

```bash
(
  set -e
  if compgen -e | grep -q '^PMS_'; then
    echo 'Use a fresh terminal without PMS_* variables.' >&2
    exit 1
  fi
  export PMS_TEST_DB_URL=jdbc:postgresql://127.0.0.1:5432/pms_chat_test
  export PMS_TEST_DB_USER=pms_test
  read -rsp 'Password for pms_test: ' PMS_TEST_DB_PASSWORD
  echo
  export PMS_TEST_DB_PASSWORD
  export PMS_TEST_DB_RESET=YES
  mvn -B -ntp clean install
)
```

If a check fails, capture the first failing execution ID and assertion. An expected protocol error in a negative test can be followed by a successful assertion. Confirm the final exit code. The dedicated recovery check runs outside Maven's JVM so delayed work ends with that process.

## 4. Run an optional workload

Choose **one command per run** inside the block from section 3. Keep sufficient memory and disk free, especially for files and mixed traffic. Use a dedicated test environment away from production.

```shell
mvn -pl chat-tests compile exec:exec@stress "-Dstress=steady"
mvn -pl chat-tests compile exec:exec@stress "-Dstress=spike"
mvn -pl chat-tests compile exec:exec@stress "-Dstress=files"
mvn -pl chat-tests compile exec:exec@stress "-Dstress=mixed"
```

| Scenario | Workload and acceptance criteria |
|---|---|
| `steady` | 32 clients × 100 messages. Starts staggered by 50 ms, with a one-second pause after each reply. Expect 3,200 accepted sends and 102,400 events including the senders. |
| `spike` | 32 clients send 10, 50 and 10 requests each in three phases. Only the middle phase permits `BUSY` and `EXPIRED`. Every accepted text should reach every participant. |
| `files` | Batches of 5 × 5 MiB and 10 × 20 MiB. Each batch uploads in parallel, publishes and downloads in parallel. Check sizes, digests, exact bytes and outstanding uploads. |
| `mixed` | Ten senders × 100 texts, five uploads and five downloads of 20 MiB each. Check 20,000 text events, 1,000 distinct UUIDs in SQL, file integrity, heartbeat and session survival. |

[StressSuite](../chat-tests/src/main/java/labnet/demo/StressSuite.java) combines the earlier `StressDemo`, `SpikeDemo`, `ConcurrentFileDemo` and `MixedHeartbeatDemo`. `MixedWorkloadDemo` and `MixedRecoveryDemo` were diagnostic iterations. The five FINISH regressions live in [FileFinishRecoveryDemo](../chat-tests/src/main/java/labnet/demo/FileFinishRecoveryDemo.java).

The workloads use loopback TLS, temporary ports, unique users and temporary file storage. Teardown removes the temporary directory. Test rows can remain in PostgreSQL. Record the commit, phase, response codes, p95, accepted and rejected requests, recovery data and final exit code. The [historical numbers](steps/STEP_12.md) predate consolidation. Run the new suite separately to obtain results for your checkout.

## 5. Check the user experience

1. Register and sign in with two accounts. Sign out of one and verify that the other stays connected.
2. Exchange a contact invitation, accept it and send private and group messages. Check history after signing back in.
3. Download a file and compare hashes with `Get-FileHash` or `sha256sum`. Record and replay a voice message.
4. Call between two different networks. Separately test a group call. Confirm two-way audio and video, leaving and device release.
5. Inspect `/stats` on a local console or the [service status and logs](HOSTING.md) on a hosted machine. Remove private data, tokens and recordings from reports.
