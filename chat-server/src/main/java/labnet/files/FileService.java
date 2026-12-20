package labnet.files;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import labnet.Frame;
import labnet.Room;
import labnet.db.AttachmentRepository;
import labnet.db.ConversationRepository;
import labnet.media.Wav;
import labnet.protocol.JsonCodec;
import labnet.store.PostgresChatStore;
import labnet.store.StoreGateway;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;

import static labnet.Frame.*;

/**
 * Step 9: files and voice messages on the server. The bytes are files on disk, the metadata is in PostgreSQL
 * ({@link AttachmentRepository}). Inspired by Telegram's upload.saveFilePart / upload.getFile:
 *
 * <ol>
 *   <li>{@code FILE_UPLOAD_START} (JSON): name, type, size and SHA-256 are declared first, so a file that is too
 *       large is refused before any byte is sent. The reply has the {@code uploadId} and the part size.</li>
 *   <li>{@code FILE_PART} (binary frame): {@code uploadId | part | bytes}. Parts are numbered from 0 and all have
 *       {@link #PART_BYTES} bytes except the last. A repeated part simply overwrites the same place, so the
 *       client may resend a part whose outcome is unknown.</li>
 *   <li>{@code FILE_UPLOAD_FINISH} (JSON): the server checks the size and the SHA-256 of what it stored and, for a
 *       voice message, reads the WAV header itself. Only then the attachment is READY.</li>
 *   <li>{@code MESSAGE_SEND} with {@code attachmentId} (Step 8's reliable send) creates the message.</li>
 *   <li>Download: {@code FILE_DOWNLOAD_OPEN} checks that the user sees a message with this file and
 *       grants this connection access; access is rechecked for each chunk; the client asks for each chunk with {@code FILE_CHUNK}. The client
 *       sets the pace, so the server never queues a whole file for a slow receiver.</li>
 * </ol>
 *
 * <p>Threads: the selector only parses and checks frames. Disk work runs on {@code file-io} (2 threads, queue
 * 64, {@code BUSY} when full) and database work on the StoreGateway threads, so neither the network loop nor
 * the single database writer ever waits for the disk. Uploads belong to their connection and are cancelled
 * when it closes or stays silent for {@link #IDLE_UPLOAD_MS}.
 */
public final class FileService implements AutoCloseable {
    /** 32 KiB: fits a frame (65 528-byte body) and, as in Telegram, divides 512 KiB evenly. */
    public static final int PART_BYTES = 32 * 1024;
    public static final long MAX_FILE_BYTES = 25L * 1024 * 1024;
    public static final int UPLOADS_PER_CONNECTION = 2, MAX_UPLOADS = 32, GRANTS_PER_CONNECTION = 16;
    public static final long IDLE_UPLOAD_MS = 120_000, SWEEP_MS = 30_000;
    /** A finished upload that was not sent in a message within this time is deleted. */
    public static final int UNSENT_MINUTES = 60;
    private static final int IO_THREADS = 2, IO_QUEUE = 64;
    private static final int FINISH_MAX_ATTEMPTS = 5;
    private static final long FINISH_RETRY_BASE_MS = 250;
    private static final Set<String> START_FIELDS = Set.of("type", "fileName", "contentType", "size", "sha256", "voice", "resumable", "operationId"),
            UPLOAD_FIELDS = Set.of("type", "uploadId"), OPEN_FIELDS = Set.of("type", "attachmentId");

    private enum State { RECEIVING, FINISHING, CLOSED }

    /** An upload in progress. Disk writes to it are serialized by its monitor. */
    private final class Upload {
        final long id;
        volatile Room.Peer peer;
        final UUID resumeKey,operationId;final String fingerprint;
        final String owner, fileName, storage, sha256;
        final long size;
        final boolean voice;
        final int parts;
        final BitSet received = new BitSet();   // guarded by this
        final FileChannel channel;
        State state = State.RECEIVING;          // guarded by this
        volatile long touched = System.nanoTime();

        /** Tracks an upload ID, peer, owner, file and storage names, size, digest and voice flag. The resume flag,
         * operation ID and fingerprint govern retries. */
        Upload(long id, Room.Peer peer, String owner, String fileName, String storage, long size, String sha256,
               boolean voice,boolean resumable,UUID operationId,String fingerprint) throws IOException {
            this.id = id; this.peer = peer; this.owner = owner; this.fileName = fileName; this.storage = storage;
            this.size = size; this.sha256 = sha256; this.voice=voice;this.resumeKey=resumable?UUID.randomUUID():null;this.operationId=operationId;this.fingerprint=fingerprint;
            parts = (int) ((size + PART_BYTES - 1) / PART_BYTES);
            channel=FileChannel.open(partFile(storage),StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
            try{labnet.media.PrivateFiles.file(partFile(storage));}catch(IOException failure){channel.close();throw failure;}
        }

        /** Calculates the byte length of part, allowing a shorter final chunk. */
        int partLength(int part) {
            return part < parts - 1 ? PART_BYTES : (int) (size - (long) (parts - 1) * PART_BYTES);
        }

        /** Checks actor and part before writing length bytes from body at the supplied offset. */
        synchronized void write(Room.Peer actor,int part, byte[] body, int offset, int length) throws IOException {
            if (state != State.RECEIVING || peer!=actor) throw refuse("UPLOAD_NOT_FOUND");
            var bytes = ByteBuffer.wrap(body, offset, length);
            long position = (long) part * PART_BYTES;
            while (bytes.hasRemaining()) position += channel.write(bytes, position);
            received.set(part);
            touched = System.nanoTime();
        }

        /** Runs on file-io after FINISH set the state to FINISHING, so no part write runs any more. */
        Wav.Info verify() throws IOException {
            synchronized (this) {
                channel.force(true);
                channel.close();
            }
            Path part = partFile(storage);
            if (Files.size(part) != size || !sha256(part).equals(sha256)) throw refuse("FILE_INTEGRITY");
            Wav.Info info = null;
            if (voice) {
                try { info = Wav.parse(head(part), size); }
                catch (IOException notAudio) { throw refuse("BAD_VOICE"); }
            }
            Files.move(part, finalFile(storage), StandardCopyOption.ATOMIC_MOVE);
            return info;
        }
    }

    /** A connection may read this file; granted by FILE_DOWNLOAD_OPEN after the database check. */
    private record Grant(long id, long size, String storage) {}

    private final Path root;
    private final StoreGateway store;
    private final PostgresChatStore db;
    private final ThreadPoolExecutor io = new ThreadPoolExecutor(IO_THREADS, IO_THREADS, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(IO_QUEUE), Thread.ofPlatform().name("file-io-", 1).daemon(true).factory(),
            new ThreadPoolExecutor.AbortPolicy());
    private final ScheduledThreadPoolExecutor sweeper = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().name("file-sweeper").daemon(true).factory());
    private final Map<Long, Upload> uploads = new ConcurrentHashMap<>();
    private final Map<Room.Peer, Integer> slots = new HashMap<>();   // guarded by this; reserved per connection
    private int slotsTotal;                                           // guarded by this
    private final Map<Room.Peer, LinkedHashMap<Long, Grant>> grants = new HashMap<>();   // guarded by itself
    private int sweeps;
    private volatile boolean closing;

    /** {@code PMS_FILES_DIR}, or {@code .local/files} under the working directory (ignored by Git). */
    public static Path defaultDirectory() {
        String configured = System.getenv("PMS_FILES_DIR");
        return Path.of(configured == null || configured.isBlank() ? ".local/files" : configured.trim()).toAbsolutePath();
    }

    /** Initializes upload storage under root with the store gateway and PostgreSQL backend db. */
    public FileService(Path root, StoreGateway store, PostgresChatStore db) {
        this.root = root.toAbsolutePath();
        this.store = store;
        this.db = db;
        try { labnet.media.PrivateFiles.directory(this.root); }
        catch (IOException failure) { throw new UncheckedIOException("Cannot create the file directory", failure); }
        // Queued before any connection is accepted, so it runs before the first new upload on the single writer.
        store.write(s -> db.abandonUploads()).thenAccept(this::deleteStored).exceptionally(failure -> {
            System.err.println("files: start-up cleanup failed: " + codeOf(failure));
            return null;
        });
        sweeper.scheduleWithFixedDelay(this::sweep, SWEEP_MS, SWEEP_MS, TimeUnit.MILLISECONDS);
    }

    /** Resolves the temporary upload path for a storage key. */
    private Path partFile(String storage) { return root.resolve(storage + ".part"); }
    /** Resolves the completed file path for a storage key. */
    private Path finalFile(String storage) { return root.resolve(storage + ".bin"); }

    /** For HELLO_OK: the client checks the size before it starts and splits files with this part size. */
    public void describeLimits(ObjectNode hello) {
        hello.put("maxFileBytes", MAX_FILE_BYTES).put("filePartBytes", PART_BYTES);
    }

    // ---------------------------------------------------------------- requests (called on the selector thread)

    /** Dispatches peer's JSON upload or download request and correlates the result with id. */
    public CompletableFuture<Boolean> json(Room.Peer peer, long id, JsonNode request) {
        try {
            return switch (request.path("type").asText()) {
                case "FILE_UPLOAD_START" -> start(peer, id, request);
                case "FILE_UPLOAD_RESUME" -> resume(peer,id,request);
                case "FILE_UPLOAD_FINISH" -> finish(peer, id, request);
                case "FILE_UPLOAD_CANCEL" -> cancel(peer, id, request);
                case "FILE_DOWNLOAD_OPEN" -> open(peer, id, request);
                default -> answer(peer, id, CompletableFuture.failedFuture(refuse("BAD_TYPE")));
            };
        } catch (ConversationRepository.Rejected invalid) {
            return answer(peer, id, CompletableFuture.failedFuture(invalid));
        }
    }

    /** Validates upload metadata in n and prepares a new or repeated start reply for peer and request id. */
    private CompletableFuture<Boolean> start(Room.Peer peer, long id, JsonNode n) {
        require(JsonCodec.onlyFields(n, START_FIELDS), "BAD_PAYLOAD");
        String fileName = fileName(n.get("fileName")), contentType = contentType(n.get("contentType"));
        long size = positive(n.get("size"));
        String sha256 = text(n.get("sha256"));
        JsonNode voiceField = n.get("voice");
        require(voiceField == null || voiceField.isBoolean(), "BAD_PAYLOAD");
        boolean voice = voiceField != null && voiceField.booleanValue();
        require(!n.has("resumable")||n.path("resumable").isBoolean(),"BAD_PAYLOAD");boolean resumable=n.path("resumable").asBoolean();
        require(sha256 != null && sha256.matches("[0-9a-f]{64}"), "BAD_PAYLOAD");
        require(size <= MAX_FILE_BYTES, "FILE_TOO_LARGE");
        require(!voice || Wav.CONTENT_TYPE.equals(contentType), "BAD_VOICE");
        final UUID operation;final String fingerprint;
        if(n.has("operationId")){String raw=text(n.get("operationId"));require(raw!=null,"BAD_PAYLOAD");try{operation=UUID.fromString(raw);require(operation.toString().equalsIgnoreCase(raw),"BAD_PAYLOAD");}catch(IllegalArgumentException ex){throw refuse("BAD_PAYLOAD");}fingerprint=labnet.db.OperationJournal.fingerprint(n);}
        else{operation=null;fingerprint=null;}
        String owner=peer.name,storage=UUID.randomUUID().toString();
        if(operation!=null)for(Upload existing:uploads.values())if(owner.equals(existing.owner)&&operation.equals(existing.operationId)){
            require(fingerprint.equals(existing.fingerprint),"CLIENT_ID_CONFLICT");return answer(peer,id,onDisk(()->reopenStart(peer,id,existing)));
        }
        reserve(peer);
        var work=store.write(s->db.startUpload(owner,fileName,contentType,size,sha256,storage,operation,fingerprint))
            .handle((started,failure)->{
                if(failure!=null){release(peer);return CompletableFuture.<Frame>failedFuture(failure);}
                if(!started.fresh()){
                    release(peer);
                    if("READY".equals(started.status()))return store.read(s->db.finishedUpload(owner,started.id())).thenApply(ready->reply(id,done(ready.id(),ready.fileName(),ready.size(),ready.sha256(),ready.durationMs())));
                    if(!"UPLOADING".equals(started.status()))return CompletableFuture.<Frame>failedFuture(refuse("UPLOAD_RESTART_REQUIRED"));
                    Upload existing=uploads.get(started.id());if(existing==null)return CompletableFuture.<Frame>failedFuture(refuse("BUSY"));
                    return onDisk(()->reopenStart(peer,id,existing));
                }
                return onDisk(()->{
                    long reserved=uploads.values().stream().mapToLong(u->u.size).sum();
                    require(Files.getFileStore(root).getUsableSpace()>size+reserved+100L*1024*1024,"FILE_DISK_SPACE");
                    var upload=new Upload(started.id(),peer,owner,fileName,storage,size,sha256,voice,resumable,operation,fingerprint);
                    uploads.put(started.id(),upload);if(peer.retired()){if(resumable)detach(upload,peer);else abort(upload);}return reply(id,uploadReady(upload));
                }).whenComplete((ok,diskFailure)->{if(diskFailure!=null){release(peer);markFailed(started.id(),storage);}});
            }).thenCompose(Function.identity());
        return answer(peer,id,work);
    }
    /** Reattaches peer to an existing receiving upload and returns readiness for request id. */
    private Frame reopenStart(Room.Peer peer,long id,Upload upload){
        synchronized(upload){require(upload.state==State.RECEIVING&&!peer.retired(),"BUSY");
            if(upload.peer!=peer){require(upload.peer==null&&upload.resumeKey!=null,"BUSY");attach(peer);upload.peer=peer;}
            upload.touched=System.nanoTime();return reply(id,uploadReady(upload));}
    }

    /** Builds a readiness response from the upload's current part state. */
    private ObjectNode uploadReady(Upload upload){
        synchronized(upload){var out=JsonCodec.object("FILE_UPLOAD_READY").put("uploadId",upload.id).put("partBytes",PART_BYTES).put("parts",upload.parts);
            if(upload.resumeKey!=null){out.put("resumeKey",upload.resumeKey.toString());var parts=out.putArray("received");upload.received.stream().forEach(parts::add);}
            return out;}
    }
    /** Checks the resume request n and returns upload progress to peer under request id. */
    private CompletableFuture<Boolean> resume(Room.Peer peer,long id,JsonNode n){
        require(JsonCodec.onlyFields(n,Set.of("type","uploadId","resumeKey","sha256")),"BAD_PAYLOAD");
        long uploadId=positive(n.get("uploadId"));Upload upload=uploads.get(uploadId);
        require(upload!=null&&upload.resumeKey!=null&&upload.owner.equals(peer.name)&&upload.resumeKey.toString().equals(text(n.get("resumeKey")))&&upload.sha256.equals(text(n.get("sha256"))),"UPLOAD_NOT_FOUND");
        synchronized(upload){
            require(upload.state==State.RECEIVING&&!peer.retired(),"BUSY");
            if(upload.peer!=peer){require(upload.peer==null,"BUSY");attach(peer);upload.peer=peer;}
            upload.touched=System.nanoTime();return answer(peer,id,CompletableFuture.completedFuture(reply(id,uploadReady(upload))));
        }
    }
    /** Reads the upload ID, part index and bytes from body and acknowledges request id to peer so the client can
     * advance progress. */
    public CompletableFuture<Boolean> part(Room.Peer peer, long id, byte[] body) {
        if (body.length <= Long.BYTES + Integer.BYTES) return answer(peer, id, CompletableFuture.failedFuture(refuse("BAD_PAYLOAD")));
        var header = ByteBuffer.wrap(body);
        long uploadId = header.getLong();
        int part = header.getInt(), length = body.length - Long.BYTES - Integer.BYTES;
        Upload upload = uploads.get(uploadId);
        if (upload == null || upload.peer != peer) return answer(peer, id, CompletableFuture.failedFuture(refuse("UPLOAD_NOT_FOUND")));
        if (part < 0 || part >= upload.parts || length != upload.partLength(part))
            return answer(peer, id, CompletableFuture.failedFuture(refuse("FILE_PART_INVALID")));
        return answer(peer, id, onDisk(() -> {
            upload.write(peer,part, body, Long.BYTES + Integer.BYTES, length);
            return new Frame(OK, id, EMPTY);
        }));
    }

    /** Validates the finish request n and coordinates upload finalization for peer and request id. */
    private CompletableFuture<Boolean> finish(Room.Peer peer, long id, JsonNode n) {
        require(JsonCodec.onlyFields(n, UPLOAD_FIELDS), "BAD_PAYLOAD");
        long uploadId = positive(n.get("uploadId"));
        Upload upload = uploads.get(uploadId);
        if (upload == null || upload.peer != peer) {
            // A repeat after an unknown outcome, maybe from a new connection: answer from the database.
            String owner = peer.name;
            return answer(peer, id, store.read(s -> db.finishedUpload(owner, uploadId)).thenApply(ready ->
                    reply(id, done(ready.id(), ready.fileName(), ready.size(), ready.sha256(), ready.durationMs()))));
        }
        synchronized (upload) {
            require(upload.state == State.RECEIVING && upload.peer==peer, "BUSY");   // FINISH is already running: ask again later
            require(upload.received.cardinality() == upload.parts, "FILE_INCOMPLETE");
            upload.state = State.FINISHING;
        }
        var work = onDisk(upload::verify)
                .thenCompose(voice -> persistReady(upload, voice, 1))
                .handle((voice, failure) -> {
                    synchronized (upload) { upload.state = State.CLOSED; }
                    uploads.remove(upload.id);
                    releaseUpload(upload.peer);
                    if (failure != null) {
                        markFailed(upload.id, upload.storage);
                        throw new CompletionException(failure);
                    }
                    Integer duration = voice.map(Wav.Info::durationMs).orElse(null);
                    return reply(id, done(upload.id, upload.fileName, upload.size, upload.sha256, duration));
                });
        return answer(peer, id, work);
    }

    /** Persists a verified upload with optional voice metadata. The attempt count bounds retries for BUSY and
     * EXPIRED without repeating disk verification. */
    private CompletableFuture<Optional<Wav.Info>> persistReady(
            Upload upload, Wav.Info voice, int attempt) {

        if (closing) {
            return CompletableFuture.failedFuture(refuse("FAILED"));
        }

        return store.write(s -> db.uploadReady(upload.id, voice))
                .<CompletableFuture<Optional<Wav.Info>>>handle(
                        (ignored, failure) -> {
                    if (failure == null) {
                        return CompletableFuture.completedFuture(
                                Optional.ofNullable(voice));
                    }

                    String code = codeOf(failure);

                    if (closing || attempt >= FINISH_MAX_ATTEMPTS
                            || (!"BUSY".equals(code)
                            && !"EXPIRED".equals(code))) {
                        return CompletableFuture.failedFuture(failure);
                    }

                    long delay = FINISH_RETRY_BASE_MS << (attempt - 1);

                    return CompletableFuture.runAsync(
                            () -> {},
                            CompletableFuture.delayedExecutor(
                                    delay, TimeUnit.MILLISECONDS))
                            .thenCompose(unused ->
                                    persistReady(upload, voice, attempt + 1));
                }).thenCompose(Function.identity());
    }

    /** Builds a completion reply with attachment ID, filename, byte size, digest and optional voice duration in
     * milliseconds. */
    private static ObjectNode done(long attachmentId, String fileName, long size, String sha256, Integer durationMs) {
        var done = JsonCodec.object("FILE_UPLOAD_DONE").put("attachmentId", attachmentId).put("fileName", fileName)
                .put("size", size).put("sha256", sha256);
        if (durationMs != null) done.put("durationMs", durationMs);
        return done;
    }

    /** Cancels the upload in request n for peer and acknowledges id even when the upload has already stopped. */
    private CompletableFuture<Boolean> cancel(Room.Peer peer, long id, JsonNode n) {
        require(JsonCodec.onlyFields(n, UPLOAD_FIELDS), "BAD_PAYLOAD");
        Upload upload = uploads.get(positive(n.get("uploadId")));
        if (upload != null) synchronized(upload){if(upload.peer==peer)abort(upload);}
        return answer(peer, id, CompletableFuture.completedFuture(reply(id, JsonCodec.object("OK"))));
    }

    /** Checks peer's access to the attachment in n and returns download metadata for request id. */
    private CompletableFuture<Boolean> open(Room.Peer peer, long id, JsonNode n) {
        require(JsonCodec.onlyFields(n, OPEN_FIELDS), "BAD_PAYLOAD");
        long attachmentId = positive(n.get("attachmentId"));
        String user = peer.name;
        return answer(peer, id, store.read(s -> db.download(user, attachmentId)).thenApply(file -> {
            synchronized (grants) {
                var mine = grants.computeIfAbsent(peer, p -> new LinkedHashMap<>());
                mine.remove(file.id());
                mine.put(file.id(), new Grant(file.id(), file.size(), file.storagePath()));
                if (mine.size() > GRANTS_PER_CONNECTION) mine.remove(mine.keySet().iterator().next());
            }
            return reply(id, JsonCodec.object("FILE_DOWNLOAD_READY").put("attachmentId", file.id())
                    .put("fileName", file.fileName()).put("contentType", file.contentType()).put("size", file.size())
                    .put("sha256", file.sha256()).put("partBytes", PART_BYTES));
        }));
    }

    /** Reads attachment ID, offset and length from body and sends the requested bytes to peer as a data reply for
     * id. */
    public CompletableFuture<Boolean> chunk(Room.Peer peer, long id, byte[] body) {
        if (body.length != 2 * Long.BYTES + Integer.BYTES) return answer(peer, id, CompletableFuture.failedFuture(refuse("BAD_PAYLOAD")));
        var request = ByteBuffer.wrap(body);
        long attachmentId = request.getLong(), offset = request.getLong();
        int length = request.getInt();
        Grant grant;
        synchronized (grants) {
            var mine = grants.get(peer);
            grant = mine == null ? null : mine.get(attachmentId);
        }
        if (grant == null) return answer(peer, id, CompletableFuture.failedFuture(refuse("FORBIDDEN")));
        if (offset < 0 || offset >= grant.size() || length < 1 || length > PART_BYTES)
            return answer(peer, id, CompletableFuture.failedFuture(refuse("BAD_PAYLOAD")));
        int count = (int) Math.min(length, grant.size() - offset);
        String user = peer.name;
        return answer(peer, id, store.read(s -> db.download(user, attachmentId)).thenCompose(allowed -> onDisk(() -> {
            var bytes = ByteBuffer.allocate(count);
            try (var file = FileChannel.open(finalFile(grant.storage()), StandardOpenOption.READ)) {
                long position = offset;
                while (bytes.hasRemaining()) {
                    int read = file.read(bytes, position);
                    if (read < 0) throw new IOException("Stored file is shorter than recorded");
                    position += read;
                }
            }
            return new Frame(DATA, id, bytes.array());
        })));
    }

    /** The connection closed (Room.leave): its uploads stop and its download grants end. */
    public void disconnected(Room.Peer peer) {
        synchronized (grants) { grants.remove(peer); }
        for (Upload upload : uploads.values()) if (upload.peer == peer) {if(upload.resumeKey!=null)detach(upload,peer);else abort(upload);}
    }

    /** Keep the global slot reserved while detached; a client cannot evade MAX_UPLOADS by disconnecting. */
    private void detach(Upload upload,Room.Peer peer){
        synchronized(upload){if(upload.peer!=peer||upload.state!=State.RECEIVING)return;upload.peer=null;upload.touched=System.nanoTime();synchronized(this){removePeerSlot(peer);}}
    }
    /** Counts a resumed upload against the peer's connection limit. */
    private synchronized void attach(Room.Peer peer){int mine=slots.getOrDefault(peer,0);require(mine<UPLOADS_PER_CONNECTION,"UPLOAD_LIMIT");slots.put(peer,mine+1);}
    /** Removes one upload slot from peer without changing the global count. */
    private void removePeerSlot(Room.Peer peer){if(peer==null)return;int mine=slots.getOrDefault(peer,0);if(mine<=1)slots.remove(peer);else slots.put(peer,mine-1);}
    /** Releases the peer slot and the global reservation for a finished upload. */
    private synchronized void releaseUpload(Room.Peer peer){removePeerSlot(peer);slotsTotal--;}
    // ---------------------------------------------------------------- cleanup

    /** Cancels an upload still receiving data and releases its resources. */
    private void abort(Upload upload) {
        synchronized (upload) {
            if (upload.state != State.RECEIVING) return;
            upload.state = State.CLOSED;
        }
        uploads.remove(upload.id);
        releaseUpload(upload.peer);
        try { upload.channel.close(); } catch (IOException ignored) { /* the file is deleted below */ }
        markFailed(upload.id, upload.storage);
    }

    /** FAILED in the database; the files are deleted only if the row really was not READY. */
    private void markFailed(long id, String storage) {
        store.write(s -> db.uploadFailed(id)).thenAccept(changed -> {
            if (changed) deleteStored(List.of(storage));
        }).exceptionally(failure -> null);   // left UPLOADING: the next start-up marks it FAILED
    }

    /** Schedules deletion of files associated with the supplied storage keys. */
    private void deleteStored(List<String> storages) {
        if (storages.isEmpty()) return;
        onDisk(() -> {
            for (String storage : storages) { deleteQuietly(partFile(storage)); deleteQuietly(finalFile(storage)); }
            return null;
        });
    }

    /** Attempts to delete file without failing the surrounding cleanup. */
    private static void deleteQuietly(Path file) {
        try { Files.deleteIfExists(file); }
        catch (IOException failure) { System.err.println("files: cannot delete " + file.getFileName()); }
    }

    /** Aborts idle uploads and periodically reconciles stored files. */
    private void sweep() {
        long now = System.nanoTime();
        for (Upload upload : uploads.values())
            if (now - upload.touched > TimeUnit.MILLISECONDS.toNanos(IDLE_UPLOAD_MS)) abort(upload);
        if (++sweeps % 10 == 1) cleanup();
    }

    /** Removes expired files every five minutes. Startup also reconciles unfinished upload rows so partial files
     * can be removed without scanning the directory. */
    public CompletableFuture<Integer> cleanup() {
        return store.write(s -> db.expireFiles(UNSENT_MINUTES)).thenCompose(expired -> onDisk(() -> {
            for (String storage : expired) { deleteQuietly(partFile(storage)); deleteQuietly(finalFile(storage)); }
            return expired.size();
        }));
    }

    /** Active uploads, for /stats and the checks. */
    public int activeUploads() { return uploads.size(); }

    /** Stops maintenance and disk workers and cleans up outstanding transfer state. */
    @Override
    public void close() {
        closing = true;
        sweeper.shutdownNow();
        io.shutdown();
        try { io.awaitTermination(3, TimeUnit.SECONDS); }
        catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
        io.shutdownNow();
        // Rows stay UPLOADING; the next start-up marks them FAILED and deletes the partial files.
        for (Upload upload : uploads.values()) try { upload.channel.close(); } catch (IOException ignored) {}
        uploads.clear();
    }

    // ---------------------------------------------------------------- helpers

    /** Reserves an upload slot after checking both peer and server limits. */
    private synchronized void reserve(Room.Peer peer) {
        int mine = slots.getOrDefault(peer, 0);
        require(mine < UPLOADS_PER_CONNECTION, "UPLOAD_LIMIT");
        require(slotsTotal < MAX_UPLOADS, "BUSY");
        slots.put(peer, mine + 1);
        slotsTotal++;
    }

    /** Returns a slot for peer and adjusts the global total only if a slot was held. */
    private synchronized void release(Room.Peer peer) {
        int mine = slots.getOrDefault(peer, 0);
        if (mine <= 1) slots.remove(peer); else slots.put(peer, mine - 1);
        if (mine > 0) slotsTotal--;
    }

    /** Sends exactly one reply to peer for id, mapping failed work to an error code. */
    private static CompletableFuture<Boolean> answer(Room.Peer peer, long id, CompletableFuture<Frame> work) {
        return work.handle((frame, failure) -> peer.send(failure == null ? frame : new Frame(ERROR, id, bytes(codeOf(failure)))))
                .thenCompose(Function.identity());
    }

    /** Encodes the JSON body in a data frame correlated with request id. */
    private static Frame reply(long id, ObjectNode body) { return new Frame(DATA, id, JsonCodec.encode(body)); }

    /** Runs disk work on the I/O executor and exposes its result as a future. */
    private <T> CompletableFuture<T> onDisk(Callable<T> work) {
        var result = new CompletableFuture<T>();
        try {
            io.execute(() -> {
                try { result.complete(work.call()); }
                catch (Throwable failure) {
                    if (failure instanceof IOException) System.err.println("files: " + failure.getClass().getSimpleName());
                    result.completeExceptionally(failure);
                }
            });
        } catch (RejectedExecutionException full) {
            result.completeExceptionally(refuse("BUSY"));
        }
        return result;
    }

    /** Unwraps the failure and selects the file protocol error code. */
    static String codeOf(Throwable failure) {
        Throwable cause = failure;
        while (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
        if (cause instanceof ConversationRepository.Rejected rejected) return rejected.code;
        if (cause instanceof StoreGateway.StoreException stored) return stored.code();
        return "FAILED";
    }

    /** Creates a protocol rejection carrying code. */
    private static ConversationRepository.Rejected refuse(String code) { return new ConversationRepository.Rejected(code); }

    /** Rejects the request with code unless ok is true. */
    private static void require(boolean ok, String code) { if (!ok) throw refuse(code); }

    /** Reads a textual JSON value or returns null for other node types. */
    private static String text(JsonNode value) { return value != null && value.isTextual() ? value.asText() : null; }

    /** Requires a positive integer in the supplied JSON value. */
    private static long positive(JsonNode value) {
        require(value != null && value.isIntegralNumber() && value.canConvertToLong() && value.longValue() > 0, "BAD_PAYLOAD");
        return value.longValue();
    }

    /** Only the last path segment, without control characters; the name is shown, never used as a path. */
    static String fileName(JsonNode value) {
        String name = text(value);
        require(name != null, "BAD_PAYLOAD");
        name = name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1)
                .replaceAll("\\p{Cntrl}", "").strip();
        require(!name.isEmpty() && name.length() <= 255 && !name.equals(".") && !name.equals(".."), "BAD_PAYLOAD");
        return name;
    }

    /** Normalizes a media type value and checks its length and type/subtype syntax. */
    static String contentType(JsonNode value) {
        String type = text(value);
        require(type != null, "BAD_PAYLOAD");
        type = type.strip().toLowerCase(Locale.ROOT);
        require(type.length() <= 127 && type.matches("[a-z0-9][a-z0-9.+-]*/[a-z0-9][a-z0-9.+-]*"), "BAD_PAYLOAD");
        return type;
    }

    /** Streams file through SHA-256 to calculate its content digest. */
    static String sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            var digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            for (int read; (read = in.read(buffer)) > 0; ) digest.update(buffer, 0, read);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** Reads the leading bytes of file for format inspection. */
    private static byte[] head(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) { return in.readNBytes(Wav.HEADER_LIMIT); }
    }
}
