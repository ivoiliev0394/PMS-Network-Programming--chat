package labnet.blocking;

import labnet.Frame;
import static labnet.Frame.*;

import javax.net.ssl.*;
import java.io.*;
import java.net.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public final class ChatConnection implements AutoCloseable {
    public record Message(String author, String text) {
        public String toString() { return "[" + author + "] " + text; }
    }
    // Retain the actual TCP transport: SSLSocket.close() can wait for a TLS write lock.
    private final Socket transport;
    private final Socket socket;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final DataInputStream input;
    private final OutputStream output;
    private final Consumer<Message> events;
    private final Consumer<String> jsonEvents;   // protocol v2 MESSAGE events; null for protocol-1 clients
    private final ConcurrentMap<Long, CompletableFuture<Frame>> pending = new ConcurrentHashMap<>();
    private final CompletableFuture<Void> ended = new CompletableFuture<>();
    private long lastId;

    public ChatConnection(String host, int port, SSLContext tls, Consumer<Message> events) throws IOException {
        this(host, port, tls, events, null);
    }

    /** {@code jsonEvents} receives the UTF-8 body of every EVENT_JSON frame (after HELLO, protocol v2). */
    public ChatConnection(String host, int port, SSLContext tls, Consumer<Message> events,
                          Consumer<String> jsonEvents) throws IOException {
        this.events = events;
        this.jsonEvents = jsonEvents;
        Socket plain = new Socket();
        Socket connected = plain;
        try {
            plain.connect(new InetSocketAddress(host, port), 3000);
            plain.setTcpNoDelay(true);
            if (tls != null) {
                SSLSocket secure = (SSLSocket) tls.getSocketFactory().createSocket(plain, host, port, true);
                connected = secure;
                SSLParameters policy = secure.getSSLParameters();
                policy.setEndpointIdentificationAlgorithm("HTTPS");
                secure.setSSLParameters(policy);
                secure.setSoTimeout(3000);
                secure.startHandshake();
                secure.setSoTimeout(0);
            }
            transport = plain;
            socket = connected;
            input = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            output = socket.getOutputStream();
        } catch (IOException | RuntimeException failure) {
            connected.close();
            throw failure;
        }
        Thread.ofVirtual().name("chat-receiver").start(this::receive);
    }
    private void receive() {
        try {
            while (true) {
                Frame frame = Frame.read(input);
                if (frame.type() == EVENT && frame.id() == 0) {
                    Named named = Named.unpack(frame.body());
                    events.accept(new Message(named.name(), text(named.value())));
                } else if (frame.type() == EVENT_JSON && frame.id() == 0 && jsonEvents != null) {
                    jsonEvents.accept(text(frame.body()));
                } else {
                    if (frame.type() != DATA && frame.type() != OK && frame.type() != ERROR)
                        throw new IOException("Unexpected response type");
                    var request = pending.remove(frame.id());
                    if (request == null) throw new IOException("Unexpected response ID");
                    request.complete(frame);
                }
            }
        } catch (Exception end) {
            // Abort TCP first: submit() may hold this monitor while a socket write is blocked.
            // Waiting for that monitor before closing prevents the receiver from waking the writer.
            close();
            synchronized (this) {
                pending.values().forEach(future -> future.completeExceptionally(end));
                pending.clear();
            }
        } finally { ended.complete(null); }
    }
    /** A write was attempted; an IOException cannot prove that the peer received nothing. */
    public static final class WriteOutcomeUnknown extends IOException {
        public WriteOutcomeUnknown(IOException cause) { super("TCP write outcome unknown", cause); }
    }

    static void writeFrame(OutputStream output, byte[] bytes) throws WriteOutcomeUnknown {
        try { output.write(bytes); }
        catch (IOException failure) { throw new WriteOutcomeUnknown(failure); }
    }

    public synchronized CompletableFuture<Frame> submit(int type, byte[] body) throws IOException {
        if (closed.get() || transport.isClosed() || socket.isClosed()) throw new EOFException("Connection closed");
        if (pending.size() >= 4) throw new IOException("Four requests already pending");
        long id = ++lastId;
        byte[] bytes = new Frame(type, id, body).encode().array();
        var reply = new CompletableFuture<Frame>();
        pending.put(id, reply);
        try { writeFrame(output, bytes); }
        catch (WriteOutcomeUnknown failure) { close(); throw failure; }
        return reply;
    }
    public Frame request(int type, byte[] body) throws Exception {
        return submit(type, body).get(8, TimeUnit.SECONDS);
    }
    public CompletableFuture<Void> ended() { return ended; }
    /**
     * Abort the transport without waiting for a TLS close_notify/write lock. For orderly
     * application logout ChatService.disconnect() sends QUIT and waits for its reply first.
     * The layered SSLSocket owns no separate TCP descriptor; closing the underlying socket
     * wakes blocked I/O. receive() then fails pending requests and completes ended().
     * An abort intentionally does not guarantee delivery of a TLS close_notify alert.
     */
    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        try { transport.close(); } catch (IOException ignored) {}
    }
}
