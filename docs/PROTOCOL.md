# Leafgram — протокол LabNet и разширения до V15

[Главен README](../README.md) · [Step 1](steps/STEP_01.md) · [Step 8](steps/STEP_08.md) · [Step 9](steps/STEP_09.md) · [Step 10](steps/STEP_10.md)

## Транспорт и рамкиране

TCP/TLS 1.3 на localhost:9000, UDP 9001 за учебния брояч; защитеният media relay по подразбиране е UDP 9002. `DemoKeys` генерира локални ключове и trust store; клиентът проверява сертификата и името на хоста. TLS материалите в `.local/tls` не се публикуват. Публичен сертификат/внедряване не са завършени.

`Frame` запазва двоичната версия 1 на заглавието; протокол v2 е приложен JSON формат в тялото. Big-endian:

```text
version (1 B) | type (1 B) | length (4 B) | requestId (8 B) | body
```

`length = 8 + body length`; максимум 65536, следователно body ≤65528 bytes. Заявки с положителен ID, отговор със същия ID, събития с ID 0. `Named`: един байт дължина на ASCII име, следват името и стойността. Имена до 24 символа от латински букви, цифри, `_` и `-` (проверяват се от `Frame.validName`).

## Режими и удостоверяване

Реалният режим е JavaFX + TLS + PostgreSQL. `REGISTER` (0x17) и `PASSWORD_AUTH` (0x16) приемат `Named(username, UTF-8 password)`; успех `OK`. След успешен auth следват `LOGIN` и `HELLO` с protocol=2. Не се прави автоматичен downgrade към демонстрационен AUTH. Legacy `AUTH`, `SEND`, `BROADCAST`, `USERS` не са начин за заобикаляне на реалните права.

Без DB настройки сървърът има учебен MemoryChatStore режим за оригиналния конзолен клиент и мрежови демонстрации. Той не е равностоен на реалния режим. Оригиналните версии и подробни байтови примери могат да се намерят в [историческата справка](archive/PROTOCOL_1_4.md).

## JSON операции

`JSON` request 0x30, `DATA` при успех, `ERROR` при отказ, `EVENT_JSON` за непоискани събития. `type` указва операцията. Сървърът проверява разрешените полета, типовете, удостоверяването и правата.

| type | Полета освен type |
|---|---|
| PROFILE_GET | username (optional) |
| PROFILE_SUMMARY | username |
| PROFILE_UPDATE | firstName, lastName, email, birthDate, about, visibility |
| PROFILE_PHOTO_GET | username (optional) |
| PROFILE_PHOTO_SET | photo (Base64 PNG/JPEG or null) |
| GROUP_PHOTO_GET | chatId |
| GROUP_PHOTO_SET | chatId, photo (Base64 PNG/JPEG or null) |
| OUTBOX_SCOPE | no fields |
| SEARCH_USERS | prefix |
| CONTACTS / BLOCKS | afterName (optional) |
| CATEGORIES | afterId (optional) |
| CHAT_LIST | beforeId (optional) |
| CONTACT_REQUEST / CONTACT_ACCEPT / CONTACT_DECLINE / CONTACT_REMOVE / BLOCK / UNBLOCK / PRIVATE_OPEN | username |
| CATEGORY_CREATE | name |
| CATEGORY_RENAME | categoryId, name |
| CATEGORY_DELETE | categoryId |
| CATEGORY_MOVE | username, categoryId (null за премахване) |
| GROUP_CREATE | title, description (optional), operationId (optional UUID; новият клиент винаги задава) |
| GROUP_EDIT | chatId, title, description (optional) |
| GROUP_MEMBERS | chatId, afterName (optional) |
| GROUP_LEAVE / GROUP_DELETE | chatId |
| GROUP_ADD / GROUP_REMOVE / GROUP_TRANSFER | chatId, username |
| GROUP_ROLE | chatId, username, role |
| MESSAGE_SEND | chatId, clientMessageId, content или forwardId или attachmentId; quotes (optional) |
| MESSAGE_ACK | messageId, read (boolean) |
| MESSAGE_DETAILS | messageId, afterName (optional) |
| MESSAGE_HIDE / MESSAGE_DELETE | messageId |
| CHAT_CLEAR | chatId |
| CHAT_HISTORY | chatId, beforeMessageId (optional), limit (optional) |
| CHAT_SEARCH | chatId, author, content, dateFrom, dateTo (поне един филтър), beforeMessageId, limit (optional) |

Новите фото операции връщат `PHOTO` с `photo` (Base64 или null). Максимум 24 KiB / 512×512; GET следва видимостта/членството, SET е само за собствен профил или Owner/Admin. `OUTBOX_SCOPE` връща `scope` на текущия удостоверен DB акаунт. Публичен профил не дава право на личен чат.

Източник: `ConversationRepository.execute`, `Room`, `ChatService`. `CONTACT_REMOVE` служи и за отменяне на изходяща заявка. `PROFILE_UPDATE` без лични полета се използва за изчистване на профилните данни със запазване на visibility. Не е протокол за изтриване на акаунт.

## Надеждно изпращане

Пример за тяло на JSON заявка (илюстративни IDs):

```json
{"type":"MESSAGE_SEND","chatId":42,"clientMessageId":"6e0bf875-64c1-43b0-b598-cdbaed3df312","content":"@test_maria Hello"}
```

`MESSAGE_ACCEPTED` връща clientMessageId и message със server messageId. `MESSAGE` съдържа съобщението и optional extras (quotes, forwarded, mentions, state). `RECEIPT` уведомява автора за агрегирано състояние; `MESSAGE_DETAILS` връща индивидуални `delivered_at`, `read_at`, цитати, mentions и forwarded flag. `CHAT_CHANGED` обновява списъка; `MESSAGE_DELETED` и `CHAT_CLEARED` обновяват видимостта.

Идентична повторна заявка със същия sender и UUID връща оригиналния запис без повторно MESSAGE събитие. Различно съдържание/параметри със същия ID се отказват с `CLIENT_ID_CONFLICT`. `MESSAGE_ACK` с read=true записва и доставка. ACK на мрежов пакет не е прочитане от потребителя.

Цитати до 5 видими съобщения от целевия чат, откъс до 500 символа; forward копира текст от видим източник. Текст до 4096 UTF-8 bytes. Mention разпознава `@username` с допустими граници и съпоставя с член на чата; за собствено споменаване няма известие към себе си. `CHAT_HISTORY` връща `HISTORY_PAGE` с messages и hasMore; по подразбиране 20, максимум 100, ограничено и от бюджет на JSON отговора. Редът е хронологичен в страницата; курсорът е най-старият ID от предходната страница.

## Файлове и гласови съобщения (Step 9)

Само в реалния режим и след `HELLO`. `HELLO_OK` обявява лимитите: `maxFileBytes` (26 214 400 = 25 MiB) и `filePartBytes` (32 768). Демо режимът няма тези полета и отговаря `BAD_TYPE`.

| Заявка | Тяло | Отговор |
|---|---|---|
| `JSON` FILE_UPLOAD_START | fileName, contentType, size (1…maxFileBytes), sha256 (64 hex, малки букви), voice (optional) | `FILE_UPLOAD_READY` uploadId, partBytes, parts |
| `FILE_PART` 0x31 | uploadId (8 B) \| part (4 B) \| байтове | `OK` |
| `JSON` FILE_UPLOAD_FINISH | uploadId | `FILE_UPLOAD_DONE` attachmentId, fileName, size, sha256, durationMs (само за глас) |
| `JSON` FILE_UPLOAD_CANCEL | uploadId | `OK` (и ако качването вече не съществува) |
| `JSON` MESSAGE_SEND | chatId, clientMessageId, attachmentId (без content) | `MESSAGE_ACCEPTED`, message.kind = FILE или VOICE |
| `JSON` FILE_DOWNLOAD_OPEN | attachmentId | `FILE_DOWNLOAD_READY` attachmentId, fileName, contentType, size, sha256, partBytes |
| `FILE_CHUNK` 0x32 | attachmentId (8 B) \| offset (8 B) \| length (4 B, 1…partBytes) | `DATA` със суровите байтове |

Части: номерирани от 0, всички по `partBytes` освен последната; `parts = ceil(size / partBytes)`. Повторена част се записва на същото място, затова при неизвестен резултат се изпраща отново. Сървърът записва в `.part` файл, при FINISH проверява размера и SHA-256, за глас чете WAV заглавието (PCM 8/16 bit, 1–2 канала, 8–192 kHz, до 15 минути) и тогава преименува на `.bin`. Повторен FINISH връща същия `FILE_UPLOAD_DONE` от базата.

Ограничения на връзка: 2 едновременни качвания, 16 разрешения за изтегляне (най-старото отпада), качването спира след 2 минути без част и при затваряне на връзката. Изпращането с attachmentId е позволено само на качилия файла; съобщението има content = името на файла или `Voice message (m:ss)` и поле `attachment` {attachmentId, fileName, contentType, size, sha256, durationMs, codec, sampleRate}. Препращане на FILE/VOICE използва същия attachment. Изтегляне е позволено, ако потребителят вижда поне едно съобщение с този файл; за непознат id отговорът също е `FORBIDDEN`.

## Присъствие, известия и настройки (Step 10)

Само в реалния режим и след `HELLO`. `HELLO_OK` съдържа и `heartbeatTimeoutMs` (45 000): сесия с протокол 2, която не изпрати нито една рамка за това време, се затваря (причина `HEARTBEAT_TIMEOUT`). `ChatService` праща `PING` след 15 s без изпратена рамка (най-много ⅓ от обявеното време); `PING` без отговор за 10 s означава мъртва връзка и тя се затваря. Протокол 1 няма heartbeat.

| Заявка | Полета освен type | Отговор |
|---|---|---|
| PRESENCE_LIST | — | `PRESENCE_LIST` self, items (свързаните потребители, които заявителят може да вижда) |
| PRESENCE_SET | state: ONLINE, AWAY, BUSY, DO_NOT_DISTURB, INVISIBLE; auto: true (optional, само AWAY/ONLINE) | `PRESENCE` presence (собственото копие) |
| STATUS_SET | text (1–140 знака, без управляващи, поне един видим), expiresInMinutes (optional, 1–10 080) | `PRESENCE` |
| STATUS_CLEAR | — | `PRESENCE` |
| SETTINGS_GET | — | `SETTINGS` settings |
| SETTINGS_SET | awayAfterMinutes (0–240), showPreview, quietFrom, quietTo ("HH:mm" или null, двете заедно и различни), fontSize (11–20), notifications [{type, enabled, sound, visual}] | `SETTINGS` settings (записаното) |
| NOTIFICATIONS | limit (optional, 1–100, по подразбиране 50), beforeId (optional) | `NOTIFICATIONS` unread, items (най-новите първи) |
| NOTIFICATIONS_READ | ids (optional; без него — всички) | `OK` unread |
| CHAT_MUTE | chatId и точно едно от minutes (1–527 040) или forever: true | `OK` chatId, mutedUntil ("forever" или ISO време) |
| CHAT_UNMUTE | chatId | `OK` chatId, mutedUntil: null |

`presence`: `{username, state, statusText?, statusExpiresAt?, lastSeenAt?}`. Другите виждат INVISIBLE като OFFLINE; `lastSeenAt` има само при OFFLINE. Видимостта следва `profile_visibility` (EVERYONE без блокиране, CONTACTS — взаимни контакти, по подразбиране, NOBODY) и се прилага само за свързани потребители (взаимни контакти и партньори в личен чат). Автоматичното AWAY (`auto: true`) става само от ONLINE, а автоматичното ONLINE — само от автоматично AWAY.

`CHAT_LIST` има и колоните `peer` (другият участник в личен чат), `unread` (видими съобщения без `read_at` за заявителя) и `muted_until` ("forever", ISO време или null).

Събития (`EVENT_JSON`):

| type | Съдържание | Кога |
|---|---|---|
| PRESENCE | presence | Промяна на собственото присъствие (и вход), промяна, видима за свързан потребител, промяна на видимостта (контакт, блокиране, личен чат, `profile_visibility`) |
| NOTIFICATION | notification, sound, visual | Ново съобщение, файл, глас, споменаване, покана/приемане на контакт, промяна в група, контакт влиза/излиза |

`notification`: `{id?, type, chatId?, messageId?, actor?, text?, createdAt, read}`. Типове: CONTACT_ONLINE, CONTACT_OFFLINE, MESSAGE, VOICE_MESSAGE, FILE, MENTION, CONTACT_REQUEST, CALL_INVITE (Step 11), GROUP_CHANGE. Само MENTION, CONTACT_REQUEST, CALL_INVITE и GROUP_CHANGE се записват (имат `id`). Сървърът прилага настройките: изключен тип — нищо; заглушен чат (без MENTION) или DO_NOT_DISTURB — `sound` и `visual` са false; без `showPreview` полето `text` липсва при съобщенията. При изключен MENTION споменаването идва като MESSAGE. MESSAGE_DELETE изтрива записаните известия за съобщението за всички, MESSAGE_HIDE и CHAT_CLEAR — само за потребителя. Текстът се реже до 120 знака, без да се разделя емоджи. Тихите часове прилага клиентът.

## Грешки и повторни опити

| Код | Значение |
|---|---|
| BAD_PAYLOAD / BAD_TYPE | Невалидни данни/операция |
| FORBIDDEN / CONTACT_REQUIRED | Липса на достъп/право на личен чат |
| NO_SUCH_USER | Няма допустим потребител |
| CLIENT_ID_CONFLICT | UUID с несъвпадащ fingerprint |
| MESSAGE_DELETED | Оригиналът вече е изтрит |
| FAILED / BUSY / EXPIRED | Временна или обща грешка на обработката, допустима за Retry в текущия клиент |
| FILE_TOO_LARGE / UPLOAD_LIMIT | Над лимита за размер / вече 2 качвания на тази връзка |
| UPLOAD_NOT_FOUND | Качването не е активно (отказано, прекъснато, чужда връзка) |
| FILE_PART_INVALID / FILE_INCOMPLETE | Номер или дължина на част / FINISH преди всички части |
| FILE_INTEGRITY / BAD_VOICE | SHA-256 или размерът не съвпадат / не е валиден WAV за глас |
| FILE_NOT_READY | Файлът не е READY (още се качва, отказан или изтекъл) |

При неизвестен резултат повторете същата заявка, не генерирайте нов UUID. `AccountContext` запазва временните неуспехи и отстранява окончателните откази; тестовата симулация е премахната. LocalOutbox пази оригиналната заявка и UUID по удостоверен DB scope през рестарт; повторният опит е ръчен, не автоматично преизпращане.

## Допълнения при финалната стабилизация (13.12.2026)

- След успешен `GROUP_PHOTO_SET` сървърът изпраща `EVENT_JSON` с `{"type":"GROUP_PHOTO_CHANGED","chatId":123}` само до текущите членове. Събитието не съдържа изображението. Клиентът обновява аватара чрез `GROUP_PHOTO_GET` със сървърна проверка на членството; без промяна на версията на протокола или DB схема.
- `GROUP_PHOTO_GET` и `PROFILE_PHOTO_GET` запазват съществуващите ограничения и права. `PhotoPreparation` обработва PNG/JPEG до лимитите преди SET.
- Файловият достъп се проверява и при следващи части на download; локалният файл се валидира по размер и SHA-256 преди повторно използване.
- Известията се зареждат на страници; регресията p18 проверява 105 записа (100 + 5), строг ред, липса на дублиране и общ unread.


## Step 11 — защитено възстановяване, пагинация и разговори

`RESUME_AUTH` (0x18): `Named(username, 32 bytes)`; след успешно удостоверяване `LOGIN`, после `HELLO {protocol:2}`. Не е парола; токенът се генерира криптографски, в DB се пази хеш с валидност 12 часа. Нов password login заменя предишния токен. `RESUME_TOKEN` е допустим само в реална, password-authenticated, non-resumed protocol-2 сесия; връща `{type:"RESUME_TOKEN",token:<64 hex chars>}`. Клиентът държи токена в RAM, не в логове, outbox или постоянни настройки. Logout при налична връзка анулира токена. Backoff с jitter и ограничени повторни опити. Това не е универсален хронологичен replay на всички временни събития.

| Заявка | Полета | Отговор / поведение |
|---|---|---|
| PENDING_HISTORY | afterMessageId (integer >=0, начално 0) | HISTORY_PAGE: messages, hasMore; до 50 и ограничение на байтовете, по възходящ ID; курсорът е последният ID. |
| MENTION_SUGGEST | chatId, prefix (0–24 ASCII допустими символа) | MENTION_SUGGEST items с username, до 10; canSend и членство. |
| CHAT_ACTIVITY | chatId, activity: TYPING/RECORDING/STOP | OK + transient CHAT_ACTIVITY за останалите членове; няма offline replay на индикатора; throttle 500 ms, единичен STOP за активния чат е позволен веднага. |
| CALL_START | chatId, media: AUDIO/VIDEO | CALL_JOINED за започналия; CALL_INVITE за поканените; CALL_STATE. |
| CALL_JOIN | callId (UUID) | CALL_JOINED и CALL_STATE. |
| CALL_LEAVE | callId | OK; напускане или отказ на покана. |
| CALL_END | callId | OK; само инициаторът; CALL_ENDED. |

CALL_JOINED: callId, chatId, media, initiator, endpoint (UUID), up/down (32-byte seeds в hex), port (UDP). Ключовете се изпращат само чрез TLS. CALL_INVITE/CALL_ENDED имат callId, chatId, media, initiator. CALL_STATE добавя participants (username → endpoint UUID). Поканата е ограничена до 60 s; един присъединен разговор на акаунт, 2–8 участници, до 16 едновременни разговора и 64 relay endpoints. Permission/disconnect cleanup може да прекрати разговор. При public mode HELLO_OK обявява mediaPort. Живите разговори ползват [UDP спецификацията](UDP_MEDIA_PROTOCOL.md); не са voice-message файлове.

CONTACTS/BLOCKS/GROUP_MEMBERS/MESSAGE_DETAILS: afterName (лексикографски възходящо username); CATEGORIES afterId (възходящо); CHAT_LIST beforeId (низходящо). Страници до 50 + hasMore и nextCursor. MESSAGE_DETAILS страницира receipts, не променя read_at. NOTIFICATIONS beforeId, newest-first, до 100. Клиентът събира последователните страници до безопасен предел; няма произволен скок на курсора.

ReceiptFix: MESSAGE_ACK за видимо преди присъединяване съобщение без receipt е OK/no-op само при проверен исторически случай. Няма нов receipt или RECEIPT event. Подател, скрито/невидимо съобщение или липсващ post-join receipt остават отказани. Съществуващ receipt се обновява идемпотентно.

Public mode: `--public true --bind 0.0.0.0 --port 9000 --media-port 9002`; изисква PostgreSQL и външен PKCS12 (`PMS_TLS_KEYSTORE`, `PMS_TLS_PASSWORD`), доверен сертификат за адреса на клиента, без demo UDP/diagnostics. Не публикувайте demo keys, порт 5432, локалните данни или пароли. Вижте [Step 11](steps/STEP_11.md). Реална интернет приемка все още предстои.

## NEP — търсене, препращане и операция за създаване на група

* CHAT_SEARCH използва същата видимост и чат membership като CHAT_HISTORY. `author` е точно потребителско име без разлика в регистъра; `content` е буквален case-insensitive substring до 256 знака (не SQL LIKE pattern); `dateFrom`/`dateTo` са календарни UTC дни YYYY-MM-DD, включително двата дни. Филтрите се комбинират с AND, поне един е необходим. Резултатът е HISTORY_PAGE, до 100 съобщения (20 по подразбиране) и лимит на JSON отговора. beforeMessageId е exclusive, най-малкият ID от предходната страница. Търсенето само по себе си не изпраща ACK в UI. Търсенето е в избрания чат, не глобално.
* Множествено препращане: клиентът изпраща отделен MESSAGE_SEND с forwardId и отделен clientMessageId към всеки избран чат. Всяка операция има самостоятелна сървърна проверка и Retry; няма атомарна междучатова транзакция. Преди поставяне в опашка се проверява локалният капацитет.
* GROUP_CREATE с operationId: V10 `group_create_requests` пази (user_id, operation_id) → SHA-256 fingerprint на title/description и първоначален chat_id в същата транзакция. Повторение на идентична заявка връща оригиналния OK/chatId (включително след рестарт), различни данни дават CLIENT_ID_CONFLICT. Ако групата е изтрита, повторение не я създава отново; върнатият стар ID вече няма видим чат. Нов UUID означава нова операция. Legacy заявки без operationId остават допустими, но не са идемпотентни. Новият UI запазва pending заявката за ръчен retry в отворения Groups прозорец; не е трайна опашка между затваряния/рестарти. Това не е обща идемпотентност на всички операции.


## NEP (V10–V12; upgrade server and clients together)

| Type | Fields | Result / behavior |
|---|---|---|
| MESSAGE_EDIT | messageId, content, revision | OK; own TEXT only, optimistic revision, EDIT_CONFLICT for stale changed edit. Same content no-op. |
| MESSAGE_REACTION | messageId, emoji (👍, ❤️, 😂, 😮, 😢, 🎉), active boolean | OK; per-user unique reaction, explicit add/remove. |
| MESSAGE_PIN | messageId, active boolean | OK; one live pin per chat, group owner/admin, private members. |
| CHAT_PINNED | chatId | CHAT_PINNED, optional message snapshot; membership and visibility. |
| PRIVACY_GET | none | PRIVACY with allowCalls and allowGroupAdd. |
| PRIVACY_SET | allowCalls, allowGroupAdd (booleans) | PRIVACY; new call and group invitation restrictions, not existing calls. |
| FILE_UPLOAD_START | existing fields plus optional resumable=true | FILE_UPLOAD_READY includes resumeKey UUID and received part-index array; legacy uploads still cancel on disconnect. |
| FILE_UPLOAD_RESUME | uploadId, resumeKey, sha256 | FILE_UPLOAD_READY, authorized original owner only; detached upload retained up to 120 s idle in live server process. Retry missing parts then FINISH, exact SHA checked. Not durable across server restart. |

MESSAGE_UPDATED event contains `message`, including extras revision, editedAt (optional), pinned, reactions (counts by emoji). Visible members only. Original quotes/forward snapshots remain; edit updates existing notification preview, not a new mention notification. Client file chunks/parts have a lower-priority bounded queue, interactive FIFO retained with a fairness slot after four interactive tasks. FILE_UPLOAD_START unknown first outcome remains non-idempotent; same clientMessageId for actual message send remains required. The preceding paragraph describes the earlier V10–V12 candidate; the V13–V15 amendments below supersede its limits.


## NEP local completion — V13–V15

* Durable write operations in `OperationPolicy` accept `operationId` (UUID), assigned before first send and retained for retry after unknown outcome within the same logical login. V13 stores the canonical request hash and reply per user/operation in the transaction; mismatched request -> CLIENT_ID_CONFLICT. Legacy requests without IDs are accepted; do not assume arbitrary legacy/transient requests are replay-safe. MESSAGE_SEND also retains its existing clientMessageId and supports raw-request fingerprint for new messages.
* `SYNC_EVENTS`: `checkpoint:true` or `afterEventId` (nonnegative), returns `items`, `latestEventId`, `nextEventId`, `hasMore` and snapshot fallback flag. Account journal contains durable invalidation types, no message bodies, keys or tokens; retention 4096/account. Client refreshes authorized snapshots/history and pending messages rather than replaying obsolete typing/call state. `ACCOUNT_SYNC` invalidates sibling-device snapshots. Cursor is session-local.
* Multi-device is opt-in on the server (`PMS_MULTI_DEVICE=true`, up to four sessions/account); V14 stores independently hashed resume tokens. Same-token concurrent reuse rejected; explicit logout revokes that device, presence follows first/last connected device. Call ownership is bound to the joining device, other devices receive state but cannot manipulate its live media endpoint.
* V15: FILE_UPLOAD_START with operationId returns the existing live upload grant or completed attachment on same identity, refuses changed data or stale abandoned transfer. Resume partial upload within active process and expiry; download reopens after reconnect with fresh authorization and validates final hash. No durable partial transfer across server restart. CALL_START operationId returns original live call grant for the same device, rejects changed data or ended call; repeat authorized leave/end is no-op.
* `CALL_RECORD_REQUEST` {callId}: unanimous explicit opt-in of currently joined participants. Event includes consentId and requester. `CALL_RECORD_CONSENT` {callId,consentId,allow:boolean}. `CALL_RECORD_STOP` {callId}: stop/revoke. CALL_RECORD_STATE reports active/reason; CALL_RECORD_SAVED reports recordingId/saved. No capture before unanimous consent; roster change, refusal, disconnect, withdrawal, limit or timeout cancels/stops. Server-local archive (per-source WAV, complete JPEG frames and timing index), not a public download or single MP4. Server filesystem owner is trusted.
* UDP v2 traffic key epochs and receiver video forwarding mode 2: see UDP_MEDIA_PROTOCOL.md. Upgrade all clients and server together; older UDP implementations are incompatible. See source for exact response keys and limits; DB and UI acceptance still required.

## Финализиране на файл при временна заетост на базата

В `901403e` форматът на `FILE_UPLOAD_FINISH` и `FILE_UPLOAD_DONE` е запазен. След успешна проверка на файла `FileService.persistReady` повтаря само DB операцията при `BUSY` или `EXPIRED` до пет опита общо. Повторенията спират при затваряне на услугата. При изчерпване на опитите се освобождава слотът и се прави опит за маркиране на неуспеха. Ако и той бъде отказан, следващото стартиране обработва незавършения запис. [Проверки](steps/STEP_12.md).
