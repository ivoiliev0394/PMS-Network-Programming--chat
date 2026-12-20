# Предаване на Leafgram

[Старт от чиста машина](../README.md) · [Всички стъпки](README.md) · [Хостинг](HOSTING.md) · [История до стъпка 10](archive/HANDOFF_1_10.md)

## Последно потвърдена сървърна версия

На 20.12.2026 г. Windows, GitHub, работното копие в Azure и маркерът на работещата услуга са сравнени при `901403edab2af6ef3906cb4264cae392eec32e87`. Това е базата на [отчета за етап 12](steps/STEP_12.md). Промените по тестовете и документацията могат да придвижат Git напред при непроменен сървър.

| Обект | Какво да проверите |
|---|---|
| Изходен код | `git status -sb` и `git rev-parse HEAD` от корена |
| Инсталиран сървър | `sudo cat /opt/leafgram/DEPLOYMENT_COMMIT` |
| JAR за 901403e | SHA-256 `0ec3ad1d1c2e75200b729589f7751c18f10f8df7feed777a41f9297e4b96bb74` за конкретния внедрен файл |
| Здраве на услугата | `systemctl show leafgram -p ActiveState -p SubState -p NRestarts -p Result` |
| Данни | PostgreSQL, `PMS_FILES_DIR` и `PMS_RECORDINGS_DIR`, архивирани отделно от Git |

## Обновяване само на кода след сливане в main

На Windows и на Azure влезте в съответната папка. Изпълнете `git status -sb`. Продължете само на чист `main`. При локални промени прегледайте ги отделно. Не прилагайте стария patch или запазен stash върху вече синхронизирани файлове.

```shell
git fetch origin main
git merge --ff-only origin/main
git status -sb
git rev-parse HEAD
git rev-parse origin/main
```

Последните два резултата трябва да съвпадат. На Azure проверете променените файлове спрямо внедрената версия с `git diff --name-only "$(sudo cat /opt/leafgram/DEPLOYMENT_COMMIT)" HEAD`. Ако промените са само в README, docs и chat-tests, не е нужно да обновявате JAR или да рестартирате услугата.

## Какво се предава

- Кодът, тестовете, Maven конфигурацията, скриптовете и документацията от проверения commit.
- За ZIP от чист commit използвайте `git archive --format=zip --output=../Leafgram-source.zip HEAD`. Прегледайте списъка чрез `git ls-tree -r --name-only HEAD` преди разпространение. Архивът не съдържа Git история и не включва некомитнати промени.
- Архивът на временните 11 Java теста е исторически материал. Четирите полезни натоварвания са обединени в `StressSuite`, регресиите за FINISH са в `FileFinishRecoveryDemo`.
- Частните ключове, конфигурацията на продукцията, базите и личните файлове на потребителите остават извън пакета. Архив само на `/opt/leafgram` и `/etc/leafgram` не възстановява историята и прикачените файлове.
