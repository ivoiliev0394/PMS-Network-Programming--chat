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
        /** Formats the author and message text for console output. */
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

    /** Connects to host and port with optional TLS and forwards incoming chat messages to events. */
    public ChatConnection(String host, int port, SSLContext tls, Consumer<Message> events) throws IOException {
        this(host, port, tls, events, null);
    }

    /** Connects to host and port with optional TLS. The events callback handles binary messages and jsonEvents
     * receives UTF-8 events after HELLO. */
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
    /** Reads frames from the socket and routes events separately from correlated replies. */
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
        /** Preserves the write failure cause when delivery cannot be determined. */
        public WriteOutcomeUnknown(IOException cause) { super("TCP write outcome unknown", cause); }
    }

    /** Writes the encoded bytes to output and flags an uncertain outcome on I/O failure. */
    static void writeFrame(OutputStream output, byte[] bytes) throws WriteOutcomeUnknown {
        try { output.write(bytes); }
        catch (IOException failure) { throw new WriteOutcomeUnknown(failure); }
    }

    /** Assigns a request ID to type and body, writes the frame and returns its reply future. */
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
    /** Submits type and body and waits up to eight seconds for the reply. */
    public Frame request(int type, byte[] body) throws Exception {
        return submit(type, body).get(8, TimeUnit.SECONDS);
    }
    /** Exposes the future that signals termination of the connection. */
    public CompletableFuture<Void> ended() { return ended; }
    /** Closes the TCP socket to wake blocked I/O without waiting for the TLS writer or guaranteeing a close alert.
     * The reader fails pending requests. Use ChatService.disconnect() for orderly logout. */
    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        try { transport.close(); } catch (IOException ignored) {}
    }
}
