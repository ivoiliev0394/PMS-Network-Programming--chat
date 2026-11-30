# Основа 1–4 — реализирана контролна точка

[Главен README](../README.md) · [Документация](README.md)

Този документ заменя старите инструкции за интегриране на ZIP пакета 1–4. Базовият код вече е част от текущия проект и не трябва да се копира повторно върху стъпки 5–8.

| Етап | Реализация |
|---|---|
| [Step 1](steps/STEP_01.md) | Maven, TCP, NIO, TLS, UDP, демонстрации |
| [Step 2](steps/STEP_02.md) | JavaFX, FXML/CSS, зелена тема |
| [Step 3](steps/STEP_03.md) | Асинхронен ChatService, изолирани сесии и lifecycle |
| [Step 4](steps/STEP_04.md) | PostgreSQL, HikariCP/Flyway, транзакции, история |

Контролна точка `1c95227`, резервен tag `backup-steps-1-4` (докладвани в историята на проекта). Запазени са поправките за AUTH след запис, session cleanup и неизвестен резултат при TCP write error. 36 базови сценария са докладвани като успешни: 7 network + 10 async + 5 store + 4 regression + 10 PostgreSQL. Исторически локални измервания до 32 клиента са в [benchmark](archive/BENCHMARK_STEP_04.md). Не са нови измервания на Step 8.

За текущото стартиране използвайте [главния README](../README.md), за текущата схема — [DATABASE.md](DATABASE.md), за проверки — [TESTING.md](TESTING.md). Няма необходимост от сливане на стар пакет, смяна на JDK или възстановяване на стара база.
