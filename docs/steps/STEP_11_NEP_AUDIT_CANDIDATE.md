# NEP audit — обединен кандидат след ReceiptFix

> Исторически документ за съответния етап. За работа с текущия код вижте [индекса](../README.md), [тестовете](../TESTING.md) и [резултатите](../steps/STEP_12.md). Старите инструкции за прилагане на пакети и списъците с оставащи задачи се отнасят за тогавашната версия.

## Scope

Based on f1645ba plus Step11, MediaFix, FinalFix, ReceiptFix; reconstructed from original archive and verified each changed-file and payload SHA-256. This is a consolidated candidate superseding Candidate 1, not the complete NEP III implementation. See [backlog](../NEP_AUDIT_BACKLOG.md) for all 27 original work positions.

- C02: selected chat history search by author/date/content, membership and visibility, cursor; no search-triggered ACK.
- C13: checkbox multi-target forward. Separate reliable requests, independent acceptance/error/retry; not atomic across chats; capacity preflight (100 pending messages).
- E01: V10 durable GROUP_CREATE receipt keyed by authenticated user + operation UUID; original result on retry, conflict on changed data. Legacy requests still accepted; new UI generates UUID, retains pending request only for the open Groups view. Do not retry with a new UUID if result is unknown. Explicit forget warns that previous operation may have succeeded. Other mutating operations require further audit.
- D01/D02: unified protocol updates and binary UDP specification.
- D03: actual buffer unit checks; bounded inactive endpoint reclamation; reject expired/superseded video frames. No wire format changes.
- F01: tests for text between WAV upload parts, delivery, idempotency, ACK, downloaded bytes and SHA. Not a measurement of JavaFX rendering or truly parallel request threads; those remain manual/extended tests.
- F02: read-only local Windows ACL/Git hygiene script; no automatic ACL edits or disk encryption.

## Validation and limitations

Executed using OpenJDK 21: `javac --release 21` on the production live-media classes, ResumeSecret, SecureMediaRelay, LoginLimiter and both media demos, then `java -cp ... labnet.demo.Step11MediaDemo`: 33 new buffer/loss assertions + 57 existing media/security assertions passed. JavaFX and full reactor are not built or run in the preparation environment (Maven and required dependency jars/DB are unavailable). New SQL migration and DB tests are not executed here. The script and manifest need DryRun on the actual Windows working tree. No data migration or Git action happens during patch integration. No public deployment in this package.

## Acceptance order (do not skip)

1. Apply only after SHA-256 DryRun passes; stop if unexpected local modifications exist. Keep script backup. Stop local server/clients before Apply.
2. Java 21, Maven clean install with skipTests/exec.skip. Run full verify against **pms_chat_test** only, never reset main database. db01 now expects V1–V12/27 tables, second migrate no-op. Check new `PASS media buffering and loss`, `PASS F01`, `PASS C02`, `PASS C13`, and group idempotence E01 assertions inside Step11AcceptanceDemo. All earlier regression groups must still pass.
3. Backup main PostgreSQL and server attachment directory before starting main server with V10–V12. Verify Flyway history and normal login/reconnect, messages/ACK, file and voice, calls, no errors.
4. JavaFX C02: open History of a chat; filter by exact username, text with `%`/`_`, UTC date range, combined filters; older/newest retain filters; clear filters returns normal history. Verify a hidden message does not appear and search does not automatically mark read. Invalid date range is refused.
5. JavaFX C13: select a stored text/file/voice message, Forward, check two allowed chats, confirm; verify separate deliveries, cancel sends none; retry failed destination only, no duplicate; check no unrelated account is affected.
6. E01: run DB regression across restart with same operation UUID and conflict; UI pending creation in open Groups dialog retries original UUID. If the result is uncertain, refresh group list before discarding pending creation. Test explicit new operation with same title is allowed; do not simulate failure on real user data.
7. F01: upload voice, send text while transfer active from same/another account, check arrival and GUI responsiveness; F02: run read-only ACL script; review unexpected grants and Git tracked secrets locally. Do not send sensitive file contents. D03: later run cross-network loss/latency test; rejoin with changing endpoints.
8. Do not publish, commit or push until user accepts regression; finish remaining NEP tasks and Azure deployment separately.


## Допълнения на обединения кандидат

V10–V12 са нови миграции, V1–V9 остават неизменени. Очаквани 27 приложни таблици без flyway_schema_history. Сървър и клиенти се надграждат заедно: Extras добавя revision, editedAt, pinned, reactions; media HELLO и AUDIO payload са разширени. Не смесвайте стар и нов клиент/сървър.

| Сценарий | Приемателен критерий |
|---|---|
| C01 | Редакция от автор, чужд автор отказан, конфликт на revision, повторение без промяна; история и offline refresh виждат актуалния текст. Проверка на notifications/mentions и snapshot цитати. |
| C03 | Откачане след първи part, същият акаунт с ключ resume получава bitmap; чужд акаунт е отказан; изпращат се липсващите части, SHA съвпада; expiry/cancel/restart cleanup. Download resume остава отворен. |
| C04/C05/C11 | 320/640 B аудио, HELLO feedback, RTT, loss, RX/TX; low/high hysteresis, изключване на входящо видео не спира аудио и може да се възстанови; истински устройства и контролирани загуби. |
| C06 | /admin само на локален non-headless сървър; няма публичен порт; dashboard се затваря чисто. |
| C08 | Запазване на invitation privacy и отказ на покана/групово добавяне; разрешаване отново; restart persistence. |
| C12 | Реакция add/remove, повторение без дубликат, pin/unpin, отказ на обикновен член и външен потребител, refresh/restart. |
| C14 | Приоритет и fairness при активни upload/download и текстов трафик; пълна опашка, timeout, shutdown, reconnect, никакво дублиране или reorder на интерактивни заявки. |
| C15 | Waveform на активен WAV, пауза/продължаване, прогрес, 0.5x–2x, смяна на файл/акаунт, освобождаване на Clip. |
| B01 | При откачен получател: контакт/група/настройки/известия, нов текст/глас, редакция/реакция/pin. След автоматично resume проверка на актуално състояние, pending и история без дубликати. Не предполага пълен хронологичен replay. |
| D04 | 10 състояния, блокирана директна покана, доказателства по NEP 1–8, реална JavaFX responsiveness по време на медии/файлове. |

C07, C09, C10 не са разработени в този пакет; C03/C06/C11/E01 остават частични. Не се счита за финален release. Изпълнените нови независими проверки са 33 + 65 + 23 = 121; няма пълна Maven/DB/GUI регресия. Новите C01/C03/C08/C12 и предишните C02/C13/E01/F01 тестове са написани, но не изпълнени. След интеграция в бъдеща приемателна среда първо backup, DryRun, full verify в отделна тестова база; не прилагайте като финална версия, не стартирайте главната база и не deploy-вайте, докато не са завършени оставащите задачи.
