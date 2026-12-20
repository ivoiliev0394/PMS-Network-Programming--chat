package labnet.demo;

import labnet.Frame;
import labnet.Room;
import labnet.protocol.ChatMessage;
import labnet.protocol.HistoryPage;
import labnet.store.ChatStore;
import labnet.store.MemoryChatStore;
import labnet.store.StoreGateway;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static labnet.Frame.*;

/** Deterministic fault injection: no PostgreSQL or timing-dependent TCP failures needed. */
public final class SessionLifecycleDemo {
    private static final byte[] TOKEN = bytes("demo-token-for-session-test");
    /** Fails the session lifecycle test with message when ok is false. */
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    /** Waits up to three seconds for latch to open. */
    private static void await(CountDownLatch latch) throws InterruptedException {
        check(latch.await(3, TimeUnit.SECONDS), "latch timeout");
    }
    private static final class FaultStore implements ChatStore {
        final MemoryChatStore delegate = new MemoryChatStore();
        final Set<UUID> active = ConcurrentHashMap.newKeySet();
        final AtomicInteger closeFailures = new AtomicInteger();
        volatile boolean failOpen, failAfterOpen;
        volatile CountDownLatch openGate;
        final CountDownLatch opening = new CountDownLatch(1);
        /** Returns the general chat ID from the backing test store. */
        public long generalChatId() { return delegate.generalChatId(); }
        /** Identifies this test store as the fault-injection backend. */
        public String describe() { return "fault-store"; }
        /** Signals the start of session id and applies the test gate before recording user, remote address and
         * transport. */
        public void openSession(UUID id, String user, String remote, String transport) throws Exception {
            opening.countDown();
            var gate = openGate;
            if (gate != null) await(gate);
            if (failOpen) throw new SQLException("simulated open failure");
            delegate.openSession(id, user, remote, transport);
            active.add(id);
            if (failAfterOpen) throw new SQLException("simulated lost commit acknowledgement");
        }
        /** Injects configured close failures before forwarding session id and reason to the backing store. */
        public void closeSession(UUID id, String reason) throws Exception {
            if (closeFailures.getAndUpdate(n -> Math.max(0, n - 1)) > 0)
                throw new SQLException("simulated temporary close failure");
            delegate.closeSession(id, reason);
            active.remove(id);
        }
        /** Delegates the group message from sender with content to the memory store. */
        public ChatMessage saveGroupMessage(String sender, String content) { return delegate.saveGroupMessage(sender, content); }
        /** Delegates content from sender to recipient to the memory store. */
        public ChatMessage savePrivateMessage(String sender, String recipient, String content) { return delegate.savePrivateMessage(sender, recipient, content); }
        /** Reads user history from the backing store using the before cursor and limit. */
        public HistoryPage history(String user, long before, int limit) { return delegate.history(user, before, limit); }
    }
    private static final class Peer extends Room.Peer {
        final Room room;
        final BlockingQueue<Frame> replies = new LinkedBlockingQueue<>();
        /** Registers an NIO test peer in room without opening a network socket. */
        Peer(Room room) { this.room = room; model = "NIO"; room.enter(this); }
        /** Queues frame for test assertions and reports a successful write. */
        public CompletableFuture<Boolean> send(Frame frame) { replies.add(frame); return CompletableFuture.completedFuture(true); }
        /** Simulates a peer disconnect by leaving the room. */
        public void close() { room.leave(this); }
        /** Waits for a reply and checks its type, ID and body. */
        void expect(int type, long id, String body) throws Exception {
            Frame f = replies.poll(3, TimeUnit.SECONDS);
            check(f != null && f.type() == type && f.id() == id && text(f.body()).equals(body), "unexpected frame: " + f);
        }
    }
    /** Submits a demo authentication request to room for peer using request id. */
    private static CompletableFuture<Boolean> auth(Room room, Peer peer, long id) {
        return room.handle(peer, new Frame(AUTH, id, new Named("ana", TOKEN).pack()));
    }
    /** Waits for store and gateway to finish session cleanup. */
    private static void empty(FaultStore store, StoreGateway gateway) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (!store.active.isEmpty() || !gateway.stats().contains(";sessionClosing=0;")) {
            check(System.nanoTime() < until, "unclosed session: " + gateway.stats());
            Thread.sleep(20);
        }
    }
    /** Exercises the session lifecycle with delayed opens, disconnects and injected store failures. */
    public static void main(String[] args) throws Exception {
        var store = new FaultStore();
        var gateway = new StoreGateway(store);
        try (var room = new Room(Map.of("ana", TOKEN), gateway)) {
            Peer peer = new Peer(room);
            store.openGate = new CountDownLatch(1);
            try {
                var opening = auth(room, peer, 1);
                await(store.opening);
                check(!opening.isDone() && peer.replies.isEmpty(), "premature AUTH OK");
                room.handle(peer, new Frame(LOGIN, 2, bytes("ana")));
                peer.expect(ERROR, 2, "AUTH_REQUIRED");
                auth(room, peer, 3);
                peer.expect(ERROR, 3, "AUTH_PENDING");
                var other = new Peer(room);
                room.handle(other, new Frame(PING, 1, EMPTY));
                other.expect(OK, 1, "");
                store.openGate.countDown();
                opening.get(3, TimeUnit.SECONDS);
                peer.expect(OK, 1, "");
                check(store.active.size() == 1, "AUTH before open");
                room.handle(peer, new Frame(LOGIN, 4, bytes("ana")));
                peer.expect(OK, 4, "");
                store.closeFailures.set(2);
                peer.close();
                empty(store, gateway);
                check(gateway.stats().contains("sessionCloseFailures=2"), "cleanup did not retry");
                other.close();
            } finally { store.openGate.countDown(); }
            System.out.println("PASS fix01 AUTH commit gate, pending AUTH, PING, cleanup retry");
            store.openGate = null;
            store.failOpen = true;
            Peer failed = new Peer(room);
            auth(room, failed, 1).get(3, TimeUnit.SECONDS);
            failed.expect(ERROR, 1, "FAILED");
            room.handle(failed, new Frame(LOGIN, 2, bytes("ana")));
            failed.expect(ERROR, 2, "AUTH_REQUIRED");
            store.failOpen = false;
            store.failAfterOpen = true;
            auth(room, failed, 3).get(3, TimeUnit.SECONDS);
            failed.expect(ERROR, 3, "FAILED");
            empty(store, gateway);
            store.failAfterOpen = false;
            auth(room, failed, 4).get(3, TimeUnit.SECONDS);
            failed.expect(OK, 4, "");
            failed.close();
            empty(store, gateway);
            System.out.println("PASS fix02 rejected AUTH and ambiguous commit cleanup, retry login");
        }
        // New store/latches: disconnect during an in-progress open, not after AUTH OK.
        var second = new FaultStore();
        second.openGate = new CountDownLatch(1);
        var g2 = new StoreGateway(second);
        try (var room = new Room(Map.of("ana", TOKEN), g2)) {
            Peer peer = new Peer(room);
            try {
                var pending = auth(room, peer, 1);
                await(second.opening);
                peer.close();
                second.openGate.countDown();
                check(!pending.get(3, TimeUnit.SECONDS), "retired peer authenticated");
                empty(second, g2);
                check(peer.replies.isEmpty(), "reply to retired peer");
            } finally { second.openGate.countDown(); }
        }
        System.out.println("PASS fix03 disconnect during AUTH leaves no open session");
    }
}
