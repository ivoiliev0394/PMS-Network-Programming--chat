# LabNet — мрежов протокол (актуален до Step 10)

[Главен README](../README.md) · [Step 1](steps/STEP_01.md) · [Step 8](steps/STEP_08.md) · [Step 9](steps/STEP_09.md) · [Step 10](steps/STEP_10.md)

## Транспорт и рамкиране

TCP/TLS 1.3 на localhost:9000, UDP 9001 за учебния брояч. `DemoKeys` генерира локални ключове и trust store; клиентът проверява сертификата и името на хоста. TLS материалите в `.local/tls` не се публикуват. Публичен сертификат/внедряване не са завършени.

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
| CONTACTS / BLOCKS / CATEGORIES / CHAT_LIST | — |
| CONTACT_REQUEST / CONTACT_ACCEPT / CONTACT_DECLINE / CONTACT_REMOVE / BLOCK / UNBLOCK / PRIVATE_OPEN | username |
| CATEGORY_CREATE | name |
| CATEGORY_RENAME | categoryId, name |
| CATEGORY_DELETE | categoryId |
| CATEGORY_MOVE | username, categoryId (null за премахване) |
| GROUP_CREATE | title, description (optional) |
| GROUP_EDIT | chatId, title, description (optional) |
| GROUP_MEMBERS / GROUP_LEAVE / GROUP_DELETE | chatId |
| GROUP_ADD / GROUP_REMOVE / GROUP_TRANSFER | chatId, username |
| GROUP_ROLE | chatId, username, role |
| MESSAGE_SEND | chatId, clientMessageId, content или forwardId или attachmentId; quotes (optional) |
| MESSAGE_ACK | messageId, read (boolean) |
| MESSAGE_DETAILS / MESSAGE_HIDE / MESSAGE_DELETE | messageId |
| CHAT_CLEAR | chatId |
| CHAT_HISTORY | chatId, beforeMessageId (optional), limit (optional) |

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
| NOTIFICATIONS | limit (optional, 1–100, по подразбиране 50) | `NOTIFICATIONS` unread, items (най-новите първи) |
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
