# Step 8 — Reliable Messaging

[Главен README](../../README.md) · [Предишен етап](STEP_07.md) · [Следващи задачи](../HANDOFF.md)

**Commit:** `229515d` · **Статус:** реализиран и ръчно приет на 01.12.2026. **12/12 ръчни теста**; 130 автоматични assertions преди финалните UI/Retry корекции.

## Реализация

| Функция | Поведение |
|---|---|
| Quote selected | Цитира до 5 видими съобщения от текущия чат, откъси до 500 символа |
| Forward | Препраща текст в разрешен разговор и пази връзка към оригинала |
| Mention | Вмъква @username; сървърът проверява членството и записва mention/notification |
| Message details | Awaiting delivery / Delivered / Read; индивидуални receipts |
| History | По подразбиране 20 съобщения на страница, Older messages / Newest messages |
| Retry sending | Повтаря оригиналната заявка със същия UUID при временен неуспех |
| Idempotency | Сървърът връща оригиналния запис без повторна доставка при идентична заявка |

Основни класове: `ConversationRepository`, `ChatMessage`, `ChatService`, `AccountContext`, `MainController`, `ConversationActions`, `ChatLine`. Част от сървърния фундамент е въведен в Step 7; Step 8 излага действията през JavaFX. Не добавя SQL миграция. UUID и fingerprint се пазят в `messages`; metadata в `message_quotes`, `message_forwards`, `message_mentions`, `message_receipts`, `notifications`.

## Статуси и Retry

Sent/Accepted означава успешен запис в DB. Delivered е потвърждение от получаващ клиент; Read означава маркиране като прочетено. В група има и частични статуси. При идентичен UUID и същия sender сървърът връща същия ID, а различен fingerprint води до CLIENT_ID_CONFLICT. Последната корекция в `AccountContext.java` задържа `FAILED`, `BUSY`, `EXPIRED` за Retry, но премахва окончателни откази. Не генерирайте нов UUID при повторен опит на същата заявка.

## Приемане

| № | Ръчен сценарий | Резултат |
|---|---|---|
| 01 | UI, контекстно меню, история, диалози | PASS след UI Polish |
| 02 | Личен цитат | PASS |
| 03 | Групов цитат | PASS |
| 04 | Forward към личен чат | PASS |
| 05 | Forward към група | PASS |
| 06 | Mentions и известия | PASS |
| 07 | Sent / Delivered / Read | PASS |
| 08 | History pagination | PASS |
| 09 | Reconnect | PASS |
| 10 | Retry и idempotency | PASS при контролирана симулация |
| 11 | Достъп при премахване/повторно добавяне на участник | PASS според ръчната проверка |
| 12 | Рестарт и persistence | PASS |

При Test 10 първоначалната временна грешка оставя Retry неактивен, а заявката няма DB запис. След корекция се симулира неуспех при обработка на потвърждение след действителен запис. Съобщението `Idempotency retry test 002` е един запис (`id=99`, същият client_message_id) преди и след Retry; Maria вижда само едно съобщение и статусът е Read. Временният тестов блок е премахнат; финалната компилация е успешна. Не се препоръчва повторно блокиране на основната DB таблица за fault injection.

## Ограничения

Retry опашката не е трайна през рестарт на клиента; старият червен визуален ред за грешка може да остане до рестарт след успешен Retry. Mention няма пълен център за известия или отделно оцветяване на @username. Изпитването на Retry след неизвестен резултат е контролирано, не доказателство за всички мрежови аварии. 130 assertions са докладвани за версията преди последните UI/Retry корекции, не са повторно изпълнени в този отчет.
