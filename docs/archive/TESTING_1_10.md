> Исторически документ. За текущата версия използвайте [индекса](../README.md) и [инструкциите за инсталация](../../README.md).

# Тестове и приемателни резултати — Step 1–10

[Главен README](../../README.md) · [Документация](../README.md)

Историческа контролна точка `229515d`; финалната контролна точка е 13.12.2026. Резултатите са от предоставени локални логове и потвърждения на разработчика. Този документационен пакет не изпълнява Maven или PostgreSQL. PASS за ръчен тест означава потвърждение от разработчика; не всички ръчни действия имат отделна снимка.

| Етап | Автоматични проверки | Ръчни проверки |
|---|---|---|
| 1–4 | 36 базови сценария: 7 network + 10 async + 5 store + 4 regression + 10 DB | UI, restart, локално натоварване |
| 5 | Password checks и AuthIntegrationDemo PASS | 22/22 |
| 6 | MultiAccountDemo PASS | 3 едновременни акаунта и независими сесии |
| 7 | UpgradeDemo: 126 assertions PASS | 16/16 |
| 8 | UpgradeDemo: 130 assertions PASS (преди последните UI/Retry промени) | 12/12; финална компилация SUCCESS |
| 9 | FileTransferDemo: 137 assertions PASS (13.12.2026) | Локално приет |
| 10 | PresenceDemo: p01–p18, 237 assertions PASS (13.12.2026) | Локално приет |

Step 8 log: `PASS upgrade TLS/PostgreSQL (130 assertions)`, `BUILD SUCCESS`, 6.600 s на 30.11.2026. Финална компилация след премахване на временния Retry код: 6/6 reactor проекта, `BUILD SUCCESS`, 2.903 s на 01.12.2026. `git grep` за временното test marker не връща резултат. Не сумирайте assertions от версиите 126 и 130; много се припокриват. Тези резултати не заменят нова финална регресия след следващите промени.

## Компилация без тестове

```powershell
mvn clean install "-DskipTests" "-Dexec.skip=true"
```

`-DskipTests` сам по себе си не спира exec тестовете. `chat-tests` използва Maven exec plugin, не само Surefire.

## Автоматични проверки с отделна DB

Спрете реалния сървър и клиента, за да няма конфликт на портове. Уверете се, че съществува **само тестовата цел** `pms_chat_test`, с отделен собственик `pms_test`. Тестовете могат да нулират схемата. Не използвайте URL на основната база.

```powershell
$env:PMS_TEST_DB_URL = "jdbc:postgresql://localhost:5432/pms_chat_test"
$env:PMS_TEST_DB_USER = "pms_test"
$env:PMS_TEST_DB_PASSWORD = Read-Host "Test PostgreSQL password" -AsSecureString | ForEach-Object { [System.Net.NetworkCredential]::new("", $_).Password }
$env:PMS_TEST_DB_RESET = "YES"
try {
    mvn -pl chat-tests exec:java "-Dexec.mainClass=labnet.demo.UpgradeDemo"
    if ($LASTEXITCODE -ne 0) { throw "UpgradeDemo failed" }
} finally {
    Remove-Item Env:PMS_TEST_DB_RESET -ErrorAction SilentlyContinue
}
```

За цялата регресия, със същите тестови настройки и разрешение само за test DB, заменете Maven командата в try блока с `mvn clean install`. Проверете всички PASS/SKIP и exit code; `BUILD SUCCESS` при пропуснати DB проверки не е доказателство за DB PASS. Автоматичен reset никога не се използва с `pms_chat`. Новите destructive/fault-injection тестове се правят в изолирана среда.

## Ръчна проверка

Използвайте реалния server/client от [README](../../README.md) и специално създадени тестови акаунти. Сценариите са в [Step 5](../steps/STEP_05.md), [Step 6](../steps/STEP_06.md), [Step 7](../steps/STEP_07.md), [Step 8](../steps/STEP_08.md), [Step 9](../steps/STEP_09.md) и [Step 10](../steps/STEP_10.md). При промяна на UI проверявайте реално отваряне на FXML, layout и контекстни менюта. При reconnect проверявайте и получаване на точно едно съобщение, не само Online статус. SQL проверките в основната база са read-only.

## Историческо натоварване

[Benchmark от Step 4](../archive/BENCHMARK_STEP_04.md): локални тестове при 3, 16, 20 и 32 клиента, Windows 11 / Java 21 / PostgreSQL 17.12. За 20 клиента × 10 публикации са отчетени 4000 събития без липсващи/дублирани. Това не е нов real-mode benchmark на Step 8. Финален локален тест с актуалния протокол е успешен; тест между различни мрежи предстои.

## Финална регресия — 13.12.2026

`mvn clean verify` с `pms_chat_test` / `pms_test`: **13/13 тестови групи PASS, 6/6 reactor SUCCESS, 47.062 s**. Backlog 98, Upgrade 697, FileTransfer 137 и Presence 237 assertions (общо 1169 в тези четири групи). [Пълен приемателен отчет и измервания](../FINAL_ACCEPTANCE_1_10.md).
