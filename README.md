# Leafgram

Настолен чат за Windows и Linux с лични и групови разговори, история, файлове, гласови съобщения и аудио/видео на живо. Учебен проект по **Програмиране в мрежова среда**. Интерфейсът е на английски. Името `pms-chat` се среща в Maven и в имената на базите.

## Изберете как да стартирате

| Какво искате да направите | Какво ви трябва | Откъде да започнете |
|---|---|---|
| Да се свържете с работещия сървър в Azure | Клиент, достъп до интернет и до кода | Стъпки 1, 2 и 3 |
| Да ползвате всички функции на един компютър без хостинг | Клиент, локален сървър и PostgreSQL | Стъпки 1, 2 и 4 |
| Да покажете мрежовата основа без база | Локален демо сървър и демо клиент | Стъпки 1, 2 и 5 |
| Да хоствате за други хора | Linux машина, DNS, сертификат и PostgreSQL | [Собствен сървър и Azure](docs/HOSTING.md) |

Това е JavaFX приложение. Адресът не се отваря като уеб страница. Вариантите са алтернативни. За клиент към Azure пропуснете локалните бази и сървъри. При първата компилация Maven изтегля зависимостите през интернет.

## 1. Инсталация от нулата

Не ви трябват инсталатор на Leafgram, IntelliJ IDEA или отделен JavaFX SDK. За компилация са нужни **JDK 21** и **Maven 3.9.x**. Git може да се замени със ZIP на изходния код. За видео от камерата инсталирайте и FFmpeg.

### Windows 10/11 и PowerShell 5.1

1. Инсталирайте [Git for Windows](https://git-scm.com/downloads/win). При избора на PATH оставете достъп до Git и от командния ред.
2. От [Eclipse Temurin](https://adoptium.net/temurin/releases/?version=21) изберете версия 21, Windows, архитектурата на компютъра, **JDK** и MSI. При инсталацията включете добавяне към `PATH` и настройка на `JAVA_HOME`. Последната трябва да сочи папката на JDK, без `\bin`.
3. От [Apache Maven](https://maven.apache.org/download.cgi) изтеглете **Binary zip archive** от серия 3.9. Разархивирайте го, например в `C:\Tools`. Преименувайте вътрешната папка на `maven`, така че да съществува `C:\Tools\maven\bin\mvn.cmd`.
4. В Start потърсете **Edit environment variables for your account**. Изберете потребителския `Path` → **Edit** → **New** и добавете `C:\Tools\maven\bin`. Ако JDK не е в Path, добавете и `%JAVA_HOME%\bin`.
5. За камера отворете [FFmpeg](https://ffmpeg.org/download.html), изберете Windows build, разархивирайте и добавете папката, съдържаща `ffmpeg.exe`, към Path. Алтернатива за текущия терминал е `$env:PMS_FFMPEG = 'C:\Tools\ffmpeg\bin\ffmpeg.exe'`, ако файлът е там. Разрешете камерата и микрофона за настолни приложения в настройките на Windows.
6. Затворете старите терминали и отворете нов PowerShell. Проверете средата.

```powershell
git --version
java -version
javac -version
mvn -version
Get-Command keytool
# Само при работа с камера
ffmpeg -version
```

`java`, `javac` и редът `Java version` на Maven трябва да показват 21. При различни версии проверете `where.exe java`, `where.exe javac` и `$env:JAVA_HOME`. [Инструкции за Maven](https://maven.apache.org/install.html).

### Ubuntu 24.04 с графична среда

```bash
sudo apt update
sudo apt install git openjdk-21-jdk maven libgtk-3-0t64 libasound2t64 ffmpeg
git --version
java -version
javac -version
mvn -version
ffmpeg -version
```

За Linux сървър без графична среда следвайте [инструкциите за хостинг](docs/HOSTING.md). JavaFX се стартира на компютъра на потребителя. Камерите се откриват чрез DirectShow под Windows и `/dev/video*` под Linux.

## 2. Вземете кода и компилирайте

При първо изтегляне отворете терминал в папката, където искате да се създаде проектът. За частно хранилище използвайте GitHub акаунт с достъп.

```shell
git clone https://github.com/ivoiliev0394/PMS-Network-Programming--chat.git leafgram
cd leafgram
```

Ако вече имате копие, влезте в него и проверете `git status -sb`. На чист `main` обновете с `git pull --ff-only origin main`. Ако имате ZIP с кода, разархивирайте го и отворете папката с общия `pom.xml` и петте модула. Не изпълнявайте Git команди в разархивирано копие.

**Всички следващи терминали се отварят в същата основна папка.** Изпълнете командата при първото стартиране и след промени по кода.

```shell
mvn -B -ntp clean install "-DskipTests" "-Dexec.skip=true"
```

Изчакайте `BUILD SUCCESS` за родителския проект и петте модула. Двата флага пропускат тестовете и демонстрациите. При грешка спрете и прегледайте първото съобщение `[ERROR]`. Тази команда не инсталира услуга и не променя Azure.

## 3. Връзка към хоствания сървър

При внедряването от **20.12.2026 г.** сървърът е Linux виртуална машина в **Microsoft Azure, Germany West Central**. Постоянният Java процес се управлява от `systemd`. Клиентите използват DNS име, TCP 9000 за TLS и UDP 9002 за медия. Наличността зависи от работата на машината и сертификата.

```shell
mvn -pl chat-client-javafx javafx:run "-Djavafx.args=--host leafgram-server.germanywestcentral.cloudapp.azure.com --port 9000"
```

При собствен хостинг заменете само домейна с името от сертификата. Не използвайте `https://` пред него. Ако сървърът не работи, преминете към стъпка 4. Акаунтите и историята в локалната база са отделни от тези в Azure.

## 4. Локално с PostgreSQL и всички основни функции

### 4.1. Инсталирайте PostgreSQL и създайте база

За Windows използвайте [инсталатора на PostgreSQL](https://www.postgresql.org/download/windows/), например версия 16. Включете Server и Command Line Tools. Запишете администраторската парола за `postgres` и оставете порт `5432`. Отворете **SQL Shell (psql)**, изберете `localhost`, база `postgres`, порт `5432` и потребител `postgres`. Въведете администраторската парола.

За Ubuntu отворете Bash и стартирайте psql със следните команди.

```bash
sudo apt install postgresql postgresql-client
sudo systemctl enable --now postgresql
sudo -u postgres psql -X -d postgres
```

В **psql** на двете системи проверете с `\du` и `\l` какво съществува. Само за нова инсталация изпълнете следните редове. При `\password` въведете два пъти нова парола за приложението. Командите с обратна наклонена черта са за psql.

```sql
CREATE ROLE pms LOGIN;
\password pms
CREATE DATABASE pms_chat OWNER pms;
\q
```

При вече съществуваща база запазете данните и направете [архив](docs/DATABASE.md) преди обновяване. Flyway прилага липсващите миграции при стартиране. За нормална работа не създавайте тестова база.

### 4.2. Терминал 1 — стартирайте сървъра

**PowerShell** — въведете паролата за ролята `pms`.

```powershell
Remove-Item Env:PMS_TEST_DB_RESET -ErrorAction SilentlyContinue
$env:PMS_DB_URL = "jdbc:postgresql://127.0.0.1:5432/pms_chat"
$env:PMS_DB_USER = "pms"
$secret = Read-Host "Password for pms" -AsSecureString
$env:PMS_DB_PASSWORD = [System.Net.NetworkCredential]::new("", $secret).Password
try {
    mvn -pl chat-server exec:java "-Dexec.mainClass=labnet.ChatServer"
} finally {
    Remove-Item Env:PMS_DB_PASSWORD -ErrorAction SilentlyContinue
    $secret.Dispose()
}
```

**Bash** — изпълнете блока в терминал с интерактивен вход.

```bash
(
  unset PMS_TEST_DB_RESET
  export PMS_DB_URL=jdbc:postgresql://127.0.0.1:5432/pms_chat
  export PMS_DB_USER=pms
  read -rsp 'Password for pms: ' PMS_DB_PASSWORD
  echo
  export PMS_DB_PASSWORD
  mvn -pl chat-server exec:java -Dexec.mainClass=labnet.ChatServer
)
```

При първото стартиране `keytool` подготвя учебните ключове в `.local/tls`. Изчакайте `ChatServer ready`, `Storage: PostgreSQL` и `Secure media relay: UDP 9002`. Ако виждате режим в паметта, проверете `PMS_DB_URL` в терминала на сървъра. Оставете прозореца отворен.

### 4.3. Терминал 2 — стартирайте клиента

```shell
mvn -pl chat-client-javafx javafx:run
```

По подразбиране клиентът се свързва с `localhost:9000`. За допълнителен прозорец използвайте трети терминал в същата папка. При приключване затворете клиентите и напишете `/quit` в конзолата на локалния сървър.

## 5. Бърза демонстрация без PostgreSQL

Използвайте два нови терминала. В първия премахнете `PMS_DB_URL` само за текущата сесия с `Remove-Item Env:PMS_DB_URL -ErrorAction SilentlyContinue` в PowerShell или `unset PMS_DB_URL` в Bash. Проверете дали друг локален сървър вече не използва портовете.

```shell
mvn -pl chat-server exec:java "-Dexec.mainClass=labnet.ChatServer"
```

След `ChatServer ready` изпълнете във втория терминал:

```shell
mvn -pl chat-client-javafx javafx:run "-Djavafx.args=--demo true"
```

Изберете **Login** и въведете учебно име като `ana` или `boris`. Данните в паметта изчезват при спиране. За регистрация, трайна история, файлове и разговори на живо използвайте стъпка 3 или 4.

## 6. Първи разговор

1. В реален режим изберете **Register**. Използвайте свободно потребителско име и отделна парола от 12 до 128 символа. Ако акаунтът вече съществува, използвайте **Login**.
2. Добавете втори акаунт през същия прозорец или използвайте друг клиент към същия сървър.
3. От първия акаунт отворете **Find people**, потърсете втория и изпратете покана. Превключете към получателя и приемете от **Contacts**.
4. Отворете личния чат, напишете текст и натиснете **Send**. Проверете получаването в другия акаунт и историята след повторно влизане.
5. Изпробвайте **Attach file** с малък файл и **Record voice**. За група използвайте **Groups**. За **Audio call** или видео приемете поканата от другия клиент и включете желаните устройства. Използвайте слушалки. Две приложения на един компютър може да си оспорват камерата.

## 7. Чести проблеми

| Симптом | Какво да проверите |
|---|---|
| `mvn` или `javac` липсва | Проверете PATH в нов терминал и дали е инсталиран JDK. |
| Липсва `chat-common` или друг `SNAPSHOT` | Повторете `clean install` от корена, преди да пускате единичен модул. |
| `Connection refused` | Проверете адреса, порта, сървърния лог и дали локалният сървър работи. За Azure в PowerShell използвайте `Test-NetConnection leafgram-server.germanywestcentral.cloudapp.azure.com -Port 9000`. Това проверява само TCP. |
| TLS или PKIX грешка | Проверете часа, DNS името и сертификатната верига. Локално стартирайте сървъра и клиента от една папка. Не изключвайте проверката на сертификата. |
| Няма регистрация или история | Проверете `Storage`, ролята и базата. Паролата на PostgreSQL е различна от паролата на потребителя в чата. |
| Има текст, липсва звук или картина | Проверете UDP 9002, разрешенията за устройства, избраните вход и изход и `ffmpeg -version`. |
| `BUSY` или `EXPIRED` | Изчакайте и при налична опция използвайте **Retry sending**. Сървърът прави ограничени повторения при финализиране на файл. |

## 8. Архитектура и документация

Клиент–сървърна архитектура с асинхронни събития. JavaFX използва FXML, контролер и наблюдаемо състояние. На сървъра услугите работят в един Java процес. Правилата за достъп се проверяват на сървъра, включително в транзакциите на хранилищата.

| Maven модул | Роля |
|---|---|
| `chat-client-javafx` | Интерфейс, управление на акаунти и устройства |
| `chat-common` | Рамки, JSON, TLS клиент, `ChatService`, протокол за медия |
| `chat-server` | NIO, сесии, `Room`, услуги, PostgreSQL и UDP relay |
| `chat-client-console` | Учебен конзолен клиент и измервания |
| `chat-tests` | Мрежови, интеграционни и регресионни сценарии |

[Всички 12 стъпки](docs/README.md) · [Архитектура](docs/ARCHITECTURE.md) · [Хостинг](docs/HOSTING.md) · [Тестове и натоварване](docs/TESTING.md) · [Резултати за 901403e](docs/steps/STEP_12.md) · [Предаване](docs/HANDOFF.md)

Не публикувайте `.local`, бази, качени файлове, записи от разговори, пароли, токени или частни ключове. Изпълнявайте автоматизираните DB тестове само върху отделната `pms_chat_test`.
