# Документация на PMS Chat

[Към главния README](../README.md) · Контролна точка `229515d` (стъпки 1–8).

## По етапи

| Документ | Обхват |
|---|---|
| [Step 1](steps/STEP_01.md) | Maven, TCP, TLS, NIO, UDP и демонстрации |
| [Step 2](steps/STEP_02.md) | JavaFX, FXML, CSS и дизайн |
| [Step 3](steps/STEP_03.md) | ChatService, futures и нишки |
| [Step 4](steps/STEP_04.md) | PostgreSQL, repository, миграции и тестове |
| [Step 5](steps/STEP_05.md) | Регистрация и пароли |
| [Step 6](steps/STEP_06.md) | Независими акаунти |
| [Step 7](steps/STEP_07.md) | Контакти, групи, privacy и изтриване |
| [Step 8](steps/STEP_08.md) | UUID, цитати, препращане, mentions, history и Retry |
| [Step 9](steps/STEP_09.md) | Файлове и гласови съобщения: протокол на части, SHA-256, запис и възпроизвеждане |
| [Step 10](steps/STEP_10.md) | Присъствие, heartbeat, статуси, известия, непрочетени, заглушаване и настройки на акаунта |

## Общи технически справки

- [DATABASE.md](DATABASE.md) — актуална схема, роли, backup и read-only проверки.
- [PROTOCOL.md](PROTOCOL.md) — актуален протокол и legacy режим.
- [STEP34_UPGRADE.md](STEP34_UPGRADE.md) — обобщение на основата 1–4.
- [STEP_5_8_UPGRADE.md](STEP_5_8_UPGRADE.md) — текущо стартиране и интеграция 5–8; старите ZIP инструкции вече не са нужни.
- [STEP_5_8_AUDIT.md](STEP_5_8_AUDIT.md) — архитектура, права, транзакции и ограничения.
- [TESTING.md](TESTING.md) — доказателства, приемане и възпроизводимост.
- [HANDOFF.md](HANDOFF.md) — предаване към следващия разработчик.
- [Исторически benchmark](archive/BENCHMARK_STEP_04.md) — оригинални локални измервания от 24–25.11.2026.

Предишните версии на документите са запазени в Git history на `229515d`; настоящите файлове са актуалната справка. Исторически измервания не са нови резултати за стъпка 8.


- [Backlog корекции по стъпки 1–8](STEP_1_8_BACKLOG_FIXES.md) — интегрирани и локално приети.

- [Финален приемателен отчет 1–10](FINAL_ACCEPTANCE_1_10.md) — резултати от 13.12.2026 и оставащи ограничения.
