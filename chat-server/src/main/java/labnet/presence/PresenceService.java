package labnet.presence;

import com.fasterxml.jackson.databind.JsonNode;
import labnet.Frame;
import labnet.Room;
import labnet.db.ConversationRepository.Directed;
import labnet.protocol.JsonCodec;
import labnet.store.PostgresChatStore;
import labnet.store.StoreGateway;

import java.util.List;
import java.util.Set;
import java.util.concurrent.*;
import java.util.function.Function;

import static labnet.Frame.*;

/**
 * Step 10: live presence (NEP 4.1.3, 4.1.4, 4.1.22), only with real accounts (PostgreSQL).
 *
 * <ul>
 *   <li>A protocol-2 session that said HELLO is live; when it ends (QUIT, a closed socket or a missed
 *       heartbeat) the user goes OFFLINE. One account has at most one session, so live means "signed in".</li>
 *   <li>Every change is one transaction on the store writer; the PRESENCE and NOTIFICATION events it produces
 *       are sent after the commit, to whoever of the audience has a live session.</li>
 *   <li>A sweep every 30 s clears expired status messages and repairs the database if a presence write was
 *       refused (BUSY or EXPIRED): who has no live session is set OFFLINE there and the audience is told. The
 *       first sweep runs at start and ends the presence the previous run left behind.</li>
 * </ul>
 * The selector thread never waits: it only adds or removes a name and queues the write.
 */
public final class PresenceService implements AutoCloseable {
    public static final long SWEEP_MS = 30_000;
    private static final Set<String> REQUESTS = Set.of("PRESENCE_SET", "STATUS_SET", "STATUS_CLEAR", "PRESENCE_LIST");

    private final StoreGateway store;
    private final PostgresChatStore db;
    private final Function<String, List<Room.Peer>> lookup;
    private final Set<String> live = ConcurrentHashMap.newKeySet();
    private final ScheduledThreadPoolExecutor sweeper = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().name("presence-sweeper").daemon(true).factory());

    /** Connects the store gateway and database to a lookup that resolves a username to its logged-in peer or null. */
    public PresenceService(StoreGateway store, PostgresChatStore db, Function<String, List<Room.Peer>> lookup) {
        this.store = store;
        this.db = db;
        this.lookup = lookup;
        sweeper.setRemoveOnCancelPolicy(true);
        sweeper.scheduleWithFixedDelay(this::sweep, 0, SWEEP_MS, TimeUnit.MILLISECONDS);
    }

    /** Checks whether this service handles the supplied request type. */
    public static boolean handles(String type) { return REQUESTS.contains(type); }

    /** Called once per session after HELLO (Room keeps this exactly once). */
    public void connected(String user) {
        live.add(user);
        quietly(store.write(s -> db.presenceConnected(user)));
    }

    /** Called once per session when it ends, before the name can log in again. */
    public void disconnected(String user) {
        live.remove(user);
        quietly(store.write(s -> db.presenceDisconnected(user)));
    }

    /** Checks whether user belongs to the in-memory set of connected accounts. */
    public boolean live(String user) { return live.contains(user); }
    /** Counts distinct accounts in the live presence set. */
    public int liveCount() { return live.size(); }

    /** Processes peer's presence request, sends one reply for id and then delivers resulting events. */
    public CompletableFuture<Boolean> json(Room.Peer peer, long id, JsonNode request) {
        String user = peer.name;
        // The live set is read inside the transaction, on the writer: the newest connects and disconnects count.
        return store.write(s -> db.presence(user, request, Set.copyOf(live))).handle((result, failure) -> {
            if (failure != null) return peer.send(new Frame(ERROR, id, bytes(codeOf(failure))));
            var sent = peer.send(new Frame(DATA, id, JsonCodec.encode(result.reply())));
            deliver(result.directed());
            return sent;
        }).thenCompose(Function.identity());
    }

    /** Runs now and then on the sweeper thread; it only queues a write. */
    private void sweep() {
        quietly(store.write(s -> db.presenceSweep(Set.copyOf(live))));
    }

    /** One sweep now, finished when its events are sent (the checks use it instead of waiting 30 s). */
    public CompletableFuture<Void> sweepNow() {
        return store.write(s -> db.presenceSweep(Set.copyOf(live))).thenAccept(this::deliver);
    }

    /** Submits a best-effort presence write, leaving failed updates for the next sweep. */
    private void quietly(CompletableFuture<List<Directed>> write) {
        // A refused or failed write is repaired by the next sweep; nobody waits for it.
        write.whenComplete((directed, failure) -> { if (failure == null) deliver(directed); });
    }

    /** Sends each event to its recipient if that user has a live protocol-2 session now. */
    private void deliver(List<Directed> directed) {
        for (var item : directed) {
            for(Room.Peer target:lookup.apply(item.recipient()))if(target.json()&&!target.retired())target.send(new Frame(EVENT_JSON,0,JsonCodec.encode(item.event())));
        }
    }

    /** Unwraps the failure and maps it to a presence protocol error code. */
    private static String codeOf(Throwable failure) {
        Throwable cause = failure;
        while (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
        return cause instanceof StoreGateway.StoreException stored ? stored.code() : "FAILED";
    }

    /** Stops the scheduled presence reconciliation worker. */
    @Override
    public void close() { sweeper.shutdownNow(); }
}
