package labnet.demo;
import labnet.media.VoiceAnalysis;
import labnet.media.live.MediaMetrics;
import java.util.Arrays;
public final class VoiceAndMetricsDemo {
    static int checks;
    /** Counts the named check or raises an assertion when ok is false. */
    static void check(boolean ok,String name){if(!ok)throw new AssertionError(name);checks++;}
    /** Checks voice waveform and speed calculations together with media network metrics. */
    public static void main(String[] args){
        byte[] pcm={0,0,0,(byte)128,(byte)255,127,0,0};
        double[] peaks=VoiceAnalysis.waveform(pcm,1,2);
        check(peaks.length==2,"buckets");check(peaks[0]==1,"negative full scale");check(peaks[1]>0.999,"positive full scale");
        check(Arrays.equals(pcm,VoiceAnalysis.speed(pcm,1,1)),"normal unchanged");check(VoiceAnalysis.speed(pcm,1,2).length==4,"double speed");check(VoiceAnalysis.speed(pcm,1,0.5).length==16,"half speed");
        check(VoiceAnalysis.waveform(new byte[0],1,4).length==4,"empty waveform");
        var m=new MediaMetrics();m.received(1,100);m.received(3,100);m.received(2,100);m.received(2,100);m.received(68,100);m.rtt(20_000_000);m.sent(100);
        var s=m.snapshot();check(s.received()==4,"reorder duplicate");check(s.lost()==1,"finalized missing sequence 4");check(s.rttMs()==20,"RTT");check(s.rxBytes()==400&&s.txBytes()==100,"bytes");
        var q=new labnet.media.live.AdaptiveQuality();check(!q.observe(300,0),"single bad sample does not oscillate");check(q.observe(300,0),"two bad samples reduce quality");
        for(int i=0;i<4;i++)check(q.observe(50,0),"recovery hysteresis");check(!q.observe(50,0),"five good samples restore quality");
        var queue=new labnet.client.PriorityOutbox(7);var order=new java.util.ArrayList<Integer>();
        queue.add(labnet.client.PriorityOutbox.bulk(()->order.add(9)));for(int i=1;i<=6;i++){final int id=i;queue.add(()->order.add(id));}
        check(queue.remainingCapacity()==0&&!queue.offer(()->{}),"priority capacity bound");
        for(int i=0;i<7;i++)queue.poll().run();check(order.equals(java.util.List.of(1,2,3,4,9,5,6)),"interactive FIFO and fair bulk progress");
        check(queue.size()==0&&queue.remainingCapacity()==7,"priority release");
        Runnable low=labnet.client.PriorityOutbox.bulk(()->{});queue.add(low);check(queue.remove(low)&&queue.isEmpty(),"priority remove");
        queue.add(()->{});queue.add(labnet.client.PriorityOutbox.bulk(()->{}));var drained=new java.util.ArrayList<Runnable>();check(queue.drainTo(drained)==2&&queue.isEmpty(),"priority shutdown drain");
        System.out.println("PASS voice, metrics, adaptation and priority: "+checks+" assertions");
    }
}
