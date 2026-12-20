# Integrating Steps 5–8

> Historical record. For the current revision see the [documentation index](README.md), [test instructions](TESTING.md) and [release evidence](steps/STEP_12.md).

[Project](../README.md) · [Architecture review](STEP_5_8_AUDIT.md)

Checkpoint `229515d` on 1 December 2026 recorded these features on main. The one-off package dry runs and ZIP overlays are obsolete for a current checkout.

| Step | Commit | Guide |
|---|---|---|
| 5 | `3926571` | [Authentication](steps/STEP_05.md) |
| 6 | `0f31d50` | [Multiple accounts](steps/STEP_06.md) |
| 7 | `dbd6662` | [Contacts and groups](steps/STEP_07.md) |
| 8 | `229515d` | [Reliable messaging](steps/STEP_08.md) |

## Build environment

The original workstation used JDK 27.0.1.1 with Maven release 21. The 13 December acceptance used Temurin 21.0.13.1. Use **JDK 21** for today's checkout. This PowerShell example uses IntelliJ IDEA's bundled Maven. Adjust both paths to existing installations in a new terminal.

```powershell
$env:JAVA_HOME = "$env:USERPROFILE\.jdks\temurin-21.0.13.1"
$env:MAVEN_HOME = "C:\Program Files\JetBrains\IntelliJ IDEA Community Edition 2023.3.4\plugins\maven\lib\maven3"
$env:Path = "$env:JAVA_HOME\bin;$env:MAVEN_HOME\bin;$env:Path"
java -version
mvn -version
mvn clean install "-DskipTests" "-Dexec.skip=true"
```

See the [installation guide](../README.md) for standalone Maven and separate client and server windows.

## JavaFX walkthrough

Use **Register** or **Login**. Failed attempts return to the form with the name and reason. **Logout** affects the selected account. **Forget account** removes only its local remembered name. **Find people**, **Contacts**, **Groups** and **My profile** manage relationships, roles and privacy.

Open **History** to page results. **Mention** inserts a username. Right-click a message for **Quote selected**, **Forward**, **Message details**, **Retry sending**, **Delete for me** and **Delete for everyone**, subject to permissions. **Reconnect** restores communication independently for each account.

## Legacy data and integration

Legacy rows without `password_hash` cannot be claimed through public registration. An administrator may assign a first password through [EnrollLegacyAccount](steps/STEP_05.md). Retain existing rows and migrations. Give each development environment its own database and TLS material.

Back up the main database before migrations. Run reset-enabled tests only in `pms_chat_test`. Use a protected local `pms_chat` for manual checks. Coordinate changes with collaborators, check `git status` and `git diff --check`, and keep earlier packages out of newer code.

[Local acceptance](FINAL_ACCEPTANCE_1_10.md) · [Handoff](HANDOFF.md)
