# Архитектура на Leafgram

[Индекс](README.md) · [Мрежов протокол](PROTOCOL.md) · [Съхранение](DATABASE.md)

Клиент–сървърно приложение с асинхронна обработка и доставка на събития. Клиентите са отделни процеси. Сървърът е модулен монолит с общ жизнен цикъл на услугите. PostgreSQL работи като отделен процес. Освен базата сървърът използва файлово хранилище за прикачени файлове и директория за записи на разговори.

```mermaid
flowchart TD
    UI["JavaFX и FXML"] --> MC["MainController"]
    MC --> AC["AccountContext"]
    AC --> CS["ChatService"]
    CS --> CC["ChatConnection"]
    CC <-->|TCP / TLS| NIO["ChatServer и NIO сесии"]
    NIO <--> Room["Room"]
    Room --> FS["FileService"]
    Room --> Calls["CallService"]
    Room --> PS["PresenceService"]
    Room --> SG["StoreGateway"]
    FS --> SG
    FS --> Files["Файлове на диска"]
    SG --> DB["PostgresChatStore и repositories"]
    DB --> PG[("PostgreSQL")]
    Calls --> Relay["SecureMediaRelay"]
    UI --> Media["MediaClient"]
    Media <-->|UDP| Relay
```

Схемата показва основните зависимости. Контролният трафик за разговорите минава през TLS. Аудио и видео на живо се пренасят отделно от гласовите съобщения, които са файлове.

## Какво става при натискане на Send

1. [MainController](../chat-client-javafx/src/main/java/labnet/fx/MainController.java) чете текста, проверява текущия чат, празния вход, ограничението от 4096 UTF-8 байта за реалния режим и наличното място в изходящата опашка.
2. [AccountContext](../chat-client-javafx/src/main/java/labnet/fx/model/AccountContext.java) управлява състоянието за един акаунт, локалната опашка, идентификатора на съобщението и действията при неясен резултат.
3. [ChatService](../chat-common/src/main/java/labnet/client/ChatService.java) предава операцията през `ChatConnection`. Мрежовото изчакване е извън JavaFX нишката. Всеки акаунт има собствена услуга и връзка.
4. [ChatServer](../chat-server/src/main/java/labnet/ChatServer.java) приема TLS връзката. [Room](../chat-server/src/main/java/labnet/Room.java) разпознава заявката, координира записа и разпространява събитието към получателите.
5. [ConversationRepository](../chat-server/src/main/java/labnet/db/ConversationRepository.java) проверява членството и правата за изпращане. В транзакцията се проверява повторното използване на клиентския UUID. При същата операция може да се върне предишният резултат. Промяна на съдържанието със същия идентификатор може да доведе до `CLIENT_ID_CONFLICT`.
6. Клиентът обработва потвърждението и входящите събития. JavaFX актуализира екрана чрез `Platform.runLater`. Потвърждението от сървъра и прочитането от получателя са различни събития.

## Граници на отговорностите

Организацията е частично слоеста, с MVC-подобен интерфейс. `MainController` участва в създаването на някои JSON команди, например при редакция и реакции. `AccountContext` съдържа и приложна логика. `ChatService` управлява клиентската комуникация. На сървъра `FileService`, `CallService` и `PresenceService` имат специализирани отговорности. Част от бизнес правилата и SQL са заедно в repository класовете. Няма единен `MessageService` за всички операции.

Така дори клиент, който пропуска проверките във формата, трябва да премине сървърните проверки. Пример е отказът за изпращане в разговор, до който потребителят няма достъп.
