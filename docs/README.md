# Leafgram — документация

[Инсталиране от нулата](../README.md) · [Локален и облачен сървър](HOSTING.md) · [Архитектура](ARCHITECTURE.md) · [Тестове](TESTING.md) · [Предаване](HANDOFF.md)

Стъпките проследяват разработката. При инсталация започнете от общия README. Всички модули са в едно хранилище и се компилират заедно. Не се налага прилагане на архиви от по-ранни етапи.

| Стъпка | Какво покрива | Къде да погледнете в кода |
|---|---|---|
| [01](steps/STEP_01.md) | TCP, TLS, NIO, UDP и демонстрации | `Frame`, `ChatServer`, `SelectorSession` |
| [02](steps/STEP_02.md) | JavaFX, FXML и потребителски интерфейс | `ChatApplication`, `MainController` |
| [03](steps/STEP_03.md) | Асинхронно изпращане и получаване | `ChatService`, `ChatConnection` |
| [04](steps/STEP_04.md) | PostgreSQL, опашки, транзакции и миграции | `StoreGateway`, `PostgresChatStore` |
| [05](steps/STEP_05.md) | Регистрация, удостоверяване и сесии | `AccountRepository`, `PasswordHasher` |
| [06](steps/STEP_06.md) | Няколко акаунта и устройства | `AccountManager`, `AccountContext` |
| [07](steps/STEP_07.md) | Контакти, групи, права и поверителност | `Room` и хранилищата в `labnet.db` |
| [08](steps/STEP_08.md) | История, доставка, редакция и повторно изпращане | `ConversationRepository`, `OperationJournal` |
| [09](steps/STEP_09.md) | Файлове и гласови съобщения | `FileService`, `FileTransfer` |
| [10](steps/STEP_10.md) | Присъствие, известия, настройки и heartbeat | `PresenceService`, `AccountDialogs` |
| [11](steps/STEP_11.md) | Връзка през интернет, аудио и видео | `CallService`, `SecureMediaRelay` |
| [12](steps/STEP_12.md) | Измервания, поведение при претоварване и внедряване | `FileFinishRecoveryDemo`, `StressSuite` |

## Технически справки

- [Схема, миграции и архивиране](DATABASE.md)
- [TCP рамки, JSON операции и отговори](PROTOCOL.md)
- [UDP медия и версия 2](UDP_MEDIA_PROTOCOL.md)
- [Настройка на защитата на локалните файлове в Windows](../scripts/audit-local-security.ps1)

## История на разработката

- [Надграждане 3–4](STEP34_UPGRADE.md), [надграждане 5–8](STEP_5_8_UPGRADE.md), [одит 5–8](STEP_5_8_AUDIT.md) и [корекции 1–8](STEP_1_8_BACKLOG_FIXES.md).
- [Приемане 1–10](FINAL_ACCEPTANCE_1_10.md), [резултати 1–10](archive/TESTING_1_10.md), [предаване след 10](archive/HANDOFF_1_10.md) и [измервания от стъпка 4](archive/BENCHMARK_STEP_04.md).
- [Регистър от одита](NEP_AUDIT_BACKLOG.md), [първоначална приемка](steps/STEP_11_NEP_AUDIT_CANDIDATE.md), [разширение V10–V15](steps/STEP_11_NEP_LOCAL_COMPLETION.md) и [първоначален план за медията](archive/STEP_11_INITIAL.md).

Датите, старите ограничения и броят проверки са валидни за посочените исторически версии.
