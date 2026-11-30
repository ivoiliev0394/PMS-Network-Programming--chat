# Архитектурен одит — основа 1–4 и промени 5–8

## Основа

Актуалният ZIP съдържа 62 файла (40 Java), 5 Maven модула и commit comment `1c95227d76243a7e62379c8407a07964722dc8ca`. Този архив е използван като единствена основа; `lab1.zip` не е използван за замяна на код. Не са премахнати оригинални файлове. Основните 36 тестови сценария са запазени, но не са повторно изпълнени в тази среда (изключение: fix04). За детайлна спецификация и ограничения вижте STEP_5_8_UPGRADE.md.

## Карта на оригиналните Java класове

| Модул / клас | Роля | Промяна |
|---|---|---|
| common / Frame | binary framing, request IDs, Named | само нови operation codes |
| common / ConsoleIO | console charset/IO | непроменен |
| common / Options | CLI options | непроменен |
| common / blocking.ChatConnection | TLS, един четец, pending responses | непроменен |
| common / client.ChatService | outbox, futures, lifecycle, HELLO/HISTORY | real mode, credential API, JSON operation и receipt/chat callbacks |
| common / protocol.ChatMessage | wire model | optional Extras, старият 8-параметров constructor е запазен |
| common / protocol.HistoryPage | history batch | непроменен |
| common / protocol.JsonCodec | строг JSON parsing, Java time | непроменен |
| common / tls.DemoKeys | локални TLS trust/key и учебни токени | непроменен; real mode не приема AUTH с token |
| common / udp.Counter | bounded UDP демонстрация | непроменен |
| server / ChatServer | listener/selector, NIO/THREAD/POOL, bootstrap | real mode при PostgreSQL в main; стари тестови конструктори |
| server / Room | dispatcher, peer/session lifecycle, event routing | password operations, JSON repository routing, authz guard |
| server / db.Database | Hikari pool, миграции, транзакции | непроменен |
| server / db.DbConfig | environment variables | непроменен |
| server / db.UserRepository | legacy ensure, user IDs и профил | непроменен |
| server / db.SessionRepository | open/end/dangling sessions | непроменен |
| server / db.ChatRepository | group membership и private pair | непроменен, преизползван |
| server / db.MessageRepository | insert и member-filtered history | непроменен, преизползван |
| server / store.ChatStore | синхронен storage contract | непроменен |
| server / store.MemoryChatStore | original memory test storage | непроменен |
| server / store.PostgresChatStore | PostgreSQL store | account/conversation operations и rich history |
| server / store.StoreGateway | bounded DB workers, session cleanup | domain errors и по-ограничени logs |
| server / transport.Session | queue limits, ordering, close | непроменен |
| server / transport.SelectorSession | nonblocking SSLEngine/ByteBuffer | непроменен |
| server / transport.BlockingSession | baseline blocking transport | непроменен |
| console / ChatClient | учебен console client | непроменен, demo only |
| console / demo.Benchmark | network load driver | непроменен, demo mode |
| javafx / ChatApplication | app bootstrap, loading FXML | real mode, local username preferences |
| javafx / Main | launcher | непроменен |
| javafx / MainController | JavaFX event handlers, rendering | account dialogs, chat management, history/quote/forward/retry/mention |
| javafx / UiText | локализирани status/errors | нови password codes |
| javafx / model.AccountContext | state per account, chats/history/unread | chat IDs, reliable retry, receipts, membership refresh |
| javafx / model.ChatLine | визуален ред | extras и статус |
| javafx / service.AccountManager | multiple services | observable dynamic account list |
| tests / blocking.WriteOutcomeDemo | fix04 regression | непроменен, PASS local JDK21 |
| tests / demo.ClientServiceDemo | 10 async checks | непроменен |
| tests / demo.Demo | original 7 labs | непроменен |
| tests / demo.PersistenceDemo | 10 PostgreSQL checks | само текст V1–V4; логиката на тестовете е запазена |
| tests / demo.SessionLifecycleDemo | session cleanup regressions | непроменен |
| tests / demo.StorePipelineDemo | 5 store checks | непроменен |

## Нови класове и файлове

| Клас / файл | Отговорност |
|---|---|
| security.PasswordHasher | PBKDF2, salt, constant-time hash comparison, bounded work factor |
| security.EnrollLegacyAccount | local DBA enrollment, само NULL password_hash |
| db.AccountRepository | transactional registration, hash lookup, enrollment |
| db.ConversationRepository | contact/category/block/group/profile/message/receipt operations, authorization |
| fx.ConversationActions | asynchronous operation dialogs and per-chat history viewer |
| demo.PasswordDemo | 7 crypto assertions, действително изпълнени |
| demo.AuthIntegrationDemo | TLS authentication and DB session persistence; runtime предстои |
| demo.MultiAccountDemo | 3 ChatService connections + isolated logout; runtime предстои |
| demo.UpgradeDemo | contact/group/message access, duplicate UUID, receipts/mention/quote/forward/restart; runtime предстои |
| V3__account_passwords.sql | CHECK on password hash; nullable legacy state |
| V4__message_request_hash.sql | message request fingerprint; additive |

FXML `main.fxml` и зеленият `style.css` са разширени, не заменени с друг визуален проект. Maven reactor, dependency versions, compiler release 21 и съществуващите Maven executions остават. `chat-tests/pom.xml` добавя 4 тестови executions. Няма добавени външни зависимости, ключове или credential файлове.

## Таблици: структурно покритие и използване

| Таблица | 1–4 | 5–8 / следващ етап |
|---|---|---|
| users | ensure demo user | registration/hash + legacy enrollment |
| user_profiles | празен профил | text profile edit/read/visibility |
| sessions | lifecycle | password-authenticated lifecycle |
| chats | general/private | named groups + membership-authorized chats |
| chat_members | membership | OWNER/ADMIN/MEMBER |
| messages | history | client UUID, fingerprint, rich metadata |
| contacts | schema | двупосочна заявка и потвърждение |
| contact_categories | schema | CRUD, move |
| contact_blocks | schema | block/unblock |
| message_mentions | schema | @username identifiers |
| message_quotes | schema | up to 5 quotes |
| message_forwards | schema | new TEXT copy with original link |
| message_receipts | schema | per-recipient delivery/read |
| notifications | schema | mention records, general notification UI later |
| user_presence | schema | step 10 |
| user_status_messages | schema | step 10 |
| attachments | schema | step 9 |
| voice_messages | schema | step 9 |
| chat_settings | schema | step 10 |
| notification_settings | schema | step 10 |
| calls | schema | step 11 |
| call_participants | schema | step 11 |

## Контролни точки и рискове

- AUTH commit before success: запазена е оригиналната схема за резервиране, commit, cleanup и обработка на uncertain DB outcome. Реалната проверка на парола се изпълнява преди openSession.
- Реалният режим отказва AUTH с demo tokens и стария SEND/BROADCAST/USERS, за да не заобиколят новите права. Legacy constructors остават за тестове; не са предназначени за реална база.
- Правата за личен/групов чат, target/quote/forward/receipt са проверени сървърно, не само във FX. Сериализираният writer избягва race между contact/group промени и message send в един процес. Multi-server consistency не е осигурена.
- Използва се UUID + existing UNIQUE constraint + fingerprint; network retry не гарантира exactly-once delivery, а exactly-once stored logical message при идентична заявка, ако са запазени правата и източниците. Retry queue е RAM-only.
- Валидация и resource limits: frame budget, username regex, bounded workers/outboxes, 64 group members, текст UTF-8 до 4096 bytes, quote count 5; профилни полета с ограничена дължина, visibility. Големи list responses могат да върнат RESULT_TOO_LARGE.
- SQL миграциите са additive; оригиналните V1/V2 са непроменени. Сървърът автоматично мигрира, поради което тестова база и pg_dump backup са задължителни преди production startup.
- Security gaps, които трябва да се проверят/разширят: глобален rate-limit при многократно reconnect, local TLS trust bootstrap, защита на файловете в следващ етап, persistent outbox и session resumption, runtime concurrent/slow-client/failure testing. Без Maven/DB/FX runtime не може да се гарантира, че кодът се компилира и поведението е коректно.
- Не са правени runtime измервания на throughput/latency, нито са създавани фалшиви PASS записи. Предишните 36/36 и 20-клиентски резултати са предоставени от автора за базовия commit, а не резултат от това надграждане.
