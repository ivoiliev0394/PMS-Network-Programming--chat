# Стъпки 5–8 — текуща интеграция и работа

[Главен README](../README.md) · [Архитектурен одит](STEP_5_8_AUDIT.md)

**Контролна точка: `229515d`, 01.12.2026.** Стъпките са интегрирани в `main`. Старите архиви, Dry Run процедури и инструкции за преход 5–8 са исторически; при нов checkout не се прилагат повторно.

| Стъпка | Commit | Документ |
|---|---|---|
| 5 | `3926571` | [Authentication](steps/STEP_05.md) |
| 6 | `0f31d50` | [Multiple accounts](steps/STEP_06.md) |
| 7 | `dbd6662` | [Contacts and groups](steps/STEP_07.md) |
| 8 | `229515d` | [Reliable messaging](steps/STEP_08.md) |

## Настройка на средата

Отворете актуалния проект с IntelliJ IDEA. Ако използвате вградения Maven и JDK 27 от локалната среда на автора, задайте в **новия** PowerShell терминал (адаптирайте пътищата на друга машина):

```powershell
$env:JAVA_HOME = "$env:USERPROFILE\.jdks\openjdk-27.0.1.1"
$env:Path = "$env:JAVA_HOME\bin;C:\Program Files\JetBrains\IntelliJ IDEA Community Edition 2023.3.4\plugins\maven\lib\maven3\bin;$env:Path"
java -version
mvn -version
```

Текущата компилация е с JDK 27.0.1.1 и Maven release 21. Не сменяйте release без съгласуване. За нов checkout: `mvn clean install "-DskipTests" "-Dexec.skip=true"`. Следвайте [главния README](../README.md#бърз-старт--реален-режим) за отделните server/client терминали.

## Основни действия в JavaFX

**Register / Login** — реален акаунт; при отказ формата се отваря отново с причината и името. **Logout** излиза от избрания акаунт, **Forget account** премахва локално запомненото име (не изтрива сървърния профил). **Find people**, **Contacts**, **Groups**, **My profile** управляват разговори, роли и поверителност. **History** зарежда страници; **Mention** добавя @име. Десен бутон върху съобщение: **Quote selected**, **Forward**, **Message details**, **Retry sending**, **Delete for me**, **Delete for everyone** според правата. **Reconnect** възстановява връзката при спрян сървър; всяка сесия остава отделна.

## За съществуващи legacy акаунти

Старите записи без password_hash не могат да се превземат с публична регистрация. При нужда администраторът може да зададе първа парола чрез `labnet.security.EnrollLegacyAccount` (вижте Step 5). Не изтривайте редове и не възстановявайте стара версия на схемата. При прехвърляне на среда настройте своя база и локални TLS материали, не обменяйте пароли в чат или Git.

## Приемане и Git

Първо архивирайте основната база при нова миграция. Автоматичните тестове с reset са само в `pms_chat_test`; ръчните проверки — в реалния `pms_chat`. [TESTING.md](TESTING.md) съдържа командите и резултатите. Съгласувайте промени с колегата, проверявайте `git status` и `git diff --check`. Не прилагайте пакети от старите етапи върху по-нов код. За следващия етап вижте [HANDOFF.md](HANDOFF.md).

**Актуална контролна точка:** Steps 1–10 са локално приети на 13.12.2026 с Temurin 21.0.13.1. Старите инструкции за интегриране са исторически. Използвайте [главния README](../README.md) и [финалния отчет](FINAL_ACCEPTANCE_1_10.md).
