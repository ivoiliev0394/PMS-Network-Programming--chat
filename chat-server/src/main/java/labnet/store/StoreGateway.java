package labnet.store;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;

/**
 * The only way from the network code to the store: the bounded pipeline of Lab 5.
 * <ul>
 *   <li>{@code store-writer}: one thread for every write, so messages are stored and delivered in id order;</li>
 *   <li>{@code store-pool}: four threads for reads (history);</li>
 *   <li>each has a queue of 64 and refuses more with {@code BUSY} instead of growing;</li>
 *   <li>a task that waited more than 500 ms is not run and ends with {@code EXPIRED};</li>
 *   <li>a task that throws ends with {@code FAILED};</li>
 *   <li>every accepted task completes its future exactly once, also at shutdown.</li>
 * </ul>
 * Futures complete on the store threads; callers continue with non-blocking work only.
 */
public final class StoreGateway implements AutoCloseable {
    public static final int QUEUE_CAPACITY = 64, READERS = 4;
    public static final long MAX_QUEUE_WAIT_MS = 500, SHUTDOWN_WAIT_MS = 3_000, MAX_TEST_DELAY_MS = 10_000;

    @FunctionalInterface
    public interface Call<T> {
        /** Runs the caller's operation against the supplied chat store. */
        T run(ChatStore store) throws Exception;
    }

    /** The error code the client receives: BUSY, EXPIRED or FAILED. */
    public static final class StoreException extends RuntimeException {
        private final String code;

        /** Preserves the storage error code and original cause. */
        StoreException(String code, Throwable cause) {
            super(code, cause, false, false);
            this.code = code;
        }

        /** Returns the protocol-facing storage error code. */
        public String code() { return code; }
    }

    private final class Task<T> implements Runnable {
        final Call<T> call;
        final CompletableFuture<T> result = new CompletableFuture<>();
        final long queuedAt = System.nanoTime();

        /** Captures the store call for execution on a worker. */
        Task(Call<T> call) { this.call = call; }

        /** Rejects stale queued work or executes the store call and completes its future. */
        @Override
        public void run() {
            if (System.nanoTime() - queuedAt > TimeUnit.MILLISECONDS.toNanos(MAX_QUEUE_WAIT_MS)) {
                expired.increment();
                result.completeExceptionally(new StoreException("EXPIRED", null));
                return;
            }
            try {
                long pause = delayMs;
                if (pause > 0) Thread.sleep(pause);   // /db-delay: a slow database for the checks
                result.complete(call.run(store));
            } catch (Throwable failure) {
                if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                if (failure instanceof labnet.db.ConversationRepository.Rejected rejected) {
                    result.completeExceptionally(new StoreException(rejected.code, null));
                    return;
                }
                failed.increment();
                System.err.println("store: " + failure.getClass().getSimpleName() + (failure instanceof java.sql.SQLException sql ? " SQLSTATE=" + sql.getSQLState() : ""));
                result.completeExceptionally(new StoreException("FAILED", failure));
            }
        }

        /** Completes a discarded task with an expiration failure. */
        void abandon() {
            result.completeExceptionally(new StoreException("EXPIRED", null));
        }
    }

    private final ChatStore store;
    private final ThreadPoolExecutor writer, readers;
    private final LongAdder rejected = new LongAdder(), expired = new LongAdder(), failed = new LongAdder();
    private volatile long delayMs;
    // One reserved slot for each pending/active AUTH, retained until its row is closed.
    // This bounds the cleanup backlog even through a prolonged database outage.
    private static final int SESSION_SLOTS = 256;
    private final Semaphore sessionSlots = new Semaphore(SESSION_SLOTS);
    private final Map<UUID, String> closing = new ConcurrentHashMap<>();
    private final ScheduledThreadPoolExecutor cleanup = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().name("store-session-cleanup").daemon(true).factory());
    private final LongAdder cleanupFailures = new LongAdder();
    private volatile boolean cleanupStopped;

    /** Tries to reserve cleanup capacity before opening a session. */
    public boolean reserveSession() { return !cleanupStopped && sessionSlots.tryAcquire(); }

    /** Called once per reservation, after the open attempt finished (even on ambiguous failure). */
    public void endSession(UUID session, String reason) {
        if (closing.putIfAbsent(session, reason) == null) scheduleCleanup(session, reason, 0);
    }

    /** Schedules closure of session with reason after delay milliseconds and retries failed cleanup. */
    private void scheduleCleanup(UUID session, String reason, long delay) {
        if (cleanupStopped) {
            System.err.println("store: session cleanup after shutdown: " + session + " (recovered on next PostgreSQL startup)");
            return;
        }
        try {
            cleanup.schedule(() -> {
                try {
                    store.closeSession(session, reason);
                    closing.remove(session);
                    sessionSlots.release();
                } catch (Exception failure) {
                    cleanupFailures.increment();
                    // No unbounded queue and no selector blocking. Retry idempotent UPDATE on recovery.
                    scheduleCleanup(session, reason, 500);
                }
            }, delay, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException stopping) {
            // The unresolved UUID is logged at shutdown and recovered on the next DB startup.
        }
    }

    /** Creates a gateway for store with the default queue capacity. */
    public StoreGateway(ChatStore store) {
        this(store, QUEUE_CAPACITY);
    }

    /** Creates serialized writes and parallel reads for store with the specified queue capacity. */
    public StoreGateway(ChatStore store, int capacity) {
        this.store = store;
        writer = pool("store-writer", 1, capacity);
        readers = pool("store-pool", READERS, capacity);
    }

    /** Builds a named fixed-size pool with the requested thread count and queue capacity. */
    private static ThreadPoolExecutor pool(String name, int threads, int capacity) {
        return new ThreadPoolExecutor(threads, threads, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(capacity),
                Thread.ofPlatform().name(name + "-", 1).daemon(true).factory(), new ThreadPoolExecutor.AbortPolicy());
    }

    /** Returns the general chat ID from the underlying store. */
    public long generalChatId() { return store.generalChatId(); }

    /** Returns the store's status description. */
    public String describe() { return store.describe(); }

    /** Test hook (/db-delay): every task first sleeps this long, like a slow database. */
    public void delay(long millis) {
        if (millis < 0 || millis > MAX_TEST_DELAY_MS) throw new IllegalArgumentException("Delay must be 0.." + MAX_TEST_DELAY_MS);
        delayMs = millis;
    }

    /** Schedules call on the single writer to preserve update order. */
    public <T> CompletableFuture<T> write(Call<T> call) { return submit(writer, call); }

    /** Schedules call on the reader pool. */
    public <T> CompletableFuture<T> read(Call<T> call) { return submit(readers, call); }

    /** Submits call to executor and reports rejected work through the task future. */
    private <T> CompletableFuture<T> submit(ThreadPoolExecutor executor, Call<T> call) {
        var task = new Task<>(call);
        try {
            executor.execute(task);
        } catch (RejectedExecutionException full) {
            rejected.increment();
            task.result.completeExceptionally(new StoreException("BUSY", full));
        }
        return task.result;
    }

    /** Counters for /stats; {@code dbQueued} is the current backlog of both queues. */
    public String stats() {
        return "dbQueued=" + (writer.getQueue().size() + readers.getQueue().size()) + ";dbRejected=" + rejected.sum()
                + ";dbExpired=" + expired.sum() + ";dbFailed=" + failed.sum()
                + ";sessionClosing=" + closing.size() + ";sessionCloseFailures=" + cleanupFailures.sum();
    }

    /** Stops taking tasks, waits up to 3 s for the accepted ones, then reports and fails the rest. */
    @Override
    public void close() {
        writer.shutdown();
        readers.shutdown();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SHUTDOWN_WAIT_MS);
        try {
            writer.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            readers.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
        }
        List<Runnable> left = new ArrayList<>(writer.shutdownNow());
        left.addAll(readers.shutdownNow());
        for (Runnable task : left) ((Task<?>) task).abandon();
        if (!left.isEmpty()) System.err.println("store: " + left.size() + " unfinished tasks at shutdown");
        // Let AUTH completions enqueue their cleanup before draining it; bounded shutdown.
        long cleanupDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SHUTDOWN_WAIT_MS);
        try {
            while ((!closing.isEmpty() || !writer.isTerminated()) && System.nanoTime() < cleanupDeadline)
                Thread.sleep(20);
        } catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
        cleanupStopped = true;
        cleanup.shutdownNow();
        if (!closing.isEmpty() || sessionSlots.availablePermits() != SESSION_SLOTS) System.err.println("store: unresolved session cleanup at shutdown: " + closing.keySet()
                + " (recovered on next PostgreSQL startup)");
        try {
            store.close();
        } catch (Exception failure) {
            System.err.println("store: close failed: " + failure);
        }
    }
}
