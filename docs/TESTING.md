# Проверки на Leafgram

[Начало](../README.md) · [Резултати за етап 12](steps/STEP_12.md) · [Исторически проверки 1–10](archive/TESTING_1_10.md)

## 1. Изберете обхвата

| Цел | Команда от корена | Какво означава успехът |
|---|---|---|
| Само компилация и инсталация на модулите | `mvn clean install "-DskipTests" "-Dexec.skip=true"` | Модулите са налични локално. Няма резултат от тестове. |
| Основни тестове без DB настройки | `mvn clean verify` в чиста среда | Тестовете с PostgreSQL могат да покажат `SKIP`. |
| Пълен автоматизиран набор | `mvn clean install` със средата от раздел 3 | Проверете за `BUILD SUCCESS`, всички 20 изпълнения в `chat-tests` и липса на пропуснати DB сценарии. |
| Само финализиране на файл | `mvn -pl chat-tests compile exec:exec@file-finish-recovery-checks` | Пет сценария в отделна JVM. |
| Натоварване по избор | `mvn -pl chat-tests compile exec:exec@stress "-Dstress=mixed"` | Отделен локален сървър и клиенти. Проверете финалния `PASS stress mixed`. |

Изпълнете първия ред преди команди с `-pl chat-tests` и отново след промяна на сървъра. Така единичният модул няма да използва стар `SNAPSHOT`. Само `-DskipTests` не изключва демонстрациите на `exec-maven-plugin`. Изпълнението `stress` няма фаза и се стартира изрично.

## 2. Създайте изолирана среда

**Тестовете могат да нулират схемата.** Използвайте отделно копие на проекта без ценни файлове в `.local` и отделна локална база за изхвърляне. Не задавайте продукционни пътища, секрети или адреси. Не стартирайте тестове едновременно върху една база. Локалните тестови сървъри могат да променят състоянието на сесии и файлове.

При чиста инсталация отворете psql като администратор по инструкциите в [README](../README.md). Ако ролята и базата липсват:

```sql
CREATE ROLE pms_test LOGIN;
\password pms_test
CREATE DATABASE pms_chat_test OWNER pms_test;
\q
```

Проверете с `psql -h 127.0.0.1 -U pms_test -d pms_chat_test -W -c "SELECT current_database(), current_user;"`. Очаквайте точно `pms_chat_test` и `pms_test`. В Windows може да използвате SQL Shell или пълния път до `psql.exe`.

## 3. Изпълнете избраната команда

Следващите блокове изпълняват **пълната регресия**. За единичен тест заменете единствено реда `mvn ...` вътре в блока с ред от таблицата. Използвайте нов терминал от корена на тестовото копие.

### PowerShell 5.1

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

## 4. Четири отделни натоварвания

В блока от раздел 3 изберете една от следните команди за всяко изпълнение. Всяка команда създава отделна JVM. Нужни са свободна памет и дисково пространство, особено за `files` и `mixed`. Не изпълнявайте върху работещ продукционен сървър.

```shell
mvn -pl chat-tests compile exec:exec@stress "-Dstress=steady"
mvn -pl chat-tests compile exec:exec@stress "-Dstress=spike"
mvn -pl chat-tests compile exec:exec@stress "-Dstress=files"
mvn -pl chat-tests compile exec:exec@stress "-Dstress=mixed"
```

| Сценарий | Обхват и критерий |
|---|---|
| `steady` | 32 клиента × 100 съобщения, старт през 50 ms и пауза 1 s след отговор. 3200 приети публикации и 102 400 доставки, включително към подателя. |
| `spike` | 32 клиента в три фази по 10, 50 и 10 заявки на човек. Само в средната фаза се допускат `BUSY` и `EXPIRED`. Всеки приет текст трябва да стигне до всички. |
| `files` | Последователни серии от 5 × 5 MiB и 10 × 20 MiB. Във всяка серия паралелно качване, публикация и паралелно изтегляне. Проверяват се размер, SHA-256, байтове и остатъчни качвания. |
| `mixed` | 10 податели × 100 текста, 5 качвания и 5 изтегляния × 20 MiB. Проверки за 20 000 текстови събития, 1000 различни UUID в SQL, файлове, heartbeat и липса на изтекли сесии. |

[StressSuite.java](../chat-tests/src/main/java/labnet/demo/StressSuite.java) обединява `StressDemo`, `SpikeDemo`, `ConcurrentFileDemo` и `MixedHeartbeatDemo`. По-ранните `MixedWorkloadDemo` и `MixedRecoveryDemo` служат за диагностика на проблема с heartbeat. Петте теста за FINISH вече са част от [FileFinishRecoveryDemo.java](../chat-tests/src/main/java/labnet/demo/FileFinishRecoveryDemo.java).

Натоварването работи през TLS на loopback с временни портове, отделна директория и уникални потребители. Приключването премахва временната директория. В базата остават тестови редове. Използвайте единствено предназначената за това база. При грешка запазете кода на отговора, фазата, p95 и броя приети и отказани заявки. Не сумирайте assertions от последователни версии на един тест.

## 5. Ръчна проверка след инсталация

1. Регистрация и вход с два акаунта. Изходът от единия оставя другия свързан.
2. Покана, приемане, личен разговор и група. Историята остава след повторно влизане.
3. Изтегляне на файл и сравнение чрез `Get-FileHash` или `sha256sum`. Запис и възпроизвеждане на гласово съобщение.
4. Разговор с два клиента в различни мрежи, после отделен групов разговор. Потвърдете двупосочен звук, картина, напускане и освобождаване на устройствата.
5. За тестовия сървър прегледайте `/stats`. За хоствана услуга използвайте статуса и лога от [HOSTING.md](HOSTING.md). Не публикувайте лични данни, токени или записи в тестови отчети.
