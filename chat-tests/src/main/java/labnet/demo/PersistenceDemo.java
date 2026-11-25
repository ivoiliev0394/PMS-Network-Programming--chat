package labnet.demo;

import labnet.ChatServer;
import labnet.ConsoleIO;
import labnet.client.ChatService;
import labnet.db.ChatRepository;
import labnet.db.Database;
import labnet.db.DbConfig;
import labnet.protocol.ChatMessage;
import labnet.store.PostgresChatStore;
import labnet.tls.DemoKeys;

import javax.net.ssl.SSLContext;
import java.nio.file.Path;
import java.sql.Connection;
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
            "voice_messages", "chat_settings", "notifications", "notification_settings", "calls", "call_participants");

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }

    @FunctionalInterface
    private interface Rows<T> {
        T read(java.sql.ResultSet rows) throws SQLException;
    }

    private static <T> T query(Connection connection, String sql, Rows<T> reader) throws SQLException {
        try (var statement = connection.prepareStatement(sql); var rows = statement.executeQuery()) {
            return reader.read(rows);
        }
    }

    private static List<String> strings(java.sql.ResultSet rows) throws SQLException {
        var values = new ArrayList<String>();
        while (rows.next()) values.add(rows.getString(1));
        return values;
    }

    public static void main(String[] args) throws Exception {
        var config = DbConfig.fromEnvironment(DbConfig.TESTS);
        if (config.isEmpty()) {
            System.out.println("SKIP db01-db06: set PMS_TEST_DB_URL, PMS_TEST_DB_USER and PMS_TEST_DB_PASSWORD"
                    + " (a separate database that the checks may erase)");
            return;
        }
        DbConfig database = config.get();
        ConsoleIO.line("Test database: " + database.safeUrl());
        var ui = Executors.newSingleThreadExecutor(runnable -> new Thread(runnable, "fake-fx"));
        try {
            migrations(database);
            restartKeepsHistory(database, ui);
            concurrentSenders(database, ui);
            sessionsClosed(database);
            twentyClients(database);
        } finally {
            ui.shutdownNow();
        }
    }

    private static void migrations(DbConfig config) throws Exception {
        ConsoleIO.line("\ndb01. Flyway on an empty schema: V1 + V2 create the 22 tables of NEP §6");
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

    private static ChatService service(ChatServer server, String name, Executor ui) throws Exception {
        SSLContext tls = keys.clientContext(true);
        return new ChatService("localhost", server.port(), name, () -> tls, () -> keys.token(name), ui,
                new ChatService.Listener() {});
    }

    private static List<String> contents(ChatService service) throws Exception {
        var page = service.history(null, 100).get(5, TimeUnit.SECONDS);
        long previous = 0;
        for (ChatMessage message : page.messages()) {
            check(message.messageId() > previous, "ids must grow");
            previous = message.messageId();
        }
        return page.messages().stream().map(ChatMessage::content).toList();
    }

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
}
