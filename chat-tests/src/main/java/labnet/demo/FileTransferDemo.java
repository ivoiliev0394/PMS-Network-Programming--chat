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
public final class FileTransferDemo {
    private static final String PASSWORD = "file-test-password-2026";
    private static final Random RANDOM = new Random(9);
    private static int checks;

    /** Counts a successful assertion or fails with reason when ok is false. */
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

        /** Connects the named test client to the local TLS server on port. */
        Client(int port, String name) throws Exception {
            this.name = name;
            conn = new ChatConnection("localhost", port, new DemoKeys().clientContext(true), e -> {}, e -> {
                try { events.add(JsonCodec.parse(bytes(e))); } catch (Exception bad) { throw new IllegalStateException(bad); }
            });
        }

        /** Registers the test account when create is true, then signs in. */
        Client login(boolean create) throws Exception {
            if (create) check(request(REGISTER, new Named(name, bytes(PASSWORD)).pack()).type() == OK, "register " + name);
            check(request(PASSWORD_AUTH, new Named(name, bytes(PASSWORD)).pack()).type() == OK, "auth " + name);
            check(request(LOGIN, bytes(name)).type() == OK, "login " + name);
            hello = op(JsonCodec.object("HELLO").put("protocol", 2));
            return this;
        }

        /** Sends the frame type and body and waits for the server reply. */
        Frame request(int type, byte[] body) throws Exception { return conn.request(type, body); }

        /** Sends JSON node n and decodes the successful data reply. */
        JsonNode op(ObjectNode n) throws Exception {
            Frame response = request(JSON, JsonCodec.encode(n));
            if (response.type() != DATA) throw new AssertionError(n.path("type").asText() + ": " + text(response.body()));
            return JsonCodec.parse(response.body());
        }

        /** Checks that the JSON request n fails with the expected error code. */
        void denied(ObjectNode n, String code) throws Exception {
            Frame response = request(JSON, JsonCodec.encode(n));
            check(response.type() == ERROR && text(response.body()).equals(code),
                    n.path("type").asText() + " expected " + code + " got " + describe(response));
        }

        /** Checks the rejection code for type and body, using what to identify the failed scenario. */
        void refused(int type, byte[] body, String code, String what) throws Exception {
            Frame response = request(type, body);
            check(response.type() == ERROR && text(response.body()).equals(code), what + " expected " + code + " got " + describe(response));
        }

        /** Waits for an event of the requested type that satisfies match. */
        JsonNode event(String type, java.util.function.Predicate<JsonNode> match) throws Exception {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (System.nanoTime() < end) {
                var e = events.poll(200, TimeUnit.MILLISECONDS);
                if (e != null && type.equals(e.path("type").asText()) && match.test(e)) return e;
            }
            throw new AssertionError("Missing " + type + " event for " + name);
        }

        /** Checks that no unexpected message with the given ID arrives during the observation window. */
        boolean noMessage(long id) throws Exception {
            long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(600);
            while (System.nanoTime() < end) {
                var e = events.poll(100, TimeUnit.MILLISECONDS);
                if (e != null && e.path("message").path("messageId").asLong() == id) return false;
            }
            return true;
        }

        // ---- Step 9 helpers

        /** Requests an upload with fileName, media type, byte size, digest and voice flag. */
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

        /** Selects the requested part from data and checks the server's acknowledgement for uploadId. */
        void sendPart(long uploadId, byte[] data, int part) throws Exception {
            int from = part * FileService.PART_BYTES, length = Math.min(FileService.PART_BYTES, data.length - from);
            Frame ok = part(uploadId, part, data, from, length);
            check(ok.type() == OK, "part " + part + " got " + describe(ok));
        }

        /** Asks the server to finalize uploadId and returns the decoded response. */
        JsonNode finish(long uploadId) throws Exception { return op(JsonCodec.object("FILE_UPLOAD_FINISH").put("uploadId", uploadId)); }

        /** Uploads data in order using the supplied filename, media type and voice flag, then returns the finish
         * reply containing the attachment ID. */
        JsonNode upload(String fileName, String type, byte[] data, boolean voice) throws Exception {
            var ready = start(fileName, type, data.length, sha(data), voice);
            long uploadId = ready.path("uploadId").asLong();
            for (int part = 0; part < ready.path("parts").asInt(); part++) sendPart(uploadId, data, part);
            return finish(uploadId);
        }

        /** Sends attachmentId as a message in chat. */
        JsonNode send(long chat, long attachmentId) throws Exception {
            return op(JsonCodec.object("MESSAGE_SEND").put("chatId", chat).put("clientMessageId", UUID.randomUUID().toString())
                    .put("attachmentId", attachmentId)).path("message");
        }

        /** Requests length bytes of attachmentId starting at offset. */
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

        /** Closes the test client's connection. */
        public void close() { conn.close(); }
    }

    /** Formats the reply frame for assertion diagnostics. */
    private static String describe(Frame frame) {
        try { return frame.type() == ERROR ? "ERROR " + text(frame.body()) : "type " + frame.type(); }
        catch (Exception unreadable) { return "type " + frame.type(); }
    }

    /** Generates size random bytes for a test upload. */
    static byte[] random(int size) { var data = new byte[size]; RANDOM.nextBytes(data); return data; }

    /** Computes the hexadecimal SHA-256 digest of data for comparison. */
    static String sha(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    /** Generates a quiet 16 kHz mono WAV tone lasting the requested number of milliseconds. */
    static byte[] wav(int millis) {
        int samples = Wav.SAMPLE_RATE * millis / 1000;
        var pcm = ByteBuffer.allocate(samples * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < samples; i++) pcm.putShort((short) (2000 * Math.sin(2 * Math.PI * 440 * i / Wav.SAMPLE_RATE)));
        return Wav.pcm16(pcm.array(), Wav.SAMPLE_RATE, 1);
    }

    /** Reads the persisted state of attachmentId from the test database db. */
    private static String status(DbConfig db, long attachmentId) throws Exception {
        try (var c = DriverManager.getConnection(db.url(), db.user(), db.password());
             var q = c.prepareStatement("SELECT status FROM attachments WHERE id=?")) {
            q.setLong(1, attachmentId);
            try (var rs = q.executeQuery()) { return rs.next() ? rs.getString(1) : "MISSING"; }
        }
    }

    /** Runs the supplied SQL statement on db with id bound as a parameter. */
    private static void sql(DbConfig db, String statement, long id) throws Exception {
        try (var c = DriverManager.getConnection(db.url(), db.user(), db.password()); var q = c.prepareStatement(statement)) {
            q.setLong(1, id);
            q.executeUpdate();
        }
    }

    /** Counts entries in folder that match glob. */
    private static long count(Path folder, String glob) throws Exception {
        try (Stream<Path> files = Files.list(folder)) {
            var matcher = folder.getFileSystem().getPathMatcher("glob:" + glob);
            return files.filter(f -> matcher.matches(f.getFileName())).count();
        }
    }

    /** Polls condition until it succeeds or the deadline expires, then reports reason on failure. */
    private static void eventually(java.util.concurrent.Callable<Boolean> condition, String reason) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.call()) {
            check(System.nanoTime() < end, reason);
            Thread.sleep(50);
        }
        checks++;
    }

    /** Runs the database-backed file transfer suite when test settings are available. */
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
            protocol(db, folder);
            memoryMode();
            System.out.println("PASS Step 9 files and voice messages (" + checks + " assertions)");
        } finally {
            try (Stream<Path> files = Files.list(folder)) { for (Path f : files.toList()) Files.deleteIfExists(f); }
            Files.deleteIfExists(folder);
        }
    }

    /** Exercises the transfer protocol against db with uploads stored in folder. */
    private static void protocol(DbConfig db, Path folder) throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String a = "f9a_" + suffix, b = "f9b_" + suffix, c = "f9c_" + suffix;
        byte[] document = random(3 * FileService.PART_BYTES + 4000);   // 4 parts, the last one short
        byte[] picture = random(70_000);
        long chat, group, documentId, documentMessage, offlineId;
        try (var server = new ChatServer(0, 0, PostgresChatStore.open(db), true, folder);
             var alice = new Client(server.port(), a).login(true);
             var bob = new Client(server.port(), b).login(true);
             var carol = new Client(server.port(), c).login(true)) {
            check(alice.hello.path("maxFileBytes").asLong() == FileService.MAX_FILE_BYTES, "HELLO_OK maxFileBytes");
            check(alice.hello.path("filePartBytes").asInt() == FileService.PART_BYTES, "HELLO_OK filePartBytes");
            alice.op(JsonCodec.object("CONTACT_REQUEST").put("username", b));
            bob.op(JsonCodec.object("CONTACT_ACCEPT").put("username", a));
            chat = alice.op(JsonCodec.object("PRIVATE_OPEN").put("username", b)).path("chatId").asLong();
            group = alice.op(JsonCodec.object("GROUP_CREATE").put("title", "Files")).path("chatId").asLong();
            alice.op(JsonCodec.object("GROUP_ADD").put("chatId", group).put("username", b));

            // f01 parts out of order, one part twice (idempotent), a hostile file name
            var ready = alice.start("../../secret/report.pdf", "Application/PDF", document.length, sha(document), false);
            long uploadId = ready.path("uploadId").asLong();
            check(ready.path("parts").asInt() == 4 && ready.path("partBytes").asInt() == FileService.PART_BYTES, "f01 READY parts");
            for (int part : new int[]{3, 0, 2, 0, 1}) alice.sendPart(uploadId, document, part);
            check(count(folder, "*.part") == 1, "f01 partial file on disk");
            var done = alice.finish(uploadId);
            documentId = done.path("attachmentId").asLong();
            check(documentId == uploadId && done.path("fileName").asText().equals("report.pdf"), "f01 only the last path segment is kept");
            check(done.path("sha256").asText().equals(sha(document)) && done.path("size").asLong() == document.length, "f01 DONE size and SHA-256");
            check(count(folder, "*.bin") == 1 && count(folder, "*.part") == 0, "f01 stored under a random name, .part renamed");
            check(alice.finish(uploadId).path("attachmentId").asLong() == documentId, "f01 a repeated FINISH answers from the database");
            System.out.println("PASS f01 upload in parts (out of order, repeated part, repeated FINISH)");

            // f02 send, live event, idempotent send, download by the other member
            var send = JsonCodec.object("MESSAGE_SEND").put("chatId", chat).put("clientMessageId", UUID.randomUUID().toString()).put("attachmentId", documentId);
            var message = alice.op(send).path("message");
            documentMessage = message.path("messageId").asLong();
            check("FILE".equals(message.path("kind").asText()) && "report.pdf".equals(message.path("content").asText()), "f02 FILE message");
            check(message.path("attachment").path("attachmentId").asLong() == documentId
                    && "application/pdf".equals(message.path("attachment").path("contentType").asText()), "f02 attachment metadata");
            check(alice.op(send).path("message").path("messageId").asLong() == documentMessage, "f02 idempotent MESSAGE_SEND");
            alice.denied(send.deepCopy().put("attachmentId", documentId + 999), "CLIENT_ID_CONFLICT");
            alice.denied(send.deepCopy().put("clientMessageId", UUID.randomUUID().toString()).put("attachmentId", documentId + 999), "FORBIDDEN");
            var live = bob.event("MESSAGE", e -> e.path("message").path("messageId").asLong() == documentMessage);
            check(live.path("message").path("attachment").path("size").asLong() == document.length, "f02 live event carries the attachment");
            check(Arrays.equals(bob.download(documentId), document), "f02 bob downloads the same bytes");
            bob.refused(FILE_CHUNK, ByteBuffer.allocate(20).putLong(documentId).putLong(document.length).putInt(10).array(), "BAD_PAYLOAD", "f02 offset past the end");
            bob.refused(FILE_CHUNK, ByteBuffer.allocate(20).putLong(documentId).putLong(0).putInt(FileService.PART_BYTES + 1).array(), "BAD_PAYLOAD", "f02 chunk too long");
            System.out.println("PASS f02 FILE message, idempotent send, download with SHA-256");

            // f03 permissions
            carol.denied(JsonCodec.object("FILE_DOWNLOAD_OPEN").put("attachmentId", documentId), "FORBIDDEN");
            carol.denied(JsonCodec.object("FILE_DOWNLOAD_OPEN").put("attachmentId", 987654321L), "FORBIDDEN");
            Frame noGrant = carol.chunk(documentId, 0, 100);
            check(noGrant.type() == ERROR && text(noGrant.body()).equals("FORBIDDEN"), "f03 chunk without a grant");
            bob.denied(JsonCodec.object("MESSAGE_SEND").put("chatId", chat).put("clientMessageId", UUID.randomUUID().toString()).put("attachmentId", documentId), "FORBIDDEN");
            bob.denied(JsonCodec.object("MESSAGE_SEND").put("chatId", chat).put("clientMessageId", UUID.randomUUID().toString())
                    .put("attachmentId", documentId).put("content", "x"), "BAD_PAYLOAD");
            System.out.println("PASS f03 non-members, unknown ids and other users' uploads are refused");

            // f04 validation at START
            alice.denied(JsonCodec.object("FILE_UPLOAD_START").put("fileName", "big.bin").put("contentType", "application/octet-stream")
                    .put("size", FileService.MAX_FILE_BYTES + 1).put("sha256", sha(document)), "FILE_TOO_LARGE");
            alice.denied(JsonCodec.object("FILE_UPLOAD_START").put("fileName", "empty.txt").put("contentType", "text/plain")
                    .put("size", 0).put("sha256", sha(new byte[0])), "BAD_PAYLOAD");
            alice.denied(JsonCodec.object("FILE_UPLOAD_START").put("fileName", "a.txt").put("contentType", "text/plain")
                    .put("size", 5).put("sha256", "ABC"), "BAD_PAYLOAD");
            alice.denied(JsonCodec.object("FILE_UPLOAD_START").put("fileName", "a.txt").put("contentType", "not a type")
                    .put("size", 5).put("sha256", sha(document)), "BAD_PAYLOAD");
            alice.denied(JsonCodec.object("FILE_UPLOAD_START").put("fileName", "a.txt").put("contentType", "text/plain")
                    .put("size", 5).put("sha256", sha(document)).put("path", "C:/"), "BAD_PAYLOAD");
            alice.denied(JsonCodec.object("FILE_UPLOAD_START").put("fileName", "a.txt").put("contentType", "text/plain")
                    .put("size", 5).put("sha256", sha(document)).put("voice", true), "BAD_VOICE");
            System.out.println("PASS f04 size limit, empty file, checksum, type and unknown fields");

            // f05 part errors, incomplete FINISH, upload limit, cancel
            byte[] two = random(FileService.PART_BYTES + 10);
            long first = alice.start("two.bin", "application/octet-stream", two.length, sha(two), false).path("uploadId").asLong();
            alice.refused(FILE_PART, ByteBuffer.allocate(12 + 9).putLong(first).putInt(1).array(), "FILE_PART_INVALID", "f05 wrong last part length");
            alice.refused(FILE_PART, ByteBuffer.allocate(12 + 10).putLong(first).putInt(2).array(), "FILE_PART_INVALID", "f05 part index out of range");
            alice.refused(FILE_PART, ByteBuffer.allocate(12 + 10).putLong(first + 777).putInt(0).array(), "UPLOAD_NOT_FOUND", "f05 unknown upload");
            bob.refused(FILE_PART, ByteBuffer.allocate(12 + 10).putLong(first).putInt(1).array(), "UPLOAD_NOT_FOUND", "f05 another connection's upload");
            alice.refused(FILE_PART, ByteBuffer.allocate(5).array(), "BAD_PAYLOAD", "f05 truncated part");
            alice.sendPart(first, two, 1);
            alice.denied(JsonCodec.object("FILE_UPLOAD_FINISH").put("uploadId", first), "FILE_INCOMPLETE");
            long second = alice.start("other.bin", "application/octet-stream", two.length, sha(two), false).path("uploadId").asLong();
            alice.denied(JsonCodec.object("FILE_UPLOAD_START").put("fileName", "third.bin").put("contentType", "application/octet-stream")
                    .put("size", two.length).put("sha256", sha(two)), "UPLOAD_LIMIT");
            check(alice.op(JsonCodec.object("FILE_UPLOAD_CANCEL").put("uploadId", second)).path("type").asText().equals("OK"), "f05 cancel");
            check(alice.op(JsonCodec.object("FILE_UPLOAD_CANCEL").put("uploadId", second)).path("type").asText().equals("OK"), "f05 cancel is idempotent");
            alice.refused(FILE_PART, ByteBuffer.allocate(12 + 10).putLong(second).putInt(1).array(), "UPLOAD_NOT_FOUND", "f05 part after cancel");
            eventually(() -> "FAILED".equals(status(db, second)), "f05 cancelled upload marked FAILED");
            alice.sendPart(first, two, 0);
            check(alice.finish(first).path("attachmentId").asLong() == first, "f05 the first upload still finishes");
            alice.denied(send.deepCopy().put("attachmentId", first), "CLIENT_ID_CONFLICT");
            System.out.println("PASS f05 invalid parts, FILE_INCOMPLETE, UPLOAD_LIMIT, idempotent cancel");

            // f06 wrong checksum: FILE_INTEGRITY, row FAILED, files deleted
            byte[] corrupt = random(1000);
            long bad = alice.start("bad.txt", "text/plain", corrupt.length, sha(random(1000)), false).path("uploadId").asLong();
            alice.sendPart(bad, corrupt, 0);
            alice.denied(JsonCodec.object("FILE_UPLOAD_FINISH").put("uploadId", bad), "FILE_INTEGRITY");
            eventually(() -> "FAILED".equals(status(db, bad)), "f06 corrupt upload marked FAILED");
            alice.denied(JsonCodec.object("MESSAGE_SEND").put("chatId", chat).put("clientMessageId", UUID.randomUUID().toString()).put("attachmentId", bad), "FILE_NOT_READY");
            System.out.println("PASS f06 SHA-256 mismatch is refused and cleaned up");

            // f07 a closed connection cancels its upload and deletes the partial file
            long before = count(folder, "*.part");
            long dropped;
            try (var leaving = new Client(server.port(), a + "x")) {
                leaving.login(true);
                dropped = leaving.start("cut.bin", "application/octet-stream", two.length, sha(two), false).path("uploadId").asLong();
                leaving.sendPart(dropped, two, 0);
                check(count(folder, "*.part") == before + 1, "f07 partial file exists");
            }
            eventually(() -> "FAILED".equals(status(db, dropped)), "f07 upload of a closed connection marked FAILED");
            eventually(() -> count(folder, "*.part") == before, "f07 partial file deleted");
            System.out.println("PASS f07 disconnect cancels the upload");

            // C03: opt-in upload survives a connection loss, with owner-bound key and part bitmap.
            long resumedId; String resumeKey;int resumeParts;
            try(var leaving=new Client(server.port(),a+"r")){
                leaving.login(true);
                var resumable=leaving.op(JsonCodec.object("FILE_UPLOAD_START").put("fileName","resume.bin").put("contentType","application/octet-stream").put("size",two.length).put("sha256",sha(two)).put("resumable",true));
                resumedId=resumable.path("uploadId").asLong();resumeKey=resumable.path("resumeKey").asText();resumeParts=resumable.path("parts").asInt();
                check(!resumeKey.isBlank()&&resumeParts>1,"C03 resume metadata");leaving.sendPart(resumedId,two,0);
            }
            var resumeRequest=JsonCodec.object("FILE_UPLOAD_RESUME").put("uploadId",resumedId).put("resumeKey",resumeKey).put("sha256",sha(two));
            carol.denied(resumeRequest,"UPLOAD_NOT_FOUND");
            // Wait for the old session to close before a new login. No sleeps on production threads.
            eventually(()->"UPLOADING".equals(status(db,resumedId)),"C03 partial retained");
            Thread.sleep(500);
            try(var resumed=new Client(server.port(),a+"r")){
                resumed.login(false);var resumedReady=resumed.op(resumeRequest);
                check(resumedReady.path("received").size()==1&&resumedReady.path("received").get(0).asInt()==0,"C03 received bitmap");
                for(int part=1;part<resumeParts;part++)resumed.sendPart(resumedId,two,part);
                var completed=resumed.finish(resumedId);check(completed.path("sha256").asText().equals(sha(two)),"C03 completed original digest");
            }
            System.out.println("PASS C03 opt-in upload resume");

            // f08 voice: the server reads the WAV itself
            byte[] voice = wav(1500);
            var voiceReady = alice.start("rec.wav", Wav.CONTENT_TYPE, voice.length, sha(voice), true);
            long voiceUpload=voiceReady.path("uploadId").asLong();
            check(voiceReady.path("parts").asInt()>1,"F01 multipart voice fixture");
            alice.sendPart(voiceUpload,voice,0);
            var during=JsonCodec.object("MESSAGE_SEND").put("chatId",group).put("clientMessageId",UUID.randomUUID().toString()).put("content","Text during unfinished voice upload");
            var duringMessage=alice.op(during).path("message");
            long duringId=duringMessage.path("messageId").asLong();
            check(duringId>0&&"UPLOADING".equals(status(db,voiceUpload)),"F01 text accepted while voice upload is unfinished");
            bob.event("MESSAGE",e->e.path("message").path("messageId").asLong()==duringId);
            check(alice.op(during).path("message").path("messageId").asLong()==duringId,"F01 text retry preserves ID");
            bob.op(JsonCodec.object("MESSAGE_ACK").put("messageId",duringId).put("read",true));
            for(int part=1;part<voiceReady.path("parts").asInt();part++)alice.sendPart(voiceUpload,voice,part);
            var voiceDone=alice.finish(voiceUpload);
            check(voiceDone.path("durationMs").asInt() == 1500, "f08 duration from the WAV header");
            var voiceMessage = alice.send(group, voiceDone.path("attachmentId").asLong());
            check("VOICE".equals(voiceMessage.path("kind").asText()) && voiceMessage.path("content").asText().equals("Voice message (0:02)"), "f08 VOICE message and label");
            var attachment = voiceMessage.path("attachment");
            check(attachment.path("durationMs").asInt() == 1500 && "pcm_s16le".equals(attachment.path("codec").asText())
                    && attachment.path("sampleRate").asInt() == 16000, "f08 codec and sample rate");
            long voiceMessageId = voiceMessage.path("messageId").asLong();
            bob.event("MESSAGE", e -> e.path("message").path("messageId").asLong() == voiceMessageId);
            check(carol.noMessage(voiceMessageId), "f08 a non-member gets no event");
            check(Arrays.equals(bob.download(voiceDone.path("attachmentId").asLong()),voice),"F01 exact voice bytes and SHA-256 after interleaved text");
            bob.op(JsonCodec.object("MESSAGE_ACK").put("messageId",voiceMessageId).put("read",true));
            System.out.println("PASS F01 text delivered before unfinished voice upload completes, both ACKed");
            String day=JsonCodec.read(duringMessage,labnet.protocol.ChatMessage.class).sentAt().atOffset(java.time.ZoneOffset.UTC).toLocalDate().toString();
            var find=JsonCodec.object("CHAT_SEARCH").put("chatId",group).put("author",a.toUpperCase(java.util.Locale.ROOT)).put("content","UNFINISHED VOICE").put("dateFrom",day).put("dateTo",day);
            var found=bob.op(find);check(found.path("messages").size()==1&&found.path("messages").get(0).path("messageId").asLong()==duringId,"C02 combined filters");
            check(bob.op(find.deepCopy().put("beforeMessageId",duringId)).path("messages").isEmpty(),"C02 cursor excludes previous result");
            check(bob.op(find.deepCopy().put("content","%_")).path("messages").isEmpty(),"C02 literal substring, not SQL wildcard");
            check(bob.op(find.deepCopy().put("author",b)).path("messages").isEmpty(),"C02 incorrect author excluded");
            carol.denied(find,"FORBIDDEN");
            bob.denied(find.deepCopy().put("dateFrom","2026-02-30"),"BAD_PAYLOAD");
            bob.op(JsonCodec.object("MESSAGE_HIDE").put("messageId",duringId));
            check(bob.op(find).path("messages").isEmpty(),"C02 hidden message excluded");
            check(alice.op(find).path("messages").size()==1,"C02 hiding by recipient does not affect sender");
            System.out.println("PASS C02 history search filters, permissions and cursor");
            var forwardPrivate=JsonCodec.object("MESSAGE_SEND").put("chatId",chat).put("clientMessageId",UUID.randomUUID().toString()).put("forwardId",duringId);
            var forwardGroup=JsonCodec.object("MESSAGE_SEND").put("chatId",group).put("clientMessageId",UUID.randomUUID().toString()).put("forwardId",duringId);
            long privateId=alice.op(forwardPrivate).path("message").path("messageId").asLong();
            long groupId=alice.op(forwardGroup).path("message").path("messageId").asLong();
            check(privateId>0&&groupId>0&&privateId!=groupId,"C13 independent destination records");
            check(alice.op(forwardPrivate).path("message").path("messageId").asLong()==privateId,"C13 private retry idempotent");
            check(alice.op(forwardGroup).path("message").path("messageId").asLong()==groupId,"C13 group retry idempotent");
            System.out.println("PASS C13 multi-target forward protocol (UI selection requires manual test)");
            // C01/C12: own text edit, optimistic revision, idempotent reaction and group pin permissions.
            long editId=alice.op(JsonCodec.object("MESSAGE_SEND").put("chatId",group).put("clientMessageId",UUID.randomUUID().toString()).put("content","NEP original edit fixture")).path("message").path("messageId").asLong();
            var edit=JsonCodec.object("MESSAGE_EDIT").put("messageId",editId).put("revision",0).put("content","NEP revised fixture");
            bob.denied(edit,"FORBIDDEN");alice.op(edit);
            var updated=bob.event("MESSAGE_UPDATED",e->e.path("message").path("messageId").asLong()==editId).path("message");
            check(updated.path("content").asText().equals("NEP revised fixture")&&updated.path("extras").path("revision").asLong()==1,"C01 live edited text and revision");
            alice.op(edit);alice.denied(edit.deepCopy().put("content","stale edit"),"EDIT_CONFLICT");
            var react=JsonCodec.object("MESSAGE_REACTION").put("messageId",editId).put("emoji","👍").put("active",true);
            bob.op(react);bob.op(react);
            var pin=JsonCodec.object("MESSAGE_PIN").put("messageId",editId).put("active",true);
            bob.denied(pin,"FORBIDDEN");alice.op(pin);
            var pinned=bob.op(JsonCodec.object("CHAT_PINNED").put("chatId",group)).path("message");
            check(pinned.path("messageId").asLong()==editId&&pinned.path("extras").path("reactions").path("👍").asLong()==1,"C12 pinned snapshot and no duplicate reaction");
            carol.denied(react,"FORBIDDEN");bob.op(react.deepCopy().put("active",false));alice.op(pin.deepCopy().put("active",false));
            check(!bob.op(JsonCodec.object("CHAT_PINNED").put("chatId",group)).has("message"),"C12 unpin");
            System.out.println("PASS C01 and C12 message enhancement protocol");
            // C08 group invitation privacy (reset so later fixtures keep their original assumptions).
            server.enableCalls(0);
            carol.op(JsonCodec.object("PRIVACY_SET").put("allowCalls",false).put("allowGroupAdd",false));
            alice.denied(JsonCodec.object("GROUP_ADD").put("chatId",group).put("username",c),"PRIVACY_DENIED");
            bob.op(JsonCodec.object("PRIVACY_SET").put("allowCalls",false).put("allowGroupAdd",true));
            alice.denied(JsonCodec.object("CALL_START").put("chatId",chat).put("media","AUDIO"),"PRIVACY_DENIED");
            bob.op(JsonCodec.object("PRIVACY_SET").put("allowCalls",true).put("allowGroupAdd",true));
            carol.op(JsonCodec.object("PRIVACY_SET").put("allowCalls",true).put("allowGroupAdd",true));
            System.out.println("PASS C08 privacy guards");
            byte[] noise = random(5000);
            long fake = alice.start("fake.wav", Wav.CONTENT_TYPE, noise.length, sha(noise), true).path("uploadId").asLong();
            alice.sendPart(fake, noise, 0);
            alice.denied(JsonCodec.object("FILE_UPLOAD_FINISH").put("uploadId", fake), "BAD_VOICE");
            System.out.println("PASS f08 voice message: duration, codec and rate from the server's WAV check");

            // f09 forward reuses the file; deleting every message frees it
            var forwarded = bob.op(JsonCodec.object("MESSAGE_SEND").put("chatId", group).put("clientMessageId", UUID.randomUUID().toString())
                    .put("forwardId", documentMessage)).path("message");
            check("FILE".equals(forwarded.path("kind").asText()) && forwarded.path("attachment").path("attachmentId").asLong() == documentId, "f09 forward shares the attachment");
            alice.op(JsonCodec.object("MESSAGE_DELETE").put("messageId", documentMessage));
            check(Arrays.equals(alice.download(documentId), document), "f09 still downloadable through the forward");
            server.files().cleanup().get(5, TimeUnit.SECONDS);
            check("READY".equals(status(db, documentId)), "f09 kept while a message uses it");
            bob.op(JsonCodec.object("MESSAGE_DELETE").put("messageId", forwarded.path("messageId").asLong()));
            bob.denied(JsonCodec.object("FILE_DOWNLOAD_OPEN").put("attachmentId", documentId), "FORBIDDEN");
            Frame revoked = bob.chunk(documentId, 0, 100);
            check(revoked.type() == ERROR && text(revoked.body()).equals("FORBIDDEN"), "f09 previous grant revoked after last message deletion");
            long bins = count(folder, "*.bin");
            server.files().cleanup().get(5, TimeUnit.SECONDS);
            check("DELETED".equals(status(db, documentId)) && count(folder, "*.bin") == bins - 1, "f09 deleted with its last message");
            System.out.println("PASS f09 forward, then delete: file removed only after the last message");

            // f10 an upload that is never sent expires
            long unsent = alice.upload("unsent.txt", "text/plain", random(300), false).path("attachmentId").asLong();
            sql(db, "UPDATE attachments SET created_at = now() - interval '2 hours' WHERE id=?", unsent);
            server.files().cleanup().get(5, TimeUnit.SECONDS);
            check("DELETED".equals(status(db, unsent)), "f10 unsent upload expired");
            alice.denied(JsonCodec.object("MESSAGE_SEND").put("chatId", chat).put("clientMessageId", UUID.randomUUID().toString()).put("attachmentId", unsent), "FILE_NOT_READY");
            System.out.println("PASS f10 unsent uploads expire after " + FileService.UNSENT_MINUTES + " minutes");

            // f11 offline recipient: sent while bob is away
            check(bob.request(QUIT, EMPTY).type() == OK, "f11 bob leaves");
            offlineId = alice.upload("photo.png", "image/png", picture, false).path("attachmentId").asLong();
            alice.send(chat, offlineId);
        }
        // f11 after a restart bob finds it in the history and downloads it
        try (var server = new ChatServer(0, 0, PostgresChatStore.open(db), true, folder)) {
            try (var bob = new Client(server.port(), b).login(false)) {
                var history = bob.op(JsonCodec.object("HISTORY").put("limit", 100)).path("messages");
                boolean found = false;
                for (var m : history) found |= m.path("attachment").path("attachmentId").asLong() == offlineId;
                check(found, "f11 history after restart has the attachment");
                check(Arrays.equals(bob.download(offlineId), picture), "f11 download after restart");
            }
            System.out.println("PASS f11 offline recipient and server restart");
            clientApi(server, a, b, folder);   // the raw clients are closed: an account signs in only once
        }
    }

    /** Tests file progress, windowing, digest validation and cancellation between accounts a and b on server using
     * folder. */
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
    private static void memoryMode() throws Exception {
        var keys = new DemoKeys();
        try (var server = new ChatServer(0, 0);
             var conn = new ChatConnection("localhost", server.port(), keys.clientContext(true), e -> {}, e -> {})) {
            check(server.files() == null, "f13 no FileService in memory mode");
            check(conn.request(AUTH, new Named("ana", keys.token("ana")).pack()).type() == OK, "f13 auth");
            check(conn.request(LOGIN, bytes("ana")).type() == OK, "f13 login");
            var hello = JsonCodec.parse(conn.request(JSON, JsonCodec.encode(JsonCodec.object("HELLO").put("protocol", 2))).body());
            check(!hello.has("maxFileBytes"), "f13 HELLO_OK without file limits");
            Frame start = conn.request(JSON, JsonCodec.encode(JsonCodec.object("FILE_UPLOAD_START").put("fileName", "a.txt")
                    .put("contentType", "text/plain").put("size", 1).put("sha256", sha(new byte[1]))));
            check(start.type() == ERROR && text(start.body()).equals("BAD_TYPE"), "f13 FILE_UPLOAD_START refused");
            Frame part = conn.request(FILE_PART, new byte[20]);
            check(part.type() == ERROR && text(part.body()).equals("BAD_TYPE"), "f13 FILE_PART refused");
        }
        System.out.println("PASS f13 memory mode has no file transfer");
    }
}
