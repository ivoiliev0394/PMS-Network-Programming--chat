package labnet;

import labnet.db.DbConfig;
import labnet.files.FileService;
import labnet.store.ChatStore;
import labnet.store.MemoryChatStore;
import labnet.store.PostgresChatStore;
import labnet.store.StoreGateway;
import labnet.tls.DemoKeys;
import labnet.transport.*;
import labnet.udp.Counter;
import javax.net.ssl.SSLContext;
import java.io.*;
import java.net.*;
import java.nio.channels.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

public final class ChatServer implements AutoCloseable {
    public enum Model { NIO, THREAD, POOL }

    private final DemoKeys keys = new DemoKeys();
    private final boolean deployment;
    private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
    private final Room room;
    private final AdminPanel adminPanel=new AdminPanel();
    private final SSLContext tls;
    private final Selector selector;
    private final ServerSocketChannel listener;
    private final Counter.Receiver counter;
    private final Set<Session> sessions = ConcurrentHashMap.newKeySet();
    private final ExecutorService threads = Executors.newThreadPerTaskExecutor(Thread.ofPlatform().factory());
    private final Semaphore handshakes = new Semaphore(4);
    private final ThreadPoolExecutor pool = new ThreadPoolExecutor(16, 16, 0, TimeUnit.SECONDS, new SynchronousQueue<>());
    private final ThreadPoolExecutor handshakeTasks = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16));
    private final ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1);
    private final Thread loop;
    private volatile Model model = Model.NIO;
    private volatile int chunk = 65536;
    private volatile boolean running = true;

    /** Starts an in-memory server for automated checks on the supplied TCP and UDP ports. */
    public ChatServer(int port, int udpPort) throws Exception {
        this(port, udpPort, new MemoryChatStore());
    }

    /** Starts the TCP and UDP listeners and takes ownership of store until the server closes. */
    public ChatServer(int port, int udpPort, ChatStore store) throws Exception {
        this(port, udpPort, store, false);
    }

    /** Starts the TCP and UDP ports with store, selecting the default upload directory for real accounts. */
    public ChatServer(int port, int udpPort, ChatStore store, boolean realAccounts) throws Exception {
        this(port, udpPort, store, realAccounts, realAccounts ? FileService.defaultDirectory() : null);
    }

    /** Configures TCP and UDP ports, storage and account mode. Real accounts use filesDir for uploads, which lets
     * tests isolate their files. */
    public ChatServer(int port, int udpPort, ChatStore store, boolean realAccounts, Path filesDir) throws Exception {
        this(port, udpPort, store, realAccounts, filesDir, null, null);
    }

    /** Binds the server to the supplied address and ports using store, realAccounts and filesDir. Public mode
     * requires deployment TLS credentials and PostgreSQL. */
    public ChatServer(int port, int udpPort, ChatStore store, boolean realAccounts, Path filesDir,
                      InetAddress bind, SSLContext deploymentTls) throws Exception {
        this.deployment = deploymentTls != null;
        if ((deployment || realAccounts) && !(store instanceof PostgresChatStore)) {
            store.close(); throw new IllegalArgumentException("Real accounts require PostgreSQL");
        }
        try {
            if (deployment) tls = deploymentTls;
            else {
                keys.prepare();
                for (int n = 1; n <= DemoKeys.BENCH_CLIENTS; n++) keys.provision("bench" + n);
                tls = keys.serverContext();
            }
        } catch (Exception failure) {
            store.close();
            throw failure;
        }
        room = new Room(deployment ? Map.of() : keys.tokens(), new StoreGateway(store), realAccounts ? (PostgresChatStore) store : null,
                realAccounts ? filesDir : null);
        if(deployment)room.publicMode();
        if(realAccounts&&Boolean.parseBoolean(System.getenv("PMS_MULTI_DEVICE")))room.enableMultipleDevices();
        selector = Selector.open();
        listener = ServerSocketChannel.open();
        try {
            counter = deployment ? null : new Counter.Receiver(udpPort, 0);
        } catch (IOException failure) {
            listener.close(); selector.close(); room.close();
            throw failure;
        }
        try {
            listener.bind(new InetSocketAddress(deployment ? Objects.requireNonNull(bind) : InetAddress.getLoopbackAddress(), port));
            listener.configureBlocking(false);
            listener.register(selector, SelectionKey.OP_ACCEPT);
        } catch (Exception failure) {
            if (counter != null) counter.close(); listener.close(); selector.close(); room.close();
            throw failure;
        }
        timers.setRemoveOnCancelPolicy(true);
        loop = Thread.ofPlatform().name("chat-selector").start(this::run);
    }
    /** Allows concurrent device sessions for the same account. */
    public void enableMultipleDevices(){room.enableMultipleDevices();}
    /** Returns the actual TCP listener port, including an automatically assigned port. */
    public int port() throws IOException { return ((InetSocketAddress) listener.getLocalAddress()).getPort(); }
    /** Returns the UDP counter port or minus one when the counter is disabled. */
    public int udpPort() { return counter == null ? -1 : counter.port(); }

    /** Accepts a connection and dispatches it to the selected session model. */
    private void accept() throws IOException {
        SocketChannel channel = listener.accept();
        if (channel == null) return;
        if (sessions.size() >= 64 || !handshakes.tryAcquire()) { room.rejected(); channel.close(); return; }
        Session session = null;
        try {
            channel.socket().setTcpNoDelay(true);
            Model selected = model;
            if (selected == Model.NIO) {
                channel.configureBlocking(false);
                session = new SelectorSession(channel, selector, tls, room, sessions::remove, handshakeTasks, handshakes);
            } else {
                channel.configureBlocking(true);
                session = new BlockingSession(channel.socket(), tls, room, sessions::remove, timers, handshakes);
            }
            session.model = selected.name();
            session.remote = String.valueOf(channel.getRemoteAddress());
            session.remoteIp = channel.socket().getInetAddress().getHostAddress();
            room.enter(session);
            sessions.add(session);
            if (session instanceof BlockingSession blocking)
                (selected == Model.POOL ? pool : threads).execute(blocking);
        } catch (IOException | RuntimeException failure) {
            room.rejected();
            if (session != null) session.close(); else handshakes.release();
            channel.close();
        }
    }
    /** Runs the selector loop and schedules periodic heartbeat checks. */
    private void run() {
        long heartbeatCheck = System.nanoTime();
        try {
            while (running) {
                // Step 10: about once a second, close the protocol-2 sessions that missed their heartbeat.
                if (System.nanoTime() - heartbeatCheck >= TimeUnit.SECONDS.toNanos(1)) {
                    heartbeatCheck = System.nanoTime();
                    room.checkHeartbeats();
                }
                selector.select(150);
                var ready = selector.selectedKeys().iterator();
                while (ready.hasNext()) {
                    var key = ready.next();
                    ready.remove();
                    if (!key.isValid()) continue;
                    if (key.isAcceptable()) accept();
                    else if (key.isReadable()) {
                        var session = (SelectorSession) key.attachment();
                        try { session.read(); } catch (IOException end) { session.close(); }
                    }
                }
                for (Session peer : sessions) {
                    if (peer instanceof SelectorSession session) {
                        try { session.pump(chunk); } catch (IOException | CancelledKeyException end) { session.close(); }
                    }
                }
            }
        } catch (IOException failure) {
            if (running) throw new UncheckedIOException(failure);
        } finally { sessions.forEach(Session::close); }
    }

    /** Parses and executes one server administration command line. */
    public String console(String line) throws Exception {
        String[] words = line.split(" ", 2);
        if (line.equals("/stats")) return room.stats() + ";newConnections=" + model;
        if(line.equals("/admin")&&!deployment){if(java.awt.GraphicsEnvironment.isHeadless())return "Headless mode: use /stats";adminPanel.show(room::stats,room::deviceSummary,room::disconnectAccount);return "Local admin dashboard opened";}
        if (deployment) return "Deployment mode: only /stats and /quit are supported";
        if (line.equals("/help")) return "/stats, /admin, /disconnect name, /user name, /io nio|thread|pool, /chunk 1..65536, /slow name|off, /drop-ack seq, /db-delay ms, /quit";
        if (words.length == 2) {
            switch (words[0]) {
                case "/disconnect" -> {return room.disconnectAccount(words[1]).get(10,TimeUnit.SECONDS);}
                case "/user" -> { room.provision(words[1], keys.provision(words[1])); return "User ready: " + words[1]; }
                case "/io" -> { model = Model.valueOf(words[1].toUpperCase(Locale.ROOT)); return "New connections: " + model; }
                case "/chunk" -> {
                    int value = Integer.parseInt(words[1]);
                    if (value < 1 || value > 65536) throw new IllegalArgumentException("Chunk must be 1..65536");
                    chunk = value; return "NIO socket write limit=" + chunk;
                }
                case "/slow" -> {
                    boolean found = false;
                    for (Session peer : sessions) {
                        boolean match = words[1].equals(peer.name);
                        peer.slow(match);
                        found |= match;
                    }
                    return found || words[1].equals("off") ? "Slow: " + words[1] : "NO_SUCH_USER";
                }
                case "/db-delay" -> {
                    room.store().delay(Long.parseLong(words[1]));
                    return "Store delay=" + words[1] + " ms";
                }
                case "/drop-ack" -> {
                    int seq = Integer.parseInt(words[1]);
                    if (seq < 0) throw new IllegalArgumentException("SEQ must be >= 0");
                    counter.dropAck(seq); return "Drop first UDP ACK at seq=" + seq;
                }
            }
        }
        if (line.startsWith("/")) return "Unknown command. Use /help";
        return room.publish("server", Frame.bytes(line)).get(8, TimeUnit.SECONDS);
    }
    /** Stops the listener, sessions, workers and owned resources once. */
    public void close() throws Exception {
        if (!closed.compareAndSet(false,true)) return;
        adminPanel.close();
        room.stopping();
        running = false; selector.wakeup(); loop.join();
        listener.close(); selector.close(); if (counter != null) counter.close();
        threads.close(); pool.close(); handshakeTasks.close(); timers.shutdownNow(); room.close();
    }
    /** PostgreSQL when PMS_DB_URL is set (schema migrated at start), otherwise memory. */
    static ChatStore openStore() throws Exception {
        var config = DbConfig.fromEnvironment(DbConfig.SERVER);
        return config.isPresent() ? PostgresChatStore.open(config.get()) : new MemoryChatStore();
    }

    /** Starts the call relay on the loopback interface at the requested port. */
    public void enableCalls(int port)throws IOException {room.enableCalls(InetAddress.getLoopbackAddress(),port);}
    /** Describes the active chat storage backend. */
    public String storage() { return room.store().describe(); }
    /** Step 9 file service, or null without real accounts. */
    public FileService files() { return room.files(); }
    /** Step 10: presence service, or null without real accounts. */
    public labnet.presence.PresenceService presence() { return room.presence(); }
    /** Step 10: a shorter heartbeat timeout (the checks use about a second). */
    public void heartbeatTimeout(long millis) { room.heartbeatTimeout(millis); }

    /** Reads server settings from args and starts the server in the selected deployment mode. */
    public static void main(String[] args) throws Exception {
        var opts = new Options(args);
        boolean deploy = "true".equals(opts.get("public", "false"));
        SSLContext deploymentTls = null;
        InetAddress bind = null;
        if (deploy) {
            if (DbConfig.fromEnvironment(DbConfig.SERVER).isEmpty()) throw new IllegalStateException("Public mode requires PMS_DB_URL");
            String key = System.getenv("PMS_TLS_KEYSTORE"), secret = System.getenv("PMS_TLS_PASSWORD");
            if (key == null || secret == null || secret.isBlank()) throw new IllegalStateException("Set PMS_TLS_KEYSTORE and PMS_TLS_PASSWORD");
            if (Path.of(key).toAbsolutePath().normalize().startsWith(Path.of(".local","tls").toAbsolutePath().normalize()))
                throw new IllegalArgumentException("Do not use the classroom TLS store in public mode");
            deploymentTls = labnet.tls.DeploymentTls.server(Path.of(key),secret.toCharArray());
            bind = InetAddress.getByName(opts.get("bind", "127.0.0.1"));
        }
        ChatStore store;
        try {
            store = openStore();
        } catch (Exception failure) {
            // No fallback to memory: the history would then be lost without anyone noticing.
            String where = DbConfig.fromEnvironment(DbConfig.SERVER).map(DbConfig::safeUrl).orElse("PostgreSQL");
            ConsoleIO.line("Storage: cannot open " + where + ": " + failure.getMessage());
            ConsoleIO.line("The server did not start. Check PMS_DB_URL, PMS_DB_USER and PMS_DB_PASSWORD (docs/DATABASE.md).");
            System.exit(1);
            return;
        }
        try (var server = new ChatServer(opts.number("port", 9000, 0, 65535), opts.number("udp-port", 9001, 0, 65535), store, store instanceof PostgresChatStore, FileService.defaultDirectory(), bind, deploymentTls)) {
            ConsoleIO.line("ChatServer ready | TLS " + (deploy ? bind.getHostAddress() : "localhost") + ":" + server.port() + " | UDP demo " + server.udpPort());
            ConsoleIO.line("Storage: " + server.storage());
            if(store instanceof PostgresChatStore && "true".equals(opts.get("calls","true"))) {
                server.room.enableCalls(deploy?bind:InetAddress.getLoopbackAddress(),opts.number("media-port",9002,0,65535));
                ConsoleIO.line("Secure media relay: UDP "+server.room.mediaPort());
            }
            if (deploy) {
                // No stdin dependency: service managers may close stdin. Shutdown hook closes resources.
                Thread shutdown = new Thread(() -> { try { server.close(); } catch (Exception ex) { System.err.println("Shutdown failed: " + ex.getClass().getSimpleName()); } });
                Runtime.getRuntime().addShutdownHook(shutdown);
                try { server.loop.join(); } finally { try { Runtime.getRuntime().removeShutdownHook(shutdown); } catch (IllegalStateException ignored) {} }
                return;
            }
            var in = ConsoleIO.input();
            for (String line; (line = in.readLine()) != null && !line.equals("/quit");) {
                try { ConsoleIO.line(server.console(line)); }
                catch (Exception failure) { ConsoleIO.line("Error: " + failure.getMessage()); }
            }
        }
    }
}
