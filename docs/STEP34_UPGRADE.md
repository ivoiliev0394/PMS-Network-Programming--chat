# Надграждане до стъпки 1–4 (коригиран вариант)

Основата е версията на колегата `PMS-Network-Programming--chat-step3-4.zip`, надградена върху оригиналния `pms-chat.zip`. Не се променят V1/V2 миграциите, TLS/NIO/UDP транспортите, имената на Maven модулите и старите седем демонстрации. Новите функции от стъпка 5 (реални пароли) и стъпка 8 (идемпотентно препращане) остават за съответния етап.

## 1. Сливане с оригинала

Използвайте пакета `PMS_Chat_Upgrade_3_4.zip`, не ZIP от GitHub. Затворете сървъра и клиента. Направете commit/backup на вашия проект. Извлечете архива в отделна папка; `ADD/` са нови файлове, `UPDATE/` замества съществуващите със същия относителен път. `MANIFEST.tsv` изброява всички операции и SHA-256 на оригинала/новия файл. Запазете `.git`, `.idea`, `.local` и локалните настройки. Изтрийте само стария `chat-client-console/src/main/java/labnet/blocking/ChatConnection.java`, понеже класът вече е в `chat-common/src/main/java/labnet/blocking/ChatConnection.java` (иначе има две версии на класа). Не изтривайте други изходни файлове.

По желание автоматично в PowerShell от папката на извлечения пакет (с пълен път до корена с `pom.xml`):

```powershell
powershell -ExecutionPolicy Bypass -File .\Merge-Step34.ps1 -ProjectRoot "C:\Projects\pms-chat"
powershell -ExecutionPolicy Bypass -File .\Merge-Step34.ps1 -ProjectRoot "C:\Projects\pms-chat" -Apply
```

Първата команда е само проверка. Втората проверява SHA-256 на всеки заменян/премахван файл, архивира старите файлове в съседна папка и копира промените. При различна локална версия спира преди копиране; сравнете конкретния файл ръчно. Ако вече има част от новите файлове със същия хеш, пропуска ги. Ръчната алтернатива е копиране на съдържанието (не самите папки ADD/UPDATE) в корена и изтриване на единствения стар файл. Преди сливане при локални редакции сравнете със `MANIFEST.tsv`. Пълният ZIP е отделна резервна версия, не е нужен за сливането.

## 2. IntelliJ и Maven (Java 21)

Отворете същия проект; File → Project Structure → Project SDK 21; Maven Runner JRE 21; Reload All Maven Projects. От корена:

```powershell
java -version
mvn -version
mvn clean install
```

Без тестова база се очаква `SKIP db01-db10`, но `lab01–lab07`, `client01–client10`, `pipe01–pipe05`, `fix01–fix04` трябва да минат. Ако Maven не е в PATH: ползвайте Maven панела (clean, install), или задайте `MAVEN_HOME` към инсталиран/вграден Maven и изпълнете `scripts/check-with-maven.ps1`. Старите `check-with-javac` скриптове вече извикват Maven. Няма включен официален Maven Wrapper: средата за изготвяне на пакета не може да изтегли и провери неговите файлове.

## 3. PostgreSQL (Windows / pgAdmin)

Инсталирайте PostgreSQL 16/17 (минимум 15). Създайте роля и две отделни бази от Query Tool, всяка команда поотделно (заменете примерните пароли; не ги качвайте в Git):

```sql
CREATE ROLE pms LOGIN PASSWORD 'CHANGE_ME';
CREATE DATABASE pms_chat OWNER pms;
CREATE ROLE pms_test LOGIN PASSWORD 'CHANGE_ME_TEST';
CREATE DATABASE pms_chat_test OWNER pms_test;
```

Ако вече имате тези бази, не ги създавайте повторно. Flyway сам създава/мигрира таблиците при стартиране. Не пускайте V1/V2 SQL ръчно. В тестовата база не пазете реални данни: тестовете изпълняват Flyway clean.

## 4. Автоматични тестове с реална база

В отделен PowerShell от корена (заменете паролата):

```powershell
$env:PMS_TEST_DB_URL = 'jdbc:postgresql://localhost:5432/pms_chat_test'
$env:PMS_TEST_DB_USER = 'pms_test'
$env:PMS_TEST_DB_PASSWORD = Read-Host 'Парола на тестовата роля'
$env:PMS_TEST_DB_RESET = 'YES'
.\scripts\verify-step34.ps1
```

Паролата остава в променлива на текущия процес; не я публикувайте. Тестът проверява `current_database() = pms_chat_test` и изричното разрешение. Спрете реалния сървър при изпълнение на тестовете. `db07` очаква PostgreSQL да отхвърля грешна парола (не trust authentication). Очаквани 36 PASS маркера (7+10+5+4+10) и BUILD SUCCESS; не приемайте SKIP като успешен тест с база. След теста: `Remove-Item Env:PMS_TEST_DB_RESET` и при нужда премахнете паролата. Ако тест се провали, запазете първия stack trace и името му, не заобикаляйте теста.

## 5. Стартиране на действителното приложение

В първи PowerShell от корена:

```powershell
$env:PMS_DB_URL = 'jdbc:postgresql://localhost:5432/pms_chat'
$env:PMS_DB_USER = 'pms'
$env:PMS_DB_PASSWORD = Read-Host 'Парола на ролята pms'
mvn -q -pl chat-server exec:java '-Dexec.mainClass=labnet.ChatServer'
```

Трябва да се появи `Storage: PostgreSQL .../pms_chat`. Ако пише `Storage: memory`, няма постоянна история — спрете и задайте променливите. Сървърът създава локални демо TLS ключове; пазете `.local/`. В IntelliJ Run Configuration може да зададете същите environment variables; working directory да е коренът на проекта за сървъра и клиента.

Във втори PowerShell от същия корен:

```powershell
mvn -q -pl chat-client-javafx javafx:run
```

Свържете ana, boris, iva с демо токените. Стартирайте първо сървъра; няма истинска регистрация до стъпка 5. За конзолен клиент: `mvn -q -pl chat-client-console exec:java '-Dexec.mainClass=labnet.ChatClient'`.

## 6. Ръчни проверки на интерфейса и рестарт

1. Свържете трите акаунта; изпратете общо съобщение с кирилица и емотикони, лично съобщение ana→boris. Ива не трябва да вижда личното.
2. В сървърната конзола `/db-delay 1500`, изпратете съобщение или свържете един акаунт; превключвайте акаунти, редактирайте текст. JavaFX трябва да отговаря, а AUTH да чака базата. Върнете `/db-delay 0`.
3. `/stats` показва dbQueued, dbRejected, dbExpired, dbFailed, sessionClosing, sessionCloseFailures. При нормално приключване sessionClosing трябва да достигне 0.
4. Изпратете отличим общ и личен текст; излезте от акаунтите, спрете сървъра с `/quit`, стартирайте го с абсолютно същата база, отворете клиентите отново. Проверете историята на всеки; личното остава видимо само за участниците.
5. В pgAdmin на `pms_chat`: `SELECT id, user_id, started_at, ended_at, end_reason FROM sessions ORDER BY started_at DESC;` и `SELECT id, chat_id, content, created_at FROM messages ORDER BY id DESC;`. След нормално спиране `SELECT count(*) FROM sessions WHERE ended_at IS NULL;` трябва да върне 0.
6. Прекъснете сървъра при чакащи съобщения: изпратените без потвърждение са с неизвестен резултат, още неизпратените са локален отказ. Не повтаряйте автоматично. След повторно свързване проверете историята.

## 7. Десет точки за приемане (статус на пакета)

| Точка | Какво е доставено / какво остава |
|---|---|
| 1 AUTH след запис | Room: променен; fix01/02 и db10 |
| 2 Приключване на сесии | StoreGateway: ограничени повторни опити, fix01/03, db05/09 |
| 3 TCP write | ChatConnection/ChatService: UnknownOutcome, fix04 |
| 4 Регресии | fix01–04 + db10 включени в Maven lifecycle |
| 5 Maven + PostgreSQL | команди и защита на тестова база; изпълнение при вас |
| 6 lab01–07 | запазени, повторно изпълнение при вас |
| 7 client01–10, pipe01–05, db01–09 | запазени, проверка на /stats адаптирана към нови полета; изпълнение при вас |
| 8 Реален JavaFX при бавна/прекъсната връзка | ръчна процедура; изпълнение при вас |
| 9 История след рестарт | db02/03/05 + ръчна процедура; изпълнение при вас |
| 10 Скриптове/документация | обновени, проверени shell синтаксис и XML |

### Резултати в средата на изготвяне

Java 21: компилирани без външни библиотеки Frame, ChatConnection, ChatMessage, HistoryPage, ChatStore, MemoryChatStore, StoreGateway и WriteOutcomeDemo; `PASS fix04`. `Room`, `ChatService` и SessionLifecycleDemo са компилирани срещу минимални временни заместители на JSON API (само извън проекта); `PASS fix01–fix03` по не-JSON пътищата. Това е частична проверка на логиката, не Maven/JSON интеграционен тест. XML/FXML се разчитат като XML; shell скриптовете минават `bash -n`. Maven, PostgreSQL и JavaFX runtime не са налични; DNS за Maven Central е недостъпен. Пълна компилация с реалните зависимости, db01–db10, действителен JavaFX прозорец, всички стари тестове след корекцията остават за изпълнение при вас. При продължителна недостъпност на PostgreSQL след спиране на сървъра остатъчните отворени сесии се приключват при следващ старт, а не се обещава запис в недостъпна база. Приема се една сървърна инстанция на база.
