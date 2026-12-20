package labnet.demo;

import labnet.ChatServer;
import labnet.Frame;
import labnet.blocking.ChatConnection;
import labnet.ConsoleIO;
import labnet.client.ChatService;
import labnet.db.ChatRepository;
import labnet.db.Database;
import labnet.db.DbConfig;
import labnet.protocol.ChatMessage;
import labnet.store.PostgresChatStore;
import labnet.tls.DemoKeys;

import javax.net.ssl.SSLContext;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.ServerSocket;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;

/**
 * Step 4 checks against a real PostgreSQL database. They run only when PMS_TEST_DB_URL (and _USER,
 * _PASSWORD) point to a separate database: db01 erases its schema. Without it they are skipped.
 */
public final class PersistenceDemo {
    private static final DemoKeys keys = new DemoKeys();
    private static final Set<String> TABLES = Set.of("users", "user_profiles", "user_presence", "user_status_messages",
            "sessions", "contacts", "contact_categories", "contact_blocks", "chats", "chat_members", "messages",
            "message_mentions", "message_quotes", "message_forwards", "message_receipts", "attachments",
            "voice_messages", "chat_settings", "notifications", "notification_settings", "calls", "call_participants", "message_hidden",
            "user_settings", "session_resume_tokens", "group_create_requests", "message_reactions", "operation_receipts", "account_events");

    /** Fails the persistence check with label when condition is false. */
    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }

    @FunctionalInterface
    private interface Rows<T> {
        /** Consumes the result rows while the database query is still open. */
        T read(java.sql.ResultSet rows) throws SQLException;
    }

    /** Runs sql on connection and passes the open result set to reader. */
    private static <T> T query(Connection connection, String sql, Rows<T> reader) throws SQLException {
        try (var statement = connection.prepareStatement(sql); var rows = statement.executeQuery()) {
            return reader.read(rows);
        }
    }

    /** Collects the first column of rows as strings. */
    private static List<String> strings(java.sql.ResultSet rows) throws SQLException {
        var values = new ArrayList<String>();
        while (rows.next()) values.add(rows.getString(1));
        return values;
    }

    /** Runs persistence checks against the configured test database when available. */
    public static void main(String[] args) throws Exception {
        var config = DbConfig.fromEnvironment(DbConfig.TESTS);
        if (config.isEmpty()) {
            System.out.println("SKIP db01-db10: set PMS_TEST_DB_URL, PMS_TEST_DB_USER and PMS_TEST_DB_PASSWORD"
                    + " (a separate database that the checks may erase)");
            return;
        }
        DbConfig database = config.get();
        // Flyway clean is destructive. Verify the actual database, not just the text of the URL.
        if (!"YES".equals(System.getenv("PMS_TEST_DB_RESET")))
            throw new IllegalStateException("Set PMS_TEST_DB_RESET=YES only for a disposable pms_chat_test database");
        if (database.url().equals(System.getenv("PMS_DB_URL")))
            throw new IllegalStateException("The test URL must differ from PMS_DB_URL");
        try (var connection = DriverManager.getConnection(database.url(), database.user(), database.password())) {
            String actual = query(connection, "SELECT current_database()", rows -> { rows.next(); return rows.getString(1); });
            check("pms_chat_test".equals(actual), "Refusing to erase database " + actual + "; expected pms_chat_test");
        }
        ConsoleIO.line("Test database: " + database.safeUrl());
        var ui = Executors.newSingleThreadExecutor(runnable -> new Thread(runnable, "fake-fx"));
        try {
            migrations(database);
            restartKeepsHistory(database, ui);
            concurrentSenders(database, ui);
            sessionsClosed(database);
            twentyClients(database);
            unavailableAtStart(database);
            connectionsCut(database, ui);
            sessionsAfterReconnects(database, ui);
            authInsertFailure(database);
        } finally {
            ui.shutdownNow();
        }
    }

    /** An actual PostgreSQL insert failure must never yield AUTH OK. Only on the disposable test DB. */
    private static void authInsertFailure(DbConfig config) throws Exception {
        try (var server = new ChatServer(0, 0, PostgresChatStore.open(config));
             var database = new Database(config)) {
            database.inTransaction(connection -> {
                try (var sql = connection.createStatement()) {
                    sql.execute("CREATE FUNCTION pms_test_reject_session() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'injected session failure'; END; $$");
                    sql.execute("CREATE TRIGGER pms_test_reject_session BEFORE INSERT ON sessions FOR EACH ROW EXECUTE FUNCTION pms_test_reject_session()");
                }
                return null;
            });
            try (var client = new ChatConnection("localhost", server.port(), keys.clientContext(true), event -> {})) {
                byte[] auth = new Frame.Named("ana", keys.token("ana")).pack();
                try {
                    Frame refused = client.request(Frame.AUTH, auth);
                    check(refused.type() == Frame.ERROR && Frame.text(refused.body()).equals("FAILED"), "AUTH accepted failed INSERT");
                    Frame login = client.request(Frame.LOGIN, Frame.bytes("ana"));
                    check(login.type() == Frame.ERROR && Frame.text(login.body()).equals("AUTH_REQUIRED"), "LOGIN after failed AUTH");
                } finally {
                    database.inTransaction(connection -> {
                        try (var sql = connection.createStatement()) {
                            sql.execute("DROP TRIGGER pms_test_reject_session ON sessions");
                            sql.execute("DROP FUNCTION pms_test_reject_session()");
                        }
                        return null;
                    });
                }
                check(client.request(Frame.AUTH, auth).type() == Frame.OK, "AUTH did not recover");
                check(client.request(Frame.LOGIN, Frame.bytes("ana")).type() == Frame.OK, "LOGIN did not recover");
                check(client.request(Frame.QUIT, Frame.EMPTY).type() == Frame.OK, "QUIT failed");
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (database.inTransaction(connection -> query(connection,
                    "SELECT count(*) FROM sessions WHERE ended_at IS NULL", rows -> { rows.next(); return rows.getLong(1); })) != 0) {
                check(System.nanoTime() < deadline, "session left open after recovery");
                Thread.sleep(50);
            }
        }
        System.out.println("PASS db10 PostgreSQL rejects session insert; AUTH fails, then recovers");
    }

    /** Applies migrations to an empty test schema using config and verifies the result. */
    private static void migrations(DbConfig config) throws Exception {
        ConsoleIO.line("\ndb01. Flyway on an empty schema: V1–V15 create and upgrade the 22 NEP tables, account settings and operation receipts");
        try (var database = new Database(config)) {
            database.recreate();
            var tables = database.inTransaction(connection -> query(connection, """
                    SELECT table_name FROM information_schema.tables
                    WHERE table_schema = current_schema() AND table_type = 'BASE TABLE'
                      AND table_name <> 'flyway_schema_history'""", PersistenceDemo::strings));
            check(new TreeSet<>(tables).equals(new TreeSet<>(TABLES)), "tables " + new TreeSet<>(tables));
            long general = database.inTransaction(connection -> new ChatRepository().generalChatId(connection));
            check(database.migrate() == 0, "a second migrate must find nothing to do");
            ConsoleIO.line(tables.size() + " tables, general chat id " + general + ", second migrate: nothing to do");
        }
        System.out.println("PASS db01");
    }

    /** Builds a test service for name on server and dispatches callbacks through ui. */
    private static ChatService service(ChatServer server, String name, Executor ui) throws Exception {
        SSLContext tls = keys.clientContext(true);
        return new ChatService("localhost", server.port(), name, () -> tls, () -> keys.token(name), ui,
                new ChatService.Listener() {});
    }

    /** Loads recent history through service and extracts message contents. */
    private static List<String> contents(ChatService service) throws Exception {
        var page = service.history(null, 100).get(5, TimeUnit.SECONDS);
        long previous = 0;
        for (ChatMessage message : page.messages()) {
            check(message.messageId() > previous, "ids must grow");
            previous = message.messageId();
        }
        return page.messages().stream().map(ChatMessage::content).toList();
    }

    /** Uses config and ui to check that stored messages survive a server restart. */
    private static void restartKeepsHistory(DbConfig config, Executor ui) throws Exception {
        ConsoleIO.line("\ndb02. Messages survive a server restart");
        try (var server = new ChatServer(0, 0, PostgresChatStore.open(config))) {
            var ana = service(server, "ana", ui);
            var boris = service(server, "boris", ui);
            var iva = service(server, "iva", ui);
            try {
                for (var service : List.of(ana, boris, iva)) service.connect().get(5, TimeUnit.SECONDS);
                check(ana.protocol() == 2, "protocol v2 with the PostgreSQL store");
                check(ana.broadcast("persist-1").get(5, TimeUnit.SECONDS).equals("delivered=3;failed=0"), "persist-1");
                boris.sendPrivate("iva", "secret-db").get(5, TimeUnit.SECONDS);
                check(iva.broadcast("persist-2").get(5, TimeUnit.SECONDS).equals("delivered=3;failed=0"), "persist-2");
                for (var service : List.of(ana, boris, iva)) service.disconnect().get(5, TimeUnit.SECONDS);
            } finally {
                for (var service : List.of(ana, boris, iva)) service.close();
            }
        }
        // A new server process on the same database: the history comes from PostgreSQL.
        try (var server = new ChatServer(0, 0, PostgresChatStore.open(config))) {
            var ana = service(server, "ana", ui);
            var boris = service(server, "boris", ui);
            var iva = service(server, "iva", ui);
            try {
                for (var service : List.of(ana, boris, iva)) service.connect().get(5, TimeUnit.SECONDS);
                var anaSees = contents(ana);
                check(anaSees.equals(List.of("persist-1", "persist-2")), "ana after restart " + anaSees);
                var ivaSees = contents(iva);
                check(ivaSees.equals(List.of("persist-1", "secret-db", "persist-2")), "iva after restart " + ivaSees);
                ConsoleIO.line("after restart: ana " + anaSees + ", iva " + ivaSees);
                System.out.println("PASS db02");

                ConsoleIO.line("\ndb03. A private message is stored in its own chat with exactly two members");
                check(contents(boris).contains("secret-db"), "the sender sees his private message");
                check(!anaSees.contains("secret-db"), "ana must not see boris -> iva");
                for (var service : List.of(ana, boris, iva)) service.disconnect().get(5, TimeUnit.SECONDS);
            } finally {
                for (var service : List.of(ana, boris, iva)) service.close();
            }
        }
        try (var database = new Database(config)) {
            var members = database.inTransaction(connection -> query(connection, """
                    SELECT u.username FROM chat_members m
                    JOIN chats c ON c.id = m.chat_id JOIN users u ON u.id = m.user_id
                    WHERE c.type = 'PRIVATE' ORDER BY u.username""", PersistenceDemo::strings));
            check(members.equals(List.of("boris", "iva")), "members of the private chat " + members);
            ConsoleIO.line("private chat members " + members + "; ana's history has no private message");
        }
        System.out.println("PASS db03");
    }

    /** Exercises simultaneous sends with the configured database and UI callback executor. */
    private static void concurrentSenders(DbConfig config, Executor ui) throws Exception {
        ConsoleIO.line("\ndb04. Two senders x 20 messages at the same time: each stored once, in its sender's order");
        try (var server = new ChatServer(0, 0, PostgresChatStore.open(config))) {
            var ana = service(server, "ana", ui);
            var boris = service(server, "boris", ui);
            try {
                ana.connect().get(5, TimeUnit.SECONDS);
                boris.connect().get(5, TimeUnit.SECONDS);
                var receipts = new ArrayList<CompletableFuture<String>>();
                for (int n = 1; n <= 20; n++) {
                    receipts.add(ana.broadcast("conc-ana-" + n));
                    receipts.add(boris.broadcast("conc-boris-" + n));
                }
                for (var receipt : receipts)
                    check(receipt.get(10, TimeUnit.SECONDS).equals("delivered=2;failed=0"), "receipt " + receipt.join());
                ana.disconnect().get(5, TimeUnit.SECONDS);
                boris.disconnect().get(5, TimeUnit.SECONDS);
            } finally {
                ana.close();
                boris.close();
            }
        }
        try (var database = new Database(config)) {
            for (String sender : List.of("ana", "boris")) {
                var stored = database.inTransaction(connection -> {
                    try (var statement = connection.prepareStatement("""
                            SELECT m.content FROM messages m JOIN users u ON u.id = m.sender_id
                            WHERE u.username = ? AND m.content LIKE 'conc-%' ORDER BY m.id""")) {
                        statement.setString(1, sender);
                        try (var rows = statement.executeQuery()) { return strings(rows); }
                    }
                });
                var expected = new ArrayList<String>();
                for (int n = 1; n <= 20; n++) expected.add("conc-" + sender + "-" + n);
                check(stored.equals(expected), sender + " stored " + stored);
            }
            ConsoleIO.line("40 rows, no duplicates, ids follow each sender's order");
        }
        System.out.println("PASS db04");
    }

    /** Checks the database selected by config for sessions left open after disconnects. */
    private static void sessionsClosed(DbConfig config) throws Exception {
        ConsoleIO.line("\ndb05. Sessions: every connection has a closed row; a crash leftover is closed at start");
        UUID leftover = UUID.randomUUID();
        try (var database = new Database(config)) {
            var counts = database.inTransaction(connection -> query(connection, """
                    SELECT count(*), count(*) FILTER (WHERE ended_at IS NULL), count(*) FILTER (WHERE remote_address IS NULL)
                    FROM sessions""", rows -> { rows.next(); return new long[]{rows.getLong(1), rows.getLong(2), rows.getLong(3)}; }));
            check(counts[0] >= 8 && counts[1] == 0 && counts[2] == 0,
                    "sessions total/open/without address " + Arrays.toString(counts));
            var reasons = database.inTransaction(connection -> query(connection,
                    "SELECT DISTINCT end_reason FROM sessions ORDER BY 1", PersistenceDemo::strings));
            check(Set.of("QUIT", "DISCONNECTED", "SERVER_STOP").containsAll(reasons), "end reasons " + reasons);
            // A server that died without closing its sessions leaves rows like this one.
            database.inTransaction(connection -> {
                try (var insert = connection.prepareStatement("""
                        INSERT INTO sessions (id, user_id, remote_address, transport)
                        SELECT ?, id, '/127.0.0.1:1', 'NIO' FROM users WHERE username = 'ana'""")) {
                    insert.setObject(1, leftover);
                    return insert.executeUpdate();
                }
            });
            ConsoleIO.line(counts[0] + " sessions, all closed, reasons " + reasons);
        }
        new ChatServer(0, 0, PostgresChatStore.open(config)).close();
        try (var database = new Database(config)) {
            var reason = database.inTransaction(connection -> {
                try (var statement = connection.prepareStatement("SELECT end_reason FROM sessions WHERE id = ?")) {
                    statement.setObject(1, leftover);
                    try (var rows = statement.executeQuery()) { return rows.next() ? rows.getString(1) : null; }
                }
            });
            check("SERVER_RESTART".equals(reason), "leftover session reason " + reason);
            ConsoleIO.line("leftover open session closed at start with SERVER_RESTART");
        }
        System.out.println("PASS db05");
    }

    /** Runs a twenty-client messaging workload against the database selected by config. */
    private static void twentyClients(DbConfig config) throws Exception {
        ConsoleIO.line("\ndb06. 20 clients x 10 messages on PostgreSQL (NEP 8.1): each message stored once, delivered to everyone");
        String stats;
        try (var server = new ChatServer(0, 0, PostgresChatStore.open(config))) {
            // Benchmark itself fails unless all 200 publications are confirmed and all 4000 events arrive once.
            Benchmark.measure("localhost", server.port(), keys.clientContext(true), keys, 20, 10, 30, Path.of("results/chat.csv"));
            stats = server.console("/stats");
        }
        check(stats.contains(";rejected=0;") && stats.contains("dbRejected=0;dbExpired=0;dbFailed=0"), "server /stats: " + stats);
        try (var database = new Database(config)) {
            var perSender = database.inTransaction(connection -> query(connection, """
                    SELECT u.username, count(*), count(DISTINCT m.content) FROM messages m JOIN users u ON u.id = m.sender_id
                    WHERE u.username LIKE 'bench%' GROUP BY u.username""", rows -> {
                var counts = new TreeMap<String, String>();
                while (rows.next()) counts.put(rows.getString(1), rows.getLong(2) + "/" + rows.getLong(3));
                return counts;
            }));
            check(perSender.size() == 20 && perSender.values().stream().allMatch("10/10"::equals),
                    "rows per sender (all/distinct) " + perSender);
            ConsoleIO.line("200 rows: 20 senders x 10 distinct messages; store: dbRejected=0;dbExpired=0;dbFailed=0");
        }
        System.out.println("PASS db06");
    }

    /** The class path of these checks, for a ChatServer started as a separate process. */
    private static String classPath() throws Exception {
        if (Thread.currentThread().getContextClassLoader() instanceof URLClassLoader loader) {
            var entries = new ArrayList<String>();
            for (var url : loader.getURLs()) entries.add(Path.of(url.toURI()).toString());
            return String.join(File.pathSeparator, entries);
        }
        return System.getProperty("java.class.path");
    }

    private record Run(int exit, String output) {}

    /** labnet.ChatServer as its own process with these PMS_DB_* values. With quit, it is stopped once it is ready. */
    private static Run serverProcess(Map<String, String> database, boolean quit) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var builder = new ProcessBuilder(java, "-cp", classPath(), "labnet.ChatServer", "--port", "0", "--udp-port", "0")
                .redirectErrorStream(true);
        builder.environment().keySet().removeIf(key -> key.startsWith("PMS_"));
        builder.environment().putAll(database);
        Process process = builder.start();
        var output = new StringBuffer();
        var ready = new CompletableFuture<Void>();
        Thread reader = Thread.ofVirtual().start(() -> {
            try (var lines = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = lines.readLine()) != null; ) {
                    output.append(line).append('\n');
                    if (line.startsWith("ChatServer ready")) ready.complete(null);
                }
            } catch (IOException ignored) {
                // the process ended
            }
        });
        if (quit) {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!ready.isDone() && process.isAlive() && System.nanoTime() < until) Thread.sleep(20);
            if (ready.isDone()) {
                try (var console = new PrintWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8), true)) {
                    console.println("/quit");
                }
            }
        }
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("the server process did not end:\n" + output);
        }
        reader.join(5000);
        return new Run(process.exitValue(), output.toString());
    }

    /** Verifies startup behavior when the database endpoint derived from config is unreachable. */
    private static void unavailableAtStart(DbConfig config) throws Exception {
        ConsoleIO.line("\ndb07. PostgreSQL unavailable at start: one clear line, the server does not start (no memory fallback)");
        String dummy = "not-the-password-" + UUID.randomUUID();   // never the real one
        int closedPort;
        try (var socket = new ServerSocket(0)) { closedPort = socket.getLocalPort(); }
        var runs = new LinkedHashMap<String, Future<Run>>();
        try (var processes = Executors.newVirtualThreadPerTaskExecutor()) {
            // The control run proves that the process really starts ChatServer from this class path.
            var control = processes.submit(() -> serverProcess(Map.of(), true));
            runs.put("closed port", processes.submit(() -> serverProcess(Map.of("PMS_DB_URL",
                    "jdbc:postgresql://localhost:" + closedPort + "/pms_chat_test", "PMS_DB_USER", config.user(), "PMS_DB_PASSWORD", dummy), false)));
            runs.put("wrong password", processes.submit(() -> serverProcess(Map.of("PMS_DB_URL", config.url(),
                    "PMS_DB_USER", config.user(), "PMS_DB_PASSWORD", dummy), false)));
            Run started = control.get(60, TimeUnit.SECONDS);
            check(started.exit() == 0 && started.output().contains("ChatServer ready") && started.output().contains("Storage: memory"),
                    "control run without PMS_DB_*, exit " + started.exit() + ":\n" + started.output());
        }
        for (var entry : runs.entrySet()) {
            Run run = entry.getValue().get(1, TimeUnit.SECONDS);
            String reason = run.output().lines().filter(line -> line.startsWith("Storage: cannot open ")).findFirst().orElse(null);
            check(run.exit() == 1 && reason != null, entry.getKey() + ", exit " + run.exit() + ":\n" + run.output());
            check(!run.output().contains("ChatServer ready"), entry.getKey() + ": the server started anyway:\n" + run.output());
            check(!run.output().contains("\tat "), entry.getKey() + ": a stack trace instead of one line:\n" + run.output());
            check(!run.output().contains(dummy), entry.getKey() + ": the password was printed");
            ConsoleIO.line(entry.getKey() + ": exit 1, " + run.output().lines().count() + " lines: " + reason);
        }
        System.out.println("PASS db07");
    }

    /** Ends every other connection of this role to the test database: the server's pool loses all of them. */
    private static int cutServerConnections(DbConfig config) throws SQLException {
        try (var connection = DriverManager.getConnection(config.url(), config.user(), config.password());
             var statement = connection.prepareStatement("""
                     SELECT count(*) FILTER (WHERE pg_terminate_backend(pid)) FROM pg_stat_activity
                     WHERE usename = current_user AND datname = current_database() AND pid <> pg_backend_pid()""");
             var rows = statement.executeQuery()) {
            rows.next();
            return rows.getInt(1);
        }
    }

    /** Interrupts database connections during a run with config and observes client recovery through ui. */
    private static void connectionsCut(DbConfig config, Executor ui) throws Exception {
        ConsoleIO.line("\ndb08. A running server loses its database connections: every message is answered, then it recovers");
        var outcomes = new ArrayList<String>();
        int cut = 0;
        try (var server = new ChatServer(0, 0, PostgresChatStore.open(config))) {
            var ana = service(server, "ana", ui);
            var boris = service(server, "boris", ui);
            try {
                ana.connect().get(5, TimeUnit.SECONDS);
                boris.connect().get(5, TimeUnit.SECONDS);
                check("delivered=2;failed=0".equals(ana.broadcast("cut-before").get(5, TimeUnit.SECONDS)), "before the cut");
                cut = cutServerConnections(config);
                check(cut > 0, "no server connection to cut");
                for (int n = 1; n <= 5; n++) {
                    try {
                        outcomes.add(ana.broadcast("cut-after-" + n).get(10, TimeUnit.SECONDS));
                    } catch (ExecutionException failed) {
                        outcomes.add(failed.getCause() instanceof ChatService.ServerError error ? error.code() : String.valueOf(failed.getCause()));
                    }
                }
                ana.disconnect().get(5, TimeUnit.SECONDS);
                boris.disconnect().get(5, TimeUnit.SECONDS);
            } finally {
                ana.close();
                boris.close();
            }
        }
        // One request may meet a dead connection; after it the pool drops all of them (Database.lostConnection).
        check(outcomes.stream().allMatch(o -> o.equals("delivered=2;failed=0") || o.equals("FAILED")), "replies " + outcomes);
        check(outcomes.stream().filter("FAILED"::equals).count() <= 1 && outcomes.getLast().equals("delivered=2;failed=0"),
                "more than one failure after the cut: " + outcomes);
        var delivered = new ArrayList<String>();
        for (int n = 1; n <= 5; n++) if (outcomes.get(n - 1).startsWith("delivered")) delivered.add("cut-after-" + n);
        try (var database = new Database(config)) {
            var stored = database.inTransaction(connection -> query(connection,
                    "SELECT content FROM messages WHERE content LIKE 'cut-after-%' ORDER BY id", PersistenceDemo::strings));
            check(stored.equals(delivered), "stored " + stored + ", delivered " + delivered);
        }
        ConsoleIO.line(cut + " connections cut; replies " + outcomes + "; stored exactly the delivered ones");
        System.out.println("PASS db08");
    }

    /** Checks persisted session cleanup after repeated reconnects using config and ui. */
    private static void sessionsAfterReconnects(DbConfig config, Executor ui) throws Exception {
        ConsoleIO.line("\ndb09. 20 quick reconnects per account and a refused duplicate login: no session row stays open");
        long before;
        try (var database = new Database(config)) {
            before = database.inTransaction(connection -> query(connection, "SELECT count(*) FROM sessions",
                    rows -> { rows.next(); return rows.getLong(1); }));
        }
        try (var server = new ChatServer(0, 0, PostgresChatStore.open(config)); var database = new Database(config)) {
            var services = new ArrayList<ChatService>();
            for (String name : DemoKeys.NAMES) services.add(service(server, name, ui));
            var duplicate = service(server, "ana", ui);
            try {
                ClientServiceDemo.reconnectRounds(services, 20);
                services.getFirst().connect().get(5, TimeUnit.SECONDS);
                var refused = ClientServiceDemo.failureOf(duplicate.connect());
                check(refused instanceof ChatService.ServerError error && error.code().equals("NAME_IN_USE"), "duplicate login: " + refused);
                services.getFirst().disconnect().get(5, TimeUnit.SECONDS);
                ClientServiceDemo.awaitStats(server, "active=0;loggedIn=0;");
                // Checked while the server still runs: at shutdown it would close any leftover itself.
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                long[] counts;
                while (true) {
                    counts = database.inTransaction(connection -> query(connection,
                            "SELECT count(*), count(*) FILTER (WHERE ended_at IS NULL) FROM sessions",
                            rows -> { rows.next(); return new long[]{rows.getLong(1), rows.getLong(2)}; }));
                    if (counts[1] == 0 || System.nanoTime() > until) break;
                    Thread.sleep(50);
                }
                long created = counts[0] - before;
                check(counts[1] == 0, counts[1] + " session rows still open");
                check(created >= 32, "only " + created + " new session rows");
                var reasons = database.inTransaction(connection -> {
                    try (var statement = connection.prepareStatement("""
                            SELECT DISTINCT end_reason FROM (SELECT end_reason FROM sessions ORDER BY started_at DESC LIMIT ?) recent
                            ORDER BY 1""")) {
                        statement.setLong(1, created);
                        try (var rows = statement.executeQuery()) { return strings(rows); }
                    }
                });
                check(Set.of("QUIT", "DISCONNECTED").containsAll(reasons), "end reasons " + reasons);
                ConsoleIO.line(created + " new session rows, 0 open, reasons " + reasons + "; duplicate login -> NAME_IN_USE");
            } finally {
                services.forEach(ChatService::close);
                duplicate.close();
            }
        }
        System.out.println("PASS db09");
    }
}
