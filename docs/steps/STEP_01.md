# Step 1 — Maven и мрежова основа

[Главен README](../../README.md) · [Документация](../README.md) · [Следващ етап](STEP_02.md)

**Статус:** реализиран и проверен в базовата версия `1c95227`.

## Цел и реализация

Създаване на многомодулен Java проект и учебна клиент–сървър комуникация. Петте Maven модула са обединени от parent POM. `ChatServer` приема TCP връзки, обработва рамки с `Frame` и използва `Room` за маршрутизиране. `SelectorSession` реализира неблокиращи NIO операции, а `BlockingSession` участва в учебните THREAD/POOL режими. Частични записи и бавни клиенти са обработени чрез ограничени опашки. TLS 1.3 защитава TCP трафика с локален сертификат и trust store; UDP Counter демонстрира обмен и потвърждения на дейтаграми, не медийно обаждане.

| Модул/файл | Роля |
|---|---|
| `pom.xml` | Maven reactor и общи версии |
| `chat-common`: `Frame`, `DemoKeys`, `Counter` | Framing, TLS и UDP |
| `chat-server`: `ChatServer`, `Room`, `transport` | Listener, dispatcher, сесии |
| `chat-client-console`: `ChatClient`, `Benchmark` | Учебен клиент и натоварване |
| `chat-tests`: `Demo` | Мрежови демонстрации |

## Проверки

`lab01`–`lab07` покриват TCP/ECHO, обмен между клиенти, UDP ACK, NIO partial writes, бавен клиент, TLS и THREAD/POOL/NIO. Докладвани 7/7 базови проверки. Исторически byte-level описание: [PROTOCOL_1_4.md](../archive/PROTOCOL_1_4.md).

В актуалния проект реалният режим използва password auth и JSON от Step 5–7. Старият конзолен клиент остава учебен; не използвайте legacy токени за достъп до реални акаунти. Публично TLS внедряване и тестове през реална мрежа предстоят.
