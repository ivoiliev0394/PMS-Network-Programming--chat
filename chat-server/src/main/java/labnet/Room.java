package labnet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import labnet.files.FileService;
import labnet.protocol.ChatMessage;
import labnet.protocol.HistoryPage;
import labnet.protocol.JsonCodec;
import labnet.store.MemoryChatStore;
import labnet.store.StoreGateway;

import java.io.*;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.nio.ByteBuffer;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;

import static labnet.Frame.*;

public final class Room implements AutoCloseable {
    public abstract static class Peer implements AutoCloseable {
        public volatile String name;
        public String model;
        public volatile String remote;
        public volatile String remoteIp;
        private volatile String principal;
        private boolean authenticating; // guarded by Room monitor
        private int authFailures;
        private boolean retired;
        private String retireReason; // guarded by Room monitor
        private UUID session;            // guarded by the Room monitor
        private volatile boolean json;   // after HELLO: MESSAGE events as EVENT_JSON instead of binary EVENT
        private boolean present;         // guarded by the Room monitor; Step 10: announced to PresenceService
        private volatile long lastHeard = System.nanoTime();
        public abstract CompletableFuture<Boolean> send(Frame frame);
        public abstract void close();
        /** Protocol 2 (after HELLO): JSON events, and the heartbeat applies. */
        public boolean json() { return json; }
        /** Step 10: the transport received a frame from this peer (any frame counts as a heartbeat). */
        public void heard() { lastHeard = System.nanoTime(); }
    }

    /** Protocol v2 limits: a JSON reply stays well below the 65 528-byte body of a frame. */
    public static final int MAX_JSON_REPLY = 60_000, MAX_HISTORY = 100, DEFAULT_HISTORY = 50;
    /**
     * Step 10 heartbeat (NEP 4.1.22): a protocol-2 session that sends no frame for this long is closed with reason
     * HEARTBEAT_TIMEOUT. ChatService sends PING after 15 s without traffic, so three PINGs in a row must be lost.
     */
    public static final long HEARTBEAT_TIMEOUT_MS = 45_000;
    private static final Set<String> HELLO_FIELDS = Set.of("type", "protocol"),
            HISTORY_FIELDS = Set.of("type", "beforeMessageId", "limit");

    private final labnet.security.LoginLimiter loginLimiter = new labnet.security.LoginLimiter();
    private final Map<String, Peer> members = new TreeMap<>();
    private final Map<String, byte[]> tokens;
    private final Set<Peer> connected = new HashSet<>();
    private final LongAdder requests = new LongAdder(), errors = new LongAdder(), rejected = new LongAdder(),
            heartbeatTimeouts = new LongAdder();
    private volatile long heartbeatTimeoutMs = HEARTBEAT_TIMEOUT_MS;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64));
    private final StoreGateway store;
    private volatile boolean stopping;
    private final boolean realAccounts;
    private final labnet.store.PostgresChatStore accountStore;
    private final FileService files;   // Step 9: only with real accounts (PostgreSQL)
    private final labnet.presence.PresenceService presence;   // Step 10: only with real accounts

    public Room(Map<String, byte[]> tokens) {
        this(tokens, new StoreGateway(new MemoryChatStore()));
    }
    public Room(Map<String, byte[]> tokens, StoreGateway store) {
        this(tokens, store, null);
    }
    public Room(Map<String, byte[]> tokens, StoreGateway store, labnet.store.PostgresChatStore accountStore) {
        this(tokens, store, accountStore, accountStore == null ? null : FileService.defaultDirectory());
    }
    /** {@code filesDir}: where uploaded files are kept; null turns files off. */
    public Room(Map<String, byte[]> tokens, StoreGateway store, labnet.store.PostgresChatStore accountStore, Path filesDir) {
        this.accountStore = accountStore;
        this.realAccounts = accountStore != null;
        this.tokens = new ConcurrentHashMap<>(tokens);
        this.store = store;
        this.files = accountStore == null || filesDir == null ? null : new FileService(filesDir, store, accountStore);
        this.presence = accountStore == null ? null : new labnet.presence.PresenceService(store, accountStore, this::lookup);
        JsonCodec.encode(JsonCodec.object("READY"));   // load Jackson now, not inside the first message (~0.3 s)
    }
    public StoreGateway store() { return store; }
    /** Null in demo (memory) mode. */
    public FileService files() { return files; }
    public void provision(String name, byte[] token) { tokens.put(name, token); }
    public synchronized void enter(Peer peer) { connected.add(peer); }
    public void rejected() { rejected.increment(); }
    public synchronized String stats() {
        return "active=" + connected.size() + ";loggedIn=" + members.size() + ";requests=" + requests.sum()
                + ";errors=" + errors.sum() + ";rejected=" + rejected.sum() + ";workQueued=" + workers.getQueue().size()
                + ";" + store.stats() + (files == null ? "" : ";uploads=" + files.activeUploads())
                + (presence == null ? "" : ";live=" + presence.liveCount()) + ";heartbeatTimeouts=" + heartbeatTimeouts.sum();
    }
    /** The server is shutting down: sessions closed from now on end with reason SERVER_STOP. */
    public void stopping() { stopping = true; }
    public void close() {
        if (files != null) files.close();   // before the store: no disk task is left to write to it
        if (presence != null) presence.close();
        workers.shutdownNow();
        store.close();
    }

    /** Step 10: a shorter heartbeat timeout for the checks; 0.1 s to 10 min. */
    public void heartbeatTimeout(long millis) {
        if (millis < 100 || millis > 600_000) throw new IllegalArgumentException("Heartbeat timeout must be 100..600000 ms");
        heartbeatTimeoutMs = millis;
    }

    /**
     * Step 10: closes every protocol-2 session that sent no frame within the heartbeat timeout (a half-open
     * connection: the other side is gone but no FIN or RST arrived). Called about once a second by the server loop.
     */
    public void checkHeartbeats() {
        long now = System.nanoTime(), limit = TimeUnit.MILLISECONDS.toNanos(heartbeatTimeoutMs);
        var silent = new ArrayList<Peer>();
        synchronized (this) { for (Peer peer : connected) if (peer.json && now - peer.lastHeard > limit) silent.add(peer); }
        for (Peer peer : silent) {
            heartbeatTimeouts.increment();
            leave(peer, "HEARTBEAT_TIMEOUT");
            peer.close();
        }
    }

    /** Step 10: null without real accounts. */
    public labnet.presence.PresenceService presence() { return presence; }

    public void leave(Peer peer) { leave(peer, stopping ? "SERVER_STOP" : "DISCONNECTED"); }
    private void leave(Peer peer, String reason) {
        UUID session;
        synchronized (this) {
            connected.remove(peer);
            if (!peer.retired) peer.retireReason = reason;
            peer.retired = true;
            if (peer.name != null) members.remove(peer.name, peer);
            session = peer.session;
            peer.session = null;
            // Step 10: inside the monitor, so a new login of the same name is announced only after this.
            // disconnected() only queues a store write; it never waits.
            if (peer.present && presence != null) presence.disconnected(peer.name);
            peer.present = false;
        }
        // Only a committed open is published here; cleanup is idempotent and retried independently.
        if (session != null) store.endSession(session, reason);
        if (files != null) files.disconnected(peer);   // its unfinished uploads are cancelled
    }
    /** Step 10: after HELLO the session is live for PresenceService, once, unless it already ended. */
    private synchronized void announce(Peer peer) {
        if (presence == null || peer.retired || peer.present || peer.name == null) return;
        peer.present = true;
        presence.connected(peer.name);   // only queues a store write
    }
    private synchronized String login(Peer peer, String name) {
        if (peer.retired) return "SESSION_CLOSED";
        if (!validName(name)) return "BAD_PAYLOAD";
        if (peer.name != null) return "ALREADY_LOGGED_IN";
        if (peer.principal != null && !peer.principal.equals(name)) return "FORBIDDEN";
        if ("server".equals(name) || members.containsKey(name)) return "NAME_IN_USE";
        members.put(name, peer);
        peer.name = name;
        return null;
    }
    private synchronized String users() { return String.join("\n", members.keySet()); }
    private synchronized List<Peer> snapshot() { return List.copyOf(members.values()); }
    private synchronized Peer lookup(String name) { return members.get(name); }

    public static boolean validMessage(byte[] message) {
        if (message.length == 0 || message.length > 4096) return false;
        try { text(message); return true; }
        catch (IOException invalid) { return false; }
    }

    /** Console messages: stored as SYSTEM messages and delivered with author "server". */
    public CompletableFuture<String> publish(String author, byte[] message) {
        if (!validMessage(message)) return CompletableFuture.completedFuture("BAD_PAYLOAD");
        return broadcast(author, message).exceptionally(Room::codeOf);
    }

    // Lab 3: store first, then deliver. The single writer stores and queues the events, so every
    // recipient sees the messages in id order. The writer never waits for a socket.
    private CompletableFuture<String> broadcast(String author, byte[] message) {
        String text = utf8(message);
        String sender = "server".equals(author) ? null : author;
        return store.write(s -> {
            ChatMessage saved = s.saveGroupMessage(sender, text);
            var writes = new ArrayList<CompletableFuture<Boolean>>();
            Frame binary = binaryEvent(saved), json = messageEvent(saved);
            for (Peer member : snapshot()) writes.add(member.send(member.json ? json : binary));
            return writes;
        }).thenCompose(Room::receipt);
    }

    private static CompletableFuture<String> receipt(List<CompletableFuture<Boolean>> writes) {
        return CompletableFuture.allOf(writes.toArray(CompletableFuture[]::new)).thenApply(done -> {
            long delivered = writes.stream().filter(CompletableFuture::join).count();
            return "delivered=" + delivered + ";failed=" + (writes.size() - delivered);
        });
    }

    private static Frame binaryEvent(ChatMessage message) {
        String author = message.sender() == null ? "server" : message.sender();
        return new Frame(EVENT, 0, new Named(author, bytes(message.content())).pack());
    }

    private static Frame messageEvent(ChatMessage message) {
        ObjectNode event = JsonCodec.object("MESSAGE");
        event.set("message", JsonCodec.tree(message));
        return new Frame(EVENT_JSON, 0, JsonCodec.encode(event));
    }

    // Each transport dispatches requests serially per peer. NIO completes writes on its selector thread.
    public CompletableFuture<Boolean> handle(Peer peer, Frame request) {
        requests.increment();
        long id = request.id();
        int type = request.type();
        byte[] body = request.body();
        try {
            if (type == QUIT && body.length == 0) {
                leave(peer, "QUIT");
                return peer.send(new Frame(OK, id, EMPTY)).whenComplete((ok, ex) -> peer.close());
            }
            if (type == PING && body.length == 0) return peer.send(new Frame(OK, id, EMPTY));
            if (type == QUIT || type == PING) return error(peer, id, "BAD_PAYLOAD");
            if (type == REGISTER || type == PASSWORD_AUTH) {
                if (!realAccounts) return error(peer, id, "BAD_TYPE");
                return passwordOperation(peer, id, body, type == REGISTER);
            }
            if (type == AUTH) return realAccounts ? error(peer, id, "PASSWORD_REQUIRED") : authenticate(peer, id, body);
            if (peer.principal == null) return error(peer, id, "AUTH_REQUIRED");
            if (type == ECHO) return peer.send(new Frame(DATA, id, body));
            if (type == LOGIN) {
                String problem = login(peer, text(body));
                return problem == null ? peer.send(new Frame(OK, id, EMPTY)) : error(peer, id, problem);
            }
            if (type == FILE_PART || type == FILE_CHUNK) {   // Step 9: binary frames, see FileService
                if (peer.name == null) return error(peer, id, "NOT_LOGGED_IN");
                if (files == null || !peer.json) return error(peer, id, "BAD_TYPE");
                return type == FILE_PART ? files.part(peer, id, body) : files.chunk(peer, id, body);
            }
            if (type != USERS && type != BROADCAST && type != SEND && type != STATS && type != WORK && type != JSON)
                return error(peer, id, "BAD_TYPE");
            if (peer.name == null) return error(peer, id, "NOT_LOGGED_IN");
            if (realAccounts && (type == SEND || type == BROADCAST || type == USERS))
                return error(peer, id, "USE_REAL_CHAT_PROTOCOL");
            if (type == USERS)
                return body.length == 0 ? peer.send(new Frame(DATA, id, bytes(users()))) : error(peer, id, "BAD_PAYLOAD");
            if (type == STATS)
                return body.length == 0 ? peer.send(new Frame(DATA, id, bytes(stats() + ";model=" + peer.model))) : error(peer, id, "BAD_PAYLOAD");
            if (type == WORK) return work(peer, id, body);
            if (type == JSON) return json(peer, id, body);
            if (type == SEND) {
                Named to = Named.unpack(body);
                if (!validMessage(to.value())) return error(peer, id, "BAD_PAYLOAD");
                Peer target = lookup(to.name());
                if (target == null) return error(peer, id, "NO_SUCH_USER");
                return replyAfter(peer, id, sendPrivate(peer, target, to.name(), utf8(to.value())),
                        ok -> ok ? peer.send(new Frame(OK, id, EMPTY)) : error(peer, id, "SLOW_RECIPIENT"));
            }
            if (!validMessage(body)) return error(peer, id, "BAD_PAYLOAD");
            return replyAfter(peer, id, broadcast(peer.name, body), counts -> peer.send(new Frame(DATA, id, bytes(counts))));
        } catch (IOException invalid) {
            return error(peer, id, "BAD_PAYLOAD");
        }
    }

    /** Stores the message, then queues the event; protocol-2 senders also get it, with id and chat. */
    private CompletableFuture<Boolean> sendPrivate(Peer from, Peer target, String recipient, String text) {
        String sender = from.name;
        return store.write(s -> {
            ChatMessage saved = s.savePrivateMessage(sender, recipient, text);
            if (from.json && from != target) from.send(messageEvent(saved));
            return target.send(target.json ? messageEvent(saved) : binaryEvent(saved));
        }).thenCompose(Function.identity());
    }

    /** Exactly one reply: the success reply, or ERROR BUSY / EXPIRED / FAILED from the store. */
    private <T> CompletableFuture<Boolean> replyAfter(Peer peer, long id, CompletableFuture<T> task,
                                                      Function<T, CompletableFuture<Boolean>> reply) {
        return task.handle((value, failure) -> failure == null ? reply.apply(value) : error(peer, id, codeOf(failure)))
                .thenCompose(Function.identity());
    }

    private static String codeOf(Throwable failure) {
        Throwable cause = failure;
        while (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
        return cause instanceof StoreGateway.StoreException stored ? stored.code() : "FAILED";
    }

    private static String utf8(byte[] valid) {
        try { return text(valid); }
        catch (CharacterCodingException impossible) { throw new IllegalArgumentException(impossible); }   // validMessage checked it
    }

    // Protocol v2 (docs/PROTOCOL.md): a JSON object with a type; replies are DATA with a JSON object.
    private CompletableFuture<Boolean> json(Peer peer, long id, byte[] body) {
        JsonNode request;
        try { request = JsonCodec.parse(body); }
        catch (IOException invalid) { return error(peer, id, "BAD_PAYLOAD"); }
        switch (request.get("type").asText()) {
            case "HELLO" -> {
                JsonNode protocol = request.get("protocol");
                if (!JsonCodec.onlyFields(request, HELLO_FIELDS) || protocol == null || !protocol.isInt() || protocol.intValue() != 2)
                    return error(peer, id, "BAD_PAYLOAD");
                peer.json = true;
                ObjectNode reply = JsonCodec.object("HELLO_OK").put("protocol", 2).put("user", peer.name)
                        .put("generalChatId", store.generalChatId()).put("serverTime", Instant.now().toString());
                if (files != null) files.describeLimits(reply);
                reply.put("heartbeatTimeoutMs", heartbeatTimeoutMs);   // Step 10: the client pings well before this
                var sent = peer.send(new Frame(DATA, id, JsonCodec.encode(reply)));
                announce(peer);
                return sent;
            }
            case "PRESENCE_SET", "STATUS_SET", "STATUS_CLEAR", "PRESENCE_LIST" -> {   // Step 10, see PresenceService
                if (presence == null || !peer.json) return error(peer, id, "BAD_TYPE");
                return presence.json(peer, id, request);
            }
            case "HISTORY" -> {
                JsonNode before = request.get("beforeMessageId"), limit = request.get("limit");
                if (!JsonCodec.onlyFields(request, HISTORY_FIELDS)
                        || (before != null && !(before.isIntegralNumber() && before.canConvertToLong() && before.longValue() > 0))
                        || (limit != null && !(limit.isInt() && limit.intValue() >= 1 && limit.intValue() <= MAX_HISTORY)))
                    return error(peer, id, "BAD_PAYLOAD");
                String user = peer.name;
                long beforeId = before == null ? Long.MAX_VALUE : before.longValue();
                int size = limit == null ? DEFAULT_HISTORY : limit.intValue();
                return replyAfter(peer, id, (realAccounts ? store.write(s -> accountStore.realHistory(user, beforeId, size)) : store.read(s -> s.history(user, beforeId, size))),
                        page -> peer.send(new Frame(DATA, id, historyReply(page))));
            }
            case "FILE_UPLOAD_START", "FILE_UPLOAD_FINISH", "FILE_UPLOAD_CANCEL", "FILE_DOWNLOAD_OPEN" -> {
                if (files == null || !peer.json) return error(peer, id, "BAD_TYPE");
                return files.json(peer, id, request);
            }
            default -> {
                if (!realAccounts || !peer.json) return error(peer,id,"BAD_TYPE");
                return replyAfter(peer,id,store.write(s -> {
                    var result = accountStore.conversation(peer.name, request);
                    if (result.message() != null) {
                        Frame event = messageEvent(result.message());
                        for (String recipient : result.recipients()) {
                            Peer target = lookup(recipient);
                            if (target != null && target.json) target.send(event);
                        }
                    }
                    if (result.event()!=null) {
                        Frame event=new Frame(EVENT_JSON,0,JsonCodec.encode(result.event()));
                        for(String recipient:result.eventRecipients()) {
                            Peer target=lookup(recipient); if(target!=null && target.json) target.send(event);
                        }
                    }
                    // Step 10: notifications, one recipient each, after the message they are about.
                    for (var directed : result.directed()) {
                        Peer target = lookup(directed.recipient());
                        if (target != null && target.json) target.send(new Frame(EVENT_JSON, 0, JsonCodec.encode(directed.event())));
                    }
                    return result.reply();
                }), result -> {
                    byte[] data=JsonCodec.encode(result);
                    return data.length <= MAX_JSON_REPLY ? peer.send(new Frame(DATA,id,data)) : error(peer,id,"RESULT_TOO_LARGE");
                });
            }
        }
    }

    /** Keeps the newest messages that fit in MAX_JSON_REPLY; whatever is cut is reported as hasMore. */
    static byte[] historyReply(HistoryPage page) {
        List<ChatMessage> messages = page.messages();
        int budget = MAX_JSON_REPLY, keep = 0;
        for (int i = messages.size() - 1; i >= 0; i--) {
            int size = JsonCodec.encode(messages.get(i)).length + 1;
            if (size > budget) break;
            budget -= size;
            keep++;
        }
        ObjectNode reply = JsonCodec.object("HISTORY_PAGE");
        reply.set("messages", JsonCodec.tree(messages.subList(messages.size() - keep, messages.size())));
        reply.put("hasMore", page.hasMore() || keep < messages.size());
        return JsonCodec.encode(reply);
    }

    private CompletableFuture<Boolean> authenticate(Peer peer, long id, byte[] body) throws IOException {
        if (peer.principal != null) return error(peer, id, "ALREADY_AUTHENTICATED");
        Named credential = Named.unpack(body);
        byte[] token = credential.value();
        if (token.length < 16 || token.length > 128) return error(peer, id, "BAD_PAYLOAD");
        text(token);
        byte[] expected = tokens.get(credential.name());
        if (expected == null || !MessageDigest.isEqual(expected, token)) {
            var result = error(peer, id, "AUTH_FAILED");
            if (++peer.authFailures >= 3) result.thenRun(peer::close);
            return result;
        }
        return openAuthenticated(peer, id, credential.name(), false);
    }

    private CompletableFuture<Boolean> passwordOperation(Peer peer, long id, byte[] body, boolean register) throws IOException {
        Named credential = Named.unpack(body);
        String user = credential.name();
        char[] password = text(credential.value()).toCharArray();
        Arrays.fill(credential.value(), (byte)0);
        Arrays.fill(body, (byte)0);
        if ("server".equals(user) || !labnet.security.PasswordHasher.valid(password)) {
            Arrays.fill(password, '\0');
            return error(peer, id, "PASSWORD_POLICY");
        }
        synchronized (this) {
            if (peer.retired || peer.principal != null || peer.authenticating) {
                Arrays.fill(password, '\0');
                return error(peer, id, "AUTH_STATE");
            }
            if (++peer.authFailures > 3) {
                Arrays.fill(password, '\0');
                return error(peer, id, "AUTH_LIMIT").whenComplete((ok, ex) -> peer.close());
            }
            if (!register && !loginLimiter.allow(user,Objects.toString(peer.remoteIp,"unknown"))) {
                Arrays.fill(password,'\0');
                return error(peer,id,"AUTH_LIMIT").whenComplete((ok,ex)->peer.close());
            }
            peer.authenticating = true;
        }
        // Expensive hashing is on bounded store readers, not the selector or serialized writer.
        return store.read(s -> register ? labnet.security.PasswordHasher.hash(password)
                : (labnet.security.PasswordHasher.verify(password, accountStore.passwordHash(user)) ? "OK" : "NO"))
            .whenComplete((v, ex) -> Arrays.fill(password, '\0'))
            .thenCompose(result -> {
                if (register) return store.write(s -> accountStore.registerAccount(user, result) ? "REGISTERED" : "NAME_IN_USE");
                return CompletableFuture.completedFuture(result);
            }).handle((result, failure) -> {
                synchronized (this) {
                    if (peer.retired) { peer.authenticating = false; return CompletableFuture.completedFuture(false); }
                    if (failure != null || register || !"OK".equals(result)) peer.authenticating = false;
                }
                if (failure != null) return error(peer, id, codeOf(failure));
                if (register) return "REGISTERED".equals(result) ? peer.send(new Frame(OK, id, EMPTY)) : error(peer, id, result);
                if (!"OK".equals(result)) return error(peer, id, "AUTH_FAILED");
                return openAuthenticated(peer, id, user, true);
            }).thenCompose(Function.identity());
    }

    private CompletableFuture<Boolean> openAuthenticated(Peer peer, long id, String user, boolean reservedAuth) {
        UUID session = UUID.randomUUID();
        String remote = peer.remote, transport = peer.model;
        synchronized (this) {
            if (peer.retired) return error(peer, id, "SESSION_CLOSED");
            if (peer.principal != null) return error(peer, id, "ALREADY_AUTHENTICATED");
            if (peer.authenticating && !reservedAuth) return error(peer, id, "AUTH_PENDING");
            if (!store.reserveSession()) { peer.authenticating = false; return error(peer, id, "BUSY"); }
            peer.authenticating = true;
        }
        // Do not authenticate until the session transaction commits. No JDBC on the selector.
        return store.write(s -> { s.openSession(session, user, remote, transport); return null; })
                .handle((ignored, failure) -> {
                    String reason;
                    synchronized (this) {
                        peer.authenticating = false;
                        reason = peer.retireReason;
                        if (failure == null && !peer.retired) {
                            peer.session = session;
                            peer.principal = user;
                        }
                    }
                    // Even a failed commit can have an unknown outcome; close by UUID, idempotently.
                    if (failure != null || reason != null) {
                        store.endSession(session, reason != null ? reason : "AUTH_FAILED");
                        if (reason != null) return CompletableFuture.completedFuture(false);
                        return error(peer, id, codeOf(failure));
                    }
                    return peer.send(new Frame(OK, id, EMPTY));
                }).thenCompose(Function.identity());
    }
    private CompletableFuture<Boolean> work(Peer peer, long id, byte[] body) {
        if (body.length < 4 || body.length > 4100) return error(peer, id, "BAD_PAYLOAD");
        int millis = ByteBuffer.wrap(body).getInt();
        if (millis < 0 || millis > 50) return error(peer, id, "BAD_PAYLOAD");
        try {
            return CompletableFuture.supplyAsync(() -> {
                try { Thread.sleep(millis); } catch (InterruptedException end) { Thread.currentThread().interrupt(); }
                return new Frame(DATA, id, Arrays.copyOfRange(body, 4, body.length));
            }, workers).thenCompose(peer::send);
        } catch (RejectedExecutionException full) {
            rejected();
            return error(peer, id, "BUSY");
        }
    }
    private CompletableFuture<Boolean> error(Peer peer, long id, String code) {
        errors.increment();
        return peer.send(new Frame(ERROR, id, bytes(code)));
    }
}
