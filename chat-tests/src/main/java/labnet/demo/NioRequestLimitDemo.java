package labnet.demo;

import labnet.ChatServer;
import labnet.Frame;
import labnet.tls.DemoKeys;

import javax.net.ssl.SSLSocket;
import java.io.*;
import java.net.SocketException;
import java.util.*;

import static labnet.Frame.*;

public final class NioRequestLimitDemo {
    private static final DemoKeys keys = new DemoKeys();

    /** Fails the request-limit check with label when condition is false. */
    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }

    private static final class Client implements AutoCloseable {
        private final SSLSocket socket;
        private final DataInputStream input;
        private final OutputStream output;

        /** Opens a trusted TLS connection to the local test port. */
        Client(int port) throws Exception {
            socket = (SSLSocket) keys.clientContext(true)
                    .getSocketFactory().createSocket("localhost", port);
            socket.setSoTimeout(5000);
            socket.startHandshake();
            input = new DataInputStream(socket.getInputStream());
            output = socket.getOutputStream();
            send(AUTH, 1, new Named("ana", keys.token("ana")).pack());
            expect(1, OK);
            send(LOGIN, 2, bytes("ana"));
            expect(2, OK);
        }

        /** Writes and flushes a frame with the supplied type, request ID and body. */
        void send(int type, long id, byte[] body) throws IOException {
            output.write(new Frame(type, id, body).encode().array());
            output.flush();
        }

        /** Reads until a response frame arrives, skipping asynchronous events. */
        Frame response() throws IOException {
            while (true) {
                Frame frame = Frame.read(input);
                if (!Frame.isEvent(frame.type())) return frame;
            }
        }

        /** Checks the next response against request id and the expected frame type. */
        void expect(long id, int type) throws IOException {
            Frame frame = response();
            check(frame.id() == id && frame.type() == type,
                    "Unexpected response for request " + id);
        }

        /** Pipelines count pings starting at first and checks that every request receives a reply. */
        void batch(long first, int count) throws IOException {
            Set<Long> pending = new HashSet<>();
            for (long id = first; id < first + count; id++) {
                pending.add(id);
                send(PING, id, EMPTY);
            }
            while (!pending.isEmpty()) {
                Frame frame = response();
                check(frame.type() == OK && pending.remove(frame.id()),
                        "Unexpected or duplicate response: " + frame.id());
            }
        }

        /** Closes the test socket. */
        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    /** Exercises NIO request accounting across consecutive batches on a local server. */
    public static void main(String[] args) throws Exception {
        try (var server = new ChatServer(0, 0)) {
            try (var client = new Client(server.port())) {
                client.batch(3, 4);
                System.out.println("PASS NIO-01 four concurrent requests");

                for (long id = 7; id < 407; id += 4) {
                    client.batch(id, 4);
                }
                System.out.println("PASS NIO-02 400 pipelined requests");
            }
        }

        try (var server = new ChatServer(0, 0)) {
            try (var client = new Client(server.port())) {
                server.console("/db-delay 350");

                boolean disconnected = false;
                try {
                    for (long id = 3; id <= 7; id++) {
                        client.send(BROADCAST, id, bytes("limit-" + id));
                    }
                    while (true) client.response();
                } catch (EOFException | SocketException expected) {
                    disconnected = true;
                }

                check(disconnected, "Request limit was not enforced");
                System.out.println("PASS NIO-03 fifth outstanding request rejected");
            } finally {
                server.console("/db-delay 0");
            }

            try (var client = new Client(server.port())) {
                client.send(PING, 3, EMPTY);
                client.expect(3, OK);
                System.out.println("PASS NIO-04 reconnect to the same server");
            }
        }

        // QUIT must not terminate a session with outstanding requests.
        try (var server = new ChatServer(0, 0);
             var client = new Client(server.port())) {

            server.console("/db-delay 350");

            client.send(BROADCAST, 3, bytes("quit-pending"));
            client.send(QUIT, 4, EMPTY);

            client.expect(4, ERROR);

            Frame reply = client.response();
            check(reply.id() == 3 && reply.type() == DATA,
                    "Pending broadcast did not complete");

            server.console("/db-delay 0");

            client.send(PING, 5, EMPTY);
            client.expect(5, OK);

            client.send(QUIT, 6, EMPTY);
            client.expect(6, OK);

            System.out.println("PASS NIO-05 QUIT lifecycle");
        }

        // Events must not release an outstanding request.
        try (var server = new ChatServer(0, 0);
             var client = new Client(server.port())) {

            server.console("/db-delay 350");

            client.send(BROADCAST, 3, bytes("event-isolation"));

            boolean eventSeen = false;
            while (true) {
                Frame frame = Frame.read(client.input);

                if (Frame.isEvent(frame.type())) {
                    check(frame.id() == 0, "Invalid event ID");

                    if (frame.type() == EVENT) {
                        Named event = Named.unpack(frame.body());

                        if (text(event.value()).equals("event-isolation")) {
                            eventSeen = true;
                        }
                    }
                    continue;
                }

                check(frame.id() == 3 && frame.type() == DATA,
                        "Unexpected broadcast response");
                break;
            }

            check(eventSeen, "Broadcast event missing");

            server.console("/db-delay 0");
            client.batch(4, 4);

            System.out.println("PASS NIO-06 event and response isolation");
        }

        // Verify compatibility with both blocking transport models.
        for (String model : List.of("thread", "pool")) {
            try (var server = new ChatServer(0, 0)) {
                String selected = server.console("/io " + model);

                check(selected.equals("New connections: " +
                        model.toUpperCase(Locale.ROOT)),
                        "Transport model not selected");

                try (var client = new Client(server.port())) {
                    client.send(STATS, 3, EMPTY);
                    Frame stats = client.response();

                    check(stats.id() == 3 && stats.type() == DATA &&
                            text(stats.body()).contains("model=" +
                            model.toUpperCase(Locale.ROOT)),
                            "Unexpected transport model");

                    for (long id = 4; id < 404; id += 4) {
                        client.batch(id, 4);
                    }

                    client.send(QUIT, 404, EMPTY);
                    client.expect(404, OK);
                }

                System.out.println("PASS NIO-07 " +
                        model.toUpperCase(Locale.ROOT));
            }
        }

        System.out.println("PASS NIO request lifecycle: 7/7");
    }
}
