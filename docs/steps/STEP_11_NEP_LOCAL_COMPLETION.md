# Local acceptance plan for the V10–V15 candidate

> Historical record. For the current revision see the [documentation index](../README.md), [test instructions](../TESTING.md) and [release evidence](../steps/STEP_12.md).

The package targeted `f1645ba` plus Step11, MediaFix, FinalFix and ReceiptFix before either earlier candidate overlay. Public internet work was deferred at this stage. See the [27-item register](../NEP_AUDIT_BACKLOG.md) and [later release](STEP_12.md). Use one current checkout for new work.

## Acceptance checklist

1. **Protect the starting state.** The historical package used a manifest dry run and review before application with the server and clients stopped. Keep V1–V9 unchanged. Back up the application database and storage before the first V10–V15 startup.
2. **Compile with Java 21.** Run `mvn clean install "-DskipTests" "-Dexec.skip=true"`. Resolve build errors before migration.
3. **Run the isolated regression.** Use `mvn clean verify` with the [disposable environment](../TESTING.md). Expect `pms_chat_test`, its separate role, `PMS_TEST_DB_RESET=YES` and 29 application tables excluding Flyway history. Inspect `RecordingAndRotationDemo`, `NEPCompletionDbDemo` and earlier groups. Remove the password and reset flag afterward.
4. **Compare session modes.** On an isolated local server enable `PMS_MULTI_DEVICE=true`. Use two clients with one account. Check independent tokens, delivery, sync and logout of one device without losing the other. Reject concurrent reuse of the same token. A sibling device must have no control over another endpoint. Restore single-session mode and repeat the original duplicate-login case.
5. **Exercise write identity.** Test revision conflicts, author permissions, date, author and content search, reactions, pinning, multi-target forward and privacy. For status, categories, groups, upload and call initiation, simulate a lost response and reuse the exact operation ID. A changed payload should conflict. Reconnect with a valid cursor and with snapshot fallback. Check for duplicate messages and notifications.
6. **Interrupt transfers.** Break TLS during upload and download, resume and compare SHA-256. Cancel on logout or login change, and verify denial after rights change. Partial transfers are process-local. Send text during a voice transfer and inspect progress, retry, waveform and playback speed.
7. **Place a three-person call.** Check adaptive quality, receiver video modes, RTT, loss and throughput. Exercise refusal, unanimous consent, withdrawal, leaving, joining and timeout. Verify no capture before consent and inspect WAV, JPEG and index files in the private server archive. Observe JavaFX responsiveness on a slow route with several streams.
8. **Check administration and local access.** Exercise `/admin` and `/disconnect username` locally. Check disconnect and revocation without a public management endpoint. The [audit script](../../scripts/audit-local-security.ps1) is read-only. Review ownership with [the hardening script](../../scripts/harden-local-security.ps1) in `-DryRun` mode before any separate Apply decision. Back up files and stop apps before modifying permissions. Check effective Windows access and tracked secrets. ACLs do not encrypt file contents.
9. **Collect evidence.** Keep redacted lifecycle logs, UI screenshots and PostgreSQL observations. The separate A01–A04 network exercise followed this local stage.

## Preparation evidence

Java 21 parsed 105 Java sources. Selected independent classes compiled and **151 assertions passed**. The breakdown was 33 buffer, 65 media/security, 23 waveform/metrics/adaptation/priority and 30 recording/rotation/privacy/forwarding assertions.

The preparation environment did not run the full Maven build, PostgreSQL migrations, JavaFX or PowerShell 5.1. Database integration and UI checks remained pending there. No Git publication or deployment was part of that preparation.
