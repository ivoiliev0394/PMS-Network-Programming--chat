# Hosting Leafgram on Azure or another Linux server

[Install a desktop client](../README.md) · [Architecture](ARCHITECTURE.md) · [Database](DATABASE.md) · [Release handoff](HANDOFF.md)

## Where the server runs

The deployment checked on 20 December 2026 used `leafgram-server.germanywestcentral.cloudapp.azure.com` in **Azure Germany West Central**. An Ubuntu virtual machine runs `leafgram.service` under systemd and PostgreSQL 16 on loopback. This is Infrastructure as a Service. The JVM stays running between requests. Clients connect to it directly using the desktop protocol.

| Port | Purpose | Scope |
|---|---|---|
| TCP 9000 | TLS 1.3, authentication, chat, files and call signalling | Client networks |
| UDP 9002 | Live audio and video relay | Client networks |
| TCP 5432 | PostgreSQL | Loopback only |
| TCP 22 | Administrative SSH | Administrator IP or protected management network |
| UDP 9001 | Teaching counter | Disabled in public mode |

On one device, use [local mode](../README.md#4-run-locally-with-postgresql). For a LAN, use a reachable address, DNS and a certificate trusted by every client. Restrict firewall rules to the LAN. Changing the client's `--host` alone cannot make a loopback listener reachable.

## 1. Prepare a new machine

This walkthrough assumes **a fresh installation**. The steps create a new service account, configuration and certificate bundle. For an existing installation skip to [upgrades](#7-upgrades-and-rollback).

1. In the [Azure portal](https://portal.azure.com/) select **Virtual machines → Create → Azure virtual machine**. Choose a subscription, resource group, region, Ubuntu Server 24.04 LTS and SSH public key authentication. Review VM, disk, IP and bandwidth costs. Keep the private key on the administrator's machine. See [Microsoft's VM walkthrough](https://learn.microsoft.com/en-us/azure/virtual-machines/linux/quick-create-portal).
2. Assign a static public IP and a DNS label, or point a domain at that IP. In the [network security group](https://learn.microsoft.com/en-us/azure/virtual-network/manage-network-security-group) allow the required inbound traffic from the table. On another provider, apply equivalent rules.
3. Behind a router, reserve the server's LAN address and forward TCP 9000 and UDP 9002 for internet access. With carrier-grade NAT, arrange a reachable address or use a VM. Each client initiates its own connection to the server.
4. Replace `chat.example.org` throughout this guide with your DNS name. Connect from the administrator's machine and verify the host fingerprint on first use.

```shell
ssh -i path/to/private-key azureuser@chat.example.org
```

In Bash on the server, install the runtime and build tools. Both Java and Maven should use Java 21.

```bash
sudo apt update
sudo apt install git openjdk-21-jdk-headless maven postgresql postgresql-client openssl
sudo systemctl enable --now postgresql
java -version
mvn -version
sudo ufw status verbose
```

If UFW is active, preserve SSH access before allowing `sudo ufw allow 9000/tcp` and `sudo ufw allow 9002/udp` for a public service. Narrow these rules to your client networks when appropriate. Check both the host and provider firewalls. Keep 5432 private.

## 2. Create the database and service account

Open `sudo -u postgres psql -X -d postgres`. Run these statements once in psql, choosing a strong password when prompted.

```sql
CREATE ROLE pms LOGIN;
\password pms
CREATE DATABASE pms_chat OWNER pms;
\q
```

Check with `psql -h 127.0.0.1 -U pms -d pms_chat -W -c 'SELECT current_database(), current_user;'`. Expect `pms_chat` and `pms`. The following commands create a separate Linux identity with no interactive login. It can write its data directories and read the installed application.

```bash
sudo useradd --system --user-group --home-dir /var/lib/leafgram --shell /usr/sbin/nologin leafgram
sudo install -d -o root -g leafgram -m 0750 /opt/leafgram /opt/leafgram/lib /etc/leafgram /etc/leafgram/tls
sudo install -d -o leafgram -g leafgram -m 0700 /var/lib/leafgram /var/lib/leafgram/files /var/lib/leafgram/recordings
```

## 3. Build as an ordinary user

Use read access to the repository. Clone once and inspect the branch and commit before building. For an existing clone, start at `cd ~/leafgram`. Install only the reviewed revision.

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

The first Maven invocation installs `chat-common` in the local cache. The second collects runtime dependencies into `target/dependency`. If either fails, fix the error before continuing. The service runs from `/opt/leafgram` independently of the developer's checkout, home directory and Maven.

## 4. Set up TLS and private configuration

Obtain a certificate for your DNS name with a chain trusted by client JVMs. For example, use [Certbot](https://certbot.eff.org/instructions?ws=other&os=snap). DNS validation requires access to the DNS provider. HTTP-01 requires TCP 80 during validation. Set up renewal and test it.

Export the key and full chain to [PKCS12](https://docs.openssl.org/3.0/man1/openssl-pkcs12/). This example expects the Certbot files to exist. Choose a separate strong export password. The final `install` creates an empty configuration file on a **new host** and would truncate an existing one.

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

In the editor, replace both placeholders. Use systemd EnvironmentFile quoting, without `export`. Keep passwords out of Git and shell history.

```ini
PMS_DB_URL=jdbc:postgresql://127.0.0.1:5432/pms_chat
PMS_DB_USER=pms
PMS_DB_PASSWORD='REPLACE_WITH_DATABASE_PASSWORD'
PMS_TLS_KEYSTORE=/etc/leafgram/tls/leafgram-server.p12
PMS_TLS_PASSWORD='REPLACE_WITH_PKCS12_PASSWORD'
PMS_FILES_DIR=/var/lib/leafgram/files
PMS_RECORDINGS_DIR=/var/lib/leafgram/recordings
```

Public mode requires PostgreSQL and an external PKCS12 keystore. Keep the local teaching keys in `.local/tls` out of the deployment. Set `PMS_MULTI_DEVICE=true` only if simultaneous sessions for the same account are desired. Keep test variables out of the service.

**Certificate renewal.** After renewal, export a fresh PKCS12 bundle, verify ownership and permissions, schedule a restart and repeat the TLS check. Avoid recreating `server.env`.

## 5. Start with systemd

Use `sudoedit /etc/systemd/system/leafgram.service` to create the following unit. The recorded Azure installation also has a separate hardening drop-in.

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

Verify the unit before enabling it. Check the actual sockets after startup.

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

Look for `ChatServer ready`, `Storage: PostgreSQL` and `Secure media relay: UDP 9002`. The expected teaching counter status is `UDP demo -1`. PostgreSQL should listen only on loopback. Monitor space for attachments and recordings. Use `sudo systemctl stop leafgram` for a planned stop.

## 6. Verify from a different network

```bash
DOMAIN=chat.example.org
openssl s_client -connect "$DOMAIN:9000" -servername "$DOMAIN" \
  -verify_hostname "$DOMAIN" -verify_return_error -tls1_3 -brief </dev/null
```

Look for `Verification: OK` and the expected peer name. Run the [hosted client command](../README.md#3-connect-to-a-hosted-server) with your DNS name on two desktops. Verify login, text and file transfer in both directions. Place a call and check two-way sound. A successful TLS check covers only the TCP path.

## 7. Upgrades and rollback

1. Compare the checkout with `/opt/leafgram/DEPLOYMENT_COMMIT` using the [handoff checklist](HANDOFF.md). Documentation and test-only updates leave the installed JAR and marker alone.
2. Before a runtime update, take a consistent backup of PostgreSQL, attachments, recordings, application files, service configuration and TLS material. Test pending migrations against an isolated copy.
3. Stage the server JAR, exact dependency set and commit marker away from the running directory. Verify checksums and permissions. Schedule downtime, stop the service, replace the reviewed files and start it again.
4. Recheck the journal, restart count, TLS, PostgreSQL and desktop clients. If validation fails, restore the previous compatible set. An incompatible schema change also requires a database recovery plan. Replacing the JAR alone cannot reverse it.
