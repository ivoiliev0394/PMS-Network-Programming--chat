# LabNet — мрежов протокол (актуален до Step 9)

[Главен README](../README.md) · [Step 1](steps/STEP_01.md) · [Step 8](steps/STEP_08.md) · [Step 9](steps/STEP_09.md)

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

При неизвестен резултат повторете същата заявка, не генерирайте нов UUID. `AccountContext` запазва временните неуспехи и отстранява окончателните откази; тестовата симулация е премахната. Съхранение на чакащите заявки през рестарт на клиента не е реализирано.
