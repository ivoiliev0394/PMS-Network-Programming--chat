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
    public LoginLimiter() { this(System::nanoTime); }
    public LoginLimiter(LongSupplier clock) { this(clock,8,60); }
    public LoginLimiter(int perUser,int perIp) { this(System::nanoTime,perUser,perIp); }
    public LoginLimiter(LongSupplier clock,int perUser,int perIp) {
        if(perUser<1 || perIp<1)throw new IllegalArgumentException("Invalid budget");
        this.clock=clock;this.perUser=perUser;this.perIp=perIp;
    }
    public synchronized boolean allow(String user,String ip) {
        long now=clock.getAsLong();
        users.values().removeIf(w -> now-w.start()>=WINDOW);
        ips.values().removeIf(w -> now-w.start()>=WINDOW);
        if(!available(users,user,perUser)||!available(ips,ip,perIp))return false;
        add(users,user,now);add(ips,ip,now);return true;
    }
    private static boolean available(Map<String,Window> map,String key,int limit) {
        Window w=map.get(key);return w==null?map.size()<CAPACITY:w.count()<limit;
    }
    private static void add(Map<String,Window> map,String key,long now) {
        map.compute(key,(k,w)->w==null?new Window(now,1):new Window(w.start(),w.count()+1));
    }
}
