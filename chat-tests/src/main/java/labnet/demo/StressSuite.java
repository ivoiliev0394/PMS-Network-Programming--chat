package labnet.demo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import labnet.ChatServer;
import labnet.Frame;
import labnet.blocking.ChatConnection;
import labnet.db.DbConfig;
import labnet.files.FileService;
import labnet.protocol.JsonCodec;
import labnet.store.PostgresChatStore;
import labnet.tls.DemoKeys;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static labnet.Frame.*;

/** Opt-in loopback load tests. Run a single scenario in a fresh JVM with a disposable DB. */
public final class StressSuite {
    private static final String PASSWORD = "stress-" + UUID.randomUUID();
    private static final Random RANDOM = new Random(9);
    private static final AtomicInteger checks = new AtomicInteger();

    /** Runs the single opt-in stress scenario selected by args after checking the test environment. */
    public static void main(String[] args) throws Exception {
        if (args.length != 1 || !Set.of("steady", "spike", "files", "mixed").contains(args[0])) {
            throw new IllegalArgumentException("Select -Dstress=steady, spike, files or mixed");
        }
        DbConfig db = DbConfig.fromEnvironment(DbConfig.TESTS).orElseThrow(
                () -> new IllegalStateException("Set PMS_TEST_DB_URL for pms_chat_test"));
        if (!"YES".equals(System.getenv("PMS_TEST_DB_RESET"))
                || !"pms_test".equals(db.user()) || db.password() == null || db.password().isBlank()
                || !Set.of("jdbc:postgresql://127.0.0.1:5432/pms_chat_test",
                           "jdbc:postgresql://localhost:5432/pms_chat_test").contains(db.url())
                || System.getenv("PMS_DB_URL") != null) {
            throw new IllegalStateException("Use only a dedicated local pms_chat_test / pms_test. See docs/TESTING.md");
        }
        Class.forName("org.postgresql.Driver");
        try (var connection = DriverManager.getConnection(db.url(), db.user(), db.password());
             var query = connection.createStatement();
             var rows = query.executeQuery("SELECT current_database(), current_user")) {
            if (!rows.next() || !"pms_chat_test".equals(rows.getString(1)) || !"pms_test".equals(rows.getString(2)))
                throw new IllegalStateException("Unexpected database or role");
        }
        Path folder = Files.createTempDirectory("leafgram-stress-");
        try {
            switch (args[0]) {
                case "steady", "spike" -> textLoad(db, folder, args[0].equals("spike"));
                case "files" -> {
                    concurrentTransfers(db, folder, 5, 5 * 1024 * 1024);
                    concurrentTransfers(db, folder, 10, 20 * 1024 * 1024);
                }
                case "mixed" -> mixedWorkload(db, folder);
            }
        } finally {
            try (var files = Files.walk(folder)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
            }
        }
        System.out.printf("PASS stress %s (%d assertions)%n", args[0], checks.get());
    }

    /** Runs paced or spike traffic against db with server files in folder. */
    private static void textLoad(DbConfig db, Path folder, boolean spike) throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        var clients = new ArrayList<Client>();
        try (var server = new ChatServer(0, 0, PostgresChatStore.open(db), true, folder)) {
            try {
                for (int i = 0; i < 32; i++) {
                    var client = new Client(server.port(), "load" + i + "_" + suffix);
                    clients.add(client);
                    client.login();
                    for (var peer : clients) check(peer.request(PING, EMPTY).type() == OK, "Setup ping");
                }
                var owner = clients.getFirst();
                long chat = owner.op(JsonCodec.object("GROUP_CREATE").put("title", "Load " + suffix))
                        .path("chatId").asLong();
                check(chat > 0, "Group created");
                for (int i = 1; i < clients.size(); i++)
                    owner.op(JsonCodec.object("GROUP_ADD").put("chatId", chat).put("username", clients.get(i).name));
                if (spike) {
                    phase(clients, chat, "normal-", 10, false);
                    phase(clients, chat, "peak-", 50, true);
                    phase(clients, chat, "recovery-", 10, false);
                } else {
                    phase(clients, chat, "steady-", 100, false);
                }
            } finally {
                clients.forEach(Client::close);
            }
        }
    }

    /** Coordinates clients in chat using a message prefix, per-client count and peak flag, then checks delivery
     * and latency. */
    private static void phase(List<Client> clients, long chat, String prefix, int perClient, boolean peak)
            throws Exception {
        var expected = ConcurrentHashMap.<Long>newKeySet();
        var latency = new ConcurrentLinkedQueue<Long>();
        var rejected = new ConcurrentHashMap<String, AtomicInteger>();
        var gate = new CountDownLatch(1);
        var jobs = new ArrayList<Future<?>>();
        long start = System.nanoTime();
        try (var pool = Executors.newFixedThreadPool(clients.size())) {
            for (int i = 0; i < clients.size(); i++) {
                final int sender = i;
                jobs.add(pool.submit(() -> {
                    gate.await();
                    if (!peak) Thread.sleep(sender * 50L);
                    for (int n = 0; n < perClient; n++) {
                        var request = JsonCodec.object("MESSAGE_SEND").put("chatId", chat)
                                .put("clientMessageId", UUID.randomUUID().toString())
                                .put("content", prefix + sender + "-" + n);
                        long before = System.nanoTime();
                        Frame response = clients.get(sender).request(JSON, JsonCodec.encode(request));
                        if (response.type() == DATA) {
                            var result = JsonCodec.parse(response.body());
                            long id = result.path("message").path("messageId").asLong();
                            check("MESSAGE_ACCEPTED".equals(result.path("type").asText())
                                    && id > 0 && expected.add(id), "Unique accepted message");
                            latency.add(System.nanoTime() - before);
                        } else if (peak && response.type() == ERROR
                                && Set.of("BUSY", "EXPIRED").contains(text(response.body()))) {
                            rejected.computeIfAbsent(text(response.body()), code -> new AtomicInteger()).incrementAndGet();
                        } else {
                            throw new AssertionError("MESSAGE_SEND: " + describe(response));
                        }
                        if (!peak) Thread.sleep(1000);
                    }
                    return null;
                }));
            }
            gate.countDown();
            for (var job : jobs) job.get(180, TimeUnit.SECONDS);
        }
        int refused = rejected.values().stream().mapToInt(AtomicInteger::get).sum();
        check(!expected.isEmpty() && expected.size() + refused == clients.size() * perClient,
                "Every attempt accounted for");
        int received = 0;
        for (var client : clients) {
            check(client.request(PING, EMPTY).type() == OK, "Client connected");
            var seen = new HashSet<Long>();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < deadline) {
                var event = client.events.poll(100, TimeUnit.MILLISECONDS);
                if (event == null) {
                    if (seen.size() == expected.size()) break;
                    continue;
                }
                var msg = event.path("message");
                if ("MESSAGE".equals(event.path("type").asText()) && msg.path("chatId").asLong() == chat) {
                    long id = msg.path("messageId").asLong();
                    check(msg.path("content").asText().startsWith(prefix) && expected.contains(id)
                            && seen.add(id), "Unexpected or duplicate delivery");
                }
            }
            check(seen.equals(expected), "Every publication reached " + client.name);
            received += seen.size();
        }
        var sorted = latency.stream().sorted().toList();
        double p95 = sorted.get((int) Math.ceil(sorted.size() * 0.95) - 1) / 1e6;
        System.out.printf(Locale.ROOT, "PASS %s attempted=%d accepted=%d rejected=%s events=%d p95=%.3f ms time=%.2f s%n",
                prefix, clients.size() * perClient, expected.size(), rejected, received, p95,
                (System.nanoTime() - start) / 1e9);
    }

    private static final AtomicInteger
        retryExpired = new AtomicInteger(),
        retryBusy = new AtomicInteger(),
        recovered = new AtomicInteger(),
        attempts = new AtomicInteger(),
        maxDbQueued = new AtomicInteger(),
        metricSamples = new AtomicInteger();

    /** Retries eligible failures through client while preserving the original message request. */
    private static JsonNode reliableSend(
            Client client, ObjectNode request
    ) throws Exception {

        for (int attempt = 1; attempt <= 8; attempt++) {

            attempts.incrementAndGet();

            Frame response = client.request(
                JSON, JsonCodec.encode(request));

            if (response.type() == DATA) {
                var result = JsonCodec.parse(response.body());

                check("MESSAGE_ACCEPTED".equals(
                    result.path("type").asText()),
                    "Message accepted response");

                if (attempt > 1)
                    recovered.incrementAndGet();

                return result;
            }

            String code = text(response.body());

            if (response.type() != ERROR
                    || !Set.of("EXPIRED", "BUSY").contains(code))
                throw new AssertionError(
                    "MESSAGE_SEND: " + describe(response));

            if ("EXPIRED".equals(code))
                retryExpired.incrementAndGet();
            else
                retryBusy.incrementAndGet();

            System.out.printf(
                "RETRY: client=%s uuid=%s attempt=%d code=%s%n",
                client.name,
                request.path("clientMessageId").asText(),
                attempt, code);

            if (attempt == 8)
                throw new AssertionError(
                    "Retry budget exhausted: " + code);

            long delay = Math.min(
                4000L, 250L << Math.min(attempt - 1, 4));

            Thread.sleep(delay
                + ThreadLocalRandom.current().nextLong(100));
        }

        throw new AssertionError("Unexpected retry exit");
    }

    /** Counts a successful concurrent check or fails with reason when ok is false. */
    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
        checks.incrementAndGet();
    }

    /** A raw protocol client, as in UpgradeDemo. */
    private static final class Client implements AutoCloseable {
        final ChatConnection conn;
        final String name;
        final BlockingQueue<JsonNode> events = new LinkedBlockingQueue<>();

        /** Opens a named stress client on the local TLS port. */
        Client(int port, String name) throws Exception {
            this.name = name;
            conn = new ChatConnection("localhost", port, new DemoKeys().clientContext(true), e -> {}, e -> {
                try { events.add(JsonCodec.parse(bytes(e))); } catch (Exception bad) { throw new IllegalStateException(bad); }
            });
        }

        /** Registers the client, signs in and negotiates protocol version two. */
        void login() throws Exception {
            check(request(REGISTER, new Named(name, bytes(PASSWORD)).pack()).type() == OK, "register " + name);
            check(request(PASSWORD_AUTH, new Named(name, bytes(PASSWORD)).pack()).type() == OK, "auth " + name);
            check(request(LOGIN, bytes(name)).type() == OK, "login " + name);
            check(op(JsonCodec.object("HELLO").put("protocol", 2)).path("protocol").asInt() == 2, "HELLO");
        }

        /** Sends the supplied frame type and body and waits for its reply. */
        Frame request(int type, byte[] body) throws Exception { return conn.request(type, body); }

        /** Executes JSON request n and returns the decoded response for the workload. */
        JsonNode op(ObjectNode n) throws Exception {
            Frame response = request(JSON, JsonCodec.encode(n));
            if (response.type() != DATA) throw new AssertionError(n.path("type").asText() + ": " + text(response.body()));
            return JsonCodec.parse(response.body());
        }

        /** Starts an upload with filename, media type, byte size, digest and voice flag. */
        JsonNode start(String fileName, String type, long size, String sha, boolean voice) throws Exception {
            var n = JsonCodec.object("FILE_UPLOAD_START").put("fileName", fileName).put("contentType", type).put("size", size).put("sha256", sha);
            if (voice) n.put("voice", true);
            return op(n);
        }

        /** Builds a frame for part of uploadId using length bytes from data starting at offset. */
        Frame part(long uploadId, int part, byte[] data, int offset, int length) throws Exception {
            var body = ByteBuffer.allocate(12 + length).putLong(uploadId).putInt(part).put(data, offset, length).array();
            return request(FILE_PART, body);
        }

        /** Selects part from data for uploadId and checks its acknowledgement. */
        void sendPart(long uploadId, byte[] data, int part) throws Exception {
            int from = part * FileService.PART_BYTES, length = Math.min(FileService.PART_BYTES, data.length - from);
            Frame ok = part(uploadId, part, data, from, length);
            check(ok.type() == OK, "part " + part + " got " + describe(ok));
        }

        /** Finalizes uploadId and returns the attachment metadata. */
        JsonNode finish(long uploadId) throws Exception { return op(JsonCodec.object("FILE_UPLOAD_FINISH").put("uploadId", uploadId)); }

        /** Uploads data in order using the supplied filename, media type and voice flag, then returns the finish
         * reply containing the attachment ID. */
        JsonNode upload(String fileName, String type, byte[] data, boolean voice) throws Exception {
            var ready = start(fileName, type, data.length, sha(data), voice);
            long uploadId = ready.path("uploadId").asLong();
            for (int part = 0; part < ready.path("parts").asInt(); part++) sendPart(uploadId, data, part);
            return finish(uploadId);
        }

        /** Posts attachmentId as a message in chat. */
        JsonNode send(long chat, long attachmentId) throws Exception {
            return op(JsonCodec.object("MESSAGE_SEND").put("chatId", chat).put("clientMessageId", UUID.randomUUID().toString())
                    .put("attachmentId", attachmentId)).path("message");
        }

        /** Requests length bytes from attachmentId starting at offset. */
        Frame chunk(long attachmentId, long offset, int length) throws Exception {
            return request(FILE_CHUNK, ByteBuffer.allocate(20).putLong(attachmentId).putLong(offset).putInt(length).array());
        }

        /** Opens attachmentId and retrieves all chunks in order as a byte array. */
        byte[] download(long attachmentId) throws Exception {
            var ready = op(JsonCodec.object("FILE_DOWNLOAD_OPEN").put("attachmentId", attachmentId));
            check("FILE_DOWNLOAD_READY".equals(ready.path("type").asText()), "download ready");
            long size = ready.path("size").asLong();
            var out = new ByteArrayOutputStream();
            for (long offset = 0; offset < size; offset += FileService.PART_BYTES) {
                Frame data = chunk(attachmentId, offset, FileService.PART_BYTES);
                check(data.type() == DATA, "chunk at " + offset + " got " + describe(data));
                out.write(data.body());
            }
            byte[] bytes = out.toByteArray();
            check(sha(bytes).equals(ready.path("sha256").asText()), "downloaded SHA-256");
            return bytes;
        }

        /** Closes the stress client's connection. */
        public void close() { conn.close(); }
    }

    /** Formats a protocol frame for load-test diagnostics. */
    private static String describe(Frame frame) {
        try { return frame.type() == ERROR ? "ERROR " + text(frame.body()) : "type " + frame.type(); }
        catch (Exception unreadable) { return "type " + frame.type(); }
    }

    /** Creates a test payload of size bytes. */
    static byte[] random(int size) { var data = new byte[size]; RANDOM.nextBytes(data); return data; }

    /** Calculates the SHA-256 digest of data for transfer verification. */
    static String sha(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    /** Counts entries in folder that match glob. */
    private static long count(Path folder, String glob) throws Exception {
        try (Stream<Path> files = Files.list(folder)) {
            var matcher = folder.getFileSystem().getPathMatcher("glob:" + glob);
            return files.filter(f -> matcher.matches(f.getFileName())).count();
        }
    }

    /** Runs count simultaneous transfers of size bytes using db and the supplied storage folder. */
    private static void concurrentTransfers(
            DbConfig db, Path folder, int count, int size
    ) throws Exception {
        String suffix = UUID.randomUUID()
            .toString().substring(0, 8);
        var clients = new ArrayList<Client>();
        byte[][] payloads = new byte[count][];
        long[] attachments = new long[count];
        for (int i = 0; i < count; i++)
            payloads[i] = random(size);
        long binsBefore = count(folder, "*.bin");
        try (var server = new ChatServer(
                0, 0, PostgresChatStore.open(db), true, folder)) {
            try {
                for (int i = 0; i < count; i++) {
                    var client = new Client(server.port(), "ft" + i + "_" + suffix);
                    clients.add(client);
                    client.login();
                    for (var peer : clients)
                        check(peer.request(PING, EMPTY).type() == OK,
                            "Client connected");
                }

                Client owner = clients.getFirst();
                long chat = owner.op(
                    JsonCodec.object("GROUP_CREATE")
                        .put("title", "Concurrent files " + suffix)
                ).path("chatId").asLong();
                check(chat > 0, "Group created");
                for (int i = 1; i < count; i++)
                    owner.op(JsonCodec.object("GROUP_ADD")
                        .put("chatId", chat)
                        .put("username", clients.get(i).name));

                var gate = new CountDownLatch(1);
                var jobs = new ArrayList<Future<?>>();
                long start = System.nanoTime();

                try (var pool = Executors.newFixedThreadPool(count)) {
                    for (int i = 0; i < count; i++) {
                        final int index = i;
                        jobs.add(pool.submit(() -> {
                            gate.await();
                            var done = clients.get(index).upload(
                                "file-" + index + ".bin",
                                "application/octet-stream",
                                payloads[index],
                                false
                            );
                            long id = done.path("attachmentId").asLong();
                            check(id > 0, "Valid attachment ID");
                            check(done.path("size").asLong() == size,
                                "Uploaded size");
                            check(done.path("sha256").asText()
                                .equals(sha(payloads[index])),
                                "Uploaded SHA-256");
                            attachments[index] = id;
                            return null;
                        }));
                    }
                    gate.countDown();
                    for (var job : jobs)
                        job.get(180, TimeUnit.SECONDS);
                }
                double uploadSeconds =
                    (System.nanoTime() - start) / 1e9;
                check(Arrays.stream(attachments).distinct().count()
                    == count, "Unique attachment IDs");
                check(server.files().activeUploads() == 0,
                    "No active uploads remaining");
                check(count(folder, "*.part") == 0,
                    "No partial files remaining");
                check(count(folder, "*.bin") == binsBefore + count,
                    "All completed files stored");
                System.out.printf(Locale.ROOT,
                    "UPLOAD PASS: clients=%d files=%d bytes=%d " +
                    "seconds=%.3f MiB/s=%.3f%n",
                    count, count, (long) count * size,
                    uploadSeconds,
                    count * (size / 1048576.0) / uploadSeconds);
                for (int i = 0; i < count; i++) {
                    var message = clients.get(i).send(
                        chat, attachments[i]);
                    check(message.path("messageId").asLong() > 0,
                        "File message accepted");
                    check("FILE".equals(
                        message.path("kind").asText()),
                        "File message kind");
                }
                var downloadGate = new CountDownLatch(1);
                jobs.clear();
                start = System.nanoTime();

                try (var pool = Executors.newFixedThreadPool(count)) {
                    for (int i = 0; i < count; i++) {
                        final int index = i;
                        jobs.add(pool.submit(() -> {
                            downloadGate.await();
                            int remote = (index + 1) % count;
                            byte[] downloaded = clients.get(index)
                                .download(attachments[remote]);
                            check(downloaded.length == size,
                                "Downloaded size");
                            check(Arrays.equals(
                                downloaded, payloads[remote]),
                                "Exact original file bytes");
                            check(sha(downloaded).equals(
                                sha(payloads[remote])),
                                "Original SHA-256");
                            return null;
                        }));
                    }
                    downloadGate.countDown();
                    for (var job : jobs)
                        job.get(180, TimeUnit.SECONDS);
                }
                double downloadSeconds =
                    (System.nanoTime() - start) / 1e9;
                System.out.printf(Locale.ROOT,
                    "DOWNLOAD PASS: clients=%d files=%d bytes=%d " +
                    "seconds=%.3f MiB/s=%.3f%n",
                    count, count, (long) count * size,
                    downloadSeconds,
                    count * (size / 1048576.0) / downloadSeconds);
                for (var client : clients)
                    check(client.request(PING, EMPTY).type() == OK,
                        "Client remains connected");
                System.out.printf(Locale.ROOT,
                    "TRANSFER PASS: clients=%d files=%d " +
                    "size=%d SHA-256=%d/%d%n",
                    count, count, size, count, count);

            } finally {
                for (var client : clients)
                    client.close();
            }
        }
    }

    /** Exercises messages and file traffic together against db with files stored in folder. */
    private static void mixedWorkload(
            DbConfig db, Path folder
    ) throws Exception {
        final int count = 20;
        final int size = 20 * 1024 * 1024;
        final int messages = 100;
        String suffix = UUID.randomUUID()
            .toString().substring(0, 8);
        String prefix = "mixed-" + suffix + "-";
        var clients = new ArrayList<Client>();
        byte[][] payloads = new byte[5][];
        long[] prepared = new long[5];
        long[] uploaded = new long[5];
        for (int i = 0; i < 5; i++)
            payloads[i] = random(size);
        var expected = ConcurrentHashMap.<Long>newKeySet();
        var latency = new ConcurrentLinkedQueue<Long>();
        var overlapLatency = new ConcurrentLinkedQueue<Long>();
        var activeTransfers =
            new AtomicInteger(10);
        try (var server = new ChatServer(
                0, 0, PostgresChatStore.open(db), true, folder)) {
            try {
                for (int i = 0; i < count; i++) {
                    var client = new Client(server.port(), "mx" + i + "_" + suffix);
                    clients.add(client);
                    client.login();
                    for (var peer : clients) check(peer.request(PING, EMPTY).type() == OK, "Setup ping");
                }

                Client owner = clients.getFirst();
                long chat = owner.op(
                    JsonCodec.object("GROUP_CREATE")
                        .put("title", "Mixed workload " + suffix)
                ).path("chatId").asLong();
                check(chat > 0, "Group created");
                for (int i = 1; i < count; i++)
                    owner.op(JsonCodec.object("GROUP_ADD")
                        .put("chatId", chat)
                        .put("username", clients.get(i).name));
                // Prepare files for concurrent downloads.
                for (int i = 0; i < 5; i++) {
                    var done = owner.upload(
                        "prepared-" + i + ".bin",
                        "application/octet-stream",
                        payloads[i], false
                    );
                    prepared[i] =
                        done.path("attachmentId").asLong();
                    check(prepared[i] > 0,
                        "Prepared attachment");
                    check(owner.send(chat, prepared[i])
                        .path("messageId").asLong() > 0,
                        "Prepared file published");
                }
                for (var client : clients)
                    check(client.request(PING, EMPTY).type() == OK,
                        "Client ready");
                System.out.println(
                    "PREPARATION PASS: 20 clients, 5 download fixtures");
                double workloadSeconds;
                int totalEvents = 0;
                try (var heartbeat =
                        Executors.newScheduledThreadPool(4)) {
                    var heartbeatSuccess =
                        new AtomicInteger();
                    var heartbeatFailures =
                        new AtomicInteger();
                    for (int i = 0; i < clients.size(); i++) {
                        final var client = clients.get(i);
                        heartbeat.scheduleWithFixedDelay(() -> {
                            try {
                                var response =
                                    client.request(PING, EMPTY);
                                if (response.type() != OK)
                                    throw new AssertionError(
                                        "Unexpected PING response");
                                heartbeatSuccess.incrementAndGet();

                            } catch (Exception | AssertionError failure) {
                                heartbeatFailures.incrementAndGet();
                                System.err.println(
                                    "HEARTBEAT FAILURE: "
                                    + client.name + ": " + failure);
                            }
                        }, 1000L + i * 100L,
                            15000L, TimeUnit.MILLISECONDS);
                    }

                    var gate = new CountDownLatch(1);
                    var jobs = new ArrayList<Future<?>>();
                    System.out.println("METRICS BEFORE: "
                        + server.console("/stats"));
                    var monitor =
                        Executors.newSingleThreadScheduledExecutor();
                    monitor.scheduleAtFixedRate(() -> {
                        try {
                            String stats = server.console("/stats");
                            var matcher = java.util.regex.Pattern
                                .compile("dbQueued=(\\d+)")
                                .matcher(stats);
                            if (matcher.find()) {
                                int queued = Integer.parseInt(
                                    matcher.group(1));
                                maxDbQueued.accumulateAndGet(
                                    queued, Math::max);
                                metricSamples.incrementAndGet();
                            }
                        } catch (Exception failure) {
                            System.err.println(
                                "METRICS ERROR: " + failure);
                        }
                    }, 0, 250, TimeUnit.MILLISECONDS);
                    long start = System.nanoTime();

                    try (var pool = Executors.newFixedThreadPool(count)) {
                        // 10 text clients, 100 messages each.
                        for (int i = 0; i < 10; i++) {
                            final int index = i;
                            jobs.add(pool.submit(() -> {
                                gate.await();
                                Thread.sleep(index * 100L);
                                for (int n = 0; n < messages; n++) {
                                    boolean overlap =
                                        activeTransfers.get() > 0;
                                    long before = System.nanoTime();
                                    var result = reliableSend(clients.get(index),
                                        JsonCodec.object("MESSAGE_SEND")
                                            .put("chatId", chat)
                                            .put("clientMessageId",
                                                UUID.randomUUID().toString())
                                            .put("content",
                                                prefix + index + "-" + n)
                                    );
                                    long elapsed =
                                        System.nanoTime() - before;
                                    long id = result.path("message")
                                        .path("messageId").asLong();
                                    check(id > 0 && expected.add(id),
                                        "Unique text message ID");
                                    latency.add(elapsed);
                                    if (overlap)
                                        overlapLatency.add(elapsed);
                                    Thread.sleep(1000);
                                }
                                return null;
                            }));
                        }
                        // 5 simultaneous uploads.
                        for (int i = 0; i < 5; i++) {
                            final int index = i;
                            jobs.add(pool.submit(() -> {
                                gate.await();
                                try {
                                    var done = clients.get(10 + index)
                                        .upload(
                                            "mixed-" + index + ".bin",
                                            "application/octet-stream",
                                            payloads[index], false
                                        );
                                    long id = done.path("attachmentId")
                                        .asLong();
                                    check(id > 0,
                                        "Uploaded attachment");
                                    check(done.path("size").asLong()
                                        == size, "Upload size");
                                    check(done.path("sha256").asText()
                                        .equals(sha(payloads[index])),
                                        "Upload SHA-256");
                                    uploaded[index] = id;
                                    check(reliableSend(clients.get(10 + index),
                                        JsonCodec.object("MESSAGE_SEND")
                                            .put("chatId", chat)
                                            .put("clientMessageId",
                                                UUID.randomUUID().toString())
                                            .put("attachmentId", id))
                                        .path("message")
                                        .path("messageId").asLong() > 0,
                                        "Uploaded file published");
                                    return null;

                                } finally {
                                    activeTransfers.decrementAndGet();
                                }
                            }));
                        }
                        // 5 simultaneous downloads.
                        for (int i = 0; i < 5; i++) {
                            final int index = i;
                            jobs.add(pool.submit(() -> {
                                gate.await();
                                try {
                                    byte[] data = clients.get(15 + index)
                                        .download(prepared[index]);
                                    check(data.length == size,
                                        "Download size");
                                    check(Arrays.equals(
                                        data, payloads[index]),
                                        "Exact original bytes");
                                    check(sha(data).equals(
                                        sha(payloads[index])),
                                        "Download SHA-256");
                                    return null;

                                } finally {
                                    activeTransfers.decrementAndGet();
                                }
                            }));
                        }
                        gate.countDown();
                        for (var job : jobs)
                            job.get(180, TimeUnit.SECONDS);
                    } finally {
                        monitor.shutdownNow();
                        monitor.awaitTermination(
                            5, TimeUnit.SECONDS);
                        System.out.println("METRICS AFTER: "
                            + server.console("/stats"));
                        System.out.printf(
                            "RETRY SUMMARY: attempts=%d expired=%d "
                            + "busy=%d recovered=%d maxDbQueued=%d "
                            + "metricSamples=%d%n",
                            attempts.get(), retryExpired.get(),
                            retryBusy.get(), recovered.get(),
                            maxDbQueued.get(), metricSamples.get());
                    }
                    workloadSeconds =
                        (System.nanoTime() - start) / 1e9;
                    check(metricSamples.get() > 0,
                        "Server metrics sampled");
                    check(attempts.get() ==
                        1005 + retryExpired.get() + retryBusy.get(),
                        "All message attempts accounted for");
                    check(expected.size() == 1000,
                        "All text messages accepted");
                    check(!overlapLatency.isEmpty(),
                        "Text requests during file workload");
                    check(activeTransfers.get() == 0,
                        "All transfers completed");
                    check(Arrays.stream(uploaded).distinct().count()
                        == 5, "Unique uploaded attachments");
                    check(server.files().activeUploads() == 0,
                        "No active uploads remaining");
                    check(count(folder, "*.part") == 0,
                        "No partial files remaining");
                    check(count(folder, "*.bin") == 10,
                        "All prepared and uploaded files stored");
                    for (var client : clients) {
                        check(client.request(PING, EMPTY).type() == OK,
                            "Client remains connected");
                        var seen = new HashSet<Long>();
                        long deadline = System.nanoTime()
                            + TimeUnit.SECONDS.toNanos(10);
                        while (System.nanoTime() < deadline) {
                            var event = client.events.poll(
                                100, TimeUnit.MILLISECONDS);
                            if (event == null) {
                                if (seen.equals(expected)) break;
                                continue;
                            }
                            var message = event.path("message");
                            if (!"MESSAGE".equals(
                                    event.path("type").asText())
                                || message.path("chatId").asLong() != chat
                                || !message.path("content").asText()
                                    .startsWith(prefix))
                                continue;
                            long id = message.path("messageId").asLong();
                            check(expected.contains(id),
                                "Known message event");
                            check(seen.add(id),
                                "No duplicate message event");
                        }
                        check(seen.equals(expected),
                            "All text events delivered");
                        totalEvents += seen.size();
                    }
                    check(totalEvents == 20000,
                        "Expected total text events");
                    try (var connection = DriverManager.getConnection(
                            db.url(), db.user(), db.password());
                         var query = connection.prepareStatement(
                            "SELECT count(*), count(DISTINCT client_message_id) "
                            + "FROM messages WHERE chat_id=? AND content LIKE ?")) {
                        query.setLong(1, chat);
                        query.setString(2, prefix + "%");
                        try (var rows = query.executeQuery()) {
                            check(rows.next(), "Database result");
                            check(rows.getLong(1) == 1000,
                                "Exactly 1000 persisted text messages");
                            check(rows.getLong(2) == 1000,
                                "Exactly 1000 distinct client message IDs");
                        }
                    }
                    System.out.println(
                        "DATABASE PASS: 1000 rows, 1000 distinct UUIDs");
                    heartbeat.shutdown();
                    check(heartbeat.awaitTermination(10, TimeUnit.SECONDS), "Heartbeat stopped");
                    String finalStats = server.console("/stats");
                    System.out.println(
                        "FINAL SERVER METRICS: " + finalStats);
                    System.out.printf(
                        "HEARTBEAT SUMMARY: success=%d failures=%d%n",
                        heartbeatSuccess.get(),
                        heartbeatFailures.get());
                    check(heartbeatSuccess.get() >= 20,
                        "Heartbeat requests executed");
                    check(heartbeatFailures.get() == 0,
                        "No heartbeat failures");
                    check(finalStats.contains(
                        "heartbeatTimeouts=0;"),
                        "No server heartbeat timeouts");
                    check(finalStats.startsWith(
                        "active=20;loggedIn=20;"),
                        "All 20 clients remain connected");
                }
                var sorted = latency.stream().sorted().toList();
                double p95 = sorted.get(
                    (int)Math.ceil(sorted.size() * 0.95) - 1
                ) / 1e6;
                var overlap = overlapLatency.stream()
                    .sorted().toList();
                double overlapP95 = overlap.get(
                    (int)Math.ceil(overlap.size() * 0.95) - 1
                ) / 1e6;
                System.out.printf(Locale.ROOT,
                    "TEXT PASS: messages=%d events=%d p95=%.3f ms%n",
                    expected.size(), totalEvents, p95);
                System.out.printf(Locale.ROOT,
                    "OVERLAP: textRequests=%d p95=%.3f ms%n",
                    overlap.size(), overlapP95);
                System.out.println(
                    "UPLOAD PASS: files=5 bytes=104857600");
                System.out.println(
                    "DOWNLOAD PASS: files=5 bytes=104857600");
                System.out.println(
                    "INTEGRITY PASS: SHA-256 and exact bytes");
                System.out.printf(Locale.ROOT,
                    "MIXED PASS: clients=%d messages=%d events=%d "
                    + "fileMiB=200 seconds=%.3f%n",
                    count, expected.size(), totalEvents,
                    workloadSeconds);

            } finally {
                for (var client : clients)
                    client.close();
            }
        }
    }

}
