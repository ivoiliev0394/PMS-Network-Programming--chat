package labnet.blocking;

import java.io.*;
import java.util.Arrays;
import java.net.*;
import java.util.concurrent.*;
import javax.net.ssl.*;
import labnet.tls.DemoKeys;
import labnet.Frame;

/** Deterministically inject a write failure after the full frame has already reached the output. */
public final class WriteOutcomeDemo {
    /** Tests ambiguous writes and pending reply cleanup over plain and TLS connections. */
    public static void main(String[] args) throws Exception {
        byte[] frame = new Frame(Frame.ECHO, 1, Frame.bytes("Чат")).encode().array();
        var received = new ByteArrayOutputStream();
        var output = new OutputStream() {
            /** Appends the single byte b to the simulated receiver. */
            @Override public void write(int b) { received.write(b); }
            /** Captures the full byte array b before raising the simulated write failure. */
            @Override public void write(byte[] b) throws IOException {
                received.write(b);
                throw new IOException("simulated failure after write");
            }
        };
        try {
            ChatConnection.writeFrame(output, frame);
            throw new AssertionError("write unexpectedly succeeded");
        } catch (ChatConnection.WriteOutcomeUnknown expected) {
            if (!Arrays.equals(received.toByteArray(), frame) || expected.getCause() == null)
                throw new AssertionError("ambiguous write not preserved");
        }
        var successful = new ByteArrayOutputStream();
        ChatConnection.writeFrame(successful, frame);
        if (!Arrays.equals(successful.toByteArray(), frame)) throw new AssertionError("normal write changed");
        System.out.println("PASS fix04 TCP write exception can follow a complete frame");
        var keys = new DemoKeys();
        keys.prepare();
        closeWithPendingReply(null, null);
        closeWithPendingReply(keys.serverContext(), keys.clientContext(true));
        receiverClosesBeforeWriterMonitor(null, null);
        receiverClosesBeforeWriterMonitor(keys.serverContext(), keys.clientContext(true));
    }

    /** A peer receives a request but never answers. Close must wake the reader and fail the pending request. */
    private static void closeWithPendingReply(SSLContext serverTls, SSLContext clientTls) throws Exception {
        try (ServerSocket server = serverTls == null ? new ServerSocket() : serverTls.getServerSocketFactory().createServerSocket()) {
            server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            server.setSoTimeout(5000);
            var received = new CompletableFuture<Void>();
            var peerEnded = new CompletableFuture<Void>();
            Thread.ofVirtual().name("close-regression-peer").start(() -> {
                try (Socket peer = server.accept()) {
                    peer.setSoTimeout(5000);
                    if (peer instanceof SSLSocket tls) tls.startHandshake();
                    var input = new DataInputStream(peer.getInputStream());
                    Frame frame = Frame.read(input);
                    if (frame.type() != Frame.ECHO) throw new AssertionError("unexpected request");
                    received.complete(null);
                    // No reply: client close must tear down TCP even while the receiver waits.
                    try {
                        if (input.read() != -1) throw new AssertionError("unexpected additional bytes");
                    } catch (SSLException | EOFException expected) { /* abort may omit TLS close_notify */ }
                } catch (Throwable failure) {
                    received.completeExceptionally(failure);
                    peerEnded.completeExceptionally(failure);
                    return;
                }
                peerEnded.complete(null);
            });
            var connection = new ChatConnection("localhost", server.getLocalPort(), clientTls, e -> {});
            try {
                var pending = connection.submit(Frame.ECHO, Frame.bytes("pending"));
                received.get(5, TimeUnit.SECONDS);
                var close = new CompletableFuture<Void>();
                Thread.ofVirtual().name("close-regression-client").start(() -> {
                    try { connection.close(); connection.close(); close.complete(null); }
                    catch (Throwable failure) { close.completeExceptionally(failure); }
                });
                close.get(5, TimeUnit.SECONDS);
                connection.ended().get(5, TimeUnit.SECONDS);
                try {
                    pending.get(5, TimeUnit.SECONDS);
                    throw new AssertionError("pending request unexpectedly succeeded");
                } catch (ExecutionException expected) { /* connection closed */ }
                try {
                    connection.submit(Frame.ECHO, Frame.EMPTY);
                    throw new AssertionError("closed connection accepted request");
                } catch (EOFException expected) { /* definitely not sent */ }
                peerEnded.get(5, TimeUnit.SECONDS);
                System.out.println("PASS close with pending reply: " + (clientTls == null ? "TCP" : "TLS"));
            } finally {
                // Never let a failing close regression block the test's own cleanup.
                Thread.ofVirtual().start(connection::close);
            }
        }
    }

    /** Model a writer holding submit's monitor while the receiver encounters a protocol error. */
    private static void receiverClosesBeforeWriterMonitor(SSLContext serverTls, SSLContext clientTls) throws Exception {
        try (ServerSocket server = serverTls == null ? new ServerSocket() : serverTls.getServerSocketFactory().createServerSocket()) {
            server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            server.setSoTimeout(5000);
            var sendInvalid = new CompletableFuture<Void>();
            var peerSawClose = new CompletableFuture<Void>();
            var peerDone = new CompletableFuture<Void>();
            Thread.ofVirtual().name("receiver-abort-peer").start(() -> {
                try (Socket peer = server.accept()) {
                    peer.setSoTimeout(5000);
                    if (peer instanceof SSLSocket tls) tls.startHandshake();
                    sendInvalid.get(5, TimeUnit.SECONDS);
                    // PING is a request, never a valid server reply.
                    peer.getOutputStream().write(new Frame(Frame.PING, 1, Frame.EMPTY).encode().array());
                    try {
                        if (peer.getInputStream().read() != -1) throw new AssertionError("unexpected client data");
                    } catch (SSLException | EOFException expected) { /* abort may omit close_notify */ }
                    peerSawClose.complete(null);
                    peerDone.complete(null);
                } catch (Throwable failure) {
                    peerSawClose.completeExceptionally(failure);
                    peerDone.completeExceptionally(failure);
                }
            });
            var connection = new ChatConnection("localhost", server.getLocalPort(), clientTls, e -> {});
            try {
                synchronized (connection) {
                    sendInvalid.complete(null);
                    // Must see TCP close even while the submit monitor is held.
                    peerSawClose.get(4, TimeUnit.SECONDS);
                }
                connection.ended().get(5, TimeUnit.SECONDS);
                peerDone.get(5, TimeUnit.SECONDS);
                System.out.println("PASS receiver abort before writer monitor: " + (clientTls == null ? "TCP" : "TLS"));
            } finally { connection.close(); }
        }
    }
}
