package labnet.demo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import labnet.ChatServer;
import labnet.Frame;
import labnet.blocking.ChatConnection;
import labnet.client.ChatService;
import labnet.client.FileTransfer;
import labnet.db.DbConfig;
import labnet.files.FileService;
import labnet.media.Wav;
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
import java.util.stream.Stream;

import static labnet.Frame.*;

/**
 * Step 9 checks: files and voice messages over TLS with PostgreSQL, on the disposable test database and a
 * temporary file folder. The protocol is driven frame by frame (like a hostile client would) and through the
 * same ChatService/FileTransfer API that the JavaFX client uses.
 */
public final class FileFinishRecoveryDemo {
    private static final String PASSWORD = "file-test-password-2026";
    private static final Random RANDOM = new Random(9);
    private static int checks;

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
        checks++;
    }

    /** A raw protocol client, as in UpgradeDemo. */
    private static final class Client implements AutoCloseable {
        final ChatConnection conn;
        final String name;
        final BlockingQueue<JsonNode> events = new LinkedBlockingQueue<>();
        JsonNode hello;

        Client(int port, String name) throws Exception {
            this.name = name;
            conn = new ChatConnection("localhost", port, new DemoKeys().clientContext(true), e -> {}, e -> {
                try { events.add(JsonCodec.parse(bytes(e))); } catch (Exception bad) { throw new IllegalStateException(bad); }
            });
        }

        Client login(boolean create) throws Exception {
            if (create) check(request(REGISTER, new Named(name, bytes(PASSWORD)).pack()).type() == OK, "register " + name);
            check(request(PASSWORD_AUTH, new Named(name, bytes(PASSWORD)).pack()).type() == OK, "auth " + name);
            check(request(LOGIN, bytes(name)).type() == OK, "login " + name);
            hello = op(JsonCodec.object("HELLO").put("protocol", 2));
            return this;
        }

        Frame request(int type, byte[] body) throws Exception { return conn.request(type, body); }

        JsonNode op(ObjectNode n) throws Exception {
            Frame response = request(JSON, JsonCodec.encode(n));
            if (response.type() != DATA) throw new AssertionError(n.path("type").asText() + ": " + text(response.body()));
            return JsonCodec.parse(response.body());
        }

        void denied(ObjectNode n, String code) throws Exception {
            Frame response = request(JSON, JsonCodec.encode(n));
            check(response.type() == ERROR && text(response.body()).equals(code),
                    n.path("type").asText() + " expected " + code + " got " + describe(response));
        }

        void refused(int type, byte[] body, String code, String what) throws Exception {
            Frame response = request(type, body);
            check(response.type() == ERROR && text(response.body()).equals(code), what + " expected " + code + " got " + describe(response));
        }

        JsonNode event(String type, java.util.function.Predicate<JsonNode> match) throws Exception {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (System.nanoTime() < end) {
                var e = events.poll(200, TimeUnit.MILLISECONDS);
                if (e != null && type.equals(e.path("type").asText()) && match.test(e)) return e;
            }
            throw new AssertionError("Missing " + type + " event for " + name);
        }

        boolean noMessage(long id) throws Exception {
            long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(600);
            while (System.nanoTime() < end) {
                var e = events.poll(100, TimeUnit.MILLISECONDS);
                if (e != null && e.path("message").path("messageId").asLong() == id) return false;
            }
            return true;
        }

        // ---- Step 9 helpers

        JsonNode start(String fileName, String type, long size, String sha, boolean voice) throws Exception {
            var n = JsonCodec.object("FILE_UPLOAD_START").put("fileName", fileName).put("contentType", type).put("size", size).put("sha256", sha);
            if (voice) n.put("voice", true);
            return op(n);
        }

        Frame part(long uploadId, int part, byte[] data, int offset, int length) throws Exception {
            var body = ByteBuffer.allocate(12 + length).putLong(uploadId).putInt(part).put(data, offset, length).array();
            return request(FILE_PART, body);
        }

        void sendPart(long uploadId, byte[] data, int part) throws Exception {
            int from = part * FileService.PART_BYTES, length = Math.min(FileService.PART_BYTES, data.length - from);
            Frame ok = part(uploadId, part, data, from, length);
            check(ok.type() == OK, "part " + part + " got " + describe(ok));
        }

        JsonNode finish(long uploadId) throws Exception { return op(JsonCodec.object("FILE_UPLOAD_FINISH").put("uploadId", uploadId)); }

        /** START, every part in order, FINISH: the attachment id. */
        JsonNode upload(String fileName, String type, byte[] data, boolean voice) throws Exception {
            var ready = start(fileName, type, data.length, sha(data), voice);
            long uploadId = ready.path("uploadId").asLong();
            for (int part = 0; part < ready.path("parts").asInt(); part++) sendPart(uploadId, data, part);
            return finish(uploadId);
        }

        JsonNode send(long chat, long attachmentId) throws Exception {
            return op(JsonCodec.object("MESSAGE_SEND").put("chatId", chat).put("clientMessageId", UUID.randomUUID().toString())
                    .put("attachmentId", attachmentId)).path("message");
        }

        Frame chunk(long attachmentId, long offset, int length) throws Exception {
            return request(FILE_CHUNK, ByteBuffer.allocate(20).putLong(attachmentId).putLong(offset).putInt(length).array());
        }

        /** OPEN and every chunk: the bytes. */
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

        public void close() { conn.close(); }
    }

    private static String describe(Frame frame) {
        try { return frame.type() == ERROR ? "ERROR " + text(frame.body()) : "type " + frame.type(); }
        catch (Exception unreadable) { return "type " + frame.type(); }
    }

    static byte[] random(int size) { var data = new byte[size]; RANDOM.nextBytes(data); return data; }

    static String sha(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    /** A 16 kHz mono WAV with a quiet tone. */
    static byte[] wav(int millis) {
        int samples = Wav.SAMPLE_RATE * millis / 1000;
        var pcm = ByteBuffer.allocate(samples * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < samples; i++) pcm.putShort((short) (2000 * Math.sin(2 * Math.PI * 440 * i / Wav.SAMPLE_RATE)));
        return Wav.pcm16(pcm.array(), Wav.SAMPLE_RATE, 1);
    }

    private static String status(DbConfig db, long attachmentId) throws Exception {
        try (var c = DriverManager.getConnection(db.url(), db.user(), db.password());
             var q = c.prepareStatement("SELECT status FROM attachments WHERE id=?")) {
            q.setLong(1, attachmentId);
            try (var rs = q.executeQuery()) { return rs.next() ? rs.getString(1) : "MISSING"; }
        }
    }

    private static void sql(DbConfig db, String statement, long id) throws Exception {
        try (var c = DriverManager.getConnection(db.url(), db.user(), db.password()); var q = c.prepareStatement(statement)) {
            q.setLong(1, id);
            q.executeUpdate();
        }
    }

    private static long count(Path folder, String glob) throws Exception {
        try (Stream<Path> files = Files.list(folder)) {
            var matcher = folder.getFileSystem().getPathMatcher("glob:" + glob);
            return files.filter(f -> matcher.matches(f.getFileName())).count();
        }
    }

    private static void eventually(java.util.concurrent.Callable<Boolean> condition, String reason) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.call()) {
            check(System.nanoTime() < end, reason);
            Thread.sleep(50);
        }
        checks++;
    }

    public static void main(String[] args) throws Exception {
        var config = DbConfig.fromEnvironment(DbConfig.TESTS);
        if (config.isEmpty()) { System.out.println("SKIP file transfer checks: PMS_TEST_DB_* absent"); return; }
        DbConfig db = config.get();
        Class.forName("org.postgresql.Driver");
        if (!"YES".equals(System.getenv("PMS_TEST_DB_RESET")) || db.url().equals(System.getenv("PMS_DB_URL")))
            throw new IllegalStateException("Disposable database required");
        try (var c = DriverManager.getConnection(db.url(), db.user(), db.password()); var s = c.createStatement();
             var rs = s.executeQuery("SELECT current_database()")) {
            rs.next();
            if (!"pms_chat_test".equals(rs.getString(1))) throw new IllegalStateException("Wrong test database");
        }
        Path folder = Files.createTempDirectory("pms-files-");
        try {
            runScenario(db, folder.resolve("expired"),
                    FileFinishRecoveryDemo::expiredRecovery);

            runScenario(db, folder.resolve("busy"),
                    FileFinishRecoveryDemo::busyRecovery);

            runScenario(db, folder.resolve("voice"),
                    FileFinishRecoveryDemo::voiceRecovery);

            runScenario(db, folder.resolve("exhaustion"),
                    FileFinishRecoveryDemo::retryExhaustion);

            runScenario(db, folder.resolve("shutdown"),
                    FileFinishRecoveryDemo::shutdownAndRestart);
            System.out.println("PASS file finish recovery regressions (" + checks + " assertions)");
        } finally {
            try (Stream<Path> files = Files.walk(folder)) {
                for (Path f : files.sorted(
                        Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(f);
                }
            }
        }
    }


    private static long shutdownAttachment;

    @FunctionalInterface
    private interface Scenario {
        void run(DbConfig db, Path folder) throws Exception;
    }

    private static void runScenario(
            DbConfig db, Path folder, Scenario scenario)
            throws Exception {

        Files.createDirectories(folder);

        System.out.println("=== FINISH RECOVERY: "
                + folder.getFileName() + " ===");

        scenario.run(db, folder);
    }

    private static void shutdownAndRestart(
            DbConfig db, Path folder) throws Exception {

        shutdownRecovery(db, folder);

        try (var restarted = new ChatServer(
                0, 0, PostgresChatStore.open(db), true, folder)) {

            check("FAILED".equals(
                    status(db, shutdownAttachment)),
                    "Startup must mark interrupted upload FAILED");

            eventually(() -> {
                try {
                    return count(folder, "*.part") == 0
                            && count(folder, "*.bin") == 0;
                } catch (Exception failure) {
                    return false;
                }
            }, "Startup must remove abandoned files");

            check(restarted.files().activeUploads() == 0,
                    "Unexpected active uploads after restart");

            System.out.println("STARTUP DATABASE CLEANUP: PASS");
            System.out.println("STARTUP PHYSICAL CLEANUP: PASS");
        }

        System.out.println("FILE FINISH SHUTDOWN: PASS");
    }

    private static void expiredRecovery(
            DbConfig db, Path folder) throws Exception {

        String suffix = UUID.randomUUID().toString().substring(0, 8);

        try (var server = new ChatServer(
                     0, 0, PostgresChatStore.open(db), true, folder);
             var alice = new Client(
                     server.port(), "fra_" + suffix).login(true);
             var bob = new Client(
                     server.port(), "frb_" + suffix).login(true)) {

            long chat = alice.op(JsonCodec.object("GROUP_CREATE")
                    .put("title", "Finish retry regression"))
                    .path("chatId").asLong();

            alice.op(JsonCodec.object("GROUP_ADD")
                    .put("chatId", chat)
                    .put("username", bob.name));

            byte[] data = random(70000);

            var started = alice.start(
                    "finish-retry.bin",
                    "application/octet-stream",
                    data.length, sha(data), false);

            long id = started.path("uploadId").asLong();

            for (int i = 0; i < started.path("parts").asInt(); i++) {
                alice.sendPart(id, data, i);
            }

            check("UPLOADING".equals(status(db, id)),
                    "Expected UPLOADING");

            System.out.println("PREPARATION PASS: attachment=" + id);
            System.out.println("BEFORE: " + server.console("/stats"));

            Frame response;

            try {
                server.console("/db-delay 2000");

                var blocker = bob.conn.submit(JSON, JsonCodec.encode(
                        JsonCodec.object("MESSAGE_SEND")
                                .put("chatId", chat)
                                .put("clientMessageId",
                                        UUID.randomUUID().toString())
                                .put("content", "db-blocker")));

                Thread.sleep(150);

                check(!blocker.isDone(), "Blocker finished too early");

                var queued = bob.conn.submit(JSON, JsonCodec.encode(
                        JsonCodec.object("MESSAGE_SEND")
                                .put("chatId", chat)
                                .put("clientMessageId",
                                        UUID.randomUUID().toString())
                                .put("content", "db-queued")));

                var finish = alice.conn.submit(JSON, JsonCodec.encode(
                        JsonCodec.object("FILE_UPLOAD_FINISH")
                                .put("uploadId", id)));

                eventually(() -> {
                    String stats = server.console("/stats");
                    var matcher = java.util.regex.Pattern
                            .compile("dbQueued=(\\d+)")
                            .matcher(stats);

                    return matcher.find()
                            && Integer.parseInt(matcher.group(1)) >= 2;
                }, "FINISH did not enter the pressured DB queue");

                System.out.println("PRESSURE PASS: "
                        + server.console("/stats"));

                server.console("/db-delay 0");

                blocker.get(15, TimeUnit.SECONDS);
                queued.get(15, TimeUnit.SECONDS);
                response = finish.get(20, TimeUnit.SECONDS);

            } finally {
                server.console("/db-delay 0");
            }

            System.out.println("FINISH RESPONSE: " + describe(response));
            System.out.println("AFTER: " + server.console("/stats"));
            System.out.println("ATTACHMENT STATUS: " + status(db, id));

            check(response.type() == DATA,
                    "FR01: FINISH must recover from DB pressure");

            var done = JsonCodec.parse(response.body());

            check(done.path("attachmentId").asLong() == id,
                    "FR02: attachment identity");

            check(done.path("sha256").asText().equals(sha(data)),
                    "FR03: SHA-256");

            check("READY".equals(status(db, id)),
                    "FR04: database READY");

            check(alice.finish(id).path("attachmentId").asLong() == id,
                    "FR05: repeated FINISH");

            alice.send(chat, id);

            check(Arrays.equals(bob.download(id), data),
                    "FR06: downloaded bytes");

            check(count(folder, "*.part") == 0,
                    "FR07: no partial files");

            check(count(folder, "*.bin") == 1,
                    "FR08: exactly one stored file");

            System.out.println("FILE FINISH RETRY: PASS");
        }
    }

    private static void busyRecovery(
            DbConfig db, Path folder) throws Exception {

        String suffix = UUID.randomUUID().toString().substring(0, 8);

        try (var server = new ChatServer(
                     0, 0, PostgresChatStore.open(db), true, folder);
             var alice = new Client(
                     server.port(), "fra_" + suffix).login(true);
             var bob = new Client(
                     server.port(), "frb_" + suffix).login(true)) {

            long chat = alice.op(JsonCodec.object("GROUP_CREATE")
                    .put("title", "Finish retry regression"))
                    .path("chatId").asLong();

            alice.op(JsonCodec.object("GROUP_ADD")
                    .put("chatId", chat)
                    .put("username", bob.name));

            byte[] data = random(70000);

            var started = alice.start(
                    "finish-retry.bin",
                    "application/octet-stream",
                    data.length, sha(data), false);

            long id = started.path("uploadId").asLong();

            for (int i = 0; i < started.path("parts").asInt(); i++) {
                alice.sendPart(id, data, i);
            }

            check("UPLOADING".equals(status(db, id)),
                    "Expected UPLOADING");

            System.out.println("PREPARATION PASS: attachment=" + id);
            System.out.println("BEFORE: " + server.console("/stats"));

            Frame response;

            try {

                var field = ChatServer.class.getDeclaredField("room");
                field.setAccessible(true);

                var room = (labnet.Room) field.get(server);
                var gateway = room.store();

                var entered = new CountDownLatch(1);
                var release = new CountDownLatch(1);

                var blocker = gateway.write(s -> {
                    entered.countDown();

                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException(
                                "Test blocker timeout");
                    }

                    return 0;
                });

                try {
                    check(entered.await(3, TimeUnit.SECONDS),
                            "Writer blocker did not start");

                    var queued = new ArrayList<
                            CompletableFuture<Integer>>();

                    for (int i = 0; i < 64; i++) {
                        queued.add(gateway.write(s -> 1));
                    }

                    check(gateway.stats().contains("dbQueued=64;"),
                            "Expected full DB queue: " + gateway.stats());

                    check(gateway.stats().contains("dbRejected=0;"),
                            "Unexpected rejection before FINISH");

                    System.out.println("QUEUE FULL PASS: "
                            + gateway.stats());

                    var finish = alice.conn.submit(JSON, JsonCodec.encode(
                            JsonCodec.object("FILE_UPLOAD_FINISH")
                                    .put("uploadId", id)));

                    eventually(() -> {
                        var matcher = java.util.regex.Pattern
                                .compile("dbRejected=(\\d+)")
                                .matcher(gateway.stats());

                        return matcher.find()
                                && Long.parseLong(matcher.group(1)) >= 1;
                    }, "FINISH did not encounter BUSY");

                    check(!finish.isDone(),
                            "FINISH failed instead of scheduling retry");

                    System.out.println("BUSY CONFIRMED: "
                            + gateway.stats());

                    release.countDown();

                    blocker.get(5, TimeUnit.SECONDS);

                    for (var task : queued) {
                        task.handle((value, error) -> null)
                                .get(5, TimeUnit.SECONDS);
                    }

                    response = finish.get(20, TimeUnit.SECONDS);

                } finally {
                    release.countDown();
                }


            } finally {
                server.console("/db-delay 0");
            }

            System.out.println("FINISH RESPONSE: " + describe(response));
            System.out.println("AFTER: " + server.console("/stats"));
            System.out.println("ATTACHMENT STATUS: " + status(db, id));

            check(response.type() == DATA,
                    "FR01: FINISH must recover from DB pressure");

            var done = JsonCodec.parse(response.body());

            check(done.path("attachmentId").asLong() == id,
                    "FR02: attachment identity");

            check(done.path("sha256").asText().equals(sha(data)),
                    "FR03: SHA-256");

            check("READY".equals(status(db, id)),
                    "FR04: database READY");

            check(alice.finish(id).path("attachmentId").asLong() == id,
                    "FR05: repeated FINISH");

            alice.send(chat, id);

            check(Arrays.equals(bob.download(id), data),
                    "FR06: downloaded bytes");

            check(count(folder, "*.part") == 0,
                    "FR07: no partial files");

            check(count(folder, "*.bin") == 1,
                    "FR08: exactly one stored file");

            System.out.println("FILE FINISH BUSY RECOVERY: PASS");
        }
    }

    private static void voiceRecovery(
            DbConfig db, Path folder) throws Exception {

        String suffix = UUID.randomUUID().toString().substring(0, 8);

        try (var server = new ChatServer(
                     0, 0, PostgresChatStore.open(db), true, folder);
             var alice = new Client(
                     server.port(), "fra_" + suffix).login(true);
             var bob = new Client(
                     server.port(), "frb_" + suffix).login(true)) {

            long chat = alice.op(JsonCodec.object("GROUP_CREATE")
                    .put("title", "Finish retry regression"))
                    .path("chatId").asLong();

            alice.op(JsonCodec.object("GROUP_ADD")
                    .put("chatId", chat)
                    .put("username", bob.name));

            byte[] data = wav(2000);

            var started = alice.start(
                    "finish-retry.wav",
                    "audio/wav",
                    data.length, sha(data), true);

            long id = started.path("uploadId").asLong();

            for (int i = 0; i < started.path("parts").asInt(); i++) {
                alice.sendPart(id, data, i);
            }

            check("UPLOADING".equals(status(db, id)),
                    "Expected UPLOADING");

            System.out.println("PREPARATION PASS: attachment=" + id);
            System.out.println("BEFORE: " + server.console("/stats"));

            Frame response;

            try {

                var field = ChatServer.class.getDeclaredField("room");
                field.setAccessible(true);

                var room = (labnet.Room) field.get(server);
                var gateway = room.store();

                var entered = new CountDownLatch(1);
                var release = new CountDownLatch(1);

                var blocker = gateway.write(s -> {
                    entered.countDown();

                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException(
                                "Test blocker timeout");
                    }

                    return 0;
                });

                try {
                    check(entered.await(3, TimeUnit.SECONDS),
                            "Writer blocker did not start");

                    var queued = new ArrayList<
                            CompletableFuture<Integer>>();

                    for (int i = 0; i < 64; i++) {
                        queued.add(gateway.write(s -> 1));
                    }

                    check(gateway.stats().contains("dbQueued=64;"),
                            "Expected full DB queue: " + gateway.stats());

                    check(gateway.stats().contains("dbRejected=0;"),
                            "Unexpected rejection before FINISH");

                    System.out.println("QUEUE FULL PASS: "
                            + gateway.stats());

                    var finish = alice.conn.submit(JSON, JsonCodec.encode(
                            JsonCodec.object("FILE_UPLOAD_FINISH")
                                    .put("uploadId", id)));

                    eventually(() -> {
                        var matcher = java.util.regex.Pattern
                                .compile("dbRejected=(\\d+)")
                                .matcher(gateway.stats());

                        return matcher.find()
                                && Long.parseLong(matcher.group(1)) >= 1;
                    }, "FINISH did not encounter BUSY");

                    check(!finish.isDone(),
                            "FINISH failed instead of scheduling retry");

                    System.out.println("BUSY CONFIRMED: "
                            + gateway.stats());

                    release.countDown();

                    blocker.get(5, TimeUnit.SECONDS);

                    for (var task : queued) {
                        task.handle((value, error) -> null)
                                .get(5, TimeUnit.SECONDS);
                    }

                    response = finish.get(20, TimeUnit.SECONDS);

                } finally {
                    release.countDown();
                }


            } finally {
                server.console("/db-delay 0");
            }

            System.out.println("FINISH RESPONSE: " + describe(response));
            System.out.println("AFTER: " + server.console("/stats"));
            System.out.println("ATTACHMENT STATUS: " + status(db, id));

            check(response.type() == DATA,
                    "FR01: FINISH must recover from DB pressure");

            var done = JsonCodec.parse(response.body());

            check(done.path("durationMs").asInt() == 2000,
                    "VOICE: expected 2000 ms");

            check(alice.finish(id).path("durationMs").asInt() == 2000,
                    "VOICE: repeated FINISH duration");

            System.out.println("VOICE DURATION PASS: 2000 ms");

            check(done.path("attachmentId").asLong() == id,
                    "FR02: attachment identity");

            check(done.path("sha256").asText().equals(sha(data)),
                    "FR03: SHA-256");

            check("READY".equals(status(db, id)),
                    "FR04: database READY");

            check(alice.finish(id).path("attachmentId").asLong() == id,
                    "FR05: repeated FINISH");

            alice.send(chat, id);

            check(Arrays.equals(bob.download(id), data),
                    "FR06: downloaded bytes");

            check(count(folder, "*.part") == 0,
                    "FR07: no partial files");

            check(count(folder, "*.bin") == 1,
                    "FR08: exactly one stored file");

            System.out.println("VOICE FINISH BUSY RECOVERY: PASS");
        }
    }

    private static void retryExhaustion(
            DbConfig db, Path folder) throws Exception {

        String suffix = UUID.randomUUID().toString().substring(0, 8);

        try (var server = new ChatServer(
                     0, 0, PostgresChatStore.open(db), true, folder);
             var alice = new Client(
                     server.port(), "fra_" + suffix).login(true);
             var bob = new Client(
                     server.port(), "frb_" + suffix).login(true)) {

            long chat = alice.op(JsonCodec.object("GROUP_CREATE")
                    .put("title", "Finish retry regression"))
                    .path("chatId").asLong();

            alice.op(JsonCodec.object("GROUP_ADD")
                    .put("chatId", chat)
                    .put("username", bob.name));

            byte[] data = random(70000);

            var started = alice.start(
                    "finish-retry.bin",
                    "application/octet-stream",
                    data.length, sha(data), false);

            long id = started.path("uploadId").asLong();

            for (int i = 0; i < started.path("parts").asInt(); i++) {
                alice.sendPart(id, data, i);
            }

            check("UPLOADING".equals(status(db, id)),
                    "Expected UPLOADING");

            System.out.println("PREPARATION PASS: attachment=" + id);
            System.out.println("BEFORE: " + server.console("/stats"));

            Frame response;

            try {

                var field = ChatServer.class.getDeclaredField("room");
                field.setAccessible(true);

                var room = (labnet.Room) field.get(server);
                var gateway = room.store();

                var entered = new CountDownLatch(1);
                var release = new CountDownLatch(1);

                var blocker = gateway.write(s -> {
                    entered.countDown();

                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException(
                                "Test blocker timeout");
                    }

                    return 0;
                });

                try {
                    check(entered.await(3, TimeUnit.SECONDS),
                            "Writer blocker did not start");

                    var queued = new ArrayList<
                            CompletableFuture<Integer>>();

                    for (int i = 0; i < 64; i++) {
                        queued.add(gateway.write(s -> 1));
                    }

                    check(gateway.stats().contains("dbQueued=64;"),
                            "Expected full DB queue: " + gateway.stats());

                    check(gateway.stats().contains("dbRejected=0;"),
                            "Unexpected rejection before FINISH");

                    System.out.println("QUEUE FULL PASS: "
                            + gateway.stats());

                    var finish = alice.conn.submit(JSON, JsonCodec.encode(
                            JsonCodec.object("FILE_UPLOAD_FINISH")
                                    .put("uploadId", id)));

                    eventually(() -> {
                        var matcher = java.util.regex.Pattern
                                .compile("dbRejected=(\\d+)")
                                .matcher(gateway.stats());

                        return matcher.find()
                                && Long.parseLong(matcher.group(1)) >= 1;
                    }, "FINISH did not encounter BUSY");

                    check(!finish.isDone(),
                            "FINISH failed instead of scheduling retry");

                    System.out.println("BUSY CONFIRMED: "
                            + gateway.stats());

                    response = finish.get(20, TimeUnit.SECONDS);

                    check(response.type() == ERROR,
                            "Expected controlled ERROR");

                    check(gateway.stats().contains("dbRejected=6;"),
                            "Expected five rejected FINISH attempts "
                                    + "and one rejected cleanup: "
                                    + gateway.stats());

                    check(server.files().activeUploads() == 0,
                            "Upload resource not released");

                    System.out.println("RETRY EXHAUSTION PASS: "
                            + gateway.stats());

                    release.countDown();

                    blocker.get(5, TimeUnit.SECONDS);

                    for (var task : queued) {
                        task.handle((value, error) -> null)
                                .get(5, TimeUnit.SECONDS);
                    }

                    response = finish.get(20, TimeUnit.SECONDS);

                } finally {
                    release.countDown();
                }


            } finally {
                server.console("/db-delay 0");
            }

            System.out.println("FINISH RESPONSE: " + describe(response));
            System.out.println("AFTER: " + server.console("/stats"));
            System.out.println("ATTACHMENT STATUS: " + status(db, id));


            check(response.type() == ERROR,
                    "Expected controlled FINISH failure");

            check(describe(response).contains("BUSY"),
                    "Expected BUSY response");

            check(server.files().activeUploads() == 0,
                    "Active upload leak");

            System.out.println("EXHAUSTION ATTACHMENT STATUS: "
                    + status(db, id));

            System.out.println("FILE FINISH EXHAUSTION: PASS");

        }
    }

    private static void shutdownRecovery(
            DbConfig db, Path folder) throws Exception {

        String suffix = UUID.randomUUID().toString().substring(0, 8);

        try (var server = new ChatServer(
                     0, 0, PostgresChatStore.open(db), true, folder);
             var alice = new Client(
                     server.port(), "fra_" + suffix).login(true);
             var bob = new Client(
                     server.port(), "frb_" + suffix).login(true)) {

            long chat = alice.op(JsonCodec.object("GROUP_CREATE")
                    .put("title", "Finish retry regression"))
                    .path("chatId").asLong();

            alice.op(JsonCodec.object("GROUP_ADD")
                    .put("chatId", chat)
                    .put("username", bob.name));

            byte[] data = random(70000);

            var started = alice.start(
                    "finish-retry.bin",
                    "application/octet-stream",
                    data.length, sha(data), false);

            long id = started.path("uploadId").asLong();

            for (int i = 0; i < started.path("parts").asInt(); i++) {
                alice.sendPart(id, data, i);
            }

            check("UPLOADING".equals(status(db, id)),
                    "Expected UPLOADING");

            System.out.println("PREPARATION PASS: attachment=" + id);
            System.out.println("BEFORE: " + server.console("/stats"));

            Frame response;

            try {

                var field = ChatServer.class.getDeclaredField("room");
                field.setAccessible(true);

                var room = (labnet.Room) field.get(server);
                var gateway = room.store();

                var entered = new CountDownLatch(1);
                var release = new CountDownLatch(1);

                var blocker = gateway.write(s -> {
                    entered.countDown();

                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException(
                                "Test blocker timeout");
                    }

                    return 0;
                });

                try {
                    check(entered.await(3, TimeUnit.SECONDS),
                            "Writer blocker did not start");

                    var queued = new ArrayList<
                            CompletableFuture<Integer>>();

                    for (int i = 0; i < 64; i++) {
                        queued.add(gateway.write(s -> 1));
                    }

                    check(gateway.stats().contains("dbQueued=64;"),
                            "Expected full DB queue: " + gateway.stats());

                    check(gateway.stats().contains("dbRejected=0;"),
                            "Unexpected rejection before FINISH");

                    System.out.println("QUEUE FULL PASS: "
                            + gateway.stats());

                    var finish = alice.conn.submit(JSON, JsonCodec.encode(
                            JsonCodec.object("FILE_UPLOAD_FINISH")
                                    .put("uploadId", id)));

                    eventually(() -> {
                        var matcher = java.util.regex.Pattern
                                .compile("dbRejected=(\\d+)")
                                .matcher(gateway.stats());

                        return matcher.find()
                                && Long.parseLong(matcher.group(1)) >= 1;
                    }, "FINISH did not encounter BUSY");

                    check(!finish.isDone(),
                            "FINISH failed instead of scheduling retry");

                    System.out.println("BUSY CONFIRMED: "
                            + gateway.stats());

                    server.files().close();

                    System.out.println("FILE SERVICE CLOSED");

                    response = finish.get(10, TimeUnit.SECONDS);

                    check(response.type() == ERROR,
                            "Expected controlled shutdown error");

                    check(describe(response).contains("FAILED"),
                            "Expected FAILED during shutdown");

                    check(server.files().activeUploads() == 0,
                            "Upload resource leak");

                    System.out.println("RETRY STOPPED: "
                            + gateway.stats());

                    release.countDown();

                    blocker.get(5, TimeUnit.SECONDS);

                    for (var task : queued) {
                        task.handle((value, error) -> null)
                                .get(5, TimeUnit.SECONDS);
                    }

                    response = finish.get(20, TimeUnit.SECONDS);

                } finally {
                    release.countDown();
                }


            } finally {
                server.console("/db-delay 0");
            }

            System.out.println("FINISH RESPONSE: " + describe(response));
            System.out.println("AFTER: " + server.console("/stats"));
            System.out.println("ATTACHMENT STATUS: " + status(db, id));


            check(response.type() == ERROR,
                    "Expected shutdown failure");

            check("UPLOADING".equals(status(db, id)),
                    "Expected deferred startup cleanup");

            System.out.println("SHUTDOWN RETRY PASS");

            shutdownAttachment = id;

        }
    }



    /** f12 the API of the JavaFX client: progress, window, SHA-256 check, cancel. */
    private static void clientApi(ChatServer server, String a, String b, Path folder) throws Exception {
        var ui = Executors.newSingleThreadExecutor(r -> new Thread(r, "fake-fx"));
        // Only this test pauses the upload worker after it posts the first partial progress.
        // Callbacks themselves still run on fake-fx. No production sleeps or timing assumptions.
        var gateArmed = new java.util.concurrent.atomic.AtomicBoolean();
        var progressPosts = new java.util.concurrent.atomic.AtomicInteger();
        var releaseWorker = new CountDownLatch(1);
        Executor aliceCallbacks = action -> {
            boolean hold = gateArmed.get() && Thread.currentThread().getName().equals("file-upload-" + a)
                    && progressPosts.incrementAndGet() == 2;  // initial zero, then first acknowledged part
            ui.execute(action);
            if (hold) {
                try { releaseWorker.await(15, TimeUnit.SECONDS); }
                catch (InterruptedException cancelled) { Thread.currentThread().interrupt(); }
            }
        };
        var tls = new DemoKeys().clientContext(true);
        ChatService alice = new ChatService("localhost", server.port(), a, () -> tls, () -> { throw new AssertionError(); }, aliceCallbacks, new ChatService.Listener() {}, true);
        ChatService bob = new ChatService("localhost", server.port(), b, () -> tls, () -> { throw new AssertionError(); }, ui, new ChatService.Listener() {}, true);
        Path work = Files.createTempDirectory("pms-client-");
        try {
            // A service in another session than the raw client above: log in again.
            alice.connect(bytes(PASSWORD), false).get(10, TimeUnit.SECONDS);
            bob.connect(bytes(PASSWORD), false).get(10, TimeUnit.SECONDS);
            check(alice.maxFileBytes() == FileService.MAX_FILE_BYTES && alice.filePartBytes() == FileService.PART_BYTES, "f12 limits from HELLO_OK");
            long chat = alice.operation(JsonCodec.object("PRIVATE_OPEN").put("username", b)).get(5, TimeUnit.SECONDS).path("chatId").asLong();
            byte[] data = random(1_000_000);
            Path source = work.resolve("archive.zip");
            Files.write(source, data);
            var updates = new CopyOnWriteArrayList<long[]>();
            var uploaded = FileTransfer.upload(alice, source, null, false, (done, total) -> updates.add(new long[]{done, total}))
                    .result().get(30, TimeUnit.SECONDS);
            check(uploaded.size() == data.length && uploaded.fileName().equals("archive.zip"), "f12 upload result");
            check(!updates.isEmpty() && updates.getLast()[0] == data.length && updates.getLast()[1] == data.length, "f12 progress ends at 100%");
            check(updates.stream().anyMatch(p -> p[0] > 0 && p[0] < p[1]), "f12 first partial progress");
            long message = alice.operation(JsonCodec.object("MESSAGE_SEND").put("chatId", chat).put("clientMessageId", UUID.randomUUID().toString())
                    .put("attachmentId", uploaded.attachmentId())).get(5, TimeUnit.SECONDS).path("message").path("messageId").asLong();
            check(message > 0, "f12 message sent");
            var remote = FileTransfer.describe(bob, uploaded.attachmentId()).get(5, TimeUnit.SECONDS);
            check(remote.contentType().equals("application/zip") && remote.size() == data.length, "f12 describe");
            Path target = work.resolve("saved.zip");
            check(FileTransfer.download(bob, uploaded.attachmentId(), target, null).result().get(30, TimeUnit.SECONDS).equals(target), "f12 download");
            check(Arrays.equals(Files.readAllBytes(target), data), "f12 same bytes after download");
            // Corrupt a temporary cached copy without changing its size, then use the same
            // verified-download API as the JavaFX image/voice recovery path.
            byte[] damaged=data.clone(); damaged[0]^=1; Files.write(target,damaged);
            check(!labnet.media.VerifiedFile.matches(target,remote.size(),remote.sha256()),"f12 corrupt cache rejected");
            FileTransfer.download(bob,uploaded.attachmentId(),target,null,remote.size(),remote.sha256()).result().get(30,TimeUnit.SECONDS);
            check(labnet.media.VerifiedFile.matches(target,remote.size(),remote.sha256()) && Arrays.equals(Files.readAllBytes(target),data),"f12 corrupt cache replaced by verified download");
            try (Stream<Path> left = Files.list(work)) { check(left.noneMatch(p -> p.getFileName().toString().endsWith(".part")), "f12 no temporary file left"); }

            // Verify a full large upload separately: cancellation must not hide transport failures.
            Path big = work.resolve("big.bin");
            Files.write(big, random(20_000_000));
            var bigUploaded = FileTransfer.upload(alice, big, null, false, null).result().get(30, TimeUnit.SECONDS);
            check(bigUploaded.size() == Files.size(big) && bigUploaded.sha256().equals(FileTransfer.sha256(big)),
                    "f12 full 20 MB upload size and SHA-256");
            System.out.println("PASS f12 full 20 MB upload");

            // Now cancel another upload at a real acknowledged part, before the worker can finish.
            var started = new CountDownLatch(1);
            var lastProgress = new java.util.concurrent.atomic.AtomicLong(-1);
            long binsBeforeCancel = count(folder, "*.bin");
            gateArmed.set(true);
            var transfer = FileTransfer.upload(alice, big, null, false, (done, total) -> {
                lastProgress.set(done);
                if (done > 0 && done < total) started.countDown();
            });
            try {
                if (!started.await(10, TimeUnit.SECONDS)) {
                    System.out.println("DIAG f12 cancel: progress=" + lastProgress.get()
                            + ", resultDone=" + transfer.result().isDone() + ", clientState=" + alice.state()
                            + ", activeUploads=" + server.files().activeUploads());
                    if (transfer.result().isDone()) {
                        try { transfer.result().get(); }
                        catch (ExecutionException failed) {
                            throw new AssertionError("f12 big upload failed before cancellation", failed.getCause());
                        }
                    }
                    throw new AssertionError("f12 the big upload started");
                }
                checks++;
                check(!transfer.result().isDone() && server.files().activeUploads() == 1,
                        "f12 upload is in progress before cancel");
                check(lastProgress.get() > 0 && lastProgress.get() < Files.size(big), "f12 intermediate bytes before cancel");
                transfer.cancel();
            } finally {
                if (!transfer.result().isDone() && !transfer.cancelled()) transfer.cancel();
                gateArmed.set(false);
                releaseWorker.countDown();
            }
            try {
                transfer.result().get(10, TimeUnit.SECONDS);
                check(false, "f12 cancelled upload must not succeed");
            } catch (CancellationException expected) {   // CompletableFuture.get() throws it unwrapped
                checks++;
            }
            eventually(() -> server.files().activeUploads() == 0, "f12 server cancelled the upload");
            eventually(() -> count(folder, "*.part") == 0, "f12 partial file deleted");
            check(count(folder, "*.bin") == binsBeforeCancel, "f12 cancelled upload did not create a finished file");
            check(alice.state() == ChatService.State.ONLINE, "f12 cancel keeps client online");
            System.out.println("PASS f12 cancel during upload, partial file removed");

            // voice through the API
            Path recording = work.resolve("voice.wav");
            Files.write(recording, wav(2300));
            var voice = FileTransfer.upload(alice, recording, null, true, null).result().get(10, TimeUnit.SECONDS);
            check(voice.durationMs() != null && voice.durationMs() == 2300, "f12 voice duration");
            System.out.println("PASS f12 client API: progress, download check, cancel, voice");
        } finally {
            alice.close();
            bob.close();
            ui.shutdownNow();
            try (Stream<Path> files = Files.list(work)) { for (Path f : files.toList()) Files.deleteIfExists(f); }
            Files.deleteIfExists(work);
        }
    }

    /** f13 demo mode (memory store): no file support at all. */


}
