# Хостване на Leafgram на Linux и в Azure

[Начало](../README.md) · [Архитектура](ARCHITECTURE.md) · [Предаване](HANDOFF.md)

## Къде работи текущата инсталация

Към проверката от 20.12.2026 г. адресът е `leafgram-server.germanywestcentral.cloudapp.azure.com`. В Azure Germany West Central работи **виртуална машина с Ubuntu**, постоянна услуга `leafgram.service` и PostgreSQL 16 на същата машина. Моделът е IaaS. Няма serverless функции и клиентът не се свързва директно с PostgreSQL.

| Трафик | Кой го използва | Достъп |
|---|---|---|
| TCP 9000 | TLS 1.3, удостоверяване, чат, файлове и сигнализация | От клиентските мрежи |
| UDP 9002 | Звук и видео на живо, централен relay | От клиентските мрежи |
| TCP 5432 | PostgreSQL | Само loopback |
| TCP 22 | SSH до виртуалната машина | Само от администраторски IP или през защитен административен достъп |
| UDP 9001 | Учебен брояч | Изключен в public mode |

За работа без хостинг следвайте [локалната инсталация](../README.md). За други устройства, включително в LAN, се нуждаете от мрежов режим с достижим адрес и валиден за него TLS сертификат. Само промяната на `--host` няма да направи локалния сървър достъпен отвън.

## 1. Подгответе нова машина

Следващият пример е за **нова инсталация**. Не презаписвайте с него съществуващата услуга, конфигурация или база.

1. В [Azure Portal](https://portal.azure.com/) изберете **Virtual machines → Create → Azure virtual machine**, абонамент, ресурсна група, регион, Ubuntu Server 24.04 LTS и SSH public key. Прегледайте разходите за машината, диска, IP и трафика преди създаване. Съхранявайте частния SSH ключ на административния компютър. [Ръководство на Microsoft](https://learn.microsoft.com/en-us/azure/virtual-machines/linux/quick-create-portal).
2. Задайте постоянен публичен IP и DNS име или насочете собствения си домейн към IP адреса. В [Network Security Group](https://learn.microsoft.com/en-us/azure/virtual-network/manage-network-security-group) разрешете нужните входящи портове от таблицата по-горе. Ограничете SSH до административния адрес. При друг доставчик задайте еквивалентни правила.
3. При собствен рутер препратете TCP 9000 и UDP 9002 към локалния IP на сървъра. При CGNAT е нужен достижим входящ адрес или друг хост. Клиентите инициират връзките към централния сървър.
4. Свържете се през SSH. Заменете примерните адреси по-долу със своите. Проверете отпечатъка на хоста при първата връзка.

```shell
ssh -i path/to/private-key azureuser@chat.example.org
```

В Bash на сървъра:

```bash
sudo apt update
sudo apt install git openjdk-21-jdk-headless maven postgresql postgresql-client openssl
sudo systemctl enable --now postgresql
java -version
mvn -version
sudo ufw status verbose
```

Ако UFW е активен, запазете разрешения SSH достъп, след което разрешете `sudo ufw allow 9000/tcp` и `sudo ufw allow 9002/udp` за публична услуга или ги ограничете до клиентските мрежи. Проверете двата слоя на защитната стена. Не отваряйте 5432.

## 2. Създайте базата и служебния потребител

Отворете `sudo -u postgres psql -X -d postgres` и изпълнете само за празна инсталация:

```sql
CREATE ROLE pms LOGIN;
\password pms
CREATE DATABASE pms_chat OWNER pms;
\q
```

Проверете от Bash с `psql -h 127.0.0.1 -U pms -d pms_chat -W -c 'SELECT current_database(), current_user;'`. Следващите команди създават отделен Linux потребител без интерактивен вход. Това е различна идентичност от PostgreSQL ролята.

```bash
sudo useradd --system --user-group --home-dir /var/lib/leafgram --shell /usr/sbin/nologin leafgram
sudo install -d -o root -g leafgram -m 0750 /opt/leafgram /opt/leafgram/lib /etc/leafgram /etc/leafgram/tls
sudo install -d -o leafgram -g leafgram -m 0700 /var/lib/leafgram /var/lib/leafgram/files /var/lib/leafgram/recordings
```

## 3. Компилирайте като обикновен потребител

За частно хранилище използвайте достъп за четене. На новата машина клонирайте веднъж. Вече клониран проект може да се използва от съответната папка.

```bash
git clone https://github.com/ivoiliev0394/PMS-Network-Programming--chat.git ~/leafgram
cd ~/leafgram
(
  set -e
  test -z "$(git status --porcelain)"
  mvn -B -ntp -pl chat-server -am clean install -DskipTests -Dexec.skip=true
  mvn -B -ntp -pl chat-server dependency:copy-dependencies -DincludeScope=runtime
  test -s chat-server/target/dependency/chat-common-0.1.0-SNAPSHOT.jar
  sudo install -o root -g leafgram -m 0640 chat-server/target/chat-server-0.1.0-SNAPSHOT.jar /opt/leafgram/
  sudo install -o root -g leafgram -m 0640 chat-server/target/dependency/*.jar /opt/leafgram/lib/
  git rev-parse HEAD | sudo tee /opt/leafgram/DEPLOYMENT_COMMIT
  sudo chown root:leafgram /opt/leafgram/DEPLOYMENT_COMMIT
  sudo chmod 0640 /opt/leafgram/DEPLOYMENT_COMMIT
)
```

Първата команда на Maven инсталира и `chat-common` в локалния Maven кеш. Втората събира runtime зависимостите. При грешка прекратете подготовката. Услугата не се нуждае от достъп до Git, домашната директория на разработчика или Maven.

## 4. Подгответе TLS и настройките

1. Използвайте сертификат за вашето DNS име с верига, на която клиентската JVM се доверява. Например издайте чрез [Certbot](https://certbot.eff.org/instructions?ws=other&os=snap). За DNS проверка използвайте поддържан DNS доставчик. При HTTP-01 осигурете достъп до TCP 80 за валидирането. Проверете и автоматичното подновяване.
2. Обединете сертификата, междинните сертификати и частния ключ в [PKCS12](https://docs.openssl.org/3.0/man1/openssl-pkcs12/). Примерът е за съществуваща директория на Certbot. Заменете `chat.example.org` с действителното име на сертификата. Изберете отделна силна парола при запитването от OpenSSL.

```bash
(
  set -e
  DOMAIN=chat.example.org
  sudo openssl pkcs12 -export -name leafgram \
      -inkey "/etc/letsencrypt/live/$DOMAIN/privkey.pem" \
      -in "/etc/letsencrypt/live/$DOMAIN/fullchain.pem" \
      -out /etc/leafgram/tls/leafgram-server.p12
  sudo chown root:leafgram /etc/leafgram/tls/leafgram-server.p12
  sudo chmod 0640 /etc/leafgram/tls/leafgram-server.p12
  sudo install -o root -g root -m 0600 /dev/null /etc/leafgram/server.env
)
sudoedit /etc/leafgram/server.env
```

3. В редактора запишете следните редове. Заменете двата маркера с реалните пароли. Използвайте синтаксиса на systemd EnvironmentFile, без `export`. При специални символи спазвайте правилата за кавички. Не записвайте паролите в Git или в командната история.

```ini
PMS_DB_URL=jdbc:postgresql://127.0.0.1:5432/pms_chat
PMS_DB_USER=pms
PMS_DB_PASSWORD='REPLACE_WITH_DATABASE_PASSWORD'
PMS_TLS_KEYSTORE=/etc/leafgram/tls/leafgram-server.p12
PMS_TLS_PASSWORD='REPLACE_WITH_PKCS12_PASSWORD'
PMS_FILES_DIR=/var/lib/leafgram/files
PMS_RECORDINGS_DIR=/var/lib/leafgram/recordings
```

Публичният режим изисква база и външен PKCS12. Не използвайте `.local/tls`. По избор `PMS_MULTI_DEVICE=true` включва едновременно използване на един акаунт от няколко устройства. Не добавяйте тестови променливи. При подновяване на сертификата преизградете PKCS12, проверете правата, рестартирайте услугата в планиран прозорец и проверете TLS отново.

## 5. Стартирайте със systemd

Създайте със `sudoedit /etc/systemd/system/leafgram.service` следния примерен unit за новата инсталация. Съществуващият Azure сървър има и допълнителен файл за ограниченията на услугата.

```ini
[Unit]
Description=Leafgram Chat Server
Wants=network-online.target
After=network-online.target postgresql.service

[Service]
Type=simple
User=leafgram
Group=leafgram
WorkingDirectory=/var/lib/leafgram
EnvironmentFile=/etc/leafgram/server.env
ExecStart=/usr/bin/java -Dfile.encoding=UTF-8 -cp /opt/leafgram/chat-server-0.1.0-SNAPSHOT.jar:/opt/leafgram/lib/* labnet.ChatServer --public true --bind 0.0.0.0 --port 9000 --media-port 9002
Restart=on-failure
RestartSec=5
UMask=0077
NoNewPrivileges=true
PrivateTmp=true
ProtectHome=true
ProtectSystem=strict
ReadWritePaths=/var/lib/leafgram

[Install]
WantedBy=multi-user.target
```

```bash
sudo systemd-analyze verify /etc/systemd/system/leafgram.service
sudo systemctl daemon-reload
sudo systemctl enable --now leafgram
sudo systemctl status leafgram --no-pager
sudo journalctl -u leafgram -n 40 --no-pager
sudo ss -lntp 'sport = :9000'
sudo ss -lnup 'sport = :9002'
sudo ss -lntp 'sport = :5432'
```

Очаквайте `ChatServer ready`, `Storage: PostgreSQL` и `Secure media relay: UDP 9002`. `UDP demo -1` е очаквано. PostgreSQL трябва да слуша само локално. За спиране използвайте `sudo systemctl stop leafgram`. Записите и файловете изискват отделно наблюдение за свободно място.

## 6. Проверете от друга мрежа

```bash
DOMAIN=chat.example.org
openssl s_client -connect "$DOMAIN:9000" -servername "$DOMAIN" \
  -verify_hostname "$DOMAIN" -verify_return_error -tls1_3 -brief </dev/null
```

Търсете `Verification: OK`. На два клиентски компютъра изпълнете командата от [главния README](../README.md) със своя домейн. Проверете вход, двупосочни текст и файл и разговор с двупосочен звук. Успешна TCP връзка сама по себе си не доказва UDP свързаност.

## 7. Последващи промени

Изтеглянето на Git промени в `~/leafgram` не заменя работещия JAR. За промени само по документация и тестове оставете услугата и `DEPLOYMENT_COMMIT` непроменени. При нов сървърен код направете съгласуван архив на PostgreSQL, файловете, записите, приложението и конфигурацията. Проверете миграциите на отделна база. Подгответе новия JAR и точния комплект зависимости извън работещата директория, планирайте прекъсването, сменете версията и проверете лога, TLS и клиентите. При неуспех върнете предишния съвместим комплект. Ако схемата е променена несъвместимо, само старият JAR не е достатъчен.
