# NEP Local completion — приемка (кандидат)

> Исторически документ за съответния етап. За работа с текущия код вижте [индекса](../README.md), [тестовете](../TESTING.md) и [резултатите](../steps/STEP_12.md). Старите инструкции за прилагане на пакети и списъците с оставащи задачи се отнасят за тогавашната версия.

База f1645ba + Step11 + MediaFix + FinalFix + ReceiptFix. Предишните два NEP кандидата не трябва да са приложени. Интернетът е отложен. Точният статус и граници по всички 27 позиции: ../NEP_AUDIT_BACKLOG.md.

1. DryRun с manifest; Apply само след проверка, при спрени клиенти и сървър. Backup на основната DB и storage преди каквото и да е стартиране на V10–V15. Не се променят V1–V9. Запазете Java 21.
2. `mvn clean install "-DskipTests" "-Dexec.skip=true"` — пълна компилация. При грешка спрете; не мигрирайте основната база.
3. `mvn clean verify` — само disposable pms_chat_test, PMS_TEST_DB_URL/USER/PASSWORD и PMS_TEST_DB_RESET=YES. Очаквана схема: 29 приложни таблици без Flyway history. Изчистете паролата и reset env след тестовете. Не обявявайте новите тестове за PASS преди изпълнение. Включени RecordingAndRotationDemo, NEPCompletionDbDemo и предишните тестове.
4. Стартирайте локално с тестова база и PMS_MULTI_DEVICE=true. Тествайте два отделни клиента с един акаунт: независим вход/token, fanout и sync, logout на единия запазва другия, същият token не може да се използва едновременно. Сестринска сесия не може да прекрати чуждия media endpoint. Изключете режима и повторете стария single-session сценарий.
5. Проверете редакция и конфликт на revision, чужди права, търсене по дата/автор/съдържание, реакции, pin, множествен forward, поверителност. При загубен отговор повторете еднакъв operationId; различен payload трябва да се отхвърли. Проверете статус, категории, група, upload start, call start. Проверете cursor и snapshot fallback при reconnect; без дублирани съобщения/известия.
6. Прекъснете TLS при качване и при изтегляне; продължете след resume, сравнете SHA-256, отменете при logout/смяна на login, проверете отказ след промяна на права. Частични файлове не преживяват рестарт на процеса. Изпратете текст по време на voice transfer. Проверете progress/retry/waveform/speed.
7. Групов разговор: 3 участници, adaptive quality, receiver video modes, RTT/loss/throughput. Проверете отказ, единодушно съгласие, withdrawal/leave/join/timeout, архив с WAV/JPEG и index. Преди съгласие не трябва да има запис. Записът е локален на доверения сървър; без автоматично публикуване. Измерете отзивчивостта на JavaFX при бавна мрежа и няколко потока. Няма нужда от нов хардуер само за локален тест.
8. Локална администраторска конзола `/admin`, `/disconnect username`; проверете disconnect/revoke, няма публичен admin endpoint. `scripts/audit-local-security.ps1` е read-only. `scripts/harden-local-security.ps1 -ProjectRoot ... -DryRun` проверява собственост; Apply е отделно и само след review/backup, при спрени приложения. Проверете Windows effective access и че няма tracked secrets. ACL не са криптиране на диска.
9. Финална документация: реални тестови логове, снимки на lifecycle, UI и PostgreSQL. След всички локални PASS: отделно интернет A01–A04. Не купувайте VPS или променяйте Azure на този етап.

## Доказателства от подготовката

Java 21: 105 Java файла синтактично парсирани, независими класове компилирани и 151 assertions PASS (33 buffer, 65 media/security, 23 waveform/metrics/adaptation/priority, 30 recording/rotation/privacy/forwarding). Това НЕ е пълна Maven компилация. Няма PostgreSQL, JavaFX runtime или PS5.1 execution в подготовителната среда; DB migrations, DB integration и UI предстоят. Не е правен commit, push или deployment.
