package labnet.client;

import com.fasterxml.jackson.databind.node.ObjectNode;
import labnet.Frame;
import labnet.protocol.JsonCodec;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Durable, manual-retry message requests, scoped to a server-issued account UUID. No secrets. */
public final class LocalOutbox {
    public static final int LIMIT=100;
    private final Path directory;
    public LocalOutbox(Path root, UUID scope) { directory=root.resolve(scope.toString()); }
    private Path file(UUID id) { return directory.resolve(id+".json"); }
    private static UUID validate(ObjectNode request) throws IOException {
        if(!"MESSAGE_SEND".equals(request.path("type").asText()) || !request.path("chatId").isIntegralNumber() || request.path("chatId").asLong()<=0 ||
            !JsonCodec.onlyFields(request,Set.of("type","chatId","clientMessageId","content","quotes","forwardId","attachmentId"))) throw new IOException("Invalid saved message request");
        try { return UUID.fromString(request.path("clientMessageId").asText()); }
        catch(IllegalArgumentException ex) { throw new IOException("Invalid saved client ID",ex); }
    }
    public synchronized Map<UUID,ObjectNode> load() throws IOException {
        var result=new LinkedHashMap<UUID,ObjectNode>();
        if(!Files.exists(directory)) return result;
        try(var files=Files.newDirectoryStream(directory,"*.json")) {
            for(Path path:files) {
                if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid outbox file");
                byte[] bytes;
                try(var in=Files.newInputStream(path)) { bytes=in.readNBytes(Frame.MAX_PAYLOAD+1); }
                if(bytes.length>Frame.MAX_PAYLOAD-8 || !(JsonCodec.parse(bytes) instanceof ObjectNode request)) throw new IOException("Invalid outbox entry");
                UUID id=validate(request);
                if(!path.equals(file(id)) || result.size()>=LIMIT) throw new IOException("Outbox is invalid or exceeds its limit");
                result.put(id,request);
            }
        }
        return result;
    }
    public synchronized void save(ObjectNode request) throws IOException {
        UUID id=validate(request);byte[] bytes=JsonCodec.encode(request);
        if(bytes.length>Frame.MAX_PAYLOAD-8) throw new IOException("Outbox entry too large");
        labnet.media.PrivateFiles.directory(directory);
        if(Files.exists(file(id))) {
            ObjectNode old=load().get(id);
            // Compare the same JSON representation that is persisted. A small long
            // is decoded as an int; the wire value and original UUID are unchanged.
            if(!JsonCodec.parse(bytes).equals(old))throw new IOException("Saved client ID conflict");
            return;
        }
        if(load().size()>=LIMIT)throw new IOException("Outbox is full");
        Path tmp=Files.createTempFile(directory,"request-",".tmp");
        try {
            labnet.media.PrivateFiles.file(tmp);
            try(var channel=java.nio.channels.FileChannel.open(tmp,StandardOpenOption.WRITE)) {
                var buffer=java.nio.ByteBuffer.wrap(bytes);while(buffer.hasRemaining())channel.write(buffer);channel.force(true);
            }
            Files.move(tmp,file(id),StandardCopyOption.ATOMIC_MOVE);
        } finally { Files.deleteIfExists(tmp); }
    }
    public synchronized void remove(UUID id) throws IOException { Files.deleteIfExists(file(id)); }
}
