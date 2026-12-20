package labnet.demo;
import labnet.calls.*;
import labnet.media.PrivateFiles;
import labnet.media.Wav;
import labnet.media.live.MediaPacket;
import labnet.tls.ResumeSecret;
import java.util.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.net.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipFile;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import java.io.ByteArrayOutputStream;
import java.security.GeneralSecurityException;

public final class RecordingAndRotationDemo {
    private static int checks;
    /** Counts the named check or raises an assertion when ok is false. */
    private static void check(boolean ok,String name){if(!ok)throw new AssertionError(name);checks++;}
    /** Builds a test packet for call and endpoint with the supplied counter, kind, frame and payload. */
    private static MediaPacket packet(UUID call,UUID endpoint,long count,byte kind,long frame,byte[] payload){return new MediaPacket(call,endpoint,count,endpoint,frame,System.currentTimeMillis(),kind,0,1,payload);}
    /** Encodes packet p with key and sends it through socket. */
    private static void send(DatagramSocket socket,MediaPacket p,byte[] key)throws Exception{byte[] data=p.encode(key);socket.send(new DatagramPacket(data,data.length));}
    /** Receives one datagram on socket and decodes it with key. */
    private static MediaPacket receive(DatagramSocket socket,byte[] key)throws Exception{byte[] data=new byte[1201];var d=new DatagramPacket(data,data.length);socket.receive(d);return MediaPacket.decode(data,d.getLength(),key);}
    /** Checks recording behavior and media key rotation using local test endpoints. */
    public static void main(String[] args)throws Exception{
        UUID call=UUID.randomUUID(),a=UUID.randomUUID(),b=UUID.randomUUID();byte[] seed=ResumeSecret.generate();long boundary=MediaPacket.KEY_EPOCH_PACKETS;
        check(MediaPacket.keyEpoch(boundary)==0&&MediaPacket.keyEpoch(boundary+1)==1,"epoch boundary");
        var replay=new MediaPacket.Replay();byte[] pcm=new byte[640];Arrays.fill(pcm,(byte)7);
        for(long counter:new long[]{boundary-1,boundary+1,boundary}){var p=packet(call,a,counter,MediaPacket.AUDIO,1,pcm);byte[] bytes=p.encode(seed);check(Arrays.equals(pcm,MediaPacket.decode(bytes,bytes.length,seed).payload()),"epoch roundtrip");check(replay.accept(counter),"reordering across epochs");}
        check(!replay.accept(boundary),"old-epoch replay rejected");
        byte[] ciphertext=packet(call,a,boundary+1,MediaPacket.AUDIO,2,pcm).encode(seed);ciphertext[39]^=1;
        try{MediaPacket.decode(ciphertext,ciphertext.length,seed);throw new AssertionError("counter tamper accepted");}catch(GeneralSecurityException expected){checks++;}
        try(var relay=new SecureMediaRelay(InetAddress.getLoopbackAddress(),0);var x=new DatagramSocket();var y=new DatagramSocket()){
            var up=relay.add(call);var down=relay.add(call);x.connect(InetAddress.getLoopbackAddress(),relay.port());y.connect(InetAddress.getLoopbackAddress(),relay.port());x.setSoTimeout(2000);y.setSoTimeout(2000);
            send(x,packet(call,up.endpoint(),boundary,MediaPacket.HELLO,1,new byte[]{1}),up.up());check(receive(x,up.down()).kind()==MediaPacket.HELLO,"relay old epoch");
            send(y,packet(call,down.endpoint(),1,MediaPacket.HELLO,1,new byte[]{2}),down.up());receive(y,down.down());
            send(x,packet(call,up.endpoint(),boundary+1,MediaPacket.AUDIO,1,pcm),up.up());check(Arrays.equals(receive(y,down.down()).payload(),pcm),"relay rotated epoch");
            send(x,packet(call,up.endpoint(),boundary+2,MediaPacket.VIDEO,1,new byte[]{1}),up.up());
            send(x,packet(call,up.endpoint(),boundary+3,MediaPacket.VIDEO,2,new byte[]{2}),up.up());check(receive(y,down.down()).frame()==2,"reduced receiver gets selected complete frames");
        }
        var consent=new RecordingConsent(Set.of("alice","bob"),0);
        check(!consent.approved(),"no consent by default");check(!consent.vote("outsider",consent.id(),true,1),"outsider cannot approve");check(!consent.vote("alice",UUID.randomUUID(),true,1),"stale request rejected");
        check(consent.vote("alice",consent.id(),true,1)&&!consent.approved(),"one consent insufficient");check(consent.vote("bob",consent.id(),true,2)&&consent.approved(),"unanimity required");consent.cancel();check(!consent.approved(),"withdrawal stops approval");
        var denied=new RecordingConsent(Set.of("alice","bob"),0);denied.vote("alice",denied.id(),false,1);check(!denied.vote("bob",denied.id(),true,2)&&!denied.approved(),"refusal cannot be overridden");
        var timeout=new RecordingConsent(Set.of("alice","bob"),0);check(timeout.expired(30_000_000_000L)&&!timeout.vote("alice",timeout.id(),true,30_000_000_000L),"consent timeout");
        Path dir=Files.createTempDirectory("pms-recording-test-");
        try{
            PrivateFiles.directory(dir);if(Files.getFileStore(dir).supportsFileAttributeView("posix"))check(Files.getPosixFilePermissions(dir).equals(PosixFilePermissions.fromString("rwx------")),"private directory");
            var recording=new CallRecording(dir,UUID.randomUUID(),Map.of(a,"alice",b,"bob"));
            check(!recording.offer(packet(call,UUID.randomUUID(),1,MediaPacket.AUDIO,1,pcm)),"nonconsenting endpoint excluded");
            check(recording.offer(packet(call,a,1,MediaPacket.AUDIO,1,pcm)),"consented audio queued");
            var image=new ByteArrayOutputStream();ImageIO.write(new BufferedImage(32,32,BufferedImage.TYPE_INT_RGB),"jpg",image);check(recording.offer(packet(call,b,1,MediaPacket.VIDEO,1,image.toByteArray())),"consented video queued");
            recording.stop("CONSENT_REVOKED");check(!recording.offer(packet(call,a,2,MediaPacket.AUDIO,2,pcm)),"no packets accepted after stop");
            Path result=recording.completed().get(15,TimeUnit.SECONDS);check(Files.isRegularFile(result),"actual recording ZIP");
            try(var zip=new ZipFile(result.toFile())){
                var audio=zip.getEntry("audio/"+a+".wav");check(audio!=null,"playable WAV track");byte[] bytes=zip.getInputStream(audio).readAllBytes();check(Wav.parse(bytes,bytes.length).sampleRate()==16000,"WAV header validated");
                check(zip.stream().anyMatch(e->e.getName().startsWith("video/"+b+"/")&&e.getName().endsWith(".jpg")),"video frame stored");
                check(new String(zip.getInputStream(zip.getEntry("participants.txt")).readAllBytes(),java.nio.charset.StandardCharsets.UTF_8).contains("CONSENT_REVOKED"),"consent stop reason stored");
            }
        }finally{try(var files=Files.walk(dir)){for(Path p:files.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}}
        String configured = System.getenv("PMS_RECORDINGS_DIR");
        Path expectedRoot = (configured == null || configured.isBlank()
                ? Path.of(".local", "recordings")
                : Path.of(configured)).toAbsolutePath().normalize();

        UUID testCall = UUID.randomUUID();
        UUID recordingId = UUID.randomUUID();
        Path expectedArchive = expectedRoot.resolve(recordingId + ".zip");

        try (var relay = new SecureMediaRelay(InetAddress.getLoopbackAddress(), 0)) {
            var participant = relay.add(testCall);
            var secondParticipant = relay.add(testCall);
            var capture = relay.startRecording(
                    testCall,
                    recordingId,
                    Map.of(participant.endpoint(), "alice", secondParticipant.endpoint(), "bob")
            );

            check(capture.offer(packet(testCall, participant.endpoint(),
                    1, MediaPacket.AUDIO, 1, pcm)), "relay recording accepts audio");

            relay.stopRecording(testCall, "TEST_COMPLETE");

            Path result = capture.completed().get(15, TimeUnit.SECONDS);

            check(result.toAbsolutePath().normalize().equals(expectedArchive),
                    "recording uses configured storage path");

            check(Files.isRegularFile(result), "relay recording archive exists");

            try (var zip = new ZipFile(result.toFile())) {
                check(zip.getEntry("participants.txt") != null,
                        "relay recording manifest exists");
                check(zip.getEntry("audio/" + participant.endpoint() + ".wav") != null,
                        "relay recording audio exists");
            }

            System.out.println("PASS recording storage path: " + expectedRoot);
        } finally {
            Files.deleteIfExists(expectedArchive);
        }

        System.out.println("PASS rotation, consent, recording archive, adaptive forwarding and privacy: "+checks+" assertions");
    }
}
