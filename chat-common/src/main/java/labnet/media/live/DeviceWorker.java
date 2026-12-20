package labnet.media.live;

import java.util.Objects;
import java.util.function.Consumer;

/** A single owner for each device. A new request runs only after the previous owner releases it. */
public final class DeviceWorker<C> implements AutoCloseable {
    public enum Phase { OFF, STARTING, ACTIVE, FAILED }
    public record State(long revision, Phase phase, String message) {}
    @FunctionalInterface public interface Runner<C> {
        /** Operates the device with config while run identifies the current request. */
        void run(C config, DeviceWorker<C>.Run run) throws Exception; }
    private final Object lock=new Object();
    private final Runner<C> runner; private final Consumer<State> listener; private final Thread worker;
    private volatile long revision; private volatile boolean closed; private C requested;
    /** Starts a named worker that runs device configurations and reports state to listener. */
    public DeviceWorker(String name, Runner<C> runner, Consumer<State> listener) {
        this.runner=Objects.requireNonNull(runner); this.listener=Objects.requireNonNull(listener);
        worker=Thread.ofVirtual().name(name).start(this::loop);
    }
    /** Queues the latest config and returns its revision. A null configuration releases the device. */
    public long request(C config) { synchronized(lock) { if(closed)return revision; requested=config; revision++; lock.notifyAll(); return revision; } }
    /** Returns the revision of the latest device request. */
    public long revision(){return revision;}
    public final class Run {
        private final long id;
        /** Binds this run to the request revision id. */
        private Run(long id){this.id=id;}
        /** Checks whether this run still owns the device and the worker is open. */
        public boolean current(){return !closed&&revision==id;}
        /** Reports that this run is active with the supplied status message. */
        public void active(String message){emit(id,Phase.ACTIVE,message);}
    }
    /** Sends phase and message to the listener only for the current revision id. */
    private void emit(long id,Phase phase,String msg){if(!closed&&revision==id)listener.accept(new State(id,phase,msg));}
    /** Processes configuration changes serially so the previous device is released before the next opens. */
    private void loop(){long handled=0;while(!closed){C config;long id;
        synchronized(lock){while(!closed&&handled==revision){try{lock.wait();}catch(InterruptedException ex){if(closed)return;}}if(closed)return;id=revision;config=requested;handled=id;}
        if(config==null){emit(id,Phase.OFF,"Off — device released");continue;}
        Run run=new Run(id);try{emit(id,Phase.STARTING,"Opening device…");runner.run(config,run);if(run.current())emit(id,Phase.FAILED,"Device stopped. Select it and try again.");}
        catch(Exception ex){if(run.current()){String message=ex.getMessage();emit(id,Phase.FAILED,message==null||message.isBlank()?"Device unavailable. Try another device.":message);}}
    }}
    /** Invalidates the current run, wakes the worker and interrupts pending device work. */
    @Override public void close(){synchronized(lock){closed=true;revision++;lock.notifyAll();}worker.interrupt();}
    /** Waits up to the supplied milliseconds and reports whether the worker stopped. */
    public boolean awaitStopped(long millis)throws InterruptedException{worker.join(millis);return !worker.isAlive();}
}
