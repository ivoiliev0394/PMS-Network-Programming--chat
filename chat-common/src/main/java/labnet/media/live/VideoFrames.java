package labnet.media.live;

import java.io.ByteArrayOutputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;

/** Receiver-thread-only bounded MJPEG assembly. Incomplete/old frames never reach the decoder. */
public final class VideoFrames {
    private static final long FRAME_TTL=2_000_000_000L, SOURCE_TTL=15_000_000_000L;
    private static final int MAX_SOURCES=8;
    private final LongSupplier clock;
    private final Map<UUID,Source> sources=new HashMap<>();
    private static final class Source { long lastSeen, closedFrame=-1; Assembly assembly; }
    private static final class Assembly {
        final long frame,created; final byte[][] parts; int received;
        /** Allocates n fragment slots for frame and records its creation time now. */
        Assembly(long frame,int n,long now){this.frame=frame;this.created=now;parts=new byte[n][];}
    }
    /** Uses the supplied clock to measure the lifetime of incomplete frames. */
    public VideoFrames(LongSupplier clock){this.clock=clock;}
    /** Adds video packet p to its source's assembly and returns a complete frame when all fragments arrive. */
    public byte[] offer(MediaPacket p){
        if(p.kind()!=MediaPacket.VIDEO)throw new IllegalArgumentException("Not video");
        long now=clock.getAsLong();
        sources.entrySet().removeIf(e->now-e.getValue().lastSeen>SOURCE_TTL);
        Source source=sources.get(p.source());
        if(source==null){if(sources.size()>=MAX_SOURCES)return null;source=new Source();sources.put(p.source(),source);}
        source.lastSeen=now;
        Assembly a=source.assembly;
        if(a!=null&&now-a.created>FRAME_TTL){source.closedFrame=Math.max(source.closedFrame,a.frame);source.assembly=null;a=null;}
        if(p.frame()<=source.closedFrame||a!=null&&p.frame()<a.frame)return null;
        if(a==null||p.frame()>a.frame){
            if(a!=null)source.closedFrame=Math.max(source.closedFrame,a.frame);
            a=new Assembly(p.frame(),p.parts(),now);source.assembly=a;
        }
        if(a.parts.length!=p.parts())return null;
        if(a.parts[p.part()]==null){a.parts[p.part()]=p.payload();a.received++;}
        if(a.received!=a.parts.length)return null;
        var out=new ByteArrayOutputStream();for(byte[] part:a.parts)out.writeBytes(part);
        source.closedFrame=a.frame;source.assembly=null;
        return out.toByteArray();
    }
}
