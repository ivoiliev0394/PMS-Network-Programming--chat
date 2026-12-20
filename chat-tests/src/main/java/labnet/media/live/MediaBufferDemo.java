package labnet.media.live;

import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Deterministic production-buffer tests; no devices, DB, sleeps or network needed. */
public final class MediaBufferDemo {
    private static int checks;
    /** Counts the named buffer check or fails when value is false. */
    private static void check(boolean value,String name){if(!value)throw new AssertionError(name);checks++;}
    private static final UUID CALL=UUID.randomUUID(), ENDPOINT=UUID.randomUUID();
    /** Builds a marked video fragment for source and frame with its part index and fragment count. */
    private static MediaPacket video(UUID source,long frame,int part,int parts,int marker){
        return new MediaPacket(CALL,ENDPOINT,1,source,frame,0,MediaPacket.VIDEO,part,parts,new byte[]{(byte)marker});
    }
    /** Exercises audio jitter and video reassembly with deterministic timing and packet ordering. */
    public static void main(String[] args){
        checks=0;
        var time=new AtomicLong();var b=new MediaClient.Jitter(time::get);
        byte[] one=new byte[640],two=one.clone(),four=one.clone(),five=one.clone();one[0]=1;two[0]=2;four[0]=4;five[0]=5;
        b.offer(4,four);b.offer(2,two);check(b.poll()==null,"startup waits for three frames");
        b.offer(1,one);b.offer(2,new byte[640]);b.offer(5,five);
        check(b.poll()==one,"reordered first");check(b.poll()==two,"duplicate does not replace");check(b.poll()==null,"missing third frame becomes silence at mixer");
        b.offer(3,one);check(b.poll()==four,"late frame ignored");check(b.poll()==five,"following frame delivered");
        time.addAndGet(TimeUnit.MILLISECONDS.toNanos(201));check(b.poll()==null,"empty stream resets after silence");
        time.addAndGet(TimeUnit.SECONDS.toNanos(2));b.offer(40,one);b.offer(41,two);b.offer(42,four);check(b.poll()==one,"restart after idle gap");
        time.addAndGet(TimeUnit.SECONDS.toNanos(16));check(b.inactive(),"expired endpoint can be reclaimed");check(b.poll()==null,"expired audio flushed");
        var bounded=new MediaClient.Jitter(time::get);for(int i=1;i<=30;i++)bounded.offer(i,new byte[]{(byte)i});check(bounded.poll()[0]==19,"bounded queue retains newest twelve");
        var frames=new VideoFrames(time::get);UUID src=UUID.randomUUID();
        check(frames.offer(video(src,1,2,3,3))==null,"incomplete frame not emitted");
        check(frames.offer(video(src,1,0,3,1))==null,"reordered fragment buffered");
        check(frames.offer(video(src,1,0,3,9))==null,"duplicate fragment ignored");
        check(Arrays.equals(frames.offer(video(src,1,1,3,2)),new byte[]{1,2,3}),"fragments assembled in order");
        check(frames.offer(video(src,1,1,3,2))==null,"completed frame not replayed");
        check(frames.offer(video(src,2,0,2,4))==null,"missing fragment not emitted");
        check(frames.offer(video(src,3,1,2,6))==null,"new frame abandons old");
        check(frames.offer(video(src,2,1,2,5))==null,"older frame ignored");
        check(frames.offer(video(src,3,0,3,7))==null,"conflicting fragment count refused");
        check(Arrays.equals(frames.offer(video(src,3,0,2,5)),new byte[]{5,6}),"new frame unaffected");
        check(frames.offer(video(src,4,0,2,1))==null,"pending frame");
        time.addAndGet(TimeUnit.SECONDS.toNanos(3));check(frames.offer(video(src,4,1,2,2))==null,"expired frame cannot be revived");
        check(Arrays.equals(frames.offer(video(src,5,0,1,3)),new byte[]{3}),"new frame after timeout");
        for(int i=0;i<7;i++)check(frames.offer(video(UUID.randomUUID(),1,0,1,i))!=null,"bounded independent source "+i);
        UUID newSource=UUID.randomUUID();check(frames.offer(video(newSource,1,0,1,8))==null,"source capacity enforced");
        time.addAndGet(TimeUnit.SECONDS.toNanos(16));check(frames.offer(video(newSource,1,0,1,8))!=null,"inactive source slots reclaimed");
        System.out.println("PASS media buffering and loss ("+checks+" assertions)");
    }
}
