package labnet.demo;

import labnet.ChatServer;
import labnet.ConsoleIO;
import labnet.blocking.ChatConnection;
import labnet.client.ChatService;
import labnet.client.ChatService.State;
import labnet.protocol.ChatMessage;
import labnet.protocol.HistoryPage;
import labnet.tls.DemoKeys;

import javax.net.ssl.SSLContext;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.*;
import java.util.concurrent.*;

/**
 * Step 3 checks for the UI-agnostic ChatService against a real ChatServer. One platform thread
 * plays the JavaFX Application Thread: every callback must arrive on it, and it must stay free
 * while the server is slow (the client-side version of the Lab 5 starter experiment).
 * The server speaks protocol v2, so messages arrive as MESSAGE events; client07 reads the history.
 */
public final class ClientServiceDemo {
    private static final String UI_THREAD = "fake-fx";
    private static final DemoKeys keys = new DemoKeys();

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }

    /** Records what a UI would see. */
    private static final class Probe implements ChatService.Listener {
        final String name;
        final BlockingQueue<ChatConnection.Message> inbox = new LinkedBlockingQueue<>();
        final BlockingQueue<ChatMessage> echoes = new LinkedBlockingQueue<>();   // own private messages
        final List<ChatMessage> stored = new CopyOnWriteArrayList<>();
        final BlockingQueue<State> states = new LinkedBlockingQueue<>();
        final Set<String> threads = ConcurrentHashMap.newKeySet();

        Probe(String name) { this.name = name; }

        @Override public void stateChanged(State state, Throwable cause) {
            threads.add(Thread.currentThread().getName());
            states.add(state);
        }

        @Override public void message(ChatConnection.Message message) {
            threads.add(Thread.currentThread().getName());
            inbox.add(message);
        }

        @Override public void chatMessage(ChatMessage message) {
            threads.add(Thread.currentThread().getName());
            stored.add(message);
            if (ChatMessage.PRIVATE.equals(message.chatType()) && name.equals(message.sender())) echoes.add(message);
            else inbox.add(new ChatConnection.Message(message.sender() == null ? "server" : message.sender(), message.content()));
        }

        void expect(String author, String text) throws InterruptedException {
            var wanted = new ChatConnection.Message(author, text);
            check(wanted.equals(inbox.poll(3, TimeUnit.SECONDS)), name + " missing " + wanted);
        }

        void awaitState(State wanted) throws InterruptedException {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            for (State seen; (seen = states.poll(Math.max(1, until - System.nanoTime()), TimeUnit.NANOSECONDS)) != null;)
                if (seen == wanted) return;
            throw new AssertionError(name + " never reached " + wanted);
        }
    }

    private static <T> Throwable failureOf(CompletableFuture<T> future) throws Exception {
        try {
            future.get(5, TimeUnit.SECONDS);
        } catch (ExecutionException expected) {
            return expected.getCause();
        }
        throw new AssertionError("Expected a failure, got success");
    }

    public static void main(String[] args) throws Exception {
        var ui = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1024),
                runnable -> new Thread(runnable, UI_THREAD));
        try (var server = new ChatServer(0, 0)) {
            SSLContext tls = keys.clientContext(true);
            var probes = new LinkedHashMap<String, Probe>();
            var services = new LinkedHashMap<String, ChatService>();
            for (String name : DemoKeys.NAMES) {
                var probe = new Probe(name);
                probes.put(name, probe);
                services.put(name, new ChatService("localhost", server.port(), name,
                        () -> tls, () -> keys.token(name), ui, probe));
            }
            try {
                connectWithoutBlocking(ui, services, probes);
                burstBeyondInFlightLimit(services.get("ana"), probes);
                slowServerKeepsUiFree(server, ui, services.get("ana"), probes);
                privateMessage(services, probes);
                unreachableServer(tls, ui);
                disconnectAll(server, services, probes);
                historyAfterReconnect(services, probes);
                for (var probe : probes.values())
                    check(probe.threads.equals(Set.of(UI_THREAD)), probe.name + " callbacks ran on " + probe.threads);
            } finally {
                services.values().forEach(ChatService::close);
            }
        } finally {
            ui.shutdownNow();
        }
    }

    private static void connectWithoutBlocking(Executor ui, Map<String, ChatService> services,
                                               Map<String, Probe> probes) throws Exception {
        ConsoleIO.line("\nclient01. connect() returns at once; callbacks run on the UI thread");
        var attempts = new ArrayList<CompletableFuture<Void>>();
        for (var service : services.values()) {
            long started = System.nanoTime();
            attempts.add(service.connect());
            long micros = (System.nanoTime() - started) / 1_000;
            check(micros < 100_000, service.name() + ": connect() blocked the caller for " + micros + " us");
        }
        for (var attempt : attempts) attempt.get(5, TimeUnit.SECONDS);
        for (var probe : probes.values()) probe.awaitState(State.ONLINE);
        // Keep the UI thread busy: the reply must queue behind this task, like Platform.runLater.
        var gate = new CountDownLatch(1);
        ui.execute(() -> {
            try { gate.await(); } catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
        });
        var completedOn = new CompletableFuture<String>();
        var reply = services.get("ana").users();
        var users = reply.whenComplete((list, error) -> completedOn.complete(Thread.currentThread().getName()));
        Thread.sleep(100);
        check(!reply.isDone(), "the reply completed while the UI thread was busy");
        gate.countDown();
        check(users.get(3, TimeUnit.SECONDS).equals(List.of("ana", "boris", "iva")), "USERS " + users.join());
        String thread = completedOn.get(3, TimeUnit.SECONDS);
        check(UI_THREAD.equals(thread), "future completed on " + thread + ", not on the UI thread");
        ConsoleIO.line("ana, boris, iva ONLINE; USERS=" + users.join());
        System.out.println("PASS client01");
    }

    private static void burstBeyondInFlightLimit(ChatService ana, Map<String, Probe> probes) throws Exception {
        ConsoleIO.line("\nclient02. Ten sends at once: at most four in flight, the rest wait in the outbox");
        var receipts = new ArrayList<CompletableFuture<String>>();
        for (int n = 1; n <= 10; n++) receipts.add(ana.broadcast("burst-" + n));
        for (var receipt : receipts)
            check("delivered=3;failed=0".equals(receipt.get(5, TimeUnit.SECONDS)), "receipt " + receipt.join());
        for (var probe : probes.values())
            for (int n = 1; n <= 10; n++) probe.expect("ana", "burst-" + n);
        ConsoleIO.line("10 x delivered=3;failed=0, same order for all three accounts");
        System.out.println("PASS client02");
    }

    private static void slowServerKeepsUiFree(ChatServer server, Executor ui, ChatService ana,
                                              Map<String, Probe> probes) throws Exception {
        ConsoleIO.line("\nclient03. A slow recipient delays the reply, the UI thread stays free");
        server.console("/slow boris");
        var held = ana.broadcast("held");
        Thread.sleep(300);
        check(!held.isDone(), "the reply should wait for the held recipient");
        long asked = System.nanoTime();
        long ran = CompletableFuture.supplyAsync(System::nanoTime, ui).get(1, TimeUnit.SECONDS);
        long latencyMs = (ran - asked) / 1_000_000;
        check(latencyMs < 50, "UI thread was busy for " + latencyMs + " ms");
        server.console("/slow off");
        check("delivered=3;failed=0".equals(held.get(5, TimeUnit.SECONDS)), "held receipt " + held.join());
        for (var probe : probes.values()) probe.expect("ana", "held");
        ConsoleIO.line("reply pending for 300 ms, UI task ran after " + latencyMs + " ms");
        System.out.println("PASS client03");
    }

    private static void privateMessage(Map<String, ChatService> services, Map<String, Probe> probes) throws Exception {
        ConsoleIO.line("\nclient04. A private message reaches only its recipient");
        services.get("ana").sendPrivate("iva", "secret").get(5, TimeUnit.SECONDS);
        probes.get("iva").expect("ana", "secret");
        // Any event for boris or ana would have been queued before these replies.
        services.get("boris").users().get(3, TimeUnit.SECONDS);
        services.get("ana").users().get(3, TimeUnit.SECONDS);
        check(probes.get("boris").inbox.isEmpty(), "boris received " + probes.get("boris").inbox);
        check(probes.get("ana").inbox.isEmpty(), "ana received " + probes.get("ana").inbox);
        var echo = probes.get("ana").echoes.poll(3, TimeUnit.SECONDS);
        check(echo != null && echo.content().equals("secret") && "iva".equals(echo.recipient()), "ana's echo " + echo);
        var missing = failureOf(services.get("ana").sendPrivate("nobody", "hi"));
        check(missing instanceof ChatService.ServerError error && error.code().equals("NO_SUCH_USER"), "missing: " + missing);
        ConsoleIO.line("only iva got it; unknown user -> NO_SUCH_USER");
        System.out.println("PASS client04");
    }

    private static void historyAfterReconnect(Map<String, ChatService> services, Map<String, Probe> probes) throws Exception {
        ConsoleIO.line("\nclient07. Protocol v2: after reconnecting, HISTORY returns what was said, only to members");
        var ana = services.get("ana");
        var boris = services.get("boris");
        ana.connect().get(5, TimeUnit.SECONDS);
        boris.connect().get(5, TimeUnit.SECONDS);
        check(ana.protocol() == 2 && ana.generalChatId() > 0, "HELLO_OK: protocol " + ana.protocol());
        HistoryPage page = ana.history(null, 100).get(5, TimeUnit.SECONDS);
        var texts = page.messages().stream().map(ChatMessage::content).toList();
        var expected = new ArrayList<String>();
        for (int n = 1; n <= 10; n++) expected.add("burst-" + n);
        expected.add("held");
        expected.add("secret");
        check(texts.equals(expected), "ana's history " + texts);
        check(!page.hasMore(), "hasMore for a short history");
        var ids = page.messages().stream().mapToLong(ChatMessage::messageId).toArray();
        for (int i = 1; i < ids.length; i++) check(ids[i] > ids[i - 1], "ids must grow: " + Arrays.toString(ids));
        var secret = page.messages().getLast();
        check(secret.chatType().equals(ChatMessage.PRIVATE) && "ana".equals(secret.sender()) && "iva".equals(secret.recipient()),
                "private message " + secret);
        // The ids match what the live MESSAGE events carried, so a client can merge both without duplicates.
        var live = probes.get("ana").stored.stream().mapToLong(ChatMessage::messageId).boxed().toList();
        check(page.messages().stream().allMatch(message -> live.contains(message.messageId())), "history ids vs live ids");
        HistoryPage older = ana.history(ids[ids.length - 1], 5).get(5, TimeUnit.SECONDS);
        check(older.messages().size() == 5 && older.hasMore(), "page before the last message: " + older);
        var borisTexts = boris.history(null, 100).get(5, TimeUnit.SECONDS).messages().stream().map(ChatMessage::content).toList();
        check(!borisTexts.contains("secret") && borisTexts.contains("held"), "boris must not see ana -> iva: " + borisTexts);
        ana.disconnect().get(5, TimeUnit.SECONDS);
        boris.disconnect().get(5, TimeUnit.SECONDS);
        ConsoleIO.line("ana: " + texts.size() + " messages, ids growing, private one only for ana and iva; paging with hasMore");
        System.out.println("PASS client07");
    }

    private static void unreachableServer(SSLContext tls, Executor ui) throws Exception {
        ConsoleIO.line("\nclient05. No server: fast FAILED; sending while offline is refused locally");
        int closedPort;
        try (var socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) { closedPort = socket.getLocalPort(); }
        var probe = new Probe("ana");
        try (var lost = new ChatService("localhost", closedPort, "ana", () -> tls, () -> keys.token("ana"), ui, probe)) {
            long started = System.nanoTime();
            var attempt = lost.connect();
            check(System.nanoTime() - started < TimeUnit.MILLISECONDS.toNanos(100), "connect() blocked the caller");
            var failure = failureOf(attempt);
            check(failure instanceof ConnectException, "expected ConnectException, got " + failure);
            probe.awaitState(State.FAILED);
            var offline = failureOf(lost.broadcast("x"));
            check(offline instanceof ChatService.LocalReject, "expected LocalReject, got " + offline);
        }
        ConsoleIO.line("closed port -> FAILED (ConnectException); offline send -> LocalReject");
        System.out.println("PASS client05");
    }

    private static void disconnectAll(ChatServer server, Map<String, ChatService> services,
                                      Map<String, Probe> probes) throws Exception {
        ConsoleIO.line("\nclient06. disconnect(): QUIT after pending replies, then close");
        var quits = services.values().stream().map(ChatService::disconnect).toList();
        for (var quit : quits) quit.get(5, TimeUnit.SECONDS);
        for (var probe : probes.values()) probe.awaitState(State.DISCONNECTED);
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (!server.console("/stats").startsWith("active=0;loggedIn=0;")) {
            check(System.nanoTime() < until, "Connections did not close: " + server.console("/stats"));
            Thread.sleep(10);
        }
        ConsoleIO.line("server: " + server.console("/stats"));
        System.out.println("PASS client06");
    }
}
