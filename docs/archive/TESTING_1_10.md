# Test history for Steps 1–10

> Historical record. For the current revision see the [documentation index](../README.md), [test instructions](../TESTING.md) and [release evidence](../steps/STEP_12.md).

[Project](../../README.md) · [Acceptance report](../FINAL_ACCEPTANCE_1_10.md)

The earlier reference was `229515d`. The final local checkpoint was 13 December 2026. Results came from local logs and developer confirmation. Some manual actions had screenshots and others had written confirmation.

| Stage | Automated checks | Manual evidence |
|---|---|---|
| 1–4 | 36 baseline scenarios across 7 network, 10 async, 5 storage, 4 regression and 10 database cases | UI, restart and local load |
| [5](../steps/STEP_05.md) | Password checks and AuthIntegrationDemo passed | 22/22 |
| [6](../steps/STEP_06.md) | MultiAccountDemo passed | Three simultaneous accounts with independent sessions |
| [7](../steps/STEP_07.md) | UpgradeDemo passed 126 assertions | 16/16 |
| [8](../steps/STEP_08.md) | UpgradeDemo passed 130 assertions before the last UI and retry fixes | 12/12 and final build successful |
| [9](../steps/STEP_09.md) | FileTransferDemo passed 137 assertions on 13 December | Accepted locally |
| [10](../steps/STEP_10.md) | PresenceDemo passed 237 assertions across p01–p18 on 13 December | Accepted locally |

The Step 8 log on 30 November recorded `PASS upgrade TLS/PostgreSQL (130 assertions)` and `BUILD SUCCESS` in 6.600 seconds. After removing the temporary retry code, the 1 December build completed all six projects in 2.903 seconds. A Git search found no temporary marker. The 126- and 130-assertion runs overlap.

## Build without test execution

```powershell
mvn clean install "-DskipTests" "-Dexec.skip=true"
```

`chat-tests` also runs scenarios through the exec plugin, so both flags matter.

## Historical targeted check

Use an isolated checkout with no application credentials, an unused set of ports and a disposable `pms_chat_test` owned by `pms_test`. The commands can reset that schema. For the current setup, prefer the [scoped test environment](../TESTING.md#3-run-a-regression).

```powershell
$env:PMS_TEST_DB_URL = "jdbc:postgresql://localhost:5432/pms_chat_test"
$env:PMS_TEST_DB_USER = "pms_test"
$env:PMS_TEST_DB_PASSWORD = Read-Host "Test PostgreSQL password" -AsSecureString | ForEach-Object { [System.Net.NetworkCredential]::new("", $_).Password }
$env:PMS_TEST_DB_RESET = "YES"
try {
    mvn -pl chat-tests exec:java "-Dexec.mainClass=labnet.demo.UpgradeDemo"
    if ($LASTEXITCODE -ne 0) { throw "UpgradeDemo failed" }
} finally {
    Remove-Item Env:PMS_TEST_DB_* -ErrorAction SilentlyContinue
}
```

For the full historical regression, the Maven line was `mvn clean install` under those same test settings. Check the exit code and every PASS or SKIP. A skipped database test supplies no database result.

## Manual and load checks

Use dedicated accounts in the [real client and server](../../README.md). Check FXML loading, layout and context menus visually. After reconnect, check a single delivery as well as the Online indicator. Limit inspection of the main database to read-only queries.

The [Step 4 benchmark](BENCHMARK_STEP_04.md) used 3, 16, 20 and 32 local clients on Windows 11, Java 21 and PostgreSQL 17.12. The 20 × 10 exercise recorded 4,000 events without loss or duplication. Cross-network testing was still pending at this checkpoint.

## Final run on 13 December 2026

`mvn clean verify` with `pms_chat_test` and `pms_test` completed 13/13 groups and 6/6 reactor projects in 47.062 seconds. Backlog 98, Upgrade 697, FileTransfer 137 and Presence 237 totalled 1,169 assertions within those four groups. See the [full measurements](../FINAL_ACCEPTANCE_1_10.md).
