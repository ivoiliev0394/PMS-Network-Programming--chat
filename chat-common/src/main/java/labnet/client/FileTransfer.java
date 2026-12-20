package labnet.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import labnet.Frame;
import labnet.media.Wav;
import labnet.protocol.JsonCodec;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.Set;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.*;

/**
 * Step 9: sends and fetches files in parts over an online {@link ChatService} (see docs/PROTOCOL.md).
 *
 * <p>Every transfer runs on a virtual thread of its own and keeps at most two parts on the way; all transfers
 * of one account share two of the four in-flight slots, so chat messages are never stuck behind a file.
 * A part whose reply is lost is simply sent again: the server writes it to the same place. Progress and the
 * result arrive on the service's callbacks executor (the JavaFX thread in the UI).
 */
public final class FileTransfer<T> {
    /** Requests of all transfers of one account on the way at the same time (of the four allowed). */
    public static final int MAX_FILE_REQUESTS = 2;
    static final int WINDOW = 2, ATTEMPTS = 3;
    static final long PROGRESS_EVERY_MS = 100, RETRY_PAUSE_MS = 250;

    /** Called on the callbacks executor with the bytes done so far and the total size. */
    public interface Progress {
        /** Reports completed bytes and total bytes for the transfer. */
        void update(long done, long total); }

    /** A finished upload: send it with MESSAGE_SEND {@code attachmentId}. */
    public record Uploaded(long attachmentId, String fileName, long size, String sha256, Integer durationMs) {}

    /** What FILE_DOWNLOAD_OPEN said about the file. */
    public record Remote(long attachmentId, String fileName, String contentType, long size, String sha256) {}

    private final CompletableFuture<T> result;
    private volatile Thread worker;
    private volatile boolean cancelled;

    /** Starts named transfer work and routes its result through the chat service. */
    private FileTransfer(ChatService service, String name, Work<T> work) {
        var outcome = new CompletableFuture<T>();
        result = service.deliver(outcome);
        worker = Thread.ofVirtual().name(name).unstarted(() -> {
            try { outcome.complete(work.run(this)); }
            catch (Throwable failure) {
                outcome.completeExceptionally(cancelled ? new CancellationException("Transfer cancelled") : unwrap(failure));
            }
        });
        worker.start();
    }

    private interface Work<T> {
        /** Performs one unit of file work with access to the owning transfer. */
        T run(FileTransfer<T> transfer) throws Exception; }

    /** Completes on the callbacks executor; a cancelled transfer ends with {@link CancellationException}. */
    public CompletableFuture<T> result() { return result; }

    /** Stops the transfer; an unfinished upload is cancelled on the server too, a partial download deleted. */
    public void cancel() {
        cancelled = true;
        Thread running = worker;
        if (running != null) running.interrupt();
    }

    /** Checks whether cancellation has been requested. */
    public boolean cancelled() { return cancelled; }

    // ---------------------------------------------------------------- upload

    /** Uploads file through service and reports progress, inferring contentType when null. Voice uploads require
     * WAV audio. The returned attachment ID is sent in a separate message. */
    public static FileTransfer<Uploaded> upload(ChatService service, Path file, String contentType, boolean voice,
                                                Progress progress) {
        return new FileTransfer<>(service, "file-upload-" + service.name(),
                transfer -> transfer.sendFile(service, file, contentType, voice, progress,false));
    }

    /** Starts a resumable upload of file through service using contentType, voice mode and a progress callback. */
    public static FileTransfer<Uploaded> uploadResumable(ChatService service,Path file,String contentType,boolean voice,Progress progress){
        return new FileTransfer<>(service,"file-resume-"+service.name(),t->t.sendFile(service,file,contentType,voice,progress,true));
    }
    /** Sends file through service with the requested type and voice flag, reporting progress and honoring the
     * resume policy. */
    private Uploaded sendFile(ChatService service, Path file, String requestedType, boolean voice, Progress progress,boolean resumable)
            throws Exception {
        final long login = service.loginGeneration();
        long limit = service.maxFileBytes();
        int partBytes = service.filePartBytes();
        if (limit <= 0 || partBytes <= 0) throw new ChatService.LocalReject("The server does not accept files");
        if (!Files.isRegularFile(file)) throw new ChatService.LocalReject("Not a file");
        long size = Files.size(file);
        if (size == 0) throw new ChatService.LocalReject("The file is empty");
        if (size > limit) throw new ChatService.ServerError("FILE_TOO_LARGE");
        String type = voice ? Wav.CONTENT_TYPE : contentType(file, requestedType);
        String sha256 = sha256(file);
        ObjectNode start = JsonCodec.object("FILE_UPLOAD_START").put("fileName", file.getFileName().toString())
                .put("contentType", type).put("size", size).put("sha256", sha256);
        if(voice)start.put("voice",true);if(resumable)start.put("resumable",true);start.put("operationId",java.util.UUID.randomUUID().toString());
        long firstLink=service.transportGeneration();JsonNode ready;
        try{ready=retry(service,()->startReply(service,start),true);}catch(Exception failure){
            if(!resumable||!awaitReconnect(service,login,firstLink))throw failure;ready=retry(service,()->startReply(service,start),true);
        }
        if("FILE_UPLOAD_DONE".equals(ready.path("type").asText()))return completedUpload(ready,new Meter(service,progress,size));
        long uploadId = ready.path("uploadId").asLong();
        int serverPart = ready.path("partBytes").asInt(), parts = ready.path("parts").asInt();
        if (serverPart <= 0 || parts != (int) ((size + serverPart - 1) / serverPart))
            throw new IOException("Unexpected FILE_UPLOAD_READY");
        String resumeKey=ready.path("resumeKey").asText("");
        var meter=new Meter(service,progress,size);int reconnects=0;long link=service.transportGeneration();
        try {
            for(;;){
                if(service.loginGeneration()!=login)throw new InterruptedException("Login changed");
                try{
                    BitSet received=new BitSet(parts);
                    if(ready.has("received"))for(var v:ready.path("received")){int part=v.asInt(-1);if(part<0||part>=parts)throw new IOException("Invalid received part");received.set(part);}
                    long acknowledged=0;
                    for(int part=received.nextSetBit(0);part>=0;part=received.nextSetBit(part+1))
                        acknowledged+=Math.min(serverPart,size-(long)part*serverPart);
                    if(meter.done!=acknowledged){meter.done=acknowledged;meter.report();}
                    try(var channel=FileChannel.open(file,StandardOpenOption.READ)){
                        var window=new ArrayDeque<Pending>();
                        for(int part=0;part<parts;part++)if(!received.get(part)){
                            if(window.size()==WINDOW)settle(service,window.poll(),meter);
                            window.add(sendPart(service,channel,uploadId,part,serverPart,size));
                        }
                        while(!window.isEmpty())settle(service,window.poll(),meter);
                    }
                    JsonNode done=retry(service,()->json(service,JsonCodec.object("FILE_UPLOAD_FINISH").put("uploadId",uploadId),"FILE_UPLOAD_DONE"),true);
                    return completedUpload(done,meter);
                }catch(Exception failure){
                    if(resumeKey.isBlank()||cancelled||reconnects++>=3||!awaitReconnect(service,login,link))throw failure;
                    link=service.transportGeneration();
                    if(Files.size(file)!=size||!sha256(file).equals(sha256))throw new IOException("Local file changed; cannot resume");
                    // FINISH might have committed just before losing its reply. The existing owner-checked FINISH
                    // lookup returns a READY object, or FILE_INCOMPLETE / UPLOAD_NOT_FOUND for a partial upload.
                    try{return completedUpload(retry(service,()->json(service,JsonCodec.object("FILE_UPLOAD_FINISH").put("uploadId",uploadId),"FILE_UPLOAD_DONE"),true),meter);}
                    catch(ChatService.ServerError notReady){if(!Set.of("UPLOAD_NOT_FOUND","FILE_INCOMPLETE").contains(notReady.code()))throw notReady;}
                    ready=retry(service,()->json(service,JsonCodec.object("FILE_UPLOAD_RESUME").put("uploadId",uploadId).put("resumeKey",resumeKey).put("sha256",sha256),"FILE_UPLOAD_READY"),true);
                    if(ready.path("uploadId").asLong()!=uploadId||ready.path("parts").asInt()!=parts||ready.path("partBytes").asInt()!=serverPart)throw new IOException("Resume metadata changed");
                }
            }
        }catch(Exception failure){
            if(service.state()==ChatService.State.ONLINE)service.requestJson(JsonCodec.object("FILE_UPLOAD_CANCEL").put("uploadId",uploadId));
            throw failure;
        }
    }
    /** Finishes the progress meter and extracts attachment metadata from the completion reply. */
    private Uploaded completedUpload(JsonNode done,Meter meter){meter.finish();var duration=done.get("durationMs");return new Uploaded(done.path("attachmentId").asLong(),done.path("fileName").asText(),done.path("size").asLong(),done.path("sha256").asText(),duration==null||duration.isNull()?null:duration.asInt());}
    /** Waits for service to replace previousLink within the same login. Logout or cancellation prevents
     * resumption. */
    private boolean awaitReconnect(ChatService service,long login,long previousLink)throws InterruptedException{
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(100);
        while(!cancelled&&System.nanoTime()<until){
            if(service.loginGeneration()!=login)return false; // explicit logout/password login is not resume
            if(service.state()==ChatService.State.ONLINE&&service.transportGeneration()!=previousLink)return true;
            if(!service.reconnectPending())return false;
            Thread.sleep(150);
        }return false;
    }

    /** One part on the way; resent with the same index if its outcome is unknown. */
    private final class Pending {
        final Callable<CompletableFuture<Frame>> send;
        final long bytes;
        CompletableFuture<Frame> reply;

        /** Starts the send operation and retains the byte count for progress accounting. */
        Pending(Callable<CompletableFuture<Frame>> send, long bytes) throws Exception {
            this.send = send;
            this.bytes = bytes;
            reply = send.call();
        }
    }

    /** Reads part of uploadId from channel using partBytes and total size and submits it through service. */
    private Pending sendPart(ChatService service, FileChannel channel, long uploadId, int part, int partBytes, long size)
            throws Exception {
        int length = (int) Math.min(partBytes, size - (long) part * partBytes);
        var body = ByteBuffer.allocate(Long.BYTES + Integer.BYTES + length).putLong(uploadId).putInt(part);
        long position = (long) part * partBytes;
        while (body.hasRemaining()) {
            int read = channel.read(body, position);
            if (read < 0) throw new IOException("The file changed while it was sent");
            position += read;
        }
        byte[] frame = body.array();
        return new Pending(() -> slotted(service, Frame.FILE_PART, frame, Frame.OK), length);
    }

    /** Waits for the pending part, retrying eligible failures through service before advancing meter. */
    private void settle(ChatService service, Pending pending, Meter meter) throws Exception {
        for (int attempt = 1; ; attempt++) {
            try {
                pending.reply.get();
                meter.add(pending.bytes);
                return;
            } catch (ExecutionException failed) {
                Throwable cause = unwrap(failed);
                if (attempt >= ATTEMPTS || !retryable(service, cause, true)) throw asException(cause);
                pause(attempt);
                pending.reply = pending.send.call();
            }
        }
    }

    // ---------------------------------------------------------------- download

    /** Downloads attachmentId through service with progress reports and verifies SHA-256 before moving the file to
     * target. */
    public static FileTransfer<Path> download(ChatService service, long attachmentId, Path target, Progress progress) {
        return new FileTransfer<>(service, "file-download-" + service.name(),
                transfer -> transfer.fetch(service, attachmentId, target, progress, null, null));
    }
    /** Starts a download of attachmentId to target through service, checking expected size and SHA-256 while
     * reporting progress. */
    public static FileTransfer<Path> download(ChatService service, long attachmentId, Path target, Progress progress, long expectedSize, String expectedSha256) {
        return new FileTransfer<>(service, "file-download-" + service.name(),
                transfer -> transfer.fetch(service, attachmentId, target, progress, expectedSize, expectedSha256));
    }

    /** Asks only for the description (name, type, size), e.g. before a save dialog. */
    public static CompletableFuture<Remote> describe(ChatService service, long attachmentId) {
        return service.deliver(service.requestJson(open(attachmentId)).thenApply(reply -> {
            try { return remote(reply); }
            catch (IOException malformed) { throw new CompletionException(malformed); }
        }));
    }

    /** Builds the download metadata request for attachmentId. */
    private static ObjectNode open(long attachmentId) {
        return JsonCodec.object("FILE_DOWNLOAD_OPEN").put("attachmentId", attachmentId);
    }

    /** Checks the download reply type and extracts remote file metadata. */
    private static Remote remote(JsonNode reply) throws IOException {
        if (!"FILE_DOWNLOAD_READY".equals(reply.path("type").asText())) throw new IOException("Unexpected reply");
        return new Remote(reply.path("attachmentId").asLong(), reply.path("fileName").asText(),
                reply.path("contentType").asText(), reply.path("size").asLong(), reply.path("sha256").asText());
    }

    /** Fetches attachmentId via service, verifies expected size and digest, reports progress and publishes the
     * file at target. */
    private Path fetch(ChatService service, long attachmentId, Path target, Progress progress, Long expectedSize, String expectedSha256) throws Exception {
        final long login=service.loginGeneration();
        if (service.maxFileBytes() <= 0) throw new ChatService.LocalReject("The server does not send files");
        JsonNode ready = retry(service, () -> json(service, open(attachmentId), "FILE_DOWNLOAD_READY"), true);
        Remote file = remote(ready);
        int partBytes = ready.path("partBytes").asInt();
        if (file.size() <= 0 || partBytes <= 0 || !file.sha256().matches("[0-9a-f]{64}"))
            throw new IOException("Unexpected FILE_DOWNLOAD_READY");
        if (file.attachmentId() != attachmentId || (expectedSize != null && (file.size() != expectedSize || !file.sha256().equals(expectedSha256))))
            throw new ChatService.ServerError("FILE_INTEGRITY");
        Path folder = target.toAbsolutePath().getParent();
        Path cacheRoot = Path.of(".local", "cache").toAbsolutePath().normalize();
        boolean privateCache = folder.normalize().startsWith(cacheRoot);
        if (privateCache) labnet.media.PrivateFiles.directory(folder);
        else Files.createDirectories(folder);
        Path temporary = Files.createTempFile(folder, ".pms-", ".part");
        boolean moved = false;
        try {
            if(privateCache)labnet.media.PrivateFiles.file(temporary);
            var digest = MessageDigest.getInstance("SHA-256");
            var meter = new Meter(service, progress, file.size());
            try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                long written=0,link=service.transportGeneration();int reconnects=0;
                while(written<file.size()) {
                    if(service.loginGeneration()!=login)throw new InterruptedException("Login changed");
                    var window=new ArrayDeque<Pending>();long next=written;
                    try {
                        while(next<file.size()||!window.isEmpty()) {
                            while(next<file.size()&&window.size()<WINDOW){
                                int length=(int)Math.min(partBytes,file.size()-next);
                                byte[] request=ByteBuffer.allocate(2*Long.BYTES+Integer.BYTES).putLong(attachmentId).putLong(next).putInt(length).array();
                                window.add(new Pending(()->slotted(service,Frame.FILE_CHUNK,request,Frame.DATA),length));next+=length;
                            }
                            Pending oldest=window.poll();byte[] bytes=chunk(service,oldest);
                            if(bytes.length!=oldest.bytes)throw new IOException("Unexpected chunk length");
                            var buffer=ByteBuffer.wrap(bytes);long offset=written;
                            while(buffer.hasRemaining())offset+=channel.write(buffer,offset);
                            digest.update(bytes);written=offset;meter.add(bytes.length);
                        }
                    }catch(Exception failure){
                        if(failure instanceof InterruptedException||cancelled||reconnects++>=3||!awaitReconnect(service,login,link))throw failure;
                        link=service.transportGeneration();
                        JsonNode reopened=retry(service,()->json(service,open(attachmentId),"FILE_DOWNLOAD_READY"),true);
                        if(!remote(reopened).equals(file)||reopened.path("partBytes").asInt()!=partBytes)
                            throw new ChatService.ServerError("FILE_INTEGRITY");
                        // Any replies from the old link are ignored. Preserve only fully written bytes.
                        channel.truncate(written);
                    }
                }
            }
            if (!HexFormat.of().formatHex(digest.digest()).equals(file.sha256()))
                throw new ChatService.ServerError("FILE_INTEGRITY");
            if (cancelled) throw new InterruptedException("cancelled");
            if (privateCache) labnet.media.PrivateFiles.file(temporary);
            move(temporary, target);
            moved = true;
            meter.finish();
            return target;
        } finally {
            if (!moved) Files.deleteIfExists(temporary);
        }
    }

    /** Waits for the pending chunk reply and retries recoverable failures through service. */
    private byte[] chunk(ChatService service, Pending pending) throws Exception {
        for (int attempt = 1; ; attempt++) {
            try { return pending.reply.get().body(); }
            catch (ExecutionException failed) {
                Throwable cause = unwrap(failed);
                if (attempt >= ATTEMPTS || !retryable(service, cause, true)) throw asException(cause);
                pause(attempt);
                pending.reply = pending.send.call();
            }
        }
    }

    /** Moves the source file to its destination, replacing the target atomically when supported. */
    private static void move(Path from, Path to) throws IOException {
        try { Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
        catch (AtomicMoveNotSupportedException otherDisk) { Files.move(from, to, StandardCopyOption.REPLACE_EXISTING); }
    }

    // ---------------------------------------------------------------- shared

    /** Sends type and body through a shared service slot and releases it after the expected reply or a failure. */
    private CompletableFuture<Frame> slotted(ChatService service, int type, byte[] body, int expected)
            throws InterruptedException {
        if (cancelled) throw new InterruptedException("cancelled");
        service.fileSlots.acquire();
        CompletableFuture<Frame> reply;
        try { reply = service.request(type, body, expected); }
        catch (RuntimeException failure) { service.fileSlots.release(); throw failure; }
        return reply.whenComplete((frame, failure) -> service.fileSlots.release());
    }

    /** Sends the upload start request through service after checking for cancellation. */
    private JsonNode startReply(ChatService service,ObjectNode request)throws Exception{
        if(cancelled)throw new InterruptedException("cancelled");JsonNode response;
        try{response=service.requestJson(request).get();}catch(ExecutionException failed){throw asException(unwrap(failed));}
        if(!Set.of("FILE_UPLOAD_READY","FILE_UPLOAD_DONE").contains(response.path("type").asText()))throw new IOException("Unexpected upload start reply");return response;
    }
    /** Submits request through service and validates the expected JSON response type. */
    private JsonNode json(ChatService service, ObjectNode request, String expected) throws Exception {
        if (cancelled) throw new InterruptedException("cancelled");
        JsonNode reply;
        try { reply = service.requestJson(request).get(); }
        catch (ExecutionException failed) { throw asException(unwrap(failed)); }
        if (!expected.equals(reply.path("type").asText())) throw new IOException("Unexpected reply " + reply.path("type").asText());
        return reply;
    }

    private interface Step<V> {
        /** Executes one transfer step and returns its result to the retry loop. */
        V call() throws Exception; }

    /** Retries a refused step through service within the attempt limit. Lost replies qualify only for idempotent
     * steps. */
    private <V> V retry(ChatService service, Step<V> step, boolean idempotent) throws Exception {
        for (int attempt = 1; ; attempt++) {
            try { return step.call(); }
            catch (InterruptedException stop) { throw stop; }
            catch (Exception failure) {
                if (attempt >= ATTEMPTS + 2 || !retryable(service, failure, idempotent)) throw failure;
                pause(attempt);
            }
        }
    }

    /** Checks the service state, failure type and operation idempotence before retrying. */
    private static boolean retryable(ChatService service, Throwable failure, boolean idempotent) {
        if (service.state() != ChatService.State.ONLINE) return false;
        if (failure instanceof ChatService.ServerError error) return "BUSY".equals(error.code());
        if (failure instanceof ChatService.LocalReject reject)
            return reject.getMessage().startsWith("Too many pending") || reject.getMessage().startsWith("Request was not sent");
        return idempotent && failure instanceof ChatService.UnknownOutcome;
    }

    /** Delays the next attempt according to its number, respecting cancellation. */
    private void pause(int attempt) throws InterruptedException {
        if (cancelled) throw new InterruptedException("cancelled");
        Thread.sleep(RETRY_PAUSE_MS * attempt);
    }

    /** Initial, first partial and final progress; later intermediate updates are limited to 100 ms. */
    private final class Meter {
        final ChatService service;
        final Progress progress;
        final long total;
        long done, last;

        /** Tracks total bytes and dispatches progress through service. */
        Meter(ChatService service, Progress progress, long total) {
            this.service = service; this.progress = progress; this.total = total;
            report();
        }

        /** Adds transferred bytes and throttles intermediate progress reports. */
        void add(long bytes) {
            boolean firstPart = done == 0;
            done += bytes;
            long now = System.nanoTime();
            // Even a fast multi-part transfer must expose its first acknowledged part.
            if ((firstPart && done < total) || now - last >= TimeUnit.MILLISECONDS.toNanos(PROGRESS_EVERY_MS)) report();
        }

        /** Advances progress to the total and emits the final report. */
        void finish() { done = total; report(); }

        /** Posts a progress update when a callback is present and the transfer remains active. */
        private void report() {
            last = System.nanoTime();
            if (progress == null || cancelled) return;
            long value = done;
            service.post(() -> progress.update(value, total));
        }
    }

    /** The given type when it is a valid MIME type, else a guess from the extension, else application/octet-stream. */
    static String contentType(Path file, String requested) {
        // The own table first: the operating system's guess differs between machines (zip on Windows, for example).
        String type = requested != null ? requested : guess(file.getFileName().toString().toLowerCase(Locale.ROOT));
        if ("application/octet-stream".equals(type)) {
            try { type = Objects.requireNonNullElse(Files.probeContentType(file), type); }
            catch (IOException unknown) { /* keep application/octet-stream */ }
        }
        type = type.strip().toLowerCase(Locale.ROOT);
        return type.length() <= 127 && type.matches("[a-z0-9][a-z0-9.+-]*/[a-z0-9][a-z0-9.+-]*")
                ? type : "application/octet-stream";
    }

    /** Infers the content type from the extension of name. */
    private static String guess(String name) {
        int dot = name.lastIndexOf('.');
        return switch (dot < 0 ? "" : name.substring(dot + 1)) {
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            case "pdf" -> "application/pdf";
            case "txt", "log", "md" -> "text/plain";
            case "wav" -> "audio/wav";
            case "zip" -> "application/zip";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            default -> "application/octet-stream";
        };
    }

    /** Computes a streaming SHA-256 digest of file. */
    public static String sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            var digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            for (int read; (read = in.read(buffer)) > 0; ) digest.update(buffer, 0, read);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** Returns failure as an exception, wrapping other throwable types when necessary. */
    private static Exception asException(Throwable failure) {
        return failure instanceof Exception exception ? exception : new ExecutionException(failure);
    }

    /** Removes asynchronous exception wrappers from error. */
    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) current = current.getCause();
        return current;
    }
}
