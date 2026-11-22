# ПМС чат — Стъпка 1: Maven подготовка

Това е оригиналният учебен пример **„Общ проект — многопотребителски чат“**, преподреден в **Maven multi-module проект**. Java кодът е запазен без промени в поведението; JavaFX и PostgreSQL са планирани за следващите стъпки, не са добавени тук.

## Изисквания

- **JDK 21** (за `Thread.ofVirtual()` и `List.getFirst()`).
- **Apache Maven 3.9+**, или Maven чрез IntelliJ IDEA.
- Свободен TCP порт **9000** и UDP порт **9001** за стандартно пускане.

## Структура

| Модул | Класове | Отговорност |
| --- | --- | --- |
| `chat-common` | `Frame`, `Options`, `ConsoleIO`, `Counter`, `DemoKeys` | Протокол, общи помощни класове и учебните UDP/TLS ресурси |
| `chat-server` | `Room`, `Session`, `BlockingSession`, `SelectorSession`, `ChatServer` | Сървър и мрежови сесии |
| `chat-client-console` | `ChatConnection`, `ChatClient`, `Benchmark` | Временен конзолен клиент и измерване |
| `chat-tests` | `Demo` | Оригиналните седем демонстрационни проверки |

`DemoKeys` и `Counter` остават временни учебни реализации; не са истински потребителски акаунти или UDP разговори. `ChatClient` остава конзолен в тази стъпка.

## 1. Отваряне в IntelliJ IDEA

1. Разархивирайте `pms-chat-step1.zip` в папка по избор.
2. IntelliJ IDEA → **File → Open** → изберете папката `pms-chat-step1` с главния `pom.xml`.
3. При подкана изберете **Load Maven Project** / **Trust Project**.
4. **File → Project Structure → Project SDK → JDK 21**. Същият JDK трябва да се използва и от Maven Runner.
5. Изчакайте Maven да изтегли нужните build plugins (не се ползват външни runtime библиотеки).

## 2. Проверка на всички 7 демонстрации

В IntelliJ Terminal, от **корена на проекта**:

```powershell
mvn clean test
```

Модулът `chat-tests` стартира оригиналния `Demo all` в Maven `test` фазата. Очакваните крайни редове са `PASS lab01` до `PASS lab07`. При първото стартиране ще се генерират учебни локални TLS сертификати и токени в `.local/tls/` (не ги добавяйте в Git).

Ако все още нямате Maven в терминала, може да проверите **самия Java код** чрез наличните скриптове:

- Windows PowerShell: `./scripts/check-with-javac.ps1`
- macOS/Linux: `bash scripts/check-with-javac.sh`

Тези скриптове **не са заместител на Maven теста**: компилират същите Java файлове директно с JDK 21 и изпълняват Demo.

## 3. Пускане на сървъра и клиента

От корена на проекта, след успешен `mvn clean install`:

**Терминал A:**

```powershell
mvn -pl chat-server exec:java -Dexec.mainClass=labnet.ChatServer
```

**Терминал B:**

```powershell
mvn -pl chat-client-console exec:java -Dexec.mainClass=labnet.ChatClient
```

При стартиране като Java `main()` от IntelliJ задайте **Working directory = корена на целия проект** и за сървъра, и за клиента. И двата процеса използват учебните ключове в един и същ `.local/tls/`.

В клиентската конзола напишете:

```text
/new ana
/new boris
/new iva
/use ana
Здравейте!
/send iva Само за теб
```

Очаквайте първото съобщение да се появи при тримата, а второто — само при Ива.

> Демонстрацията се използва **локално**. Сертификатите са за `localhost`, а токените са учебни. Не публикувайте този сървър в интернет като готов продукт.

## 4. Критерии за приключена Стъпка 1

- [ ] IntelliJ разпознава 4-те Maven модула и JDK 21.
- [ ] Java файловете се компилират без грешки.
- [ ] `mvn clean test` завършва с `BUILD SUCCESS` и `PASS lab01` ... `PASS lab07`.
- [ ] Работят `ChatServer` и `ChatClient`.
- [ ] Ана, Борис и Ива могат да обменят съобщения.
- [ ] `.local/` и build резултатите са изключени от Git.

## Какво предстои

**Стъпка 2:** добавяне на отделен модул `chat-client-javafx` със сцени, FXML, CSS и контролери. `chat-client-console` остава като резервен тестов клиент. PostgreSQL е Стъпка 4.
