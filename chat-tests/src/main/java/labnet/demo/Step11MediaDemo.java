package labnet.demo;

import labnet.calls.SecureMediaRelay;
import labnet.media.live.MediaPacket;
import labnet.media.live.MediaClient;
import labnet.media.live.DeviceWorker;
import labnet.media.live.MediaDevices;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import labnet.tls.ResumeSecret;
import labnet.security.LoginLimiter;
import java.net.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.security.GeneralSecurityException;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import java.io.ByteArrayOutputStream;

/** No DB/devices: real UDP sockets, authenticated frames, reordering and isolation. */
public final class Step11MediaDemo {
    private static int checks;
    /** Counts the named media check or raises an assertion when ok is false. */
    private static void check(boolean ok,String name){if(!ok)throw new AssertionError(name);checks++;}
    private static final class Client implements AutoCloseable {
        final UUID call; final SecureMediaRelay.Credentials keys;final DatagramSocket socket;
        long sequence;
        /** Allocates an endpoint for call and opens a UDP socket to relay. */
        Client(SecureMediaRelay relay,UUID call)throws Exception{this.call=call;keys=relay.add(call);socket=new DatagramSocket();socket.connect(InetAddress.getLoopbackAddress(),relay.port());socket.setSoTimeout(2000);}
        /** Encodes and sends payload with the requested kind, frame, part index and fragment count. */
        byte[] send(byte kind,long frame,int part,int parts,byte[] payload)throws Exception {
            var p=new MediaPacket(call,keys.endpoint(),++sequence,keys.endpoint(),frame,System.currentTimeMillis(),kind,part,parts,payload);
            byte[] data=p.encode(keys.up());raw(data);return data;
        }
        /** Sends prebuilt datagram data through the connected test socket. */
        void raw(byte[] data)throws Exception{socket.send(new DatagramPacket(data,data.length));}
        /** Receives and decodes one relay datagram for this client. */
        MediaPacket receive()throws Exception{byte[] bytes=new byte[1201];var d=new DatagramPacket(bytes,bytes.length);socket.receive(d);return MediaPacket.decode(bytes,d.getLength(),keys.down());}
        /** Registers the endpoint with a probe and checks its acknowledgement. */
        void hello()throws Exception{send(MediaPacket.HELLO,0,0,1,new byte[0]);check(receive().kind()==MediaPacket.HELLO,"authenticated relay handshake");}
        /** Asserts that no media packet arrives within the observation window. */
        void none()throws Exception{socket.setSoTimeout(250);try{receive();throw new AssertionError("Unexpected UDP packet");}catch(SocketTimeoutException expected){checks++;}finally{socket.setSoTimeout(2000);}}
        /** Closes the test socket and erases the endpoint's media keys. */
        @Override public void close(){socket.close();Arrays.fill(keys.up(),(byte)0);Arrays.fill(keys.down(),(byte)0);}
    }
    /** Waits for the requested revision and phase in the device state queue. */
    private static DeviceWorker.State phase(LinkedBlockingQueue<DeviceWorker.State> states,long revision,DeviceWorker.Phase phase)throws Exception{
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);while(System.nanoTime()<end){var state=states.poll(100,TimeUnit.MILLISECONDS);if(state!=null&&state.revision()==revision&&state.phase()==phase)return state;}throw new AssertionError("Missing device phase "+phase+" for revision "+revision);
    }
    /** Exercises device changes and shutdown using a controlled worker and observed state transitions. */
    private static void deviceLifecycle()throws Exception {
        var states=new LinkedBlockingQueue<DeviceWorker.State>();var active=new AtomicInteger();var released=new AtomicInteger();
        var worker=new DeviceWorker<String>("fake-device",(config,run)->{
            if(config.equals("busy"))throw new java.io.IOException("Device busy");
            if(active.incrementAndGet()!=1)throw new AssertionError("Overlapping owners");
            try{run.active(config);while(run.current())Thread.sleep(5);}finally{active.decrementAndGet();released.incrementAndGet();}
        },states::add);
        try{
            long failed=worker.request("busy");check(phase(states,failed,DeviceWorker.Phase.FAILED).message().equals("Device busy"),"busy device reported");
            long a=worker.request("mic A");phase(states,a,DeviceWorker.Phase.ACTIVE);check(active.get()==1,"retry opens device");
            long b=worker.request("mic B");phase(states,b,DeviceWorker.Phase.ACTIVE);check(active.get()==1&&released.get()==1,"selection releases old device first");
            long off=worker.request(null);phase(states,off,DeviceWorker.Phase.OFF);check(active.get()==0&&released.get()==2,"off confirmed after release");
            long again=worker.request("mic A");phase(states,again,DeviceWorker.Phase.ACTIVE);check(active.get()==1,"reactivation after off");
            worker.request("mic B");long last=worker.request(null);phase(states,last,DeviceWorker.Phase.OFF);check(active.get()==0,"rapid requests end off");
            long finalRun=worker.request("mic A");phase(states,finalRun,DeviceWorker.Phase.ACTIVE);
        }finally{worker.close();}
        check(worker.awaitStopped(3000)&&active.get()==0,"close releases device");
        var cameras=MediaDevices.parseDirectShow("[dshow] \"Camo\" (video)\n[dshow] \"Razer Kiyo V2 X\" (video)\n[dshow] \"Microphone\" (audio)\n[dshow] \"Camo\" (video)");
        check(cameras.size()==2,"camera enumeration ignores audio and duplicates");check(cameras.get(1).input().equals("Razer Kiyo V2 X"),"device names with spaces");
        byte[] stereo=new byte[960*4];for(int i=0;i<960;i++){stereo[i*4]=(byte)0xE8;stereo[i*4+1]=3;stereo[i*4+2]=(byte)0xD0;stereo[i*4+3]=7;}
        byte[] mono=MediaDevices.convertPcm(stereo,48000,2,16000,1);check(mono.length==640&&((mono[0]&255)|(mono[1]<<8))==1500,"48 kHz stereo downmix to wire format");
        byte[] out=MediaDevices.convertPcm(mono,16000,1,44100,2);check(out.length==882*4&&((out[2]&255)|(out[3]<<8))==1500,"44.1 kHz stereo playback conversion");
        var normal=MediaDevices.cameraCommand(cameras.get(1),false,90,true);var low=MediaDevices.cameraCommand(cameras.get(1),true,270,false);
        check(normal.contains("7")&&normal.stream().anyMatch(x->x.contains("transpose=clock,hflip,scale=320:240")),"normal quality and rotation/mirror");
        check(low.contains("10")&&low.stream().anyMatch(x->x.contains("transpose=cclock,scale=160:120")),"low quality and rotation");
    }
    /** Checks media transport, relay behavior and device lifecycle with local fixtures. */
    public static void main(String[] args)throws Exception {
        byte[] secret=ResumeSecret.generate();check(secret.length==32,"256-bit token");check(Arrays.equals(secret,ResumeSecret.decode(ResumeSecret.encode(secret))),"token encoding");check(!Arrays.equals(secret,ResumeSecret.digest(secret)),"digest only");check(!Arrays.equals(secret,ResumeSecret.generate()),"fresh randomness");
        var clock=new AtomicLong();var limiter=new LoginLimiter(clock::get,3,10);for(int i=0;i<3;i++)check(limiter.allow("alice","ip"),"registration budget");check(!limiter.allow("alice","other-ip"),"account registration budget");for(int i=0;i<7;i++)check(limiter.allow("user"+i,"ip"),"registration IP budget");check(!limiter.allow("other","ip"),"IP rotation by username denied");clock.addAndGet(TimeUnit.MINUTES.toNanos(1));check(limiter.allow("alice","ip"),"window expiry");
        var replay=new MediaPacket.Replay();check(replay.accept(3)&&replay.accept(1)&&replay.accept(2),"out-of-order accepted");check(!replay.accept(2),"duplicate refused");check(replay.accept(100)&&!replay.accept(3),"old packet refused");
        UUID call=UUID.randomUUID(),id=UUID.randomUUID();byte[] pcm=new byte[640];Arrays.fill(pcm,(byte)42);var p=new MediaPacket(call,id,1,id,1,1,MediaPacket.AUDIO,0,1,pcm);byte[] encoded=p.encode(secret);check(encoded.length<=1200,"MTU budget");check(Arrays.equals(MediaPacket.decode(encoded,encoded.length,secret).payload(),pcm),"AES-GCM roundtrip");
        byte[] changed=encoded.clone();changed[changed.length-1]^=1;try{MediaPacket.decode(changed,changed.length,secret);throw new AssertionError("tampering accepted");}catch(GeneralSecurityException expected){checks++;}
        changed=encoded.clone();changed[10]^=1;try{MediaPacket.decode(changed,changed.length,secret);throw new AssertionError("header tampering accepted");}catch(GeneralSecurityException expected){checks++;}
        try{MediaPacket.decode(encoded,encoded.length,ResumeSecret.generate());throw new AssertionError("wrong key accepted");}catch(GeneralSecurityException expected){checks++;}
        try(var relay=new SecureMediaRelay(InetAddress.getLoopbackAddress(),0);var a=new Client(relay,call);var b=new Client(relay,call);var c=new Client(relay,call);var outsider=new Client(relay,UUID.randomUUID())){
            a.hello();b.hello();c.hello();outsider.hello();byte[] packet=a.send(MediaPacket.AUDIO,1,0,1,pcm);
            for(var receiver:List.of(b,c)){var got=receiver.receive();check(got.source().equals(a.keys.endpoint())&&Arrays.equals(got.payload(),pcm),"three-party audio forwarding");}
            a.none();outsider.none();a.raw(packet);b.none();c.none();
            // Corrupt authenticated data and confirm it is not routed.
            packet[packet.length-1]^=1;a.raw(packet);b.none();
            byte[] fragment={1,2,3};a.send(MediaPacket.VIDEO,2,1,2,fragment);a.send(MediaPacket.VIDEO,2,0,2,new byte[]{4,5});
            for(var receiver:List.of(b,c)){check(receiver.receive().parts()==2,"video fragment metadata");check(receiver.receive().frame()==2,"video frame ID");}
            relay.remove(b.keys.endpoint());a.send(MediaPacket.AUDIO,3,0,1,pcm);check(c.receive().frame()==3,"remaining participant receives");b.none();
        }
        try(var relay=new SecureMediaRelay(InetAddress.getLoopbackAddress(),0);var a=new Client(relay,call);var b=new Client(relay,call);var c=new Client(relay,call)){
            a.hello();c.hello();b.send(MediaPacket.HELLO,123,0,1,new byte[]{0});var feedback=b.receive();
            check(feedback.kind()==MediaPacket.HELLO&&feedback.frame()==123&&feedback.payload().length==16,"C05 authenticated relay feedback");
            a.send(MediaPacket.VIDEO,1,0,1,new byte[]{1,2,3});check(c.receive().kind()==MediaPacket.VIDEO,"C11 enabled video receives");b.none();
            a.send(MediaPacket.AUDIO,2,0,1,new byte[320]);for(var target:List.of(b,c))check(target.receive().payload().length==320,"C04 reduced audio reaches both receivers");
            b.send(MediaPacket.HELLO,124,0,1,new byte[]{1});b.receive();a.send(MediaPacket.VIDEO,3,0,1,new byte[]{1,2,3});
            check(b.receive().frame()==3&&c.receive().frame()==3,"C11 receiver video can be restored");
        }
        var out=new ByteArrayOutputStream();ImageIO.write(new BufferedImage(320,240,BufferedImage.TYPE_INT_RGB),"jpg",out);check(MediaClient.safeJpeg(out.toByteArray()),"valid bounded JPEG");out.reset();ImageIO.write(new BufferedImage(1000,1000,BufferedImage.TYPE_INT_RGB),"jpg",out);check(!MediaClient.safeJpeg(out.toByteArray()),"oversized image refused");
        deviceLifecycle();
        labnet.media.live.MediaBufferDemo.main(args);
        System.out.println("PASS Step 11 media and security ("+checks+" assertions)");
    }
}
