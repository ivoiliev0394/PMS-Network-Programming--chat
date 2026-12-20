package labnet.media.live;

import javax.sound.sampled.*;
import javax.imageio.ImageIO;
import javax.imageio.stream.ImageInputStream;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/** One UDP/media context per account and call. Java Sound PCM, optional FFmpeg camera (MJPEG). */
public final class MediaClient implements AutoCloseable {
    public enum Device { MICROPHONE, SPEAKER, CAMERA }
    public record DeviceEvent(Device device, DeviceWorker.State state) {}
    private record CameraConfig(MediaDevices.CameraDevice device, boolean low, int rotation, boolean mirror) {}
    private final DeviceWorker<MediaDevices.AudioDevice> micWorker, speakerWorker;
    private final DeviceWorker<CameraConfig> cameraWorker;
    private final UUID call,endpoint;private final byte[] up,down;private final DatagramSocket socket;
    private final MediaPacket.Replay replay=new MediaPacket.Replay();private final Consumer<String> status;
    private final BiConsumer<UUID,byte[]> video;private final Map<UUID,Jitter> audio=new ConcurrentHashMap<>();
    private final VideoFrames frames=new VideoFrames(System::nanoTime);
    private final ScheduledExecutorService keepalive=Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("media-hello").factory());
    private volatile boolean closed;
    private final MediaMetrics metrics=new MediaMetrics();
    private volatile long lastProbe;private long priorUp,priorLost,priorDown,priorDownLost;
    private volatile boolean adaptive,receiveVideo=true;private final AdaptiveQuality quality=new AdaptiveQuality();private long lastLowFrame;
    /** Enables or disables automatic media quality adjustment. */
    public void adaptive(boolean enabled){adaptive=enabled;}
    /** Checks whether adaptive mode currently calls for reduced quality. */
    public boolean reducedQuality(){return adaptive&&quality.low();}
    /** Controls whether incoming video is processed. */
    public void receiveVideo(boolean enabled){receiveVideo=enabled;}
    /** Uses the matching probe packet p and current time to update latency, interval loss and quality. */
    private void feedback(MediaPacket p,long now){
        if(p.frame()!=lastProbe)return;metrics.rtt(now-lastProbe);
        var snapshot=metrics.snapshot();long down=snapshot.received(),downLost=snapshot.lost();double loss=intervalLoss(down-priorDown,downLost-priorDownLost);priorDown=down;priorDownLost=downLost;
        if(p.payload().length==16){var b=java.nio.ByteBuffer.wrap(p.payload());long up=b.getLong(),lost=b.getLong();if(up>=priorUp&&lost>=priorLost){loss=Math.max(loss,intervalLoss(up-priorUp,lost-priorLost));priorUp=up;priorLost=lost;}}
        quality.observe(snapshot.rttMs(),loss);
    }
    /** Computes the percentage lost from the interval's received and lost packet counts. */
    private static double intervalLoss(long received,long lost){return received+lost<=0?0:100.0*Math.max(0,lost)/(Math.max(0,received)+Math.max(0,lost));}
    /** Returns a snapshot of current network measurements. */
    public MediaMetrics.Snapshot metrics(){return metrics.snapshot();}
    private volatile long lastSentCounter, highestReceivedCounter;
    public record EpochDiagnostics(long txCounter,long rxCounter) {
        /** Returns the transmit key epoch or minus one before the first send. */
        public long txEpoch(){return txCounter==0?-1:MediaPacket.keyEpoch(txCounter);}
        /** Returns the receive key epoch or minus one before the first received packet. */
        public long rxEpoch(){return rxCounter==0?-1:MediaPacket.keyEpoch(rxCounter);}
    }
    /** Snapshots both packet counters for key rotation diagnostics. */
    public EpochDiagnostics epochDiagnostics(){return new EpochDiagnostics(lastSentCounter,highestReceivedCounter);}
    private long counter,audioFrame,videoFrame;private volatile long lastRelay;private final java.util.concurrent.atomic.AtomicLong lastWarning=new java.util.concurrent.atomic.AtomicLong();
    /** Connects the call endpoint to the relay host and port using uplink and downlink keys. The callbacks report
     * status, video frames and device changes. */
    public MediaClient(String host,int port,UUID call,UUID endpoint,byte[] up,byte[] down,Consumer<String> status,BiConsumer<UUID,byte[]> video,Consumer<DeviceEvent> devices)throws IOException {
        if(up.length!=32||down.length!=32||port<1||port>65535)throw new IllegalArgumentException("Invalid media credentials");
        this.call=call;this.endpoint=endpoint;this.up=up.clone();this.down=down.clone();this.status=status;this.video=video;
        socket=new DatagramSocket();try{socket.connect(InetAddress.getByName(host),port);}catch(IOException|RuntimeException ex){socket.close();throw ex;}
        Thread.ofVirtual().name("media-receive").start(this::receive);
        keepalive.scheduleAtFixedRate(()->{lastProbe=System.nanoTime()&Long.MAX_VALUE;send(MediaPacket.HELLO,lastProbe,0,1,new byte[]{(byte)(receiveVideo?(reducedQuality()?2:1):0)});if(System.nanoTime()-lastRelay>5_000_000_000L)warn("Waiting for authenticated UDP relay — check firewall and UDP port");},0,1,TimeUnit.SECONDS);
        micWorker=new DeviceWorker<>("media-capture",this::capture,state->devices.accept(new DeviceEvent(Device.MICROPHONE,state)));
        speakerWorker=new DeviceWorker<>("media-play",this::play,state->devices.accept(new DeviceEvent(Device.SPEAKER,state)));
        cameraWorker=new DeviceWorker<>("media-camera",this::captureVideo,state->devices.accept(new DeviceEvent(Device.CAMERA,state)));
    }
    /** Requests the selected microphone device and returns the configuration revision. */
    public long microphone(MediaDevices.AudioDevice device){return micWorker.request(device);}
    /** Requests the selected speaker device and returns the configuration revision. */
    public long speaker(MediaDevices.AudioDevice device){return speakerWorker.request(device);}
    /** Configures the camera device, quality, rotation and mirroring, or disables capture for a null device. */
    public long camera(MediaDevices.CameraDevice device,boolean low,int rotation,boolean mirror){return cameraWorker.request(device==null?null:new CameraConfig(device,low,rotation,mirror));}
    /** Returns the most recent request revision for device. */
    public long revision(Device device){return switch(device){case MICROPHONE->micWorker.revision();case SPEAKER->speakerWorker.revision();case CAMERA->cameraWorker.revision();};}
    /** Sends a media payload with its kind, frame, part index and total part count using a fresh packet counter. */
    private synchronized void send(byte kind,long frame,int part,int parts,byte[] payload){
        if(closed)return;
        try{var p=new MediaPacket(call,endpoint,++counter,endpoint,frame,System.currentTimeMillis(),kind,part,parts,payload);byte[] bytes=p.encode(up);socket.send(new DatagramPacket(bytes,bytes.length));lastSentCounter=p.counter();metrics.sent(bytes.length);}
        catch(Exception ex){if(!closed)warn("UDP send failed: "+ex.getClass().getSimpleName());}
    }
    /** Receives relay packets, checks their identity and freshness, then dispatches media or feedback. */
    private void receive(){byte[] bytes=new byte[MediaPacket.MAX_PACKET+1];while(!closed){
        var d=new DatagramPacket(bytes,bytes.length);
        try{socket.receive(d);var p=MediaPacket.decode(bytes,d.getLength(),down);if(!p.call().equals(call)||!p.endpoint().equals(endpoint)||!replay.accept(p.counter()))continue;
            highestReceivedCounter=Math.max(highestReceivedCounter,p.counter());metrics.received(p.counter(),d.getLength());if(p.kind()==MediaPacket.HELLO&&p.source().equals(endpoint)){long now=System.nanoTime();feedback(p,now&Long.MAX_VALUE);if(now-lastRelay>5_000_000_000L)status.accept("Authenticated UDP relay reachable");lastRelay=now;continue;}
            if(p.source().equals(endpoint))continue;
            if(p.kind()==MediaPacket.AUDIO){
                // A long-running call can have more than eight distinct endpoint IDs as people rejoin.
                if(audio.size()>=8&&!audio.containsKey(p.source()))audio.entrySet().removeIf(e->e.getValue().inactive());
                if(audio.size()<8||audio.containsKey(p.source()))audio.computeIfAbsent(p.source(),id->new Jitter()).offer(p.frame(),p.payload().length==320?MediaDevices.convertPcm(p.payload(),8000,1,16000,1):p.payload());
            }
            else if(p.kind()==MediaPacket.VIDEO&&receiveVideo)receiveVideo(p);
        }catch(IOException ex){if(closed)return;}catch(java.security.GeneralSecurityException|IllegalArgumentException ignored){}
    }}
    /** Rate-limits warning text sent to the status callback. */
    private void warn(String text){long now=System.nanoTime(),last=lastWarning.get();if(now-last>5_000_000_000L&&lastWarning.compareAndSet(last,now))status.accept(text);}
    /** Small reorder buffer (60ms initial playout), missing packets become silence. */
    static final class Jitter {
        private final LongSupplier clock;
        private final TreeMap<Long,byte[]> queue=new TreeMap<>();private long next=-1,last;
        /** Starts a jitter buffer using the system's monotonic clock. */
        Jitter(){this(System::nanoTime);}
        /** Uses clock for arrival timing and initializes the last activity timestamp. */
        Jitter(LongSupplier clock){this.clock=clock;last=clock.getAsLong();}
        /** Checks whether the source has been silent for more than 15 seconds. */
        synchronized boolean inactive(){return clock.getAsLong()-last>15_000_000_000L;}
        /** Queues the audio bytes by frame number and resets stale ordering after a long gap. */
        synchronized void offer(long frame,byte[] bytes){long now=clock.getAsLong();if(now-last>1_000_000_000L){queue.clear();next=-1;}last=now;if(next>=0&&frame<next)return;queue.putIfAbsent(frame,bytes);while(queue.size()>12){queue.pollFirstEntry();if(next>=0&&next<queue.firstKey())next=queue.firstKey();}}
        /** Returns the next playout frame or null during buffering, gaps or inactivity. */
        synchronized byte[] poll(){long now=clock.getAsLong();if(now-last>1_000_000_000L){queue.clear();next=-1;return null;}if(next<0){if(queue.size()<3)return null;next=queue.firstKey();}if(queue.isEmpty()&&now-last>200_000_000L){next=-1;return null;}if(!queue.isEmpty()&&queue.firstKey()>next&&queue.firstKey()-next>12)next=queue.firstKey();return queue.remove(next++);}
    }
    /** Mixes participant audio on the selected output device while run is current. */
    private void play(MediaDevices.AudioDevice device,DeviceWorker<MediaDevices.AudioDevice>.Run run)throws Exception {
        try(SourceDataLine line=MediaDevices.speaker(device)){
            if(!run.current())return;var format=line.getFormat();int rate=(int)format.getSampleRate(),channels=format.getChannels(),nativeBytes=rate/50*channels*2;line.start();run.active("Speaker ready · "+rate+" Hz");
            byte[] mixed=new byte[640];int[] samples=new int[320];long tick=System.nanoTime(),lastWrite=tick;
            while(run.current()&&!closed){long now=System.nanoTime();if(!line.isOpen()||now-lastWrite>5_000_000_000L)throw new IOException("Playback stopped. Select an output and retry.");if(now<tick||line.available()<nativeBytes){Thread.sleep(4);continue;}tick=Math.max(tick+20_000_000L,now);
                Arrays.fill(samples,0);for(var buffer:audio.values()){byte[] pcm=buffer.poll();if(pcm==null)continue;for(int i=0;i<320;i++)samples[i]+=(short)((pcm[i*2]&255)|(pcm[i*2+1]<<8));}
                for(int i=0;i<320;i++){int v=Math.max(-32768,Math.min(32767,samples[i]));mixed[2*i]=(byte)v;mixed[2*i+1]=(byte)(v>>8);}
                if(run.current()){byte[] pcm=MediaDevices.convertPcm(mixed,16000,1,rate,channels);line.write(pcm,0,pcm.length);lastWrite=System.nanoTime();}
            }
        }catch(LineUnavailableException|IllegalArgumentException ex){throw new IOException("Speaker unavailable or busy. Select another output and retry.",ex);}
    }
    /** Captures and converts microphone samples from device while run is current. */
    private void capture(MediaDevices.AudioDevice device,DeviceWorker<MediaDevices.AudioDevice>.Run run)throws Exception {
        try(TargetDataLine line=MediaDevices.microphone(device)){
            if(!run.current())return;var format=line.getFormat();int rate=(int)format.getSampleRate(),channels=format.getChannels(),frameSize=format.getFrameSize();line.start();run.active("Microphone live · "+rate+" Hz");
            byte[] pcm=new byte[rate/50*frameSize];int n=0;long lastRead=System.nanoTime();
            while(run.current()&&!closed){if(!line.isOpen()||System.nanoTime()-lastRead>5_000_000_000L)throw new IOException("Microphone stopped. Reconnect it and retry.");int available=Math.min(line.available(),pcm.length-n);available-=available%frameSize;if(available==0){Thread.sleep(4);continue;}int read=line.read(pcm,n,available);if(read<=0)throw new IOException("Microphone stopped. Reconnect it and retry.");n+=read;lastRead=System.nanoTime();
                if(n==pcm.length){if(run.current())send(MediaPacket.AUDIO,++audioFrame,0,1,MediaDevices.convertPcm(pcm,rate,channels,reducedQuality()?8000:16000,1));n=0;}
            }
        }catch(LineUnavailableException|IllegalArgumentException ex){throw new IOException("Microphone unavailable or busy. Select another input and retry.",ex);}
    }
    /** Reassembles packet p and forwards a complete validated JPEG to the video callback. */
    private void receiveVideo(MediaPacket p){
        byte[] image=frames.offer(p);
        if(image!=null&&safeJpeg(image))video.accept(p.source(),image);
    }
    /** Refuse decompression bombs and non-JPEG data before handing bytes to the UI. */
    public static boolean safeJpeg(byte[] image){
        if(image.length<4||image.length>MediaPacket.MAX_PARTS*MediaPacket.MAX_PAYLOAD||(image[0]&255)!=255||(image[1]&255)!=216)return false;
        try(ImageInputStream stream=ImageIO.createImageInputStream(new ByteArrayInputStream(image))){var readers=ImageIO.getImageReaders(stream);if(!readers.hasNext())return false;var reader=readers.next();try{reader.setInput(stream,true,true);return reader.getFormatName().equalsIgnoreCase("JPEG")&&reader.getWidth(0)<=640&&reader.getHeight(0)<=480;}finally{reader.dispose();}}
        catch(IOException|RuntimeException ex){return false;}
    }
    /** Launches camera capture with config and reads frames while run remains current. */
    private void captureVideo(CameraConfig config,DeviceWorker<CameraConfig>.Run run)throws Exception {
        Process process;
        try{process=new ProcessBuilder(MediaDevices.cameraCommand(config.device(),config.low(),config.rotation(),config.mirror())).start();}
        catch(IOException ex){throw new IOException("Cannot start FFmpeg. Check its installation and PATH.",ex);}
        var diagnostic=new StringBuilder();
        Thread stderr=Thread.ofVirtual().start(()->{try(var reader=new BufferedReader(new InputStreamReader(process.getErrorStream(),java.nio.charset.StandardCharsets.UTF_8))){String line;while((line=reader.readLine())!=null){synchronized(diagnostic){if(diagnostic.length()>1500)diagnostic.delete(0,diagnostic.length()-750);diagnostic.append(line,0,Math.min(line.length(),750)).append(' ');}}}catch(IOException ignored){}});
        try(var in=new BufferedInputStream(process.getInputStream())){
            int last=-1;ByteArrayOutputStream frame=null;boolean active=false;long lastFrame=System.nanoTime();
            while(run.current()&&!closed){int available=in.available();if(available==0){if(!process.isAlive())break;if(System.nanoTime()-lastFrame>10_000_000_000L)throw new IOException("Camera produced no frames. Check access, device and FFmpeg.");Thread.sleep(5);continue;}
                int b=in.read();if(b==-1)break;
                if(frame==null){if(last==255&&b==216){frame=new ByteArrayOutputStream();frame.write(255);frame.write(216);}}
                else{frame.write(b);if(frame.size()>MediaPacket.MAX_PARTS*MediaPacket.MAX_PAYLOAD)frame=null;else if(last==255&&b==217){byte[] jpeg=frame.toByteArray();frame=null;if(run.current()&&safeJpeg(jpeg)){lastFrame=System.nanoTime();if(!active){active=true;run.active("Camera live");}video.accept(endpoint,jpeg);sendVideo(jpeg,run);}}}
                last=b;
            }
        }finally{
            process.destroy();try{if(!process.waitFor(800,TimeUnit.MILLISECONDS)){process.destroyForcibly();process.waitFor();}stderr.join(500);}catch(InterruptedException ex){process.destroyForcibly();boolean interrupted=false;while(process.isAlive()){try{process.waitFor();}catch(InterruptedException again){interrupted=true;}}if(interrupted)Thread.currentThread().interrupt();}
        }
        if(run.current()){String detail;synchronized(diagnostic){detail=diagnostic.toString().strip();}throw new IOException("Camera stopped or busy. Retry or select another camera."+(detail.isEmpty()?"":" FFmpeg: "+detail.substring(0,Math.min(detail.length(),400))));}
    }
    /** Paces and fragments the JPEG for transmission while the camera run is current. */
    private void sendVideo(byte[] jpeg,DeviceWorker<CameraConfig>.Run run){
        if(reducedQuality()){
            long now=System.nanoTime();if(now-lastLowFrame<200_000_000L)return;lastLowFrame=now;
            try{var input=ImageIO.read(new ByteArrayInputStream(jpeg));if(input==null)return;
                var low=new java.awt.image.BufferedImage(160,120,java.awt.image.BufferedImage.TYPE_INT_RGB);var graphics=low.createGraphics();try{graphics.drawImage(input,0,0,160,120,null);}finally{graphics.dispose();}
                var out=new ByteArrayOutputStream();if(!ImageIO.write(low,"jpeg",out))return;jpeg=out.toByteArray();
            }catch(IOException ex){return;}
        }
        long frame=++videoFrame;int count=(jpeg.length+MediaPacket.MAX_PAYLOAD-1)/MediaPacket.MAX_PAYLOAD;for(int i=0;i<count&&!closed&&run.current();i++)send(MediaPacket.VIDEO,frame,i,count,Arrays.copyOfRange(jpeg,i*MediaPacket.MAX_PAYLOAD,Math.min(jpeg.length,(i+1)*MediaPacket.MAX_PAYLOAD)));}
    /** Stops keepalives, transport and device workers and releases media resources. */
    @Override public void close(){synchronized(this){if(closed)return;closed=true;keepalive.shutdownNow();socket.close();Arrays.fill(up,(byte)0);Arrays.fill(down,(byte)0);}micWorker.close();speakerWorker.close();cameraWorker.close();}
}
