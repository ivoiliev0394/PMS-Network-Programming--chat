package labnet.demo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import labnet.ChatServer;
import labnet.ConsoleIO;
import labnet.Frame;
import labnet.blocking.ChatConnection;
import labnet.protocol.JsonCodec;
import labnet.store.MemoryChatStore;
import labnet.store.StoreGateway;
import labnet.tls.DemoKeys;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;

import static labnet.Frame.*;

/**
 * Step 4 checks without a database: the store pipeline of Lab 5 between the network and the store,
 * protocol v2 (HELLO, HISTORY, MESSAGE events) on the memory store, and 20 concurrent clients (NEP 8.1).
 */
public final class StorePipelineDemo {
    private static final DemoKeys keys = new DemoKeys();

    /** Fails the pipeline scenario with label when condition is false. */
    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }

    /** A protocol client over ChatConnection that records both kinds of events. */
    private static final class Client implements AutoCloseable {
        final String name;
        final ChatConnection connection;
        final BlockingQueue<ChatConnection.Message> events = new LinkedBlockingQueue<>();
        final BlockingQueue<JsonNode> jsonEvents = new LinkedBlockingQueue<>();

        /** Connects the named client to the local port using tls. */
        Client(String name, int port, SSLContext tls) throws Exception {
            this.name = name;
            connection = new ChatConnection("localhost", port, tls, events::add, body -> jsonEvents.add(parse(body)));
            reply(request(AUTH, new Named(name, keys.token(name)).pack()), OK, "");
        }

        /** Logs in with the test client's name and checks the reply. */
        Client login() throws Exception {
            reply(request(LOGIN, bytes(name)), OK, "");
            return this;
        }

        /** Sends type and body over the test connection and waits for a response. */
        Frame request(int type, byte[] body) throws Exception { return connection.request(type, body); }

        /** A JSON request that must succeed: returns the DATA body as JSON. */
        JsonNode json(ObjectNode request) throws Exception {
            Frame reply = request(JSON, JsonCodec.encode(request));
            check(reply.type() == DATA, "JSON reply type " + reply.type() + " " + text(reply.body()));
            return JsonCodec.parse(reply.body());
        }

        /** A request that must fail: returns the ERROR code. */
        String error(byte[] jsonBody) throws Exception {
            Frame reply = request(JSON, jsonBody);
            check(reply.type() == ERROR, "expected ERROR, got " + reply.type());
            return text(reply.body());
        }

        /** Checks that the next message matches author and text. */
        void expect(String author, String text) throws InterruptedException {
            var wanted = new ChatConnection.Message(author, text);
            var seen = events.poll(3, TimeUnit.SECONDS);
            check(wanted.equals(seen), name + " expected " + wanted + ", got " + seen);
        }

        /** Every event sent before this round trip has arrived. */
        void barrier() throws Exception { reply(request(PING, EMPTY), OK, ""); }

        /** Closes the pipeline test connection. */
        @Override public void close() { connection.close(); }
    }

    /** Parses the UTF-8 reply body as JSON for assertions. */
    private static JsonNode parse(String body) {
        try { return JsonCodec.parse(bytes(body)); }
        catch (IOException malformed) { throw new UncheckedIOException(malformed); }
    }

    /** Checks frame type and decoded payload against the expected text. */
    private static void reply(Frame frame, int type, String text) throws IOException {
        check(frame.type() == type && text(frame.body()).equals(text),
                "expected " + type + " " + text + ", got " + frame.type() + " " + text(frame.body()));
    }

    /** Sends all bodies with at most four requests in flight; replies in the same order. */
    private static List<Frame> pipeline(Client client, int type, List<byte[]> bodies) throws Exception {
        var inFlight = new ArrayDeque<CompletableFuture<Frame>>();
        var replies = new ArrayList<Frame>();
        for (byte[] body : bodies) {
            if (inFlight.size() == 4) replies.add(inFlight.removeFirst().get(5, TimeUnit.SECONDS));
            inFlight.addLast(client.connection.submit(type, body));
        }
        while (!inFlight.isEmpty()) replies.add(inFlight.removeFirst().get(5, TimeUnit.SECONDS));
        return replies;
    }

    /** Runs local checks for store latency, ordering, failures and protocol compatibility. */
    public static void main(String[] args) throws Exception {
        SSLContext tls;
        try (var server = new ChatServer(0, 0)) {
            tls = keys.clientContext(true);
            int port = server.port();
            try (var ana = new Client("ana", port, tls).login();
                 var boris = new Client("boris", port, tls).login();
                 var iva = new Client("iva", port, tls).login()) {
                slowStoreKeepsSelectorFree(server, ana, boris, iva);
                orderFromOneSender(ana, boris, iva);
                expiredBusyFailed(server, ana, boris, iva);
                protocolTwo(port, tls, ana, boris);
            }
        }
        twentyClients(tls);
    }

    /** Delays server storage and checks that ana, boris and iva can still exchange unrelated traffic. */
    private static void slowStoreKeepsSelectorFree(ChatServer server, Client ana, Client boris, Client iva) throws Exception {
        ConsoleIO.line("\npipe01. /db-delay 200: BROADCAST waits for the store, PING from another client does not");
        server.console("/db-delay 200");
        long started = System.nanoTime();
        var held = ana.connection.submit(BROADCAST, bytes("slow store"));
        Thread.sleep(30);
        long asked = System.nanoTime();
        boris.barrier();
        long pingMs = (System.nanoTime() - asked) / 1_000_000;
        check(!held.isDone(), "BROADCAST finished before the store did");
        check(pingMs < 50, "PING took " + pingMs + " ms: the selector thread was blocked");
        reply(held.get(3, TimeUnit.SECONDS), DATA, "delivered=3;failed=0");
        long broadcastMs = (System.nanoTime() - started) / 1_000_000;
        check(broadcastMs >= 200, "BROADCAST replied after " + broadcastMs + " ms, before the store delay");
        server.console("/db-delay 0");
        for (var client : List.of(ana, boris, iva)) client.expect("ana", "slow store");
        ConsoleIO.line("PING " + pingMs + " ms while BROADCAST waited " + broadcastMs + " ms for the store");
        System.out.println("PASS pipe01");
    }

    /** Checks that boris and iva see messages from ana in their original order. */
    private static void orderFromOneSender(Client ana, Client boris, Client iva) throws Exception {
        ConsoleIO.line("\npipe02. 20 messages from one sender: same order for everyone and in the stored history");
        var bodies = new ArrayList<byte[]>();
        for (int n = 1; n <= 20; n++) bodies.add(bytes("order-" + n));
        for (Frame frame : pipeline(ana, BROADCAST, bodies)) reply(frame, DATA, "delivered=3;failed=0");
        for (var client : List.of(ana, boris, iva))
            for (int n = 1; n <= 20; n++) client.expect("ana", "order-" + n);
        JsonNode page = iva.json(JsonCodec.object("HISTORY").put("limit", 20));
        var messages = page.get("messages");
        check(messages.size() == 20, "history size " + messages.size());
        long previous = 0;
        for (int n = 1; n <= 20; n++) {
            JsonNode message = messages.get(n - 1);
            check(message.get("content").asText().equals("order-" + n), "history order at " + n + ": " + message);
            check(message.get("messageId").asLong() > previous, "ids must grow: " + messages);
            previous = message.get("messageId").asLong();
        }
        ConsoleIO.line("events and HISTORY: order-1 .. order-20, ids growing");
        System.out.println("PASS pipe02");
    }

    /** Injects store delays and failures on server and checks the responses observed by ana, boris and iva. */
    private static void expiredBusyFailed(ChatServer server, Client ana, Client boris, Client iva) throws Exception {
        ConsoleIO.line("\npipe03. EXPIRED after 500 ms in the queue, BUSY when the queue is full, FAILED on an exception");
        server.console("/db-delay 350");
        var bodies = new ArrayList<byte[]>();
        for (int n = 1; n <= 4; n++) bodies.add(bytes("expire-" + n));
        var replies = pipeline(ana, BROADCAST, bodies);
        server.console("/db-delay 0");
        reply(replies.get(0), DATA, "delivered=3;failed=0");
        reply(replies.get(1), DATA, "delivered=3;failed=0");
        reply(replies.get(2), ERROR, "EXPIRED");   // waited ~700 ms behind two slow writes: not run
        reply(replies.get(3), ERROR, "EXPIRED");
        boris.barrier();
        boris.expect("ana", "expire-1");
        boris.expect("ana", "expire-2");
        check(boris.events.isEmpty(), "an expired message was delivered: " + boris.events);
        String stats = server.console("/stats");
        check(stats.contains(";dbExpired=2;"), stats);
        JsonNode newest = iva.json(JsonCodec.object("HISTORY").put("limit", 1));
        check(newest.get("messages").get(0).get("content").asText().equals("expire-2"), "expired message was stored: " + newest);
        ana.events.clear();
        iva.events.clear();
        ConsoleIO.line("server: 2 x DATA, 2 x ERROR EXPIRED, nothing stored or delivered for them");
        ConsoleIO.line("/stats: " + stats);

        // BUSY and FAILED directly on a gateway with a queue of 4, so the check needs no 66 clients.
        var release = new CountDownLatch(1);
        var gateway = new StoreGateway(new MemoryChatStore(), 4);
        var blocker = gateway.write(store -> { release.await(); return "blocker"; });
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!gateway.stats().startsWith("dbQueued=0;")) check(System.nanoTime() < until, "writer did not start");
        Thread.sleep(20);
        var queued = new ArrayList<CompletableFuture<Integer>>();
        for (int n = 0; n < 4; n++) { int value = n; queued.add(gateway.write(store -> value)); }
        var busy = gateway.write(store -> -1);
        check(busy.isCompletedExceptionally() && codeOf(busy).equals("BUSY"), "5th queued task must be BUSY");
        check(gateway.stats().startsWith("dbQueued=4;dbRejected=1;"), gateway.stats());
        release.countDown();
        check(blocker.get(2, TimeUnit.SECONDS).equals("blocker"), "blocker");
        for (int n = 0; n < 4; n++) check(queued.get(n).get(2, TimeUnit.SECONDS) == n, "queued task " + n);
        var failed = gateway.read(store -> { throw new SQLException("simulated database error"); });
        check(codeOf(failed).equals("FAILED") && gateway.stats().contains(";dbFailed=1;"), "FAILED: " + gateway.stats());

        // Shutdown: accepted tasks that cannot finish in 3 s still complete exactly once.
        var stuck = new CountDownLatch(1);
        var running = gateway.write(store -> { stuck.await(); return "never"; });
        Thread.sleep(20);
        var waiting = gateway.write(store -> "late");
        long closing = System.nanoTime();
        gateway.close();
        long closeMs = (System.nanoTime() - closing) / 1_000_000;
        check(codeOf(running).equals("FAILED") && codeOf(waiting).equals("EXPIRED"), "shutdown completions");
        check(closeMs >= 2_900 && closeMs < 5_000, "close waited " + closeMs + " ms");
        check(codeOf(gateway.write(store -> "after close")).equals("BUSY"), "a closed gateway refuses work");
        ConsoleIO.line("gateway: 5th task BUSY, exception FAILED, shutdown after " + closeMs + " ms completed the rest");
        System.out.println("PASS pipe03");
    }

    /** Waits for future and returns its storage error code or OK on success. */
    private static String codeOf(CompletableFuture<?> future) throws InterruptedException {
        try {
            future.get(5, TimeUnit.SECONDS);
            return "OK";
        } catch (ExecutionException failure) {
            return failure.getCause() instanceof StoreGateway.StoreException stored ? stored.code() : failure.getCause().toString();
        } catch (TimeoutException late) {
            return "TIMEOUT";
        }
    }

    /** Checks protocol version two at the TLS port alongside the existing clients ana and boris. */
    private static void protocolTwo(int port, SSLContext tls, Client ana, Client boris) throws Exception {
        ConsoleIO.line("\npipe04. Protocol v2 on the memory store: HELLO, MESSAGE events, HISTORY pages, validation");
        try (var bench = new Client("bench1", port, tls)) {
            check(bench.error(JsonCodec.encode(JsonCodec.object("HELLO").put("protocol", 2))).equals("NOT_LOGGED_IN"), "JSON before LOGIN");
            bench.login();
            check(bench.error(bytes("{not json")).equals("BAD_PAYLOAD"), "malformed JSON");
            check(bench.error(bytes("[1,2]")).equals("BAD_PAYLOAD"), "not an object");
            check(bench.error(JsonCodec.encode(JsonCodec.object("HELLO").put("protocol", 3))).equals("BAD_PAYLOAD"), "protocol 3");
            check(bench.error(JsonCodec.encode(JsonCodec.object("HELLO").put("protocol", 2).put("debug", true))).equals("BAD_PAYLOAD"), "unknown field");
            check(bench.error(JsonCodec.encode(JsonCodec.object("DELETE_ALL"))).equals("BAD_TYPE"), "unknown type");
            check(bench.error(JsonCodec.encode(JsonCodec.object("HISTORY").put("limit", 101))).equals("BAD_PAYLOAD"), "limit 101");
            check(bench.error(JsonCodec.encode(JsonCodec.object("HISTORY").put("beforeMessageId", 0))).equals("BAD_PAYLOAD"), "before 0");

            JsonNode hello = bench.json(JsonCodec.object("HELLO").put("protocol", 2));
            check(hello.get("type").asText().equals("HELLO_OK") && hello.get("user").asText().equals("bench1")
                    && hello.get("generalChatId").asLong() == 1 && hello.get("protocol").asInt() == 2, "HELLO_OK " + hello);

            // After HELLO the events are JSON MESSAGE events; protocol-1 clients still get binary EVENTs.
            reply(ana.request(BROADCAST, bytes("after hello")), DATA, "delivered=4;failed=0");
            JsonNode event = bench.jsonEvents.poll(3, TimeUnit.SECONDS);
            check(event != null && event.get("type").asText().equals("MESSAGE"), "MESSAGE event " + event);
            JsonNode message = event.get("message");
            check(message.get("sender").asText().equals("ana") && message.get("content").asText().equals("after hello")
                    && message.get("chatType").asText().equals("GROUP") && message.get("messageId").asLong() > 0, "event " + message);
            check(bench.events.isEmpty(), "binary EVENT after HELLO");
            boris.expect("ana", "after hello");
            ana.expect("ana", "after hello");

            // A private message is visible only to its two members.
            reply(boris.request(SEND, new Named("ana", bytes("only for ana")).pack()), OK, "");
            ana.expect("boris", "only for ana");
            JsonNode page = bench.json(JsonCodec.object("HISTORY").put("limit", 5));
            check(page.get("messages").size() == 5 && page.get("hasMore").asBoolean(), "page of 5 " + page);
            for (JsonNode stored : page.get("messages"))
                check(!stored.get("content").asText().equals("only for ana"), "bench1 sees a private message");
            long oldest = page.get("messages").get(0).get("messageId").asLong();
            JsonNode older = bench.json(JsonCodec.object("HISTORY").put("beforeMessageId", oldest).put("limit", 3));
            check(older.get("messages").get(2).get("messageId").asLong() < oldest, "the older page is older " + older);

            // 20 messages of 4000 bytes do not fit in one reply: the page is cut to the byte budget.
            String big = "x".repeat(4000);
            var bodies = new ArrayList<byte[]>();
            for (int n = 0; n < 20; n++) bodies.add(bytes(big));
            for (Frame frame : pipeline(ana, BROADCAST, bodies)) check(frame.type() == DATA, "big broadcast");
            Frame full = bench.request(JSON, JsonCodec.encode(JsonCodec.object("HISTORY").put("limit", 100)));
            JsonNode cut = JsonCodec.parse(full.body());
            int kept = cut.get("messages").size();
            check(full.body().length <= 60_000 + 200 && kept < 20 && kept > 0 && cut.get("hasMore").asBoolean(),
                    "byte budget: " + full.body().length + " bytes, " + kept + " messages");
            ConsoleIO.line("validation codes, HELLO_OK, MESSAGE event, private kept private, paging; 20 x 4000 B -> "
                    + kept + " messages in " + full.body().length + " B, hasMore=true");
        }
        System.out.println("PASS pipe04");
    }

    /** NEP 8.1: at least 20 clients at once. A fresh server, so its counters start at zero. */
    private static void twentyClients(SSLContext tls) throws Exception {
        ConsoleIO.line("\npipe05. 20 clients x 10 messages (NEP 8.1): every event delivered exactly once, nothing rejected");
        try (var server = new ChatServer(0, 0)) {
            // Benchmark itself fails unless all 200 publications are confirmed and all 4000 events arrive once.
            Benchmark.measure("localhost", server.port(), tls, keys, 20, 10, 30, Path.of("results/chat.csv"));
            String stats = server.console("/stats");
            check(stats.contains(";rejected=0;") && stats.contains("dbRejected=0;dbExpired=0;dbFailed=0"),
                    "server /stats: " + stats);
            ConsoleIO.line("200 publications, 4000 events, each once; no slow-receiver close, store: dbRejected=0;dbExpired=0;dbFailed=0");
        }
        System.out.println("PASS pipe05");
    }
}
