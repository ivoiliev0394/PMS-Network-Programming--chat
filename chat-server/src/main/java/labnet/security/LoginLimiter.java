package labnet.security;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Server-wide password-attempt budget, independent of the lifetime of a TCP connection. */
public final class LoginLimiter {
    private record Window(long start, int count) {}
    private final Map<String,Window> users=new HashMap<>(), ips=new HashMap<>();
    private final LongSupplier clock;
    private static final long WINDOW=TimeUnit.MINUTES.toNanos(1);
    private static final int CAPACITY=8192;
    private final int perUser, perIp;
    /** Uses the system's monotonic clock and the default login limits. */
    public LoginLimiter() { this(System::nanoTime); }
    /** Uses clock to track the default limits of eight attempts per user and sixty per IP. */
    public LoginLimiter(LongSupplier clock) { this(clock,8,60); }
    /** Applies the requested per-user and per-IP limits with the system clock. */
    public LoginLimiter(int perUser,int perIp) { this(System::nanoTime,perUser,perIp); }
    /** Validates both rate limits and uses clock to measure login windows. */
    public LoginLimiter(LongSupplier clock,int perUser,int perIp) {
        if(perUser<1 || perIp<1)throw new IllegalArgumentException("Invalid budget");
        this.clock=clock;this.perUser=perUser;this.perIp=perIp;
    }
    /** Checks and counts the attempt against both user and IP address limits. */
    public synchronized boolean allow(String user,String ip) {
        long now=clock.getAsLong();
        users.values().removeIf(w -> now-w.start()>=WINDOW);
        ips.values().removeIf(w -> now-w.start()>=WINDOW);
        if(!available(users,user,perUser)||!available(ips,ip,perIp))return false;
        add(users,user,now);add(ips,ip,now);return true;
    }
    /** Checks whether key has capacity under limit or can start a window in map. */
    private static boolean available(Map<String,Window> map,String key,int limit) {
        Window w=map.get(key);return w==null?map.size()<CAPACITY:w.count()<limit;
    }
    /** Counts an attempt for key in map, starting a window at now if needed. */
    private static void add(Map<String,Window> map,String key,long now) {
        map.compute(key,(k,w)->w==null?new Window(now,1):new Window(w.start(),w.count()+1));
    }
}
