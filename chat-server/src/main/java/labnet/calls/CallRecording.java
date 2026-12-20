package labnet.calls;
import labnet.media.PrivateFiles;
import labnet.media.live.*;
import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.*;

/** A bounded, server-local recording: PCM WAV tracks, complete MJPEG frames, and a server-clock index.
 * No disk I/O on the relay thread. offer() is called only after authentication and consent.
 * A recording never continues after a participant leaves, revokes consent, or the queue/disk limit is hit. */
public final class CallRecording implements AutoCloseable {
    private static final long MAX_BYTES=100L*1024*1024,MAX_NANOS=600_000_000_000L,RESERVE=450L*1024*1024;
    private static long reserved;
    /** Checks recording space under root and reserves capacity for another writer. */
    private static synchronized void reserve(Path root)throws IOException{
        long used;try(var files=Files.list(root)){used=files.filter(Files::isRegularFile).mapToLong(p->{try{return Files.size(p);}catch(IOException e){return RESERVE;}}).sum();}
        if(used+reserved+RESERVE>1024L*1024*1024||Files.getFileStore(root).getUsableSpace()<reserved+RESERVE+100L*1024*1024)throw new IOException("Recording disk quota");reserved+=RESERVE;
    }
    /** Returns one recording's capacity to the shared budget. */
    private static synchronized void release(){reserved-=RESERVE;}
    private record Entry(MediaPacket packet,long elapsed){}
    private final ArrayBlockingQueue<Entry> queue=new ArrayBlockingQueue<>(512);
    private final long started=System.nanoTime();private final Instant startedAt=Instant.now();
    private final UUID id;private final Path root;private final Map<UUID,String> members;
    private final CompletableFuture<Path> completed=new CompletableFuture<>();
    private boolean accepting=true;private String reason="STOPPED";private long bytes;private final Thread writer;
    /** Prepares a recording under root for id with a fixed set of consenting members. */
    public CallRecording(Path root,UUID id,Map<UUID,String> members){
        if(members.size()<2||members.size()>8)throw new IllegalArgumentException("Invalid consent roster");
        this.root=root.toAbsolutePath().normalize();this.id=id;this.members=Map.copyOf(members);
        writer=Thread.ofPlatform().daemon().name("pms-recording-"+id).start(this::write);
    }
    /** Returns the recording identifier. */
    public UUID id(){return id;}
    /** Reports whether the writer still accepts media packets. */
    public synchronized boolean accepting(){return accepting;}
    /** Returns the recorded reason for stopping capture. */
    public synchronized String reason(){return reason;}
    /** Exposes the asynchronous outcome of finalizing the recording. */
    public CompletableFuture<Path> completed(){return completed;}
    /** Queues an eligible member's media packet while recording is active. */
    public synchronized boolean offer(MediaPacket packet){
        if(!accepting||packet.kind()==MediaPacket.HELLO||!members.containsKey(packet.source()))return false;
        long elapsed=System.nanoTime()-started;
        if(elapsed>=MAX_NANOS||bytes+packet.payload().length>MAX_BYTES){stop("RECORDING_LIMIT");return false;}
        var copy=new MediaPacket(packet.call(),packet.endpoint(),packet.counter(),packet.source(),packet.frame(),packet.timestamp(),packet.kind(),packet.part(),packet.parts(),packet.payload().clone());
        if(!queue.offer(new Entry(copy,elapsed))){stop("QUEUE_LIMIT");return false;}
        bytes+=copy.payload().length;return true;
    }
    /** Stops accepting packets and retains the first reason supplied in why. */
    public synchronized void stop(String why){if(accepting){accepting=false;reason=why;}}
    /** Requests a normal stop so the writer can finish the archive. */
    @Override public void close(){stop("STOPPED");}
    private static final class Audio implements AutoCloseable {
        final Path path;final RandomAccessFile file;long anchorFrame=-1,anchorBin;long lastElapsed=-1,lastFrame=-1;
        /** Opens a private audio file at path and reserves room for its WAV header. */
        Audio(Path path)throws IOException{this.path=path;file=new RandomAccessFile(path.toFile(),"rw");file.setLength(44);PrivateFiles.file(path);}
        /** Places packet p on the audio timeline using elapsed nanoseconds and 20 ms slots. */
        void add(MediaPacket p,long elapsed)throws IOException{
            long bin=elapsed/20_000_000L;
            // Re-anchor when microphone restarts after silence. Never trust a client timestamp for file offsets.
            if(anchorFrame<0||lastElapsed>=0&&elapsed-lastElapsed>1_000_000_000L&&p.frame()>lastFrame){anchorFrame=p.frame();anchorBin=bin;}
            long difference=p.frame()-anchorFrame;
            if(difference<-50||difference>30_000)return;
            long at=anchorBin+difference;if(at<0||at>=30_000||Math.abs(at-bin)>100)return;
            byte[] pcm=p.payload();if(pcm.length==320)pcm=MediaDevices.convertPcm(pcm,8000,1,16000,1);
            file.seek(44+at*640);file.write(pcm);lastElapsed=Math.max(lastElapsed,elapsed);lastFrame=Math.max(lastFrame,p.frame());
        }
        /** Writes the final WAV sizes into the reserved header and closes the track. */
        @Override public void close()throws IOException{
            long length=file.length()-44;file.seek(0);
            var h=ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
            h.putInt(0x46464952).putInt((int)(36+length)).putInt(0x45564157).putInt(0x20746d66).putInt(16).putShort((short)1).putShort((short)1).putInt(16000).putInt(32000).putShort((short)2).putShort((short)16).putInt(0x61746164).putInt((int)length);
            try{file.write(h.array());}finally{file.close();}
        }
    }
    /** Adds content to the open ZIP stream under the given entry name. */
    private static void add(ZipOutputStream zip,String name,byte[] content)throws IOException{zip.putNextEntry(new ZipEntry(name));zip.write(content);zip.closeEntry();}
    /** Drains recorded media into per-member tracks, finalizes the archive and releases reserved space. */
    private void write(){Path temp=null;boolean reservation=false;Map<UUID,Audio> audio=new HashMap<>();
        try{
            PrivateFiles.directory(root);reserve(root);reservation=true;
            temp=Files.createTempDirectory(root,".recording-");PrivateFiles.directory(temp);Path archive=temp.resolve("capture.zip");
            var video=new VideoFrames(System::nanoTime);StringBuilder index=new StringBuilder("elapsed_ms\tsource\tframe\tpath\n");
            try(var zip=new ZipOutputStream(Files.newOutputStream(archive,StandardOpenOption.CREATE_NEW))){
                PrivateFiles.file(archive);
                while(accepting()||!queue.isEmpty()){
                    Entry e=queue.poll(100,TimeUnit.MILLISECONDS);if(e==null){if(System.nanoTime()-started>=MAX_NANOS)stop("RECORDING_LIMIT");continue;}
                    MediaPacket p=e.packet();if(p.kind()==MediaPacket.AUDIO){
                        Audio track=audio.get(p.source());if(track==null){track=new Audio(temp.resolve(p.source()+".wav"));audio.put(p.source(),track);}track.add(p,e.elapsed());
                    }else if(p.kind()==MediaPacket.VIDEO){byte[] jpeg=video.offer(p);if(jpeg!=null&&MediaClient.safeJpeg(jpeg)){
                        String name="video/"+p.source()+"/"+String.format(Locale.ROOT,"%012d-%020d.jpg",e.elapsed()/1_000_000,p.frame());add(zip,name,jpeg);index.append(e.elapsed()/1_000_000).append('\t').append(p.source()).append('\t').append(p.frame()).append('\t').append(name).append('\n');
                    }}
                }
                for(var entry:audio.entrySet()){entry.getValue().close();zip.putNextEntry(new ZipEntry("audio/"+entry.getKey()+".wav"));Files.copy(entry.getValue().path,zip);zip.closeEntry();}audio.clear();
                StringBuilder manifest=new StringBuilder("PMS consented recording v1\nrecordingId="+id+"\nstartedAt="+startedAt+"\nstopReason="+reason()+"\nAll listed participants explicitly consented to this capture.\n");
                members.forEach((source,user)->manifest.append(source).append('\t').append(user).append('\n'));
                add(zip,"participants.txt",manifest.toString().getBytes(StandardCharsets.UTF_8));add(zip,"video-index.tsv",index.toString().getBytes(StandardCharsets.UTF_8));
            }
            Path result=root.resolve(id+".zip");Files.move(archive,result);PrivateFiles.file(result);completed.complete(result);
        }catch(Exception failure){
            stop("RECORDING_FAILED");
            System.getLogger(CallRecording.class.getName()).log(
                    System.Logger.Level.ERROR,
                    "Recording failed: " + id,
                    failure
            );
            completed.completeExceptionally(failure);
        }
        finally{for(Audio track:audio.values())try{track.close();}catch(IOException ignored){}if(temp!=null)try(var files=Files.walk(temp)){for(Path p:files.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}catch(IOException ignored){}if(reservation)release();queue.clear();}
    }
}
