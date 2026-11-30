# PMS Chat — стъпки 5–8: техническа документация и интеграция

**Статус:** кандидат за интеграция, не удостоверена финална версия. Изходен архив `PMS_Chat_Steps_1-4_Final.zip`, commit `1c95227d76243a7e62379c8407a07964722dc8ca`. Запазен compiler release 21; потребителската среда остава JDK 27.0.1.1, Maven 3.9.11, PostgreSQL 19, Windows 11, IntelliJ IDEA Community 2023.3.4. Не е извършван push или merge в действителния GitHub.

## 1. Изисквания и решения

Източници: NEP.pdf, стр. 2–7 (§3, §4.1, §5, §6, §7); Plan_za_nadgrazhdane_JavaFX_chat.pdf, стр. 2, 4–6. Планът съдържа 12 стъпки; настоящият пакет е за 5–8, не за пълния обхват на NEP. Преносът на снимки и файлове, гласови съобщения, статуси, настройки на известията, автоматично възстановяване и медийни разговори принадлежат към стъпки 9–11.

| Етап | Изпълнение в пакета | Критерий за приемане на локалната машина |
|---|---|---|
| 5 | REGISTER, PASSWORD_AUTH, PBKDF2-HMAC-SHA256, отделен режим, запазен lifecycle на сесиите, локално DBA enrollment на старите имена | Грешна парола/дублиране се отказват; реална сесия и история се запазват |
| 6 | Динамичен AccountManager, AccountContext за всеки акаунт, PasswordField, добавяне/премахване, запазване само на локални имена | Три едновременни акаунта, превключване и независим изход |
| 7 | Търсене, заявки за контакт, приемане/отказ, категории, блокиране, реални chat ID, роли, групови системни редове, текстов профил | Чужди чатове и операции се отказват; не се допуска последният собственик да напусне |
| 8 | UUID, fingerprint, MESSAGE_ACCEPTED, receipts, цитати до 5, препращане на текст, mentions, страници история, повторно изпращане | Един запис за идентичен UUID; състояния и времеви маркери от DB; история след restart |

Оригиналните NIO/TLS transport класове, Frame framing (версия на заглавието 1), DemoKeys, UDP Counter, HikariCP/Flyway и консолната програма са запазени като архитектура. `Room` остава dispatcher; новите транзакционни операции са в `AccountRepository` и `ConversationRepository`. Последният обединява свързаните контактни, групови и текстови операции; по-нататъшно разделяне на по-малки repositories е възможно. Не са добавени нови Maven зависимости: използват се JDK криптография, съществуващите Jackson, JDBC и JavaFX.

### Мрежов поток

JavaFX MainController / ConversationActions → AccountContext (само FX нишка) → ChatService (bounded outbox, CompletableFuture, независима връзка) → ChatConnection (TLS, request ID) → ChatServer/SelectorSession → Room → StoreGateway (bounded readers/writer) → PostgresChatStore → repositories → PostgreSQL. След commit Room изпраща JSON събития към разрешените активни получатели; callback-ите се връщат през Platform.runLater.

## 2. Режими, пароли и стара история

- `ChatServer.main` с `PMS_DB_URL` използва режим с реални пароли. `AUTH` с учебни токени е забранен. Старите SEND/BROADCAST/USERS команди са забранени в реален режим (от стъпка 7); иначе биха заобиколили проверките за контакти/блокиране. Реалният JavaFX клиент използва JSON операции. Не сменяйте режима на основната база с демонстрационен.
- Без `PMS_DB_URL` сървърът използва оригиналния memory/demo режим. За него JavaFX се стартира с `--demo true`. Старите конзолни клиенти и оригиналните тестови конструктори остават в демонстрационния режим. Реалният конзолен клиент не е надграден; JavaFX е основният реален клиент.
- PBKDF2-HMAC-SHA256: 600 000 итерации, 128-bit случайна сол, 256-bit резултат; формат `pbkdf2-sha256$iterations$saltBase64$hashBase64`. Пароли 12–128 Java char units. Паролата не се записва локално или в лог, масивите се изчистват след употреба, доколкото Java позволява. Няма гаранция за пълно изчистване на immutable String/JVM heap. Хеширането се изпълнява на ограничените store readers. Лимитът е три опита на връзка; не е глобален rate limiter.
- Съществуващите `users.password_hash IS NULL` не могат да се превземат с публична регистрация. За старите имена (`ana`, `boris`, `iva` и др.) има локална DBA процедура, която задава първа парола, без да променя user ID, профила, чатове или съобщения. **Спрете сървъра и направете backup на основната база.** От истински PowerShell terminal (не IntelliJ Run console) при зададени `PMS_DB_*` след `mvn install`:

```powershell
mvn -q -pl chat-server exec:java "-Dexec.mainClass=labnet.security.EnrollLegacyAccount" "-Dexec.args=ana"
```

Инструментът изисква `System.console()` за скрито въвеждане; при липса прекратява без задаване на парола. Ако Maven не предоставя конзола, стартирайте класа в истински terminal с пълен Maven classpath; не подавайте парола чрез command-line аргумент. Не презаписва вече зададена парола. Повторете поотделно за всеки легитимен стар акаунт. Не приемайте потребителско име като доказателство за собственост при публична регистрация.

## 3. PostgreSQL и миграции

V1 и V2 са byte-for-byte непроменени. V3 добавя CHECK за формат на `users.password_hash`, допуска NULL. V4 добавя nullable `messages.request_hash CHAR(64)` и CHECK за формат/връзка с `client_message_id`. Няма DROP/TRUNCATE, няма създаване на нови таблици; остават 22 проектни таблици + Flyway history. Наличните редове запазват идентификаторите си. Старите съобщения имат NULL UUID/fingerprint и нямат изкуствено генерирани receipts. V3/V4 се изпълняват автоматично при старт през Flyway migrate.

Използвани таблици: `users`, `user_profiles`, `sessions`, `chats`, `chat_members`, `messages`, `contacts`, `contact_categories`, `contact_blocks`, `message_mentions`, `message_quotes`, `message_forwards`, `message_receipts`, `notifications` (само запис на mention известия). Другите таблици продължават да се пазят за бъдещите функции. Съществуващата обща група остава достъпна за удостоверените потребители; старите лични разговори се виждат като история, но ново лично съобщение изисква двустранно ACCEPTED и липса на блокиране. При групи авторитет са `chat_members.role` и сървърът; последният OWNER не може да напусне без прехвърляне/друг OWNER. ADMIN може да добавя и премахва MEMBER; OWNER управлява роли и собственост. Груповите промени генерират SYSTEM ред и събитие за обновяване на списъка.

Една транзакция на операция през сериализирания StoreGateway writer. Всички стойности в SQL са PreparedStatement параметри; входните полета са allowlist. Личен чат се създава с уникална двойка потребители. UUID е уникален за sender; SHA-256 fingerprint обхваща целевия чат, съдържанието, цитатите и източник на препращане. При идентична повторна заявка се връща оригиналният запис, без нов MESSAGE event. Различен fingerprint се отказва с CLIENT_ID_CONFLICT. При липса на commit няма MESSAGE_ACCEPTED. Доставката на сокет не се брои за потребителски read.

**Backup на DB:** отделно от PowerShell файловия backup. Например от terminal с налични PostgreSQL инструменти:

```powershell
pg_dump -h localhost -p 5432 -U pms -Fc -f "C:\Users\iwail\Desktop\pms_chat_before_steps_5_8.dump" pms_chat
pg_restore -l "C:\Users\iwail\Desktop\pms_chat_before_steps_5_8.dump"
```

Не използвайте `flyway clean`, `DROP SCHEMA` или `PMS_TEST_DB_*` към основната база. Проверете exit code на pg_dump и направете пробно възстановяване само в отделна празна база. Връщането на Java файловете не връща автоматично SQL миграциите; предишният код трябва да се провери за съвместимост с новата схема. Не изтривайте V3/V4 от вече мигрирана база.

## 4. Допълнение към протокол v2

Frame header 6 bytes и положителен request ID са непроменени. `PASSWORD_AUTH` (0x16), `REGISTER` (0x17) използват `Named(username, UTF-8 password)` и са само в TLS режим с PostgreSQL. Успехът връща OK; след AUTH се изпращат LOGIN и HELLO protocol=2. JSON request type=0x30, response DATA, errors ERROR, event EVENT_JSON id=0. Няма автоматичен downgrade към legacy за реален акаунт.

| JSON type | Допълнителни полета |
|---|---|
| PROFILE_GET | username (optional; собствен профил по подразбиране) |
| PROFILE_UPDATE | firstName, lastName, email, birthDate (ISO), about, visibility (EVERYONE/CONTACTS/NOBODY) |
| SEARCH_USERS | prefix |
| CONTACTS / BLOCKS / CATEGORIES / CHAT_LIST | няма |
| CONTACT_REQUEST / CONTACT_ACCEPT / CONTACT_DECLINE / CONTACT_REMOVE / BLOCK / UNBLOCK / PRIVATE_OPEN | username |
| CATEGORY_CREATE | name |
| CATEGORY_RENAME | categoryId, name |
| CATEGORY_DELETE | categoryId |
| CATEGORY_MOVE | username, categoryId (null за премахване) |
| GROUP_CREATE | title, description (optional) |
| GROUP_EDIT | chatId, title, description (optional) |
| GROUP_MEMBERS / GROUP_LEAVE | chatId |
| GROUP_ADD / GROUP_REMOVE / GROUP_TRANSFER | chatId, username |
| GROUP_ROLE | chatId, username, role |
| MESSAGE_SEND | chatId, clientMessageId (UUID), content ИЛИ forwardId; quotes (optional array до 5 IDs от целевия чат) |
| MESSAGE_ACK | messageId, read (boolean); read=true потвърждава и доставка |
| MESSAGE_DETAILS | messageId |
| CHAT_HISTORY | chatId, beforeMessageId (optional), limit (до 100) |
| HISTORY | старият общ history endpoint, по порции |

`MESSAGE_ACCEPTED` съдържа clientMessageId и обекта message със сървърен messageId/sentAt. `MESSAGE` съдържа същия message, в реален режим с optional extras (quotes, forwarded, mentions, state). `RECEIPT` съдържа messageId и агрегирано състояние за автора; `MESSAGE_DETAILS` дава индивидуални времена. `CHAT_CHANGED` е сигнал без чужди идентификатори за обновяване на списъка. JSON отговорите са ограничени до 60 000 bytes. Групи до 64 членове; списъци контакти/категории/чатове до 200 на операция, user search до 100. Големите списъци не са страницирани; чат историята е страницирана. Текст 1–4096 UTF-8 bytes.

## 5. Файлова интеграция и Git

**Препоръчителен подход:** четирите overlay ZIP-а от `PMS_Chat_Stages_5_8.zip` се прилагат един след друг, не заедно с общия upgrade. Всеки пакет съдържа само добавени/променени файлове спрямо предишния етап + `UPGRADE_MANIFEST.json` с SHA-256 за очакваните оригинални и нови файлове. Стъпка 5 доставя backend и клиентското API; графичната регистрация и управление на акаунти влизат в стъпка 6. Стъпка 7 включва сървърната основа на надеждното изпращане (V4 и message operations), за да има работеща реална текстова комуникация; стъпка 8 добавя контекстни менюта, визуални metadata, history viewer и допълнителни тестове. Това припокриване е направено заради зависимостите, а не като твърдение, че етапите са независимо runtime тествани.

Изтеглете скрипта и разархивирайте външния `PMS_Chat_Stages_5_8.zip` в отделна папка, например `C:\Users\iwail\Desktop\PMS-upgrade` (не в Git repo). Спрете сървъра и клиента; затворете редакторите, които могат да запишат файлове. В PowerShell 5.1:

```powershell
Set-Location 'C:\Users\iwail\Desktop\pms-chat\pms-chat'
git status --short
git switch main
git pull --ff-only
git log -1 --oneline
git switch -c feature/step-5-authentication
$pkg = 'C:\Users\iwail\Desktop\PMS-upgrade'
& "$pkg\Integrate_PMS_Chat_Upgrade.ps1" -Archive "$pkg\PMS_Chat_Step_5.zip" -DryRun
# Само ако Dry Run PASS и след преглед:
& "$pkg\Integrate_PMS_Chat_Upgrade.ps1" -Archive "$pkg\PMS_Chat_Step_5.zip" -Apply
git diff --stat
git status --short
```

Скриптът по подразбиране е Dry Run. Проверява Git root, branch, чист worktree при Apply, безопасни относителни пътища, наличност, SHA-256 на payload и оригинал (допуска CRLF/LF checkout), прави backup на точните оригинални байтове извън repo, копира, проверява отново; при грешка опитва файлов rollback. Не извършва DB операции, commit, merge, push, автоматично разрешаване на conflicts или `git reset`. Не е изпълняван с PowerShell 5.1 в текущата среда. Прегледайте кода и Dry Run преди Apply. SHA-256 проверява целостта и базовото съдържание, не криптографски подпис на издателя. Архивът може да не пасне при локални редакции; не заобикаляйте проверката.

След успешен локален build и проверките за текущата стъпка:

```powershell
git add -A
git diff --cached --stat
git commit -m "Step 5: password authentication"
git switch main
git merge --no-ff feature/step-5-authentication
# След локална проверка и по твое потвърждение:
git push origin main
git switch -c feature/step-6-multi-account
```

Повторете със `PMS_Chat_Step_6.zip`, `feature/step-6-multi-account`; после `PMS_Chat_Step_7.zip`, `feature/step-7-contacts-and-chats`; накрая `PMS_Chat_Step_8.zip`, `feature/step-8-reliable-messaging`. Не squash-вайте съществуващата история на колегата. Ако се наложи корекция във файл, който следващият пакет очаква, интегрирайте чрез ръчен преглед/merge на разликите, а не чрез изключване на SHA проверката.

`PMS_Chat_Upgrade_5_8.zip` е алтернативен еднократен overlay върху изходните стъпки 1–4, с branch `feature/step-5-8`; не го прилагайте след staged пакетите. `PMS_Chat_Full_1_8.zip` е цялото файлово дърво без `.git`, `.local`, ключове, build output или IDE metadata. Може да се разархивира в отделна папка за преглед и тест; не замества съществуващото Git repo.

## 6. Стартиране и проверки

Проверете в IntelliJ Project Structure и Maven Runner, че JDK е вашият 27, не JDK 21. `pom.xml` продължава да използва release 21. Изпълнете `java -version`, `mvn -version`, `psql --version`. Не са нужни допълнителни зависимости спрямо стъпка 4.

Настройте средата за тестове в PowerShell; въведете паролата локално (не я записвайте в Git):

```powershell
$env:PMS_TEST_DB_URL = 'jdbc:postgresql://localhost:5432/pms_chat_test'
$env:PMS_TEST_DB_USER = 'pms_test'
$secret = Read-Host 'Парола за тестовата база' -AsSecureString
$env:PMS_TEST_DB_PASSWORD = [System.Net.NetworkCredential]::new('', $secret).Password
$env:PMS_TEST_DB_RESET = 'YES'
mvn clean install
```

Съществуващият PersistenceDemo може да изчисти тестовата схема и проверява `current_database() = pms_chat_test`, различен URL от `PMS_DB_URL` и RESET=YES. Новите AuthIntegrationDemo/MultiAccountDemo/UpgradeDemo също проверяват действителното име на базата; те добавят уникални тестови имена, не изпълняват clean. При липса на тестови променливи DB проверките показват SKIP. Търсете оригиналните 36 PASS + `PASS password hashing (7 assertions)` + `PASS TLS registration/authentication and persisted session` + `PASS three async accounts and isolated logout` + `PASS upgrade TLS/PostgreSQL (... assertions)` и BUILD SUCCESS. Това са **очаквани**, не потвърдени в настоящата среда резултати.

Основна база (след успешни проверки и DB backup):

```powershell
$env:PMS_DB_URL = 'jdbc:postgresql://localhost:5432/pms_chat'
$env:PMS_DB_USER = 'pms'
$secret = Read-Host 'Парола за основната база' -AsSecureString
$env:PMS_DB_PASSWORD = [System.Net.NetworkCredential]::new('', $secret).Password
mvn -q -pl chat-server exec:java "-Dexec.mainClass=labnet.ChatServer"
```

В друг terminal, същата working directory:

```powershell
mvn -q -pl chat-client-javafx javafx:run
```

Демо режим само с memory server, не с основната PostgreSQL база: премахнете `PMS_DB_URL` в процеса на сървъра, стартирайте го и клиента с `mvn -pl chat-client-javafx javafx:run "-Djavafx.args=--demo true"`. Ако plugin-ът не приема аргумента в конкретната конфигурация, използвайте IntelliJ Application `labnet.fx.Main` с Program arguments `--demo true`. Реалният клиент е по подразбиране, аргумент не е необходим. Сървърът и клиентът трябва да имат общия корен за `.local/tls` trust material. Не изтривайте/публикувайте `.local/tls`.

### Ръчна приемателна проверка на JavaFX

1. Регистрация на три нови уникални акаунта; опит за дубликат и грешна парола. Проверете хешовете, без да извеждате пароли. Алтернативно enroll на трите стари акаунта локално.
2. Изберете последователно трите акаунта, проверете състоянията, излезте само от един и проверете останалите. Рестартирайте клиента: локалните имена остават, паролите се въвеждат отново.
3. От „Контакти / групи“ изпратете заявка A→B, приемете като B, създайте личен чат. Преди приемане и след блокиране личното изпращане трябва да бъде отказано.
4. Създайте категория и преместете контакт, преименувайте/изтрийте категория. Създайте група, добавете B и C, проверете права, трансфер на собственост, последен owner, напускане и системни редове.
5. Изпратете текст и кирилица/емотикони; проверете live event, избрания chat ID и състояние на автора. Отворете разговора при другия акаунт и проверете времето на read. В група първо прочита само един участник; после останалите.
6. Маркирайте до 5 реда с Ctrl/Shift, десен бутон „Цитирай избраните“, изпратете нов текст. „Препрати“ избира друг чат. Бутон @ предлага участници; изпратете `@username` и проверете mention визуализация и запис. Десен бутон „Информация за съобщението“ показва metadata и receipts.
7. Спрете сървъра по време на изпращане; проверете неизвестен резултат, свържете се пак и използвайте „Повтори изпращане“ от контекстното меню. Повторението пази същия UUID в рамките на текущия клиентски процес. Проверете DB за един запис. Не симулирайте повреда на основната база; използвайте test DB.
8. „История“ → „По-стари“ зарежда порции за избрания chat ID. При премахнат член серверът отказва достъп. Рестартирайте сървър и клиент, проверете историята, quotes/forward/receipt metadata. Направете оригиналните 20-клиентски тестове и ново измерване в real mode.

## 7. Проведени проверки и ограничения

Реално изпълнени тук: архивът е разчетен; оригиналните 62 файла са инвентаризирани; JDK 21 `javac --release 21` компилира самостоятелния PasswordHasher, Frame, ChatConnection и тестовете PasswordDemo/WriteOutcomeDemo; двата теста PASS. Java compiler parser приема всички Java source файлове от крайното и междинните дървета без синтактични грешки (без classpath/type resolution). XML parser приема POM/FXML. ZIP CRC, manifest SHA-256 и replay на четирите overlay пакета до пълното дърво са проверени.

Не е изпълнен пълен Maven build, нито PostgreSQL/Flyway migration, нито JavaFX renderer, PowerShell 5.1 скрипт, IntelliJ или GitHub операции. Причина: средата е Linux с JDK 21; `mvn`, `psql`, `pwsh` липсват, DNS достъпът до Maven Central е недостъпен. Не са налични необходимите Jackson, JavaFX, HikariCP, Flyway и JDBC JAR файлове. Няма основание да твърдим, че всички 36 предишни или новите интеграционни тестове са минали. Не е правен runtime security audit/penetration test или real-mode load test. Преди merge трябва да се потвърди съвместимостта с вашия JDK 27 и PostgreSQL 19.

Оставащи ограничения в 5–8: UI е разширен със съществуващия прозорец и диалози, не отделни специализирани FXML екрани за всяка функция. Няма аватари/групови снимки (изискват файловете от стъпка 9), presence/status/settings от стъпка 10. Profile edit е текстов, замества всички полета; преглед на чужд профил по visibility има на сървъра, но не отделен графичен екран. Имената на акаунти се запазват локално, паролите не; няма автоматично възстановяване на login token след рестарт. Не са реализирани всички десет визуални локални lifecycle състояния като отделни persistent записи: локалният статус комбинира „в опашка/изпраща се“, retry queue е в RAM и не оцелява при рестарт на клиента. Не е реализиран persistent client outbox или автоматичен reconnect/offline sync (стъпка 11). Сървърната идемпотентност, history и индивидуалните receipts са реален код, но още не са изпълнени срещу DB. При receipts за вече премахнат участник състоянието остава спрямо първоначалния списък от получатели. Старите съобщения нямат backfilled receipts. Групови и контактни списъци са ограничени и без pagination; историята е страницирана. Споменаване се предлага с бутон @, а не автоматичен popup при писане. Записват се mention notifications, но общата notification settings система е бъдеща стъпка. Старите учебни TLS ключове, loopback binding, демонстрационният UDP брояч и ограниченията на локалната конфигурация са запазени; това **не е** готова интернет продукционна услуга. Глобален rate limiting, recovery/reset пароли, независими device sessions и външно доверие на TLS са извън тази реализация. При повече от една server instance срещу една DB сериализираният writer не е distributed lock; не разгръщайте множество server процеси срещу тази DB без допълнителен concurrency design.

Поради тези ограничения и липса на runtime проверка пакетите са кандидат за интеграция и преглед, а не гарантиран завършен релийз или доказателство за изпълнение на цялото NEP.pdf.


### Step 7 follow-up: privacy and deletion
V5 adds `chat_settings.cleared_through_id` and `message_hidden` (23 application tables including the additional privacy table). Back up the main DB before migration. Private chat deletion is per user; own text messages may be soft-deleted for everyone. Group deletion is owner-only and permanent after confirmation. Previously saved quote/forward copies may remain. Account deletion is not implemented.
