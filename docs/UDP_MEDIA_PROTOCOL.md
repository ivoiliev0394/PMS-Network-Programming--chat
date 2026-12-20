# Leafgram — UDP медия

Текущите клиенти използват UDP v2. Описанието на ротацията на ключовете и HELLO в последния раздел има предимство пред ранния формат. [Стъпка 11](steps/STEP_11.md) · [Хостинг](HOSTING.md)

Източници: `MediaPacket`, `MediaClient`, `VideoFrames`, `SecureMediaRelay`, `CallService`. Това е приложният протокол над UDP, различен от файловите voice messages (TCP/TLS). Всички числови полета са big-endian, UUID = mostSignificantBits (8 B), leastSignificantBits (8 B). PCM payload е little-endian.

| Offset | Bytes | Field | Правило |
|---:|---:|---|---|
| 0 | 16 | call | UUID на разговора |
| 16 | 16 | endpoint | UUID на endpoint, за който е ключът (up: подател; down: получател) |
| 32 | 8 | counter | положителен long, монотонен за този ключ и посока |
| 40 | 16 | source | UUID на действителния медиен източник; upstream трябва да е endpoint |
| 56 | 8 | frame | nonnegative long, отделна последователност за аудио/видео |
| 64 | 8 | timestamp | nonnegative Unix epoch milliseconds; клиентски capture timestamp, не сървърно авторитетно време |
| 72 | 1 | kind | 0 HELLO, 1 AUDIO, 2 VIDEO |
| 73 | 2 | part | unsigned short, 0-based |
| 75 | 2 | parts | unsigned short, 1–128; part < parts |
| 77 | 0–1107 | ciphertext | AES-256-GCM encrypted payload |
| 77+n | 16 | tag | GCM authentication tag (128-bit) |

Заглавие = 77 B, tag = 16 B; общ максимум 1200 B (без IP/UDP headers). Минимум 93 B. Няма padding или поле length: дължината идва от дейтаграмата. AES/GCM/NoPadding използва 32-byte ключ за една посока на един endpoint, 12-byte nonce `00000000 || counter` (4 zero bytes + 8-byte big-endian counter); всички 77 header bytes са AAD. Counter не трябва да се преизползва под същия ключ. За upstream/downstream отделни случайни ключове, издадени през TLS при CALL_JOINED; relay дешифрира и криптира наново за всеки получател. Не е end-to-end. Никога не логвайте ключове или токени.

HELLO: part=0, parts=1. Legacy uplink empty (93 B); new uplink 1 B (0=no video, 1=receive video) and frame=monotonic probe id. Downlink echoes frame and carries 16 B: two big-endian long values (uplink received/lost counters). New clients estimate relay RTT with local monotonic clock. Само автентичен HELLO може да обвърже/смени NAT address на endpoint; relay отговаря с HELLO под downstream key и собствен counter, клиентът изпраща HELLO приблизително всяка секунда. Препращане само към регистрирани endpoints от същия call с адрес и активност до 15 s. Други пакети от различен socket address се отхвърлят. Replay window 64 counters, актуализира се след успешна GCM authentication. Relay ограничава до 350 входящи пакета/секунда на endpoint (брои и неуспешните опити към известен endpoint). Невалидна дължина, header/tag/key, чужд call/source, replay или revoked endpoint се отхвърлят. UDP няма retransmit на медията. Отделни TCP/TLS събития управляват участниците.

AUDIO: signed 16-bit PCM mono, little-endian; normal 16 kHz / 640 B, reduced 8 kHz / 320 B, both 20 ms. Reduced audio converted to 16 kHz before mixing. part=0, parts=1; размер 733 B или 413 B. Receiver jitter buffer започва след 3 налични кадъра (приблизително 60 ms номинално); до 12 кадъра на източник, сортира по frame, не презаписва duplicate; липсващ кадър = silence при mixing; закъснял стар кадър се игнорира. След >1 s без данни се изчиства, след празна опашка и >200 ms започва нов prebuffer; голяма дупка прескача остарели frame numbers. До 8 източника, неактивни слотове се освобождават при нужда след >15 s. Аудио устройствата могат да ползват други локални sample rates, преобразувани до/от wire format.

VIDEO: един MJPEG/JPEG кадър се разделя на `ceil(bytes/1107)` фрагмента, 1–128 (макс 141696 B); всички носят един frame number. Фрагменти по индекс, duplicates се игнорират. По-нов кадър отменя непълния по-стар; след >2 s непълен кадър се отхвърля и не може да се възстанови от закъснели части, докато източникът е активен. До 8 източника с expiry след >15 s. Сглобеният JPEG се проверява за тип, размер на compressed payload и ширина <=640/височина <=480 преди UI. Нормален capture 320x240/8 fps, low 160x120/5 fps, ръчен избор. Пример: 2000 B JPEG → part 0 payload 1107 B (1200 B packet), part 1 payload 893 B (986 B packet). Има опционална двустепенна адаптация на източника: hysteresis по RTT и оценени загуби; намалява sample rate, JPEG размер и FPS. Получателят може да спре video forwarding чрез HELLO. Няма per-recipient bitrate negotiation или retransmission на липсваща част.

Локални доказателства: Step11MediaDemo (реален UDP relay, криптография, replay, три endpoints) + MediaBufferDemo (детерминистични загуби, закъснение, reordering, непълни кадри, expiry). Не доказват работа през различни интернет мрежи, реално audio/video качество или всички device/driver сценарии.


Статистика: authenticated counters след replay проверка, финализиране на липсващите номера извън 64-packet window; loss е оценка, не точна end-to-end packet loss. RTT е към relay, throughput е среден за текущата медийна сесия; не включва IP/UDP overhead. Съобщенията на новата версия се използват с обновен сървър и клиент. Предишната версия използваше един ключ за посока; следващото изменение V13–V15 отменя това.


## Local completion: UDP v2 amendment (supersedes static key and HELLO descriptions above)

The 32-byte up/down values issued through TLS are independent *seeds*, not direct traffic keys. For positive counter c, epoch = floor((c−1)/65536); traffic key = HMAC-SHA256(seed, ASCII("PMS/UDP/epoch-key/v2") || call UUID || endpoint UUID || epoch as 8-byte big-endian long). AES-256-GCM, AAD, header, nonce, packet sizes, and monotonic counters are unchanged. Epoch selection permits reordered packets within the replay window; no counter reset. This bounds traffic-key usage but does not provide forward secrecy against seed compromise. Older UDP clients are incompatible. HELLO uplink 1-byte mode: 0=no video, 1=all video, 2=every other frame, preserving all fragments of a selected frame. Audio is unaffected. Test: RecordingAndRotationDemo (30 assertions, including real UDP forwarding and recording/consent checks).
