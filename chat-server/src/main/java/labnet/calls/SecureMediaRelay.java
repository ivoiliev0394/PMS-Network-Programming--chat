package labnet.calls;

import labnet.media.live.MediaPacket;
import labnet.tls.ResumeSecret;
import java.net.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.security.GeneralSecurityException;

/** Central NAT-friendly UDP relay; accepts authenticated packets only from signaling-authorized endpoints. */
public final class SecureMediaRelay implements AutoCloseable {
    public record Credentials(UUID endpoint,byte[] up,byte[] down) {}
    private final class Endpoint {
        final UUID call,id; final byte[] up,down; final MediaPacket.Replay replay=new MediaPacket.Replay();
        volatile boolean revoked; int videoMode=1;final labnet.media.live.MediaMetrics metrics=new labnet.media.live.MediaMetrics();
        SocketAddress address; long last,sendCounter,window; int packets;
        private record Decision(long frame,boolean send){}
        final Map<UUID,Decision> videoDecisions=new HashMap<>();
        /** Makes one forwarding decision per source frame so all fragments of packet p's frame receive the same
         * treatment. */
        boolean video(MediaPacket p){Decision old=videoDecisions.get(p.source());if(old!=null&&old.frame()==p.frame())return old.send();if(old!=null&&old.frame()>p.frame())return false;
            if(videoDecisions.size()>=8&&!videoDecisions.containsKey(p.source()))videoDecisions.keySet().removeIf(id->!endpoints.containsKey(id));
            boolean send=videoMode==1||videoMode==2&&(p.frame()&1L)==0;
            if(videoDecisions.size()<8||videoDecisions.containsKey(p.source()))videoDecisions.put(p.source(),new Decision(p.frame(),send));return send;}

        /** Creates a fresh endpoint ID and separate uplink and downlink credentials for call. */
        Endpoint(UUID call){this.call=call;id=UUID.randomUUID();up=ResumeSecret.generate();down=ResumeSecret.generate();}
    }
    private final Map<UUID,Endpoint> endpoints=new ConcurrentHashMap<>();
    private final Map<UUID,CallRecording> recordings=new ConcurrentHashMap<>();
    private final Set<CallRecording> finishing=ConcurrentHashMap.newKeySet();
    /** PMS_RECORDINGS_DIR, or .local/recordings under the working directory. */
    private static java.nio.file.Path recordingsDirectory() {
        String configured = System.getenv("PMS_RECORDINGS_DIR");
        return configured == null || configured.isBlank()
                ? java.nio.file.Path.of(".local", "recordings")
                : java.nio.file.Path.of(configured);
    }

    /** Starts recording call under id with a fixed participant roster after checking capacity. */
    public synchronized CallRecording startRecording(UUID call,UUID id,Map<UUID,String> roster){
        if(recordings.size()+finishing.size()>=4||recordings.containsKey(call))throw new IllegalStateException("RECORDING_BUSY");
        for(UUID endpoint:roster.keySet()){Endpoint e=endpoints.get(endpoint);if(e==null||e.revoked||!e.call.equals(call))throw new IllegalStateException("RECORDING_ROSTER_CHANGED");}
        var capture=new CallRecording(recordingsDirectory(),id,roster);recordings.put(call,capture);return capture;
    }
    /** Stops the active recording for call with reason and tracks finalization. */
    public void stopRecording(UUID call,String reason){CallRecording capture=recordings.remove(call);if(capture!=null){finishing.add(capture);capture.stop(reason);capture.completed().whenComplete((p,e)->finishing.remove(capture));}}
    /** Looks up the credentials of endpoint id and rejects missing or revoked endpoints. */
    public synchronized Credentials credentials(UUID id){Endpoint e=endpoints.get(id);if(e==null||e.revoked)throw new IllegalStateException("Endpoint ended");return new Credentials(e.id,e.up.clone(),e.down.clone());}
    private final DatagramSocket socket;
    private final Thread worker;
    /** Binds the relay socket to the supplied address and port and starts the receive loop. */
    public SecureMediaRelay(InetAddress bind,int port)throws IOException {
        socket=new DatagramSocket(new InetSocketAddress(bind,port));worker=Thread.ofPlatform().daemon().name("pms-media-relay").start(this::run);
    }
    /** Returns the bound UDP port. */
    public int port(){return socket.getLocalPort();}
    /** Allocates a media endpoint for call within the relay's capacity and returns its credentials. */
    public synchronized Credentials add(UUID call){
        if(endpoints.size()>=64)throw new IllegalStateException("MEDIA_CAPACITY");
        Endpoint e=new Endpoint(call);endpoints.put(e.id,e);return new Credentials(e.id,e.up.clone(),e.down.clone());
    }
    /** Revokes endpoint id and removes its routing state. */
    public void remove(UUID id){Endpoint e=endpoints.remove(id);if(e!=null){e.revoked=true;stopRecording(e.call,"PARTICIPANT_LEFT");Thread.ofVirtual().start(()->{synchronized(this){Arrays.fill(e.up,(byte)0);Arrays.fill(e.down,(byte)0);}});}}
    /** Receives bounded datagrams and passes each packet to the relay handler. */
    private void run(){byte[] bytes=new byte[MediaPacket.MAX_PACKET+1];while(!socket.isClosed()){
        var datagram=new DatagramPacket(bytes,bytes.length);
        try{socket.receive(datagram);handle(bytes,datagram.getLength(),datagram.getSocketAddress());}
        catch(IOException ex){if(socket.isClosed())return;}
        catch(GeneralSecurityException|IllegalArgumentException ignored){/* unauthenticated or malformed UDP */}
    }}
    /** Validates length bytes of data from source and routes accepted media within its call. Only authenticated
     * probes may update an endpoint address. */
    private synchronized void handle(byte[] data,int length,SocketAddress source)throws GeneralSecurityException,IOException{
        var route=MediaPacket.route(data,length);Endpoint e=endpoints.get(route.endpoint());if(e==null||e.revoked||!e.call.equals(route.call()))return;
        long now=System.nanoTime();if(now-e.window>1_000_000_000L){e.window=now;e.packets=0;}if(++e.packets>350)return;
        MediaPacket p=MediaPacket.decode(data,length,e.up);if(!p.source().equals(e.id)||!e.replay.accept(p.counter()))return;e.metrics.received(p.counter(),length);
        // Only authenticated HELLO may bind/change the NAT endpoint. Stale packets cannot rebind it.
        if(e.revoked)return;
        if(p.kind()==MediaPacket.HELLO){if(p.payload().length!=0&&(p.payload().length!=1||(p.payload()[0]<0||p.payload()[0]>2)))return;e.address=source;e.last=now;
            if(p.payload().length==1)e.videoMode=p.payload()[0];
            var stats=e.metrics.snapshot();byte[] feedback=p.payload().length==0?new byte[0]:java.nio.ByteBuffer.allocate(16).putLong(stats.received()).putLong(stats.lost()).array();
            var ack=new MediaPacket(e.call,e.id,++e.sendCounter,e.id,p.frame(),System.currentTimeMillis(),MediaPacket.HELLO,0,1,feedback);
            byte[] out=ack.encode(e.down);socket.send(new DatagramPacket(out,out.length,source));return;}
        if(!source.equals(e.address))return;e.last=now;
        CallRecording capture=recordings.get(e.call);if(capture!=null&&!e.revoked)capture.offer(p);
        for(Endpoint target:endpoints.values()){
            if(e.revoked||target.revoked||target==e||!target.call.equals(e.call)||p.kind()==MediaPacket.VIDEO&&!target.video(p)||target.address==null||now-target.last>15_000_000_000L)continue;
            var forwarded=new MediaPacket(e.call,target.id,++target.sendCounter,e.id,p.frame(),p.timestamp(),p.kind(),p.part(),p.parts(),p.payload());
            byte[] out=forwarded.encode(target.down);socket.send(new DatagramPacket(out,out.length,target.address));
        }
    }
    /** Stops recordings, revokes endpoints and shuts down the relay socket. */
    @Override public void close(){for(UUID call:List.copyOf(recordings.keySet()))stopRecording(call,"SERVER_STOP");socket.close();try{worker.join(2000);}catch(InterruptedException ex){Thread.currentThread().interrupt();}synchronized(this){for(UUID id:List.copyOf(endpoints.keySet()))remove(id);}
        try{java.util.concurrent.CompletableFuture.allOf(finishing.stream().map(CallRecording::completed).toArray(java.util.concurrent.CompletableFuture[]::new)).get(10,java.util.concurrent.TimeUnit.SECONDS);}catch(InterruptedException ex){Thread.currentThread().interrupt();}catch(java.util.concurrent.ExecutionException|java.util.concurrent.TimeoutException ignored){}
    }
}
