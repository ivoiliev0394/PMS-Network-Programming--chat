# Step 5 — Регистрация и удостоверяване

[Главен README](../../README.md) · [Предишен етап](STEP_04.md) · [Следващ етап](STEP_06.md)

**Commit:** `3926571` · **Статус:** реализиран и приет.

## Реализация

Register и Login използват реална PostgreSQL база и TLS. `AccountRepository`, `PasswordHasher`, `Room`, `ChatService` и JavaFX диалозите осигуряват регистрация, валидиране, password auth и session lifecycle. Пароли 12–128 Java char units; PBKDF2-HMAC-SHA256, 600 000 итерации, случайна 128-bit сол и 256-bit hash. Хешът е във формат `pbkdf2-sha256$iterations$saltBase64$hashBase64`. V3 валидира формат и допуска NULL за стари акаунти. Дублирано име и грешна парола се отказват. Пароли не се пазят в локални preferences; ограниченията на Java heap остават. Три опита на връзка не са глобален rate limiter.

## Legacy акаунти

Старите users без хеш не се присвояват чрез публична регистрация. При нужда администраторът архивира DB, спира сървъра, настройва `PMS_DB_*` и изпълнява от истински terminal след компилация:

```powershell
mvn -q -pl chat-server exec:java "-Dexec.mainClass=labnet.security.EnrollLegacyAccount" "-Dexec.args=ana"
```

Инструментът изисква `System.console()` за скрит вход; ако няма конзола, прекратява. Не подавайте парола в аргумент. Не презаписва вече зададена парола. Това е администраторска процедура за легитимен стар акаунт, не публично възстановяване на парола.

## Приемане

22/22 ръчни проверки са докладвани: Register/Login, невалидно име, кратка/несъвпадаща парола, duplicate, грешен вход, Logout, Forget account, legacy enrollment, хеш и сесии, история след рестарт. Автоматичните password и TLS/PostgreSQL проверки са преминали на съответния етап. Няма реализирано пълно изтриване на акаунт или самостоятелен reset/change password поток, удостоверен в този отчет.
