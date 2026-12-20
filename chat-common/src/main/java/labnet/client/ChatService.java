package labnet.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import labnet.Frame;
import labnet.blocking.ChatConnection;
import labnet.protocol.ChatMessage;
import labnet.protocol.HistoryPage;
import labnet.protocol.JsonCodec;
import labnet.protocol.Notification;
import labnet.protocol.Presence;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static labnet.Frame.*;

/**
 * One account over one TLS connection, for a caller that must never block (a JavaFX UI).
 *
 * <p>The service is UI-agnostic: every listener call and every returned future completes on the
 * {@code callbacks} executor ({@code Platform::runLater} in JavaFX, a plain thread in tests).
 * It applies the course rules on the client side:
 * <ul>
 *   <li>bounded outbox (Labs 2 and 5): a full outbox is a local rejection, never a hidden backlog;</li>
 *   <li>at most four requests in flight (Lab 5): the fifth waits, the server never sees a fifth;</li>
 *   <li>only the expected reply type is accepted (Lab 1); anything else closes the connection;</li>
 *   <li>a reply timeout after the write is an unknown outcome (Labs 3 and 5): nothing is resent;</li>
 *   <li>QUIT only after all outstanding replies (Lab 5), then close.</li>
 * </ul>
 *
 * <p>After LOGIN it sends HELLO (protocol v2). A v2 server then sends stored messages as MESSAGE events
 * with ids, and {@link #history} pages back through the history; binary events are ignored, because the
 * history covers them. A protocol-1 server answers HELLO with ERROR, and the service keeps working with
 * binary events as in Step 3.
 */
public final class ChatService implements AutoCloseable {
    public enum State { DISCONNECTED, CONNECTING, ONLINE, FAILED }

    /** Called on the callbacks executor. Implementations must not block. */
    public interface Listener {
        /** Reports a connection state transition and its optional failure cause. */
        default void stateChanged(State state, Throwable cause) {}
        /** Protocol 1 only: a binary EVENT (author and text). */
        default void message(ChatConnection.Message message) {}
        /** Protocol 2: a stored message with its id, chat, sender and recipient. */
        default void chatMessage(ChatMessage message) {}
        /** Signals that the conversation list needs refreshing. */
        default void chatChanged() {}
        /** Requests reconciliation with changes made by another account session. */
        default void accountSync() {}
        /** Delivers a revised message to the local conversation view. */
        default void messageUpdated(ChatMessage message) {}
        /** Reports the user's typing or recording activity for chatId. */
        default void activity(long chatId,String user,String activity) {}
        /** Passes a call signaling event to the client. */
        default void callEvent(JsonNode event) {}
        /** Invalidates the cached group portrait for chatId. */
        default void groupPhotoChanged(long chatId) {}
        /** Reports the ID of a deleted message. */
        default void messageDeleted(long messageId) {}
        /** Reports a history clear for chatId through the supplied cutoff. */
        default void chatCleared(long chatId,long cutoff) {}
        /** Reports the new receipt state for messageId. */
        default void receiptChanged(long messageId,String state) {}
        /** Step 10: a PRESENCE event, for this user or for somebody this user may see. */
        default void presenceChanged(Presence presence) {}
        /** Delivers a notification with sound and visual flags already filtered by server preferences, chat muting
         * and presence. */
        default void notification(Notification notification, boolean sound, boolean visual) {}
    }

    /** The server answered with ERROR and this code (for example NO_SUCH_USER). */
    public static final class ServerError extends Exception {
        private final String code;
        /** Retains the server's rejection code as the exception message. */
        public ServerError(String code) { super(code); this.code = code; }
        /** Returns the original protocol error code. */
        public String code() { return code; }
    }

    /**
     * A write was attempted but no trustworthy reply came: a write failed, it timed out, or the connection ended first.
     * The server may or may not have run it.
     */
    public static final class UnknownOutcome extends Exception {
        /** Signals that the request's final outcome is unknown. */
        public UnknownOutcome() { super("UNKNOWN_OUTCOME"); }
        /** Preserves the underlying cause of an uncertain request outcome. */
        public UnknownOutcome(Throwable cause) { super("UNKNOWN_OUTCOME", cause); }
    }

    /** Refused on this side; nothing was written to the server. */
    public static final class LocalReject extends Exception {
        /** Describes why the client rejected an operation locally. */
        public LocalReject(String reason) { super(reason); }
    }

    /** The connection ended although this side did not ask for it. */
    public static final class ConnectionLost extends IOException {
        /** Signals loss of the current transport connection. */
        public ConnectionLost() { super("CONNECTION_LOST"); }
    }

    public static final int MAX_IN_FLIGHT = 4, OUTBOX = 32, MAX_TEXT = 4096, MAX_HISTORY = 100, MAX_EARLY_EVENTS = 1000;
    public static final long REPLY_TIMEOUT_MS = 10_000, QUIT_WAIT_MS = 3_000;
    /**
     * Step 10 heartbeat: after this long without sending anything, a protocol-2 connection sends PING (at most a
     * third of the server's heartbeatTimeoutMs from HELLO_OK). A PING without a reply within REPLY_TIMEOUT_MS
     * means the connection is dead: it is closed and the state becomes FAILED (CONNECTION_LOST).
     */
    public static final long HEARTBEAT_MS = 15_000;
    private static final int QUEUED = 0, SENT = 1, ABANDONED = 2;
    private static final String NOT_SENT = "Connection closed; request was not sent";

    private final String host, name;
    private final int port;
    private final Callable<SSLContext> tls;
    private final Callable<byte[]> token;
    private final boolean realAccount;
    private final Executor callbacks;
    private final Listener listener;
    private final ThreadPoolExecutor outbox;
    private final ScheduledThreadPoolExecutor timers;
    private final Semaphore inFlight = new Semaphore(MAX_IN_FLIGHT);
    private ChatConnection connection;          // guarded by this
    private State state = State.DISCONNECTED;   // guarded by this
    private boolean leaving, closed;            // guarded by this
    private volatile int protocol;              // of the current connection: 1 or 2, 0 when offline
    private volatile long generalChatId;
    private volatile long maxFileBytes;         // Step 9, from HELLO_OK; 0 = the server has no file support
    private volatile int filePartBytes;
    private volatile int mediaPort;
    /** File transfers share two of the four in-flight slots, so chat requests always find room. */
    final Semaphore fileSlots = new Semaphore(FileTransfer.MAX_FILE_REQUESTS);
    private volatile long lastSent = System.nanoTime();   // Step 10: last frame written, for the heartbeat
    private volatile long pingEveryMs = HEARTBEAT_MS;
    private final java.util.concurrent.atomic.AtomicBoolean pinging = new java.util.concurrent.atomic.AtomicBoolean();
    private boolean autoReconnect; // only the JavaFX client opts in; legacy tests retain their old lifecycle
    private byte[] resumeSecret;
    private int reconnectAttempts;
    private long connectionEpoch;
    private ScheduledFuture<?> reconnectTask;
    private ScheduledFuture<?> heartbeat;                 // guarded by this

    /**
     * Routes the events of one connection. Until the HELLO reply decides the protocol, binary events are
     * kept; with protocol 2 they are dropped (HISTORY and MESSAGE events cover them), with 1 delivered.
     */
    private final class Link {
        private int version;   // guarded by this; 0 until decided
        private final List<ChatConnection.Message> early = new ArrayList<>();

        /** Buffers an early binary message or delivers it when protocol version one is active. */
        synchronized void binary(ChatConnection.Message message) {
            if (version == 1) post(() -> listener.message(message));
            else if (version == 0 && early.size() < MAX_EARLY_EVENTS) early.add(message);
        }

        /** Sets protocolVersion and releases buffered binary messages only for version one. */
        synchronized void decide(int protocolVersion) {
            version = protocolVersion;
            if (protocolVersion == 1) for (var message : early) post(() -> listener.message(message));
            early.clear();
        }

        /** Runs on the receiver thread; a malformed event closes the connection (Lab 1). */
        void json(String body) {
            try {
                JsonNode event = JsonCodec.parse(Frame.bytes(body));
                if ("CHAT_CLEARED".equals(event.path("type").asText())) { post(() -> listener.chatCleared(event.path("chatId").asLong(),event.path("cutoff").asLong())); return; }
                if ("MESSAGE_DELETED".equals(event.path("type").asText())) { post(() -> listener.messageDeleted(event.path("messageId").asLong())); return; }
                if("CHAT_ACTIVITY".equals(event.path("type").asText())){post(()->listener.activity(event.path("chatId").asLong(),event.path("username").asText(),event.path("activity").asText()));return;}
                if(Set.of("CALL_INVITE","CALL_STATE","CALL_ENDED","CALL_RECORD_REQUEST","CALL_RECORD_STATE","CALL_RECORD_SAVED").contains(event.path("type").asText())){post(()->listener.callEvent(event));return;}
                if("ACCOUNT_SYNC".equals(event.path("type").asText())){post(listener::accountSync);return;}
                if ("CHAT_CHANGED".equals(event.path("type").asText())) { post(listener::chatChanged); return; }
                if ("GROUP_PHOTO_CHANGED".equals(event.path("type").asText())) {
                    long chatId=event.path("chatId").asLong();
                    if(chatId>0) post(()->listener.groupPhotoChanged(chatId));
                    return;
                }
                if ("RECEIPT".equals(event.path("type").asText())) {
                    post(() -> listener.receiptChanged(event.path("messageId").asLong(),event.path("state").asText())); return;
                }
                if ("PRESENCE".equals(event.path("type").asText())) {   // Step 10
                    Presence presence = JsonCodec.read(event.get("presence"), Presence.class);
                    post(() -> listener.presenceChanged(presence)); return;
                }
                if ("NOTIFICATION".equals(event.path("type").asText())) {   // Step 10
                    Notification notification = JsonCodec.read(event.get("notification"), Notification.class);
                    boolean sound = event.path("sound").asBoolean(), visual = event.path("visual").asBoolean();
                    post(() -> listener.notification(notification, sound, visual)); return;
                }
                if ("MESSAGE_UPDATED".equals(event.path("type").asText())) {
                    ChatMessage changed=JsonCodec.read(event.get("message"),ChatMessage.class);
                    post(()->listener.messageUpdated(changed));return;
                }
                if (!"MESSAGE".equals(event.get("type").asText())) return;   // newer event types: ignore
                ChatMessage message = JsonCodec.read(event.get("message"), ChatMessage.class);
                post(() -> listener.chatMessage(message));
            } catch (IOException | RuntimeException malformed) {
                throw new UncheckedIOException(new IOException("Malformed MESSAGE event", malformed));
            }
        }
    }

    /** Sets up the named client at host and port, dispatching listener events via callbacks. The outbox thread
     * obtains TLS and token credentials on demand without logging the token. */
    public ChatService(String host, int port, String name, Callable<SSLContext> tls,
                       Callable<byte[]> token, Executor callbacks, Listener listener) {
        this(host, port, name, tls, token, callbacks, listener, false);
    }

    /** Configures host, port, username, TLS and token suppliers, callback executor and listener. The realAccount
     * flag selects the authentication flow. */
    public ChatService(String host, int port, String name, Callable<SSLContext> tls,
                       Callable<byte[]> token, Executor callbacks, Listener listener, boolean realAccount) {
        this.realAccount = realAccount;
        if (!Frame.validName(name)) throw new IllegalArgumentException("Invalid name");
        this.host = host;
        this.port = port;
        this.name = name;
        this.tls = tls;
        this.token = token;
        this.callbacks = callbacks;
        this.listener = listener;
        // One sender preserves interactive FIFO; independent file parts use a bounded, fair lower-priority queue.
        outbox = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new PriorityOutbox(OUTBOX),
                Thread.ofVirtual().name("chat-outbox-" + name).factory(), new ThreadPoolExecutor.AbortPolicy());
        // Reply timeouts get a timer of their own that close() stops. The JDK's shared delay thread
        // (CompletableFuture.delayedExecutor) would outlive the service.
        timers = new ScheduledThreadPoolExecutor(1, Thread.ofVirtual().name("chat-timer-" + name).factory());
        timers.setRemoveOnCancelPolicy(true);
    }

    /** Returns the username bound to this service. */
    public String name() { return name; }
    /** Returns the service's current connection state. */
    public synchronized State state() { return state; }
    /** 2 when the server accepted HELLO, 1 for a protocol-1 server, 0 when not connected. */
    public int protocol() { return protocol; }
    /** Returns the general conversation ID supplied by the server. */
    public long generalChatId() { return generalChatId; }
    /** Step 9: the largest file the server accepts; 0 when it has no file support (demo mode, older server). */
    public long maxFileBytes() { return maxFileBytes; }
    /** Returns the negotiated file chunk size in bytes. */
    public int filePartBytes() { return filePartBytes; }
    /** Returns the media relay port advertised for calls. */
    public int mediaPort(){return mediaPort;}

    /** TLS handshake, AUTH and LOGIN on the outbox thread. Never blocks the caller. */
    public boolean realAccount() { return realAccount; }
    /** Enables automatic reconnection for registered accounts. */
    public synchronized void enableReconnect() { if (realAccount) autoReconnect=true; }
    private long transportGeneration;
    /** Logical login identity changes on explicit connect/logout; physical link changes on resume. */
    public synchronized long loginGeneration(){return connectionEpoch;}
    /** Returns the connection generation used to detect obsolete transport work. */
    public synchronized long transportGeneration(){return transportGeneration;}
    /** Checks whether a reconnect is scheduled or a resumable session is waiting. */
    public synchronized boolean reconnectPending() { return reconnectTask!=null || (autoReconnect && resumeSecret!=null && state==State.CONNECTING); }
    /** Erases the cached resume secret before discarding it. */
    private void clearResume() { if(resumeSecret!=null) Arrays.fill(resumeSecret,(byte)0); resumeSecret=null; }
    /** Cancels the scheduled reconnect and resets its tracking state. */
    private void cancelReconnect() { if(reconnectTask!=null)reconnectTask.cancel(false);reconnectTask=null;reconnectAttempts=0; }
    /** Starts a connection without credentials or registration. */
    public CompletableFuture<Void> connect() { return connect(null, false); }
    /** Signs in or registers with password and clears the supplied password array after use or rejection. */
    public CompletableFuture<Void> connect(byte[] password, boolean register) {
        final long epoch;
        synchronized (this) {
            if (closed || state == State.CONNECTING || state == State.ONLINE) {
                if (password != null) Arrays.fill(password, (byte)0);
                return deliver(CompletableFuture.failedFuture(new LocalReject("Already connected or service closed")));
            }
            cancelReconnect();clearResume();
            epoch=++connectionEpoch;
            leaving = false;
            setState(State.CONNECTING, null);
        }
        var done = new CompletableFuture<Void>();
        try {
            outbox.execute(() -> { try { open(done, register, password, false, epoch); } finally { if (password != null) Arrays.fill(password, (byte)0); } });
        } catch (RejectedExecutionException full) {
            if (password != null) Arrays.fill(password, (byte)0);
            synchronized (this) { setState(State.FAILED, new LocalReject("Too many pending requests")); }
            done.completeExceptionally(new LocalReject("Too many pending requests"));
        }
        return deliver(done);
    }

    /** Opens and authenticates a connection for epoch using registration, password or resume data. Completes done
     * with the outcome. */
    private void open(CompletableFuture<Void> done, boolean register, byte[] password, boolean resume, long epoch) {
        ChatConnection opened = null;
        int version;
        try {
            synchronized(this) {if(epoch!=connectionEpoch || leaving || closed)throw new LocalReject("Connection attempt cancelled");}
            var link = new Link();
            SSLContext context = tls.call();
            if (realAccount && context == null) throw new IOException("TLS_REQUIRED");
            opened = new ChatConnection(host, port, context, link::binary, link::json);
            byte[] secret = password != null ? password : token.call();
            try {
                if (register) {
                    if (!realAccount) throw new IllegalStateException("Registration requires real account mode");
                    byte[] packed = new Named(name, secret).pack();
                    try { expect(opened.request(REGISTER, packed), OK); }
                    finally { Arrays.fill(packed, (byte)0); }
                }
                byte[] packed = new Named(name, secret).pack();
                try { expect(opened.request(resume ? RESUME_AUTH : realAccount ? PASSWORD_AUTH : AUTH, packed), OK); }
                finally { Arrays.fill(packed, (byte)0); }
            } finally { if (realAccount) Arrays.fill(secret, (byte)0); }
            expect(opened.request(LOGIN, bytes(name)), OK);
            version = hello(opened);
            if(autoReconnect && !resume && version==2) {
                Frame response=opened.request(JSON,JsonCodec.encode(JsonCodec.object("RESUME_TOKEN")));
                expect(response,DATA);
                var tokenReply=JsonCodec.parse(response.body());
                if(!"RESUME_TOKEN".equals(tokenReply.path("type").asText()))throw new IOException("Invalid resume reply");
                byte[] issued=labnet.tls.ResumeSecret.decode(tokenReply.path("token").asText());
                synchronized(this) { if(epoch!=connectionEpoch||leaving||closed)Arrays.fill(issued,(byte)0);else {clearResume();resumeSecret=issued;} }
            }
            link.decide(version);
        } catch (Exception failure) {
            if (opened != null) opened.close();
            Throwable cause = unwrap(failure);
            synchronized (this) {
                if(epoch!=connectionEpoch) {done.completeExceptionally(cause);return;}
                if(resume && !leaving && !closed) {
                    boolean terminal=cause instanceof ServerError se && Set.of("AUTH_FAILED","BAD_TYPE","FORBIDDEN","BAD_PAYLOAD").contains(se.code());
                    if(terminal)clearResume();
                    if(!terminal && scheduleReconnect()) setState(State.CONNECTING,null);
                    else {clearResume();setState(State.FAILED,cause);}
                } else setState(leaving || closed ? State.DISCONNECTED : State.FAILED, leaving || closed ? null : cause);
            }
            done.completeExceptionally(cause);
            return;
        }
        synchronized (this) {
            if (epoch!=connectionEpoch || leaving || closed) {
                opened.close();
                if(epoch==connectionEpoch)setState(State.DISCONNECTED, null);
                done.completeExceptionally(new LocalReject("Connection attempt cancelled"));
                return;
            }
            connection = opened;
            transportGeneration++;
            reconnectAttempts=0;
            protocol = version;
            setState(State.ONLINE, null);
            if (version == 2) startHeartbeat(opened);
        }
        ChatConnection current = opened;
        opened.ended().thenRun(() -> onEnded(current));
        done.complete(null);
    }

    /** HELLO {"protocol":2}: 2 on HELLO_OK, 1 when the server answers with ERROR (no JSON support). */
    private int hello(ChatConnection target) throws Exception {
        ObjectNode request = JsonCodec.object("HELLO").put("protocol", 2);
        Frame reply = target.request(JSON, JsonCodec.encode(request));
        if (reply.type() == ERROR && !realAccount) return 1;
        expect(reply, DATA);
        JsonNode ok = JsonCodec.parse(reply.body());
        if (!"HELLO_OK".equals(ok.get("type").asText()) || ok.path("protocol").asInt() != 2)
            throw new IOException("Unexpected HELLO reply");
        generalChatId = ok.path("generalChatId").asLong();
        maxFileBytes = ok.path("maxFileBytes").asLong(0);
        filePartBytes = ok.path("filePartBytes").asInt(0);
        mediaPort=ok.path("mediaPort").asInt(0);
        long serverTimeout = ok.path("heartbeatTimeoutMs").asLong(0);
        pingEveryMs = serverTimeout > 0 ? Math.max(100, Math.min(HEARTBEAT_MS, serverTimeout / 3)) : HEARTBEAT_MS;
        return 2;
    }

    /** Step 10: the PING interval of the current connection (from HELLO_OK). */
    public long heartbeatMillis() { return pingEveryMs; }

    /** Replaces the heartbeat timer with one bound to the target connection. */
    private void startHeartbeat(ChatConnection target) {   // caller holds the lock
        if (heartbeat != null) heartbeat.cancel(false);
        long check = Math.max(50, pingEveryMs / 3);
        lastSent = System.nanoTime();
        try {
            heartbeat = timers.scheduleWithFixedDelay(() -> beat(target), check, check, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException closedService) {
            heartbeat = null;
        }
    }

    /** One PING when nothing was sent for a while; an unanswered PING closes the connection (it is dead). */
    private void beat(ChatConnection target) {
        if (!isCurrent(target) || System.nanoTime() - lastSent < TimeUnit.MILLISECONDS.toNanos(pingEveryMs)) return;
        if (!pinging.compareAndSet(false, true)) return;
        send(PING, EMPTY, OK).whenComplete((frame, error) -> {
            pinging.set(false);
            if (error instanceof UnknownOutcome && isCurrent(target)) target.close();   // onEnded reports CONNECTION_LOST
        });
    }

    /** Fetches up to limit stored messages older than beforeMessageId in the user's chats, oldest first. A null
     * cursor requests the newest page. */
    public CompletableFuture<HistoryPage> history(Long beforeMessageId, int limit) {
        if (protocol != 2) return deliver(CompletableFuture.failedFuture(new LocalReject("Server does not support history")));
        if (limit < 1 || limit > MAX_HISTORY) throw new IllegalArgumentException("limit 1.." + MAX_HISTORY);
        ObjectNode request = JsonCodec.object("HISTORY").put("limit", limit);
        if (beforeMessageId != null) request.put("beforeMessageId", beforeMessageId);
        return deliver(send(JSON, JsonCodec.encode(request), DATA).thenApply(ChatService::historyPage));
    }

    /** Requests pending message history after the given nonnegative message ID. */
    public CompletableFuture<HistoryPage> pendingHistory(long after) {
        if(after<0)throw new IllegalArgumentException("Negative cursor");
        return deliver(send(JSON,JsonCodec.encode(JsonCodec.object("PENDING_HISTORY").put("afterMessageId",after)),DATA).thenApply(ChatService::historyPage));
    }

    /** Parses the reply frame into a history page and validates its contents. */
    private static HistoryPage historyPage(Frame frame) {
        try {
            JsonNode page = JsonCodec.parse(frame.body());
            if (!"HISTORY_PAGE".equals(page.get("type").asText()) || !page.path("messages").isArray())
                throw new IOException("Unexpected HISTORY reply");
            return new HistoryPage(List.of(JsonCodec.read(page.get("messages"), ChatMessage[].class)),
                    page.path("hasMore").asBoolean());
        } catch (IOException malformed) {
            throw new CompletionException(malformed);
        }
    }

    /** BROADCAST; completes with the server receipt, for example {@code delivered=3;failed=0}. */
    public CompletableFuture<String> broadcast(String text) {
        try {
            byte[] body = messageBytes(text);
            return deliver(send(BROADCAST, body, DATA).thenApply(frame -> utf8(frame.body())));
        } catch (LocalReject invalid) {
            return deliver(CompletableFuture.failedFuture(invalid));
        }
    }

    /** SEND to one logged-in user; completes when the server has written it to the recipient. */
    public CompletableFuture<Void> sendPrivate(String recipient, String text) {
        try {
            if (recipient == null || !Frame.validName(recipient)) throw new LocalReject("Invalid recipient username");
            byte[] body = new Named(recipient, messageBytes(text)).pack();
            return deliver(send(SEND, body, OK).thenApply(frame -> (Void) null));
        } catch (LocalReject invalid) {
            return deliver(CompletableFuture.failedFuture(invalid));
        }
    }

    /** Encodes a JSON request and selects the retry policy for its operation type. */
    public CompletableFuture<JsonNode> operation(ObjectNode request) {
        boolean durable=realAccount&&labnet.protocol.OperationPolicy.durable(request.path("type").asText());
        if(durable&&!request.has("operationId"))request.put("operationId",UUID.randomUUID().toString());
        byte[] body=JsonCodec.encode(request);long login=loginGeneration();
        return deliver(operationAttempt(body,durable,login,0));
    }
    /** Sends the encoded body and retries an unknown durable outcome up to three times within the same login. */
    private CompletableFuture<JsonNode> operationAttempt(byte[] body,boolean durable,long login,int attempt){
        return send(JSON,body,DATA).thenApply(frame->{try{return JsonCodec.parse(frame.body());}catch(IOException invalid){throw new UncheckedIOException(invalid);}})
            .exceptionallyCompose(error->{
                Throwable cause=unwrap(error);
                if(!durable||attempt>=3||!(cause instanceof UnknownOutcome)||state()!=State.ONLINE||login!=loginGeneration())
                    return CompletableFuture.failedFuture(cause);
                return operationAttempt(body,true,login,attempt+1);
            });
    }

    /** Sends a file frame with type and body, checking the expected reply type. Completion runs on a background
     * thread. */
    CompletableFuture<Frame> request(int type, byte[] body, int expected) { return send(type, body, expected, true); }

    /** Sends a JSON request and decodes the data reply asynchronously. */
    CompletableFuture<JsonNode> requestJson(ObjectNode request) {
        return send(JSON, JsonCodec.encode(request), DATA).thenApply(frame -> {
            try { return JsonCodec.parse(frame.body()); }
            catch (IOException invalid) { throw new CompletionException(invalid); }
        });
    }

    /** Requests a snapshot of the usernames currently logged in. */
    public CompletableFuture<List<String>> users() {
        return deliver(send(USERS, EMPTY, DATA).thenApply(frame ->
                Arrays.stream(utf8(frame.body()).split("\n")).filter(user -> !user.isBlank()).toList()));
    }

    /** Waits (bounded) for outstanding replies, sends QUIT, then closes. Never blocks the caller. */
    public CompletableFuture<Void> disconnect() {
        ChatConnection target;
        synchronized (this) {
            leaving = true;
            connectionEpoch++;cancelReconnect();clearResume();
            target = connection;
            if (target == null) {
                setState(State.DISCONNECTED, null);
                return deliver(CompletableFuture.completedFuture(null));
            }
        }
        var done = new CompletableFuture<Void>();
        Thread.ofVirtual().name("chat-quit-" + name).start(() -> {
            try {
                // Lab 5: QUIT only when nothing is in flight; holding every permit also stops new writes.
                if (inFlight.tryAcquire(MAX_IN_FLIGHT, QUIT_WAIT_MS, TimeUnit.MILLISECONDS)) {
                    try { target.submit(QUIT, EMPTY).get(QUIT_WAIT_MS, TimeUnit.MILLISECONDS); }
                    finally { inFlight.release(MAX_IN_FLIGHT); }
                }
            } catch (Exception ignored) {
                // Best effort: the socket is closed below in every case.
            } finally {
                target.close();
                onEnded(target);
                done.complete(null);
            }
        });
        return deliver(done);
    }

    /** Immediate shutdown for application exit: closes the socket without waiting for replies. */
    @Override
    public void close() {
        ChatConnection target;
        synchronized (this) {
            if (closed) return;
            closed = true;
            leaving = true;
            connectionEpoch++;cancelReconnect();clearResume();
            target = connection;
        }
        if (target != null) {
            target.close();
            onEnded(target);
        }
        outbox.shutdownNow();
        // Timeouts already scheduled still fire: they end the requests the outbox dropped. Then the timer stops.
        timers.shutdown();
    }

    /** Queues type and body at normal priority and checks for the expected response type. */
    private CompletableFuture<Frame> send(int type, byte[] body, int expected) { return send(type,body,expected,false); }
    /** Queues a request with type, body and expected reply, using the bulk lane for file traffic. */
    private CompletableFuture<Frame> send(int type, byte[] body, int expected,boolean bulk) {
        ChatConnection target;
        synchronized (this) {
            if (state != State.ONLINE || connection == null || leaving)
                return CompletableFuture.failedFuture(new LocalReject("Not connected to server"));
            target = connection;
        }
        var result = new CompletableFuture<Frame>();
        var stage = new AtomicInteger(QUEUED);
        // Not written yet: definitely not executed. Written but unanswered: outcome unknown (Lab 3).
        ScheduledFuture<?> timeout;
        try {
            timeout = timers.schedule(() -> {
                if (stage.compareAndSet(QUEUED, ABANDONED))
                    result.completeExceptionally(new LocalReject("Request was not sent in time"));
                else result.completeExceptionally(new UnknownOutcome());
            }, REPLY_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException closedService) {
            return CompletableFuture.failedFuture(new LocalReject("Service is closed"));
        }
        try {
            Runnable task=()->write(target,type,body,expected,stage,result);
            outbox.execute(bulk?PriorityOutbox.bulk(task):task);
        } catch (RejectedExecutionException full) {
            timeout.cancel(false);
            return CompletableFuture.failedFuture(new LocalReject("Too many pending messages"));
        }
        result.whenComplete((frame, error) -> timeout.cancel(false));
        return result;
    }

    /** Writes type and body to target under the in-flight limit. Tracks the send stage and completes result after
     * checking the expected reply. */
    private void write(ChatConnection target, int type, byte[] body, int expected,
                       AtomicInteger stage, CompletableFuture<Frame> result) {
        if (result.isDone()) return;
        try {
            inFlight.acquire();
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
            if (stage.compareAndSet(QUEUED, ABANDONED)) result.completeExceptionally(new LocalReject("Sending cancelled"));
            return;
        }
        if (!isCurrent(target)) {
            inFlight.release();
            if (stage.compareAndSet(QUEUED, ABANDONED)) result.completeExceptionally(new LocalReject(NOT_SENT));
            return;
        }
        if (!stage.compareAndSet(QUEUED, SENT)) { inFlight.release(); return; }
        CompletableFuture<Frame> reply;
        try {
            reply = target.submit(type, body);
            lastSent = System.nanoTime();
        } catch (ChatConnection.WriteOutcomeUnknown failure) {
            inFlight.release();
            result.completeExceptionally(new UnknownOutcome(failure));
            return;
        } catch (IOException closed) {
            // ChatConnection rejects these cases before attempting a write.
            inFlight.release();
            result.completeExceptionally(new LocalReject(NOT_SENT));
            return;
        } catch (RuntimeException failure) {
            inFlight.release();
            result.completeExceptionally(failure);
            return;
        }
        reply.whenComplete((frame, error) -> {
            inFlight.release();
            // Written, but the connection ended before the reply: the server may have run it (Lab 3).
            if (error != null) result.completeExceptionally(new UnknownOutcome(unwrap(error)));
            else if (frame.type() == expected) result.complete(frame);
            else if (frame.type() == ERROR) result.completeExceptionally(new ServerError(utf8(frame.body())));
            else {
                target.close();   // Lab 1: a wrong reply type means the stream can no longer be trusted
                result.completeExceptionally(new UnknownOutcome(new IOException("Unexpected reply type " + frame.type())));
            }
        });
    }

    /** Checks that target is still the online connection and is not being disconnected. */
    private synchronized boolean isCurrent(ChatConnection target) {
        return connection == target && state == State.ONLINE && !leaving;
    }

    /** Handles termination only if ended is still the active connection. */
    private void onEnded(ChatConnection ended) {
        synchronized (this) {
            if (connection != ended) return;
            connection = null;
            protocol = 0;mediaPort=0;
            if (heartbeat != null) { heartbeat.cancel(false); heartbeat = null; }
            if (leaving || closed) setState(State.DISCONNECTED, null);
            else if(scheduleReconnect()) setState(State.CONNECTING,null);
            else setState(State.FAILED, new ConnectionLost());
        }
    }

    /** Bounded retries; credentials are held only in this process, never written to disk. Caller holds lock. */
    private boolean scheduleReconnect() {
        if(!autoReconnect || resumeSecret==null || closed || leaving || reconnectAttempts>=20)return false;
        long delay=Math.min(30000L,1000L << Math.min(reconnectAttempts++,5));
        delay+=java.util.concurrent.ThreadLocalRandom.current().nextLong(250);
        try {
            reconnectTask=timers.schedule(()->{
                final byte[] copy;
                final long epoch;
                synchronized(this) {
                    reconnectTask=null;
                    if(closed||leaving||resumeSecret==null||connection!=null)return;
                    copy=resumeSecret.clone();epoch=connectionEpoch;
                }
                try {outbox.execute(()->{
                    try {synchronized(this) {if(closed||leaving||epoch!=connectionEpoch)return;} open(new CompletableFuture<>(),false,copy,true,epoch);}
                    finally {Arrays.fill(copy,(byte)0);}
                });} catch(RejectedExecutionException ex) {
                    Arrays.fill(copy,(byte)0);
                    synchronized(this) { if(epoch==connectionEpoch && !scheduleReconnect())setState(State.FAILED,ex); }
                }
            },delay,TimeUnit.MILLISECONDS);
            return true;
        } catch(RejectedExecutionException ex) {return false;}
    }

    /** Stores the next state and posts it with the optional failure cause to the listener. */
    private void setState(State next, Throwable cause) {   // caller holds the lock
        state = next;
        post(() -> listener.stateChanged(next, cause));
    }

    /** Relays completion of source to a future on the callback executor. */
    <T> CompletableFuture<T> deliver(CompletableFuture<T> source) {
        var target = new CompletableFuture<T>();
        source.whenComplete((value, error) -> post(() -> {
            if (error == null) target.complete(value);
            else target.completeExceptionally(unwrap(error));
        }));
        return target;
    }

    /** Schedules action on the callback executor and isolates callback failures. */
    void post(Runnable action) {
        try {
            callbacks.execute(() -> {
                try { action.run(); }
                catch (RuntimeException bug) { System.err.println("ChatService callback failed: " + bug); }
            });
        } catch (RuntimeException rejected) {
            // The UI executor is gone (application exit); nothing left to notify.
        }
    }

    /** Checks reply against the requested type and translates server errors into exceptions. */
    private static void expect(Frame reply, int type) throws ServerError, IOException {
        if (reply.type() == type) return;
        if (reply.type() == ERROR) throw new ServerError(utf8(reply.body()));
        throw new IOException("Unexpected reply type " + reply.type());
    }

    /** Validates outgoing text before encoding it as message bytes. */
    private static byte[] messageBytes(String text) throws LocalReject {
        if (text == null || text.isBlank()) throw new LocalReject("Empty message");
        byte[] bytes = Frame.bytes(text);
        if (bytes.length > MAX_TEXT) throw new LocalReject("Message exceeds 4096 bytes");
        return bytes;
    }

    /** Decodes data as UTF-8 text. */
    private static String utf8(byte[] data) { return new String(data, StandardCharsets.UTF_8); }

    /** Finds the underlying failure beneath asynchronous exception wrappers. */
    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) current = current.getCause();
        return current;
    }
}
