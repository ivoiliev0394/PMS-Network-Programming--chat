# Step 5 — Registration and authentication

[Project](../../README.md) · [Index](../README.md) · [Previous](STEP_04.md) · [Next](STEP_06.md)

## Sign in

Use the [PostgreSQL setup](../../README.md#4-run-locally-with-postgresql). Register an unused name, log out and return with **Login**. Authentication runs over TLS. V9 added time-limited resume tokens and V14 separated them by device. Logout or an expired credential can require another login. See [session recovery](STEP_11.md).

## Credential handling

`AccountRepository`, `PasswordHasher`, `Room`, `ChatService` and JavaFX dialogs cover validation and session lifecycle. Password length is 12–128 Java UTF-16 code units. The hash uses PBKDF2-HMAC-SHA256 with 600,000 iterations, a random 128-bit salt and a 256-bit result. The stored form is `pbkdf2-sha256$iterations$saltBase64$hashBase64`.

V3 permits null hashes for legacy users. Registration rejects duplicate names and cannot claim those accounts. Passwords stay out of local preferences, although a Java heap can contain transient copies. The original three attempts per connection did not impose a global rate limit. See [later login protections](../STEP_1_8_BACKLOG_FIXES.md).

## Enrol a legitimate legacy user

An administrator should verify the account, back up the database, stop the server, build the project and configure `PMS_DB_*`. Run the following in a real terminal and replace `ana` with the authorised account name.

```powershell
mvn -q -pl chat-server exec:java "-Dexec.mainClass=labnet.security.EnrollLegacyAccount" "-Dexec.args=ana"
```

The tool requires `System.console()` for hidden input. It exits without a console and refuses to replace an existing password. Keep the password out of command arguments.

## Acceptance record

Revision `3926571` reported 22/22 manual checks. These covered registration, login, invalid names, short or mismatched passwords, duplicate accounts, wrong credentials, logout, forgetting a name, legacy enrolment, stored hash format, session rows and history after restart. Automated password and TLS/PostgreSQL checks passed at that stage. Full account deletion and self-service password reset or change were outside this acceptance record.
