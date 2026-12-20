package labnet.media.live;

/** Measurements for one hop. Loss is finalized only after a 64-packet reordering window. */
public final class MediaMetrics {
    public record Snapshot(long received,long lost,long txBytes,long rxBytes,double rttMs,double rxKbps,double txKbps){
        /** Returns packet loss as a percentage, using zero before any observations. */
        public double lossPercent(){return received+lost==0?0:100.0*lost/(received+lost);}
    }
    private final java.util.BitSet pending=new java.util.BitSet(64);
    private long high,base=1,received,lost,tx,rx,start=System.nanoTime();private double rtt=-1;
    /** Adds the transmitted bytes to the outgoing traffic total. */
    public synchronized void sent(int bytes){tx+=bytes;}
    /** Tracks received bytes and sequence gaps, accounting for late packets within the tracking window. */
    public synchronized void received(long sequence,int bytes){
        if(sequence<=0||sequence<base)return; // late outside replay window
        long newBase=Math.max(base,sequence-63);
        if(newBase>base){long advance=newBase-base;int n=(int)Math.min(advance,64);
            lost+=advance-pending.get(0,n).cardinality();var remaining=pending.get(n,64);pending.clear();pending.or(remaining);base=newBase;}
        int index=(int)(sequence-base);if(pending.get(index))return;pending.set(index);high=Math.max(high,sequence);received++;rx+=bytes;
    }
    /** Converts a valid round-trip measurement from nanoseconds to milliseconds. */
    public synchronized void rtt(long nanos){if(nanos>=0&&nanos<=30_000_000_000L)rtt=nanos/1_000_000.0;}
    /** Snapshots traffic totals, loss, latency and average bit rates over the elapsed interval. */
    public synchronized Snapshot snapshot(){double seconds=Math.max(0.001,(System.nanoTime()-start)/1e9);return new Snapshot(received,lost,tx,rx,rtt,rx*8/seconds/1000,tx*8/seconds/1000);}
}
