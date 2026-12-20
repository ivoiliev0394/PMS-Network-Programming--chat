package labnet.demo;

import labnet.security.LoginLimiter;
import labnet.media.ChatPhoto;
import labnet.client.LocalOutbox;
import labnet.protocol.JsonCodec;
import java.io.*;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import javax.imageio.ImageIO;

/** No DB, no microphone, no persistent changes to the project. */
public final class BacklogDemo {
    private static int checks;
    /** Counts a successful check or fails with message when ok is false. */
    private static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);checks++;}
    /** Creates an in-memory PNG with the requested width and height. */
    private static String png(int width,int height)throws IOException {
        var out=new ByteArrayOutputStream();ImageIO.write(new BufferedImage(width,height,BufferedImage.TYPE_INT_RGB),"PNG",out);
        return Base64.getEncoder().encodeToString(out.toByteArray());
    }
    /** Asserts that the photo validator rejects the supplied image data. */
    private static void rejectPhoto(String data)throws Exception {
        try{ChatPhoto.validate(data);}catch(IOException expected){check(true,"photo rejected");return;}throw new AssertionError("Invalid photo accepted");
    }
    /** Runs regression checks for login limits, photo validation and outstanding chat features. */
    public static void main(String[] args)throws Exception {
        var clock=new AtomicLong();var limiter=new LoginLimiter(clock::get);
        for(int i=0;i<8;i++)check(limiter.allow("alice","ip"+i),"attempt budget");
        check(!limiter.allow("alice","new-ip"),"new connection/IP cannot bypass account budget");
        clock.addAndGet(TimeUnit.MINUTES.toNanos(1));check(limiter.allow("alice","ip0"),"window expiry");
        var ipLimiter=new LoginLimiter(clock::get);
        for(int i=0;i<60;i++)check(ipLimiter.allow("name"+i,"same-ip"),"IP attempt budget");
        check(!ipLimiter.allow("new-name","same-ip"),"new username cannot bypass IP budget");
        String photo=png(32,32);check(ChatPhoto.validate(photo).equals(photo),"valid PNG");
        rejectPhoto("not-base64!");rejectPhoto(png(513,16));rejectPhoto(Base64.getEncoder().encodeToString(new byte[ChatPhoto.MAX_BYTES+1]));
        Path dir=Files.createTempDirectory("pms-outbox-test-");
        try {
            Path photoPath=dir.resolve("large.png");
            var large=new BufferedImage(820,640,BufferedImage.TYPE_INT_RGB);
            var random=new Random(42);
            for(int y=0;y<large.getHeight();y++)for(int x=0;x<large.getWidth();x++)large.setRGB(x,y,random.nextInt());
            ImageIO.write(large,"png",photoPath.toFile());
            var prepared=labnet.media.PhotoPreparation.prepare(photoPath);
            check(ChatPhoto.validate(prepared).equals(prepared),"large image converted to valid portrait");
            check(Base64.getDecoder().decode(prepared).length<=ChatPhoto.MAX_BYTES,"portrait within frame budget");
            Path source=dir.resolve("source.bin"), destination=dir.resolve("export.bin");
            Files.write(source,new byte[]{1,2,3,4});
            String hash=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(new byte[]{1,2,3,4}));
            check(labnet.media.VerifiedFile.matches(source,4,hash),"cache digest matches");
            labnet.media.VerifiedFile.copy(source,destination,4,hash);
            check(Arrays.equals(Files.readAllBytes(source),Files.readAllBytes(destination)),"verified export exact bytes");
            Files.write(source,new byte[]{4,3,2,1});
            check(!labnet.media.VerifiedFile.matches(source,4,hash),"same-size corruption detected");
            try { labnet.media.VerifiedFile.copy(source,destination,4,hash);throw new AssertionError("Corrupt export accepted"); } catch(IOException expected) {check(true,"corrupt export refused");}
            check(labnet.media.VerifiedFile.matches(destination,4,hash),"existing destination preserved on failure");
            UUID scope=UUID.randomUUID(),id=UUID.randomUUID();
            var request=JsonCodec.object("MESSAGE_SEND").put("chatId",3).put("clientMessageId",id.toString()).put("content","Retry after restart");
            var first=new LocalOutbox(dir,scope);first.save(request);first.save(request);
            var reopened=new LocalOutbox(dir,scope);check(reopened.load().size()==1&&reopened.load().get(id).equals(request),"restart keeps original UUID and body");
            check(new LocalOutbox(dir,UUID.randomUUID()).load().isEmpty(),"account isolation");
            try{reopened.save(request.deepCopy().put("content","changed"));throw new AssertionError("ID conflict accepted");}catch(IOException expected){check(true,"ID conflict rejected");}
            reopened.remove(id);check(new LocalOutbox(dir,scope).load().isEmpty(),"confirmed request removed");
            // JavaFX uses long chat/message IDs; JSON reparses small values as int.
            for(int kind=0;kind<3;kind++) {
                UUID retryId=UUID.randomUUID();
                var actual=JsonCodec.object("MESSAGE_SEND").put("chatId",3L).put("clientMessageId",retryId.toString());
                if(kind==0) { actual.put("content","Retry with quotes"); actual.set("quotes",JsonCodec.tree(List.of(7L,8L))); }
                if(kind==1) actual.put("forwardId",7L);
                if(kind==2) actual.put("attachmentId",UUID.randomUUID().toString());
                var disk=new LocalOutbox(dir,scope);disk.save(actual);
                disk.save(actual);check(disk.load().size()==1,"same in-memory long IDs can retry");
                var afterRestart=new LocalOutbox(dir,scope);
                afterRestart.save(actual);check(afterRestart.load().get(retryId).equals(JsonCodec.parse(JsonCodec.encode(actual))),"restart preserves wire values and UUID");
                try{afterRestart.save(actual.deepCopy().put("chatId",4L));throw new AssertionError("ID conflict accepted");}catch(IOException expected){check(true,"changed chat ID refused");}
                afterRestart.remove(retryId);check(afterRestart.load().isEmpty(),"retry entry removed after confirmation");
            }
        }finally{try(var files=Files.walk(dir)){for(Path p:files.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}}
        System.out.println("PASS backlog local validation ("+checks+" assertions)");
    }
}
