# Leafgram — PostgreSQL и миграции V1–V15

[Главен README](../README.md) · [Step 4](steps/STEP_04.md) · [Тестове](TESTING.md)

## Среда и конфигурация

Azure използва PostgreSQL 16 на loopback. В историческата локална среда е използван PostgreSQL 19.0 на Windows 11, порт 5432. JDBC 42.7.10, HikariCP 5.1.0, Flyway 11.20.3 и Jackson 2.19.1 са версиите в базовата документация/пакети. PostgreSQL ≥15 е необходим за част от SQL синтаксиса. Flyway предупреждава за 19 спрямо последно верифицирана версия 18; Финалният db01 премина успешно на 13.12.2026; V8 добавя снимки и retry scope без нови таблици.

| База | Роля | Употреба |
|---|---|---|
| `pms_chat` | `pms` | Реално приложение и ръчни тестове |
| `pms_chat_test` | `pms_test` | Автоматизирани тестове, които могат да нулират схемата |

При нова инсталация, ако ролите/базите не съществуват, създайте ги чрез pgAdmin или psql като администратор. Задайте различни пароли през pgAdmin (Login/Group Roles → Definition) или `\password` в psql. Изпълнете всяко `CREATE DATABASE` отделно, извън транзакция:

```sql
CREATE ROLE pms LOGIN;
CREATE ROLE pms_test LOGIN;
CREATE DATABASE pms_chat OWNER pms;
CREATE DATABASE pms_chat_test OWNER pms_test;
```

Не изпълнявайте повторно тези команди върху вече настроена среда. Вижте [бърз старт](../README.md) за `PMS_DB_*`. Не използвайте администраторската роля за нормалния сървър. Не записвайте пароли в SQL файлове, README или Git.

## Миграции

Път: `chat-server/src/main/resources/db/migration`.

| Версия | Предназначение |
|---|---|
| V1 | Core schema — основни таблици |
| V2 | Remaining tables — разширена схема |
| V3 | Account passwords — формат на password hash, допуска NULL за legacy |
| V4 | Message request hash — fingerprint за надеждно изпращане |
| V5 | Personal chat deletion — `chat_settings.cleared_through_id` и `message_hidden` |
| V6 | Message attachments — `messages.attachment_id`, `voice_messages` с ключ по attachment (Step 9) |
| V7 | Presence and settings — `user_presence.preferred_state`, таблица `user_settings`, индекси за известията и изтичащите статуси (Step 10) |
| V8 | Profile/group photos (`photo_data`, ограничение 32768 Base64 символа) и `users.retry_scope` (случаен уникален UUID) |

V1–V2 са запазени, V3–V8 надграждат. Стъпка 8 използва съществуващата схема; стъпка 9 добавя V6 без нови таблици; стъпка 10 добавя V7 с една нова таблица (`user_settings`). Не редактирайте вече приложени миграции. Следващите промени се правят с нова миграция при необходимост.

## Таблици и използване

Към V15 проверката отчита 29 приложни таблици и отделна история на Flyway. Броят 24 се отнася до стара локална проверка. За конкретната база използвайте read-only заявката по-долу.

| Група | Таблици |
|---|---|
| Акаунти и сесии | `users`, `user_profiles`, `sessions` |
| Контакти | `contacts`, `contact_categories`, `contact_blocks` |
| Разговори | `chats`, `chat_members`, `chat_settings` |
| Съобщения | `messages`, `message_quotes`, `message_forwards`, `message_mentions`, `message_receipts`, `message_hidden` |
| Присъствие, известия и настройки (Step 10) | `user_presence`, `user_status_messages`, `notifications`, `notification_settings`, `user_settings`, `chat_settings.muted_until` |
| Файлове и глас (Step 9) | `attachments`, `voice_messages` |
| Предвидени функции | `calls`, `call_participants` |
| Миграции | `flyway_schema_history` |

Наличието на таблица не означава, че съответната функция е реализирана. Центърът за известия и настройките са реализирани в Step 10. Таблиците за разговори в реално време не означават готова реализация на аудио/видео.

## Слой за достъп

`Database` управлява HikariCP и Flyway; `DbConfig` чете настройките. `StoreGateway` ограничава DB работата, отделя я от мрежовата нишка и осигурява сериализиран writer. `PostgresChatStore` делегира към `UserRepository`, `SessionRepository`, `ChatRepository`, `MessageRepository`, `AccountRepository`, `ConversationRepository`. В базовата конфигурация пулът е до 8 връзки, connection timeout 3 s и statement timeout 5 s. Изпращането е транзакционно; събитие за прието съобщение след успешен commit. Подготвените SQL заявки параметризират стойностите.

## Права, изтриване и надеждност

- Преглед на лични данни: `EVERYONE`, `CONTACTS`, `NOBODY`; двустранно блокиране има приоритет. Членството в чат се проверява на сървъра.
- Офлайн получател: съобщение се записва в `messages`, след което се възстановява от историята/събитията при достъп.
- `client_message_id` е UUID; идентична заявка от същия автор връща съществуващия ID, различен fingerprint се отказва. `request_hash` е SHA-256 върху съдържание и параметри на заявката, не парола.
- `message_receipts` пази `delivered_at` и `read_at`. Sent означава запис, не доставка.
- Delete for me: `message_hidden`; Delete conversation for me: cutoff в `chat_settings`; Delete for everyone: `messages.deleted_at` за собствено съобщение (текст, файл или глас). Цитати/препратени копия могат да останат. Изтриването на група е операция на Owner.

## Безопасни проверки (pgAdmin)

```sql
SELECT version, description, success
FROM flyway_schema_history ORDER BY installed_rank;

SELECT count(*) AS tables_in_public
FROM information_schema.tables
WHERE table_schema = 'public' AND table_type = 'BASE TABLE';

SELECT id, chat_id, sender_id, client_message_id, created_at
FROM messages
WHERE content = 'Idempotency retry test 002';

SELECT * FROM message_hidden;
SELECT * FROM message_receipts;
SELECT * FROM message_mentions;
SELECT * FROM message_quotes;
SELECT * FROM message_forwards;

SELECT id, file_name, content_type, size_bytes, status, message_id, created_at
FROM attachments ORDER BY id DESC LIMIT 20;
SELECT * FROM voice_messages;
```

Файловете на Step 9 са на диска в `PMS_FILES_DIR` (по подразбиране `.local/files`) с имена `<storage_path>.bin`; в базата са само метаданните. Архивът на базата не съдържа самите файлове.

В локалната приемателна проверка на Step 8 Retry записът е един, `id=99`. На друга база ID е различен. Не публикувайте лични данни или записи с пароли; проверявайте хешове само като наличие/формат, без показване на стойността.

## Архивиране преди миграции

Спрете клиентите и сървъра. В терминал с `pg_dump` и `pg_restore` в PATH:

```powershell
$backup = Join-Path $env:USERPROFILE ("Desktop\pms_chat_" + (Get-Date -Format yyyyMMdd_HHmmss) + ".backup")
pg_dump -h localhost -p 5432 -U pms -Fc -f $backup pms_chat
if ($LASTEXITCODE -ne 0) { throw "Backup failed" }
pg_restore -l $backup
if ($LASTEXITCODE -ne 0) { throw "Backup validation failed" }
```

Архивът съдържа чувствителни данни: пазете го извън Git. Списъкът от `pg_restore -l` проверява четимостта, не е пълен restore test. Пробно възстановяване се прави в отделна празна база. Файлов rollback на Java не връща SQL миграции. Никога не изпълнявайте `flyway clean`, DROP/TRUNCATE или тестов reset върху `pms_chat`.

[Исторически benchmark на Step 4](archive/BENCHMARK_STEP_04.md) — отделен от актуалните приемателни проверки.


## Миграции след Step 10

| Версия | Промяна |
|---|---|
| V9 | Токени за възстановяване на сесия |
| V10 | Идентификатори на заявките за създаване на групи |
| V11 | Ревизии, редакции, закрепване и реакции на съобщения |
| V12 | Разрешения за разговори и добавяне в група |
| V13 | Резултати от операции, събития за акаунти и идентичност на заявки |
| V14 | Отделни токени за няколко устройства |
| V15 | Устойчиви идентификатори за започване на качване и разговор |

Проверка през psql при стандартна схема:

```sql
SELECT version, description, success FROM flyway_schema_history
WHERE version IS NOT NULL ORDER BY installed_rank;
SELECT count(*) FROM information_schema.tables
WHERE table_schema = 'public' AND table_type = 'BASE TABLE'
  AND table_name <> 'flyway_schema_history';
```

[Изходни миграции](../chat-server/src/main/resources/db/migration) · [Изолирани тестове](TESTING.md)

V9 `session_resume_tokens`: хеширани токени с валидност 12 часа. V10 `group_create_requests`: първичен ключ (user_id, operation_id), FK users ON DELETE CASCADE, SHA-256 fingerprint и първоначален chat_id. Няма FK към chats умишлено: след изтриване на групата повторение не трябва да я създава отново. Не пази текст на заявката. Записът се създава в същата транзакция като групата и OWNER членството. V1–V9 остават непроменени; очакваните приложни таблици след V10 са 26 (22 от NEP + 4 допълнителни), без flyway_schema_history. V10 е кандидат и изисква `db01` и E01 тестовете с реална PostgreSQL. Направете backup на реалната база и файловете преди първото стартиране с V10. Никога не използвайте `PMS_TEST_DB_RESET=YES` върху pms_chat.


V11: `messages.revision`, `edited_at`, `pinned_at`, partial unique index за един live pin и `message_reactions` с PK (message_id, user_id, emoji), FK cascade. V12: `user_profiles.allow_calls`, `allow_group_add`, default true за съвместимост със съществуващите потребители. Общо 27 приложни таблици след V1–V12, без Flyway history. Миграциите са написани, но не са изпълнени в PostgreSQL тук. Архивирайте основната база и файловете преди миграция; не редактирайте V1–V9.
