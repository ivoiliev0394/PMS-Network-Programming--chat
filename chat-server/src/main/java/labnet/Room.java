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
        private boolean authenticating;
        private volatile boolean resumeIssued;
        private byte[] resumeDigest; // guarded by Room monitor; never stored as raw secret
        private UUID callDevice=UUID.randomUUID();
        private volatile boolean resumed; // a resumed session may not mint another credential // guarded by Room monitor
        private int authFailures;
        private volatile boolean retired;
        /** Reports whether this peer has been retired from the room. */
        public boolean retired(){return retired;}
        private String retireReason; // guarded by Room monitor
        private UUID session;            // guarded by the Room monitor
        private volatile boolean json;   // after HELLO: MESSAGE events as EVENT_JSON instead of binary EVENT
        private boolean present;         // guarded by the Room monitor; Step 10: announced to PresenceService
        private volatile long lastHeard = System.nanoTime();
        private long lastActivity;
        private long activityChat;
        /** Queues frame and returns a future reporting whether the write succeeded. */
        public abstract CompletableFuture<Boolean> send(Frame frame);
        /** Closes this peer's transport and initiates session cleanup. */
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
    private final labnet.security.LoginLimiter registrationLimiter = new labnet.security.LoginLimiter(3, 10);
    private final Map<String,LinkedHashSet<Peer>> members=new TreeMap<>();
    private final Map<String,Peer> activeResumeDigests=new HashMap<>();
    private volatile boolean multipleDevices;
    /** Opt in before any client connects; preserves the existing demo/single-session behavior otherwise. */
    public synchronized void enableMultipleDevices(){if(!realAccounts||!connected.isEmpty())throw new IllegalStateException("Enable multi-device before connecting");multipleDevices=true;}
    /** Claims digest for peer unless a different active peer already holds it. */
    private boolean claimDigest(Peer peer,byte[] digest){
        String key=HexFormat.of().formatHex(digest);Peer active=activeResumeDigests.get(key);if(active!=null&&active!=peer)return false;
        releaseDigest(peer);activeResumeDigests.put(key,peer);peer.resumeDigest=digest.clone();return true;
    }
    /** Removes the peer's resume claim and clears its local digest bytes. */
    private void releaseDigest(Peer peer){if(peer.resumeDigest!=null){activeResumeDigests.remove(HexFormat.of().formatHex(peer.resumeDigest),peer);Arrays.fill(peer.resumeDigest,(byte)0);peer.resumeDigest=null;}}
    private final Map<String, byte[]> tokens;
    private final Set<Peer> connected = new HashSet<>();
    private final LongAdder requests = new LongAdder(), errors = new LongAdder(), rejected = new LongAdder(),
            heartbeatTimeouts = new LongAdder();
    private final Map<String,LongAdder> errorCodes=new TreeMap<>();
    private volatile long heartbeatTimeoutMs = HEARTBEAT_TIMEOUT_MS;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64));
    private final StoreGateway store;
    private volatile boolean stopping;
    private volatile boolean publicMode;
    /** Enables deployment restrictions on diagnostic commands and registration attempts. */
    public void publicMode(){publicMode=true;}
    private final boolean realAccounts;
    private final labnet.store.PostgresChatStore accountStore;
    private final FileService files;   // Step 9: only with real accounts (PostgreSQL)
    private volatile labnet.calls.CallService calls;
    private final java.util.concurrent.atomic.AtomicBoolean callTickPending=new java.util.concurrent.atomic.AtomicBoolean();
    private final labnet.presence.PresenceService presence;   // Step 10: only with real accounts

    /** Creates a demo room with the supplied authentication tokens and in-memory storage. */
    public Room(Map<String, byte[]> tokens) {
        this(tokens, new StoreGateway(new MemoryChatStore()));
    }
    /** Creates a token-based room backed by the supplied store gateway. */
    public Room(Map<String, byte[]> tokens, StoreGateway store) {
        this(tokens, store, null);
    }
    /** Initializes tokens and store, selecting default upload storage when accountStore is available. */
    public Room(Map<String, byte[]> tokens, StoreGateway store, labnet.store.PostgresChatStore accountStore) {
        this(tokens, store, accountStore, accountStore == null ? null : FileService.defaultDirectory());
    }
    /** Builds a room with demo tokens, the store gateway and optional account database. A null filesDir disables
     * uploads. */
    public Room(Map<String, byte[]> tokens, StoreGateway store, labnet.store.PostgresChatStore accountStore, Path filesDir) {
        this.accountStore = accountStore;
        this.realAccounts = accountStore != null;
        this.tokens = new ConcurrentHashMap<>(tokens);
        this.store = store;
        this.files = accountStore == null || filesDir == null ? null : new FileService(filesDir, store, accountStore);
        this.presence = accountStore == null ? null : new labnet.presence.PresenceService(store, accountStore, this::devices);
        JsonCodec.encode(JsonCodec.object("READY"));   // load Jackson now, not inside the first message (~0.3 s)
    }
    /** Starts the call relay on the requested bind address and port for registered accounts. */
    public void enableCalls(java.net.InetAddress bind,int port)throws IOException {
        if(!realAccounts || calls!=null)throw new IllegalStateException("Calls require a real database and a single relay");
        calls=new labnet.calls.CallService(accountStore,new labnet.calls.SecureMediaRelay(bind,port),this::callEvent);
    }
    /** Returns the relay port or minus one when calling is disabled. */
    public int mediaPort(){return calls==null?-1:calls.port();}
    /** Encodes a signaling event and routes it to the user's connected devices. */
    private void callEvent(String user,ObjectNode event){sendUser(user,new Frame(EVENT_JSON,0,JsonCodec.encode(event)));}
    /** Checks whether peer is still registered under its current username. */
    private synchronized boolean current(Peer peer){return !peer.retired&&peer.name!=null&&members.getOrDefault(peer.name,new LinkedHashSet<>()).contains(peer);}
    /** Returns the gateway used for asynchronous storage operations. */
    public StoreGateway store() { return store; }
    /** Returns the file service, or null when attachment handling is disabled. */
    public FileService files() { return files; }
    /** Associates a demo authentication token with name. */
    public void provision(String name, byte[] token) { tokens.put(name, token); }
    /** Tracks peer as a connected transport before login. */
    public synchronized void enter(Peer peer) { connected.add(peer); }
    /** Increments the count of rejected connections. */
    public void rejected() { rejected.increment(); }
    /** Summarizes current connections, signed-in accounts and request statistics. */
    public synchronized String stats() {
        return "active=" + connected.size() + ";loggedIn=" + members.values().stream().mapToInt(Set::size).sum()+ ";requests=" + requests.sum()
                + ";errors=" + errors.sum() + ";errorCodes=" + errorSummary() + ";rejected=" + rejected.sum() + ";workQueued=" + workers.getQueue().size()
                + ";" + store.stats() + (files == null ? "" : ";uploads=" + files.activeUploads())
                + (presence == null ? "" : ";live=" + presence.liveCount()) + ";heartbeatTimeouts=" + heartbeatTimeouts.sum() + ";accounts=" + members.size();
    }
    /** The server is shutting down: sessions closed from now on end with reason SERVER_STOP. */
    public void stopping() { stopping = true; }
    /** Shuts down room services, background workers and storage resources. */
    public void close() {
        if(calls!=null)calls.close();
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

    /** Closes protocol version two sessions that sent no frame within the heartbeat timeout. The server loop
     * checks about once per second. */
    public void checkHeartbeats() {
        if(calls!=null && callTickPending.compareAndSet(false,true))store.write(s->{calls.tick();return null;}).whenComplete((v,e)->callTickPending.set(false));
        long now = System.nanoTime(), limit = TimeUnit.MILLISECONDS.toNanos(heartbeatTimeoutMs);
        var silent = new ArrayList<Peer>();
        synchronized (this) { for (Peer peer : connected) if (peer.json && now - peer.lastHeard > limit) silent.add(peer); }
        for (Peer peer : silent) {
            heartbeatTimeouts.increment();
            leave(peer, "HEARTBEAT_TIMEOUT");
            peer.close();
        }
    }

    /** Returns the presence service when registered accounts are enabled, otherwise null. */
    public labnet.presence.PresenceService presence() { return presence; }

    /** Removes peer using the appropriate server-stop or disconnect reason. */
    public void leave(Peer peer) { leave(peer, stopping ? "SERVER_STOP" : "DISCONNECTED"); }
    /** Retires peer, updates membership and schedules persistent session cleanup with reason. */
    private void leave(Peer peer, String reason) {
        UUID session;
        synchronized (this) {
            connected.remove(peer);
            if (!peer.retired) peer.retireReason = reason;
            peer.retired = true;
            if(peer.name!=null){var devices=members.get(peer.name);if(devices!=null){devices.remove(peer);if(devices.isEmpty())members.remove(peer.name);}}
            releaseDigest(peer);
            session = peer.session;
            peer.session = null;
            // Step 10: inside the monitor, so a new login of the same name is announced only after this.
            // disconnected() only queues a store write; it never waits.
            if(peer.present&&presence!=null&&devices(peer.name).stream().noneMatch(p->p.present))presence.disconnected(peer.name);
            peer.present = false;
        }
        // Only a committed open is published here; cleanup is idempotent and retried independently.
        if (session != null) store.endSession(session, reason);
        if(calls!=null&&peer.name!=null)calls.markDisconnected(peer.name,peer.callDevice);
        if (files != null) files.disconnected(peer);   // its unfinished uploads are cancelled
    }
    /** Step 10: after HELLO the session is live for PresenceService, once, unless it already ended. */
    private synchronized void announce(Peer peer) {
        if (presence == null || peer.retired || peer.present || peer.name == null) return;
        boolean already=devices(peer.name).stream().anyMatch(p->p.present);peer.present=true;
        if(!already)presence.connected(peer.name);   // only queues a store write
    }
    /** Registers peer under name after identity and device-limit checks, returning null on success. */
    private synchronized String login(Peer peer, String name) {
        if (peer.retired) return "SESSION_CLOSED";
        if (!validName(name)) return "BAD_PAYLOAD";
        if (peer.name != null) return "ALREADY_LOGGED_IN";
        if (peer.principal != null && !peer.principal.equals(name)) return "FORBIDDEN";
        if("server".equals(name)||(!multipleDevices&&members.containsKey(name)))return "NAME_IN_USE";
        var devices=members.computeIfAbsent(name,k->new LinkedHashSet<>());if(devices.size()>=4)return "SESSION_LIMIT";
        devices.add(peer);
        peer.name = name;
        return null;
    }
    /** Returns the signed-in usernames separated by newlines. */
    synchronized String users(){return String.join("\n",members.keySet());}
    /** Summarizes connected devices for each signed-in account. */
    synchronized String deviceSummary(){return members.entrySet().stream().map(e->e.getKey()+"  devices="+e.getValue().size()).collect(java.util.stream.Collectors.joining("\n"));}
    /** Snapshots all logged-in peers across accounts and devices. */
    private synchronized List<Peer> snapshot(){return members.values().stream().flatMap(Set::stream).toList();}
    /** Returns a stable list of the current devices for name. */
    private synchronized List<Peer> devices(String name){return List.copyOf(members.getOrDefault(name,new LinkedHashSet<>()));}
    /** Finds the first connected device for name or returns null. */
    private synchronized Peer lookup(String name){return devices(name).stream().findFirst().orElse(null);}
    /** Sends event to the active JSON-capable devices registered under name. */
    private void sendUser(String name,Frame event){for(Peer target:devices(name))if(target.json&&!target.retired)target.send(event);}
    /** Local operator only: revoke all account resume tokens before disconnecting its current devices. */
    CompletableFuture<String> disconnectAccount(String name){
        if(!realAccounts||!validName(name))return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid account"));
        return store.write(s->{accountStore.revokeResume(name);return null;}).thenApply(ignored->{
            var peers=devices(name);for(Peer peer:peers){leave(peer,"ADMIN_DISCONNECT");peer.close();}return "Disconnected "+peers.size()+" device(s); resume tokens revoked";
        });
    }

    /** Checks message byte length and validates the decoded chat text. */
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
    /** Stores the author's message and distributes it to the room, treating server notices specially. */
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

    /** Combines the write futures into delivered and failed counts. */
    private static CompletableFuture<String> receipt(List<CompletableFuture<Boolean>> writes) {
        return CompletableFuture.allOf(writes.toArray(CompletableFuture[]::new)).thenApply(done -> {
            long delivered = writes.stream().filter(CompletableFuture::join).count();
            return "delivered=" + delivered + ";failed=" + (writes.size() - delivered);
        });
    }

    /** Encodes a stored message as a legacy binary chat event. */
    private static Frame binaryEvent(ChatMessage message) {
        String author = message.sender() == null ? "server" : message.sender();
        return new Frame(EVENT, 0, new Named(author, bytes(message.content())).pack());
    }

    /** Wraps a stored message in a JSON event for protocol version two. */
    private static Frame messageEvent(ChatMessage message) {
        ObjectNode event = JsonCodec.object("MESSAGE");
        event.set("message", JsonCodec.tree(message));
        return new Frame(EVENT_JSON, 0, JsonCodec.encode(event));
    }

    // Each transport dispatches requests serially per peer. NIO completes writes on its selector thread.
    /** Dispatches a request from peer and correlates the response with its frame ID. */
    public CompletableFuture<Boolean> handle(Peer peer, Frame request) {
        requests.increment();
        long id = request.id();
        int type = request.type();
        byte[] body = request.body();
        try {
            if (type == QUIT && body.length == 0) {
                if(realAccounts && peer.name!=null && (peer.resumed||peer.resumeIssued)) {
                    String user=peer.name;byte[] digest; synchronized(this){digest=peer.resumeDigest==null?null:peer.resumeDigest.clone();}
                    return store.write(s -> {if(!multipleDevices)accountStore.revokeResume(user);else if(digest!=null)accountStore.revokeResume(user,digest);return null;})
                        .handle((v,failure) -> { leave(peer,"QUIT"); return (failure==null ? peer.send(new Frame(OK,id,EMPTY)) : error(peer,id,codeOf(failure))); })
                        .thenCompose(Function.identity()).whenComplete((ok,ex)->peer.close());
                }
                leave(peer, "QUIT");
                return peer.send(new Frame(OK, id, EMPTY)).whenComplete((ok, ex) -> peer.close());
            }
            if (type == PING && body.length == 0) return peer.send(new Frame(OK, id, EMPTY));
            if (type == QUIT || type == PING) return error(peer, id, "BAD_PAYLOAD");
            if(type==RESUME_AUTH) return realAccounts ? resume(peer,id,body) : error(peer,id,"BAD_TYPE");
            if (type == REGISTER || type == PASSWORD_AUTH) {
                if (!realAccounts) return error(peer, id, "BAD_TYPE");
                return passwordOperation(peer, id, body, type == REGISTER);
            }
            if (type == AUTH) return realAccounts ? error(peer, id, "PASSWORD_REQUIRED") : authenticate(peer, id, body);
            if (peer.principal == null) return error(peer, id, "AUTH_REQUIRED");
            if(publicMode && (type==ECHO||type==STATS||type==WORK))return error(peer,id,"FORBIDDEN");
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

    /** Stores text from the sender for recipient and queues it for the target. Protocol version two also echoes
     * the stored ID and chat to the sender. */
    private CompletableFuture<Boolean> sendPrivate(Peer from, Peer target, String recipient, String text) {
        String sender = from.name;
        return store.write(s -> {
            ChatMessage saved = s.savePrivateMessage(sender, recipient, text);
            if (from.json && from != target) from.send(messageEvent(saved));
            return target.send(target.json ? messageEvent(saved) : binaryEvent(saved));
        }).thenCompose(Function.identity());
    }

    /** Sends peer one response for id using the task result and reply function, or a store error code on failure. */
    private <T> CompletableFuture<Boolean> replyAfter(Peer peer, long id, CompletableFuture<T> task,
                                                      Function<T, CompletableFuture<Boolean>> reply) {
        return task.handle((value, failure) -> failure == null ? reply.apply(value) : error(peer, id, codeOf(failure)))
                .thenCompose(Function.identity());
    }

    /** Unwraps a failed operation and selects the corresponding protocol error code. */
    private static String codeOf(Throwable failure) {
        Throwable cause = failure;
        while (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
        return cause instanceof StoreGateway.StoreException stored ? stored.code() : "FAILED";
    }

    /** Decodes a previously validated byte array as UTF-8. */
    private static String utf8(byte[] valid) {
        try { return text(valid); }
        catch (CharacterCodingException impossible) { throw new IllegalArgumentException(impossible); }   // validMessage checked it
    }

    // Protocol v2 (docs/PROTOCOL.md): a JSON object with a type; replies are DATA with a JSON object.
    /** Parses the JSON body from peer and routes the operation under request id. */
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
                if(calls!=null)reply.put("mediaPort",calls.port());
                reply.put("heartbeatTimeoutMs", heartbeatTimeoutMs);   // Step 10: the client pings well before this
                var sent = peer.send(new Frame(DATA, id, JsonCodec.encode(reply)));
                announce(peer);
                return sent;
            }
            case "RESUME_TOKEN" -> {
                if(!realAccounts || !peer.json || peer.resumed || !JsonCodec.onlyFields(request,Set.of("type")))return error(peer,id,"FORBIDDEN");
                byte[] secret=labnet.tls.ResumeSecret.generate();
                byte[] hash=labnet.tls.ResumeSecret.digest(secret);
                String encoded=labnet.tls.ResumeSecret.encode(secret);Arrays.fill(secret,(byte)0);
                return replyAfter(peer,id,store.write(s -> {if(!current(peer))throw new labnet.db.ConversationRepository.Rejected("SESSION_CLOSED");byte[] previous; synchronized(this){previous=peer.resumeDigest==null?null:peer.resumeDigest.clone();}
                        accountStore.issueResume(peer.name,hash,previous,multipleDevices);
                        synchronized(this){if(!peer.retired){if(!claimDigest(peer,hash))throw new labnet.db.ConversationRepository.Rejected("AUTH_STATE");peer.resumeIssued=true;}}
                        return encoded;}),
                    value->peer.send(new Frame(DATA,id,JsonCodec.encode(JsonCodec.object("RESUME_TOKEN").put("token",value)))));
            }
            case "CALL_START", "CALL_JOIN", "CALL_LEAVE", "CALL_END", "CALL_RECORD_REQUEST", "CALL_RECORD_CONSENT", "CALL_RECORD_STOP" -> {
                if(calls==null || !peer.json)return error(peer,id,"BAD_TYPE");
                return replyAfter(peer,id,store.write(s->{if(!current(peer))throw new labnet.db.ConversationRepository.Rejected("SESSION_CLOSED");var result=calls.operation(peer.name,peer.callDevice,request);if(!current(peer))calls.markDisconnected(peer.name,peer.callDevice);return result;}),
                    value->peer.send(new Frame(DATA,id,JsonCodec.encode(value))));
            }
            case "PRESENCE_SET", "STATUS_SET", "STATUS_CLEAR", "PRESENCE_LIST" -> {   // Step 10, see PresenceService
                if (presence == null || !peer.json) return error(peer, id, "BAD_TYPE");
                return presence.json(peer, id, request);
            }
            case "PENDING_HISTORY" -> {
                var after=request.get("afterMessageId");
                if(!realAccounts || !peer.json || !JsonCodec.onlyFields(request,Set.of("type","afterMessageId"))
                    || after==null || !after.isIntegralNumber() || !after.canConvertToLong() || after.longValue()<0)return error(peer,id,"BAD_PAYLOAD");
                return replyAfter(peer,id,store.read(s->accountStore.pendingHistory(peer.name,after.longValue(),50)),page->{
                    var data=JsonCodec.object("HISTORY_PAGE");var keep=new ArrayList<ChatMessage>();int budget=MAX_JSON_REPLY-200;
                    for(var message:page.messages()){int size=JsonCodec.encode(message).length+1;if(size>budget)break;keep.add(message);budget-=size;}
                    if(keep.isEmpty()&&!page.messages().isEmpty())return error(peer,id,"RESULT_TOO_LARGE");
                    data.set("messages",JsonCodec.tree(keep));data.put("hasMore",page.hasMore()||keep.size()<page.messages().size());
                    return peer.send(new Frame(DATA,id,JsonCodec.encode(data)));
                });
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
            case "FILE_UPLOAD_START", "FILE_UPLOAD_RESUME", "FILE_UPLOAD_FINISH", "FILE_UPLOAD_CANCEL", "FILE_DOWNLOAD_OPEN" -> {
                if (files == null || !peer.json) return error(peer, id, "BAD_TYPE");
                return files.json(peer, id, request);
            }
            default -> {
                if (!realAccounts || !peer.json) return error(peer,id,"BAD_TYPE");
                if("CHAT_ACTIVITY".equals(request.path("type").asText())){
                    long now=System.nanoTime();boolean stop="STOP".equals(request.path("activity").asText());
                    synchronized(this){
                        // A single STOP may follow a just-sent activity immediately; other requests stay rate limited.
                        long chat=request.path("chatId").asLong();
                        if(!(stop&&chat>0&&peer.activityChat==chat)&&now-peer.lastActivity<500_000_000L)return error(peer,id,"BUSY");
                        peer.lastActivity=now;peer.activityChat=stop?0:chat;
                    }
                }
                return replyAfter(peer,id,store.write(s -> {
                    var result = accountStore.conversation(peer.name, request);
                    if(calls!=null&&!result.replayed())try{calls.permissionChanged(peer.name,request);}catch(java.sql.SQLException ex){System.err.println("Call cleanup: "+ex.getSQLState());}
                    if (result.message() != null) {
                        Frame event = messageEvent(result.message());
                        for (String recipient : result.recipients()) {
                            sendUser(recipient,event);
                        }
                    }
                    if (result.event()!=null) {
                        Frame event=new Frame(EVENT_JSON,0,JsonCodec.encode(result.event()));
                        for(String recipient:result.eventRecipients()) {
                            sendUser(recipient,event);
                        }
                    }
                    // Step 10: notifications, one recipient each, after the message they are about.
                    for (var directed : result.directed()) {
                        sendUser(directed.recipient(),new Frame(EVENT_JSON,0,JsonCodec.encode(directed.event())));
                    }
                    if(multipleDevices&&!result.replayed()&&labnet.protocol.OperationPolicy.durable(request.path("type").asText())){
                        Frame sync=new Frame(EVENT_JSON,0,JsonCodec.encode(JsonCodec.object("ACCOUNT_SYNC")));
                        for(Peer sibling:devices(peer.name))if(sibling!=peer&&sibling.json)sibling.send(sync);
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

    /** Checks the demo credentials in body and sends peer a reply for request id. */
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

    /** Validates the resume credential in body and claims it for peer under request id. */
    private CompletableFuture<Boolean> resume(Peer peer,long id,byte[] body) throws IOException {
        Named credential=Named.unpack(body);String user=credential.name();
        if(credential.value().length!=32)return error(peer,id,"BAD_PAYLOAD");
        byte[] hash=labnet.tls.ResumeSecret.digest(credential.value());Arrays.fill(credential.value(),(byte)0);Arrays.fill(body,(byte)0);
        synchronized(this) {
            if(peer.retired || peer.principal!=null || peer.authenticating)return error(peer,id,"AUTH_STATE");
            if((!multipleDevices&&members.containsKey(user))||activeResumeDigests.containsKey(HexFormat.of().formatHex(hash)))return error(peer,id,"NAME_IN_USE");
            if(++peer.authFailures>3 || !loginLimiter.allow(user,Objects.toString(peer.remoteIp,"unknown")))return error(peer,id,"AUTH_LIMIT");
            peer.authenticating=true;
        }
        return store.read(s -> accountStore.verifyResume(user,hash)).handle((valid,failure)-> {
            synchronized(this) {
                if(failure!=null || !Boolean.TRUE.equals(valid) || peer.retired)peer.authenticating=false;
                else if(claimDigest(peer,hash))peer.resumed=true;
                else {peer.authenticating=false;return error(peer,id,"NAME_IN_USE");}
            }
            if(failure!=null)return error(peer,id,codeOf(failure));
            if(!Boolean.TRUE.equals(valid))return error(peer,id,"AUTH_FAILED");
            return openAuthenticated(peer,id,user,true);
        }).thenCompose(Function.identity());
    }

    /** Processes peer's registration or login body off the selector thread and correlates the reply with id. */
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
            if ((!register || publicMode) && !(register ? registrationLimiter : loginLimiter).allow(user,Objects.toString(peer.remoteIp,"unknown"))) {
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

    /** Opens a stored session for user and peer, accounting for the authentication reservation and request id. */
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
    /** Reads a bounded delay from body and asynchronously echoes the remaining bytes to peer under id. */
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
    /** Formats the collected error counts by protocol code. */
    private synchronized String errorSummary(){
        return errorCodes.entrySet().stream().map(e->e.getKey()+":"+e.getValue().sum()).collect(java.util.stream.Collectors.joining(","));
    }
    /** Records code in the error counters and sends an error frame to peer for request id. */
    private CompletableFuture<Boolean> error(Peer peer, long id, String code) {
        synchronized(this){errors.increment();String key=code.matches("[A-Z_]{1,48}")&&(errorCodes.containsKey(code)||errorCodes.size()<64)?code:"OTHER";errorCodes.computeIfAbsent(key,k->new LongAdder()).increment();}
        return peer.send(new Frame(ERROR, id, bytes(code)));
    }
}
