package labnet.fx.model;

import javafx.beans.property.*;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.collections.ObservableMap;
import labnet.blocking.ChatConnection;
import labnet.client.ChatService;
import labnet.client.ChatService.State;
import labnet.client.FileTransfer;
import labnet.fx.UiText;
import labnet.protocol.ChatMessage;
import labnet.protocol.JsonCodec;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * UI state of one account. Every method runs on the JavaFX Application Thread: ChatService
 * delivers its callbacks and futures there, so nothing in this class blocks or needs locks.
 *
 * <p>Conversations (Step 4): "Everyone (general)" is the general group, every other key is a private chat with
 * that user. With protocol v2 the history is loaded after connecting, page by page, and merged with the
 * live MESSAGE events by message id, so nothing is shown twice. With a protocol-1 server everything goes
 * to "Everyone (general)", as in Step 3.
 */
public final class AccountContext implements ChatService.Listener {
    public static final String EVERYONE = "Everyone (general)";
    /**
     * A HISTORY page holds the newest messages of all the user's chats together, so with one page a busy
     * group pushed older private chats out of a new window. Older pages are loaded too, up to HISTORY_LIMIT
     * messages per connection; each conversation keeps its newest MAX_LINES lines.
     */
    private static final int MAX_LINES = 500, HISTORY_PAGE = ChatService.MAX_HISTORY, HISTORY_LIMIT = 1000;

    private final String name;
    private final ChatService service;
    private final ObjectProperty<State> state = new SimpleObjectProperty<>(State.DISCONNECTED);
    private final StringProperty status = new SimpleStringProperty("Sign in to continue");
    private final IntegerProperty unread = new SimpleIntegerProperty();
    private final IntegerProperty pending = new SimpleIntegerProperty();
    private final Map<String, ObservableList<ChatLine>> conversations = new HashMap<>();
    private final ObservableMap<String, Integer> unreadByConversation = FXCollections.observableHashMap();
    private final ObservableList<String> recipients = FXCollections.observableArrayList(EVERYONE);
    private final Set<String> online = new TreeSet<>(), partners = new TreeSet<>();
    private final Set<Long> seen = new HashSet<>(), deleted = new HashSet<>();
    private boolean visible;
    private String current = EVERYONE;
    private final Map<String,String> chatTitles = new HashMap<>();
    private final Set<String> sendable = new HashSet<>(), privateChats = new HashSet<>();
    private final Map<Long,Long> clearedThrough = new HashMap<>();
    public boolean isPrivateChat(String key){return privateChats.contains(key);}
    public boolean canSend(String key) { return online() && (!realAccount() || sendable.contains(key)); }
    private final Map<UUID,ObjectNode> failed = new LinkedHashMap<>();
    private final Map<String,List<Long>> quoteSelection = new HashMap<>();
    private final Map<Long,Boolean> acks = new LinkedHashMap<>();
    private boolean ackRunning;
    private final Set<Long> receiptEligible=new HashSet<>();
    private final Map<Long,Boolean> confirmedAcks=new HashMap<>();
    private int refreshRun;
    private boolean refreshing, refreshAgain;
    private String requestedChat;
    private int historyRun;   // the history loading of the latest connection; an older one stops
    // Step 9: uploads are shown above the composer; downloads in their message, keyed by attachment id.
    private final ObservableList<Transfer> uploads = FXCollections.observableArrayList();
    private final Map<Long, Transfer> downloads = new HashMap<>();
    private final Map<Long, CompletableFuture<Path>> voiceLoads = new HashMap<>();
    private final Map<UUID, String> attachmentLabels = new HashMap<>();

    public AccountContext(String name, Function<ChatService.Listener, ChatService> serviceFactory) {
        this.name = name;
        this.service = serviceFactory.apply(this);
    }

    public boolean realAccount() { return service.realAccount(); }
    public void connect() { connect(null, false); }
    public void connect(byte[] password, boolean register) {
        service.connect(password, register).thenRun(() -> {
            refreshUsers();
            loadHistory();
        }).exceptionally(failure -> null);   // stateChanged shows the cause
    }

    public void disconnect() { service.disconnect(); }

    public CompletableFuture<JsonNode> operation(ObjectNode request) { return service.operation(request); }
    public String title(String key) { return chatTitles.getOrDefault(key, key); }
    public long chatId(String key) { return key != null && key.startsWith("#") ? Long.parseLong(key.substring(1)) : 0; }
    public void openChat(long id) { requestedChat = "#" + id; refreshUsers(); }
    public void refreshUsers() {
        if (realAccount()) {
            if (!online()) return;
            if (refreshing) { refreshAgain = true; return; }
            refreshing = true;
            int run = refreshRun;
            operation(JsonCodec.object("CHAT_LIST")).whenComplete((result,error) -> {
                if (run != refreshRun) return;
                refreshing = false;
                try {
                if (error != null) { status.set(UiText.describe(error)); return; }
                if (!online()) return;
                var keys = new ArrayList<String>(); chatTitles.clear(); sendable.clear(); privateChats.clear();
                for (var item:result.path("items")) {
                    String key="#"+item.path("id").asLong(); keys.add(key);
                    chatTitles.put(key,item.path("is_system").asBoolean() ? "General" : item.path("title").asText(key));
                    if("PRIVATE".equals(item.path("type").asText()))privateChats.add(key);
                    if(item.path("can_send").asBoolean()) sendable.add(key);
                }
                // On permission loss, discard the now inaccessible conversation from the UI.
                for(String key:new ArrayList<>(conversations.keySet())) if(key.startsWith("#")&&!keys.contains(key)) {
                    for(var line:conversations.get(key)) if(line.stored()) {
                        seen.remove(line.messageId()); receiptEligible.remove(line.messageId()); acks.remove(line.messageId()); confirmedAcks.remove(line.messageId());
                    }
                    conversations.get(key).clear(); conversations.remove(key);
                }
                unreadByConversation.keySet().removeIf(key -> key.startsWith("#") && !keys.contains(key));
                if (requestedChat != null && keys.contains(requestedChat)) { current = requestedChat; requestedChat = null; }
                if (!keys.contains(current)) current = keys.isEmpty() ? EVERYONE : keys.getFirst();
                recipients.setAll(keys);
                } finally { if (refreshAgain) { refreshAgain = false; refreshUsers(); } }
            });
            return;
        }
        service.users().whenComplete((users, error) -> {
            if (error != null) { status.set(UiText.describe(error)); return; }
            online.clear();
            users.stream().filter(user -> !user.equals(name)).forEach(online::add);
            rebuildRecipients();
        });
    }

    /** Protocol v2: the stored messages of all this user's chats, newest page first. */
    private void loadHistory() {
        if (service.protocol() != 2) {
            add(EVERYONE, ChatLine.system("Server does not support history (protocol 1)"));
            return;
        }
        loadHistory(null, 0, ++historyRun);
    }

    /** One page, then the next older one while the server has more, the limit allows and we are online. */
    private void loadHistory(Long beforeMessageId, int loaded, int run) {
        service.history(beforeMessageId, HISTORY_PAGE).whenComplete((page, error) -> {
            boolean wanted = run == historyRun && state.get() == State.ONLINE;
            if (error != null) {
                // After a disconnect the failed page is expected; the state line already says what happened.
                if (wanted) add(current, ChatLine.error("Could not load history: " + UiText.describe(error)));
                return;
            }
            if (!wanted) return;
            for (ChatMessage message : page.messages()) store(message, false);
            int total = loaded + page.messages().size();
            if (wanted && page.hasMore() && !page.messages().isEmpty() && total < HISTORY_LIMIT)
                loadHistory(page.messages().getFirst().messageId(), total, run);
        });
    }

    /** Sends to everyone or to one user; the reply arrives later on the FX thread. */

    public void send(String recipient, String text) {
        if (realAccount()) {
            if (!canSend(recipient)) { status.set("Select an available conversation. Check the recipient’s messaging permissions."); return; }
            ObjectNode request=JsonCodec.object("MESSAGE_SEND").put("chatId",chatId(recipient))
                    .put("clientMessageId",UUID.randomUUID().toString()).put("content",text);
            var quotes=quoteSelection.remove(recipient);
            if (quotes!=null) request.set("quotes",JsonCodec.tree(quotes));
            submitReliable(request); return;
        }
        boolean everyone = recipient == null || EVERYONE.equals(recipient);
        boolean stored = service.protocol() == 2;
        String key = everyone ? EVERYONE : recipient;
        pending.set(pending.get() + 1);

        CompletableFuture<?> request = everyone
                ? service.broadcast(text)
                : service.sendPrivate(recipient, text);

        request.whenComplete((result, error) -> {
            pending.set(pending.get() - 1);

            if (error != null) {
                add(key, ChatLine.error(UiText.describe(error)
                        + " — „" + preview(text) + "“"));
            } else if (everyone) {
                status.set(UiText.delivery((String) result));
            } else {
                status.set("Private message is sent to " + recipient);

                if (!stored) {
                    add(key, ChatLine.privateOut(name, recipient, text));
                }
            }
        });
    }


    // ---------------------------------------------------------------- Step 9: files and voice messages

    /** Downloaded voice messages; under .local (ignored by Git), one folder per account. */
    public Path voiceCache() { return Path.of(".local", "cache", "voice", name).toAbsolutePath(); }
    public static Path recordings() { return Path.of(".local", "cache", "recordings").toAbsolutePath(); }

    public boolean filesSupported() { return realAccount() && online() && service.maxFileBytes() > 0; }
    public long maxFileBytes() { return service.maxFileBytes(); }
    public ObservableList<Transfer> uploads() { return uploads; }
    public Transfer transfer(long attachmentId) { return downloads.get(attachmentId); }

    /**
     * Uploads the file and then sends it to the conversation {@code key} with MESSAGE_SEND, like a text
     * (same retry with the same client id). A voice recording is a temporary file: after the upload it is
     * kept as the cached copy of the new attachment, so playing it needs no download.
     */
    public void sendFile(String key, Path file, boolean voice) {
        long chatId = chatId(key);
        if (!canSend(key) || chatId == 0 || !filesSupported()) {
            status.set("Select a conversation you can message to send a file.");
            if (voice) deleteQuietly(file);
            return;
        }
        var transfer = new Transfer(voice ? "Voice message" : file.getFileName().toString(), Transfer.Direction.UPLOAD, 0);
        var handle = FileTransfer.upload(service, file, null, voice, transfer::progress);
        transfer.attach(handle);
        uploads.add(transfer);
        handle.result().whenComplete((uploaded, error) -> {
            if (error != null) {
                if (voice) deleteQuietly(file);
                if (error instanceof CancellationException) { uploads.remove(transfer); status.set("Upload cancelled"); }
                else { transfer.fail(UiText.describe(error)); status.set("Upload failed: " + UiText.describe(error)); }
                return;
            }
            uploads.remove(transfer);
            if (voice) {
                try {
                    Files.createDirectories(voiceCache());
                    Files.move(file, voiceCache().resolve(uploaded.attachmentId() + ".wav"), StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException failure) { deleteQuietly(file); }
            }
            ObjectNode request = JsonCodec.object("MESSAGE_SEND").put("chatId", chatId)
                    .put("clientMessageId", UUID.randomUUID().toString()).put("attachmentId", uploaded.attachmentId());
            attachmentLabels.put(UUID.fromString(request.path("clientMessageId").asText()),
                    voice ? "Voice message" : uploaded.fileName());
            submitReliable(request);
        });
    }

    /** A short note in the status line (for example from the voice player). */
    public void notice(String text) { status.set(text); }

    /** Removes a failed upload from the list. */
    public void dismiss(Transfer transfer) { if (!transfer.running()) uploads.remove(transfer); }

    /** Downloads the file of {@code line} to {@code target}; the message shows the progress. */
    public Transfer download(ChatLine line, Path target) {
        var file = line.attachment();
        Transfer running = downloads.get(file.attachmentId());
        if (running != null && running.running()) return running;
        var transfer = new Transfer(file.fileName(), Transfer.Direction.DOWNLOAD, file.attachmentId());
        downloads.put(file.attachmentId(), transfer);
        var handle = FileTransfer.download(service, file.attachmentId(), target, transfer::progress);
        transfer.attach(handle);
        handle.result().whenComplete((saved, error) -> {
            if (error == null) { transfer.done("Saved to " + saved.getFileName()); status.set("Saved " + saved); }
            else if (error instanceof CancellationException) downloads.remove(file.attachmentId(), transfer);
            else { transfer.fail(UiText.describe(error)); status.set("Download failed: " + UiText.describe(error)); }
        });
        return transfer;
    }

    /** The local WAV of a voice message: the cached copy when it is complete, otherwise downloaded once. */
    public CompletableFuture<Path> voiceFile(ChatLine line) {
        var voice = line.attachment();
        Path cached = voiceCache().resolve(voice.attachmentId() + ".wav");
        try {
            if (Files.size(cached) == voice.size()) return CompletableFuture.completedFuture(cached);
        } catch (IOException notCached) { /* download it */ }
        var loading = voiceLoads.get(voice.attachmentId());
        if (loading != null && !loading.isDone()) return loading;
        var transfer = download(line, cached);
        var result = new CompletableFuture<Path>();
        voiceLoads.put(voice.attachmentId(), result);
        transfer.phaseProperty().addListener((observable, before, phase) -> {
            if (phase == Transfer.Phase.DONE) { downloads.remove(voice.attachmentId(), transfer); result.complete(cached); }
            else if (phase == Transfer.Phase.FAILED) result.completeExceptionally(new IOException(transfer.detailProperty().get()));
        });
        return result;
    }

    /** What a pending MESSAGE_SEND is about, for the retry list. */
    public String describeRequest(UUID id) {
        var request = failed.get(id);
        if (request == null) return "";
        if (attachmentLabels.containsKey(id)) return attachmentLabels.get(id);
        return request.path("content").asText(request.has("forwardId") ? "Forwarded message" : "Pending message");
    }

    private static void deleteQuietly(Path file) {
        try { Files.deleteIfExists(file); } catch (IOException ignored) { /* a temporary file */ }
    }

    public void quote(List<Long> ids) { quoteSelection.put(current,List.copyOf(ids)); status.set("Selected quotes: "+ids.size()); }
    public void forward(long id,String destination) {
        if (chatId(destination)==0) return;
        submitReliable(JsonCodec.object("MESSAGE_SEND").put("chatId",chatId(destination))
                .put("clientMessageId",UUID.randomUUID().toString()).put("forwardId",id));
    }
    public void viewedHistory(ChatMessage message) { if(realAccount() && message.extras()!=null && message.sender()!=null && !name.equals(message.sender())) { receiptEligible.add(message.messageId()); ack(message.messageId(),true); } }
    public Map<UUID,ObjectNode> failedMessages() { return Map.copyOf(failed); }
    public void retry(UUID id) { var request=failed.get(id); if(request!=null) submitReliable(request); }
    private void submitReliable(ObjectNode request) {
        UUID id=UUID.fromString(request.path("clientMessageId").asText());
        if (failed.size()>=100 && !failed.containsKey(id)) { status.set("Outbox is full"); return; }
        failed.put(id,request); pending.set(pending.get()+1);
        status.set("Queued / sending…");
        operation(request).whenComplete((result,error) -> {
            pending.set(Math.max(0,pending.get()-1));
            if (error!=null) {
                Throwable cause = error;
                while (cause instanceof java.util.concurrent.CompletionException && cause.getCause()!=null) cause=cause.getCause();
                if (cause instanceof ChatService.LocalReject) {
                    failed.remove(id);
                } else if (cause instanceof ChatService.ServerError serverError) {
                    if (!java.util.Set.of("FAILED", "BUSY", "EXPIRED")
                            .contains(serverError.code())) {
                        failed.remove(id);
                    }
                }
                status.set(UiText.describe(error));
                if(cause instanceof ChatService.ServerError) refreshUsers();
                add("#"+request.path("chatId").asLong(), ChatLine.error(UiText.describe(error)+" — "+preview(attachmentLabels.getOrDefault(id, request.path("content").asText("Message")))));
                if (!failed.containsKey(id)) attachmentLabels.remove(id);
                return;
            }
            try {
                if (!"MESSAGE_ACCEPTED".equals(result.path("type").asText())) throw new java.io.IOException("Unexpected response");
                store(JsonCodec.read(result.get("message"),ChatMessage.class),true);
                failed.remove(id); attachmentLabels.remove(id); status.set("Accepted and stored by the server");
            } catch(java.io.IOException invalid) { status.set("Invalid acknowledgement — retry with the same ID"); }
        });
    }
    private void ack(long id,boolean read) {
        if (!realAccount() || !receiptEligible.contains(id) || Boolean.TRUE.equals(confirmedAcks.get(id)) || (!read && confirmedAcks.containsKey(id))) return;
        acks.merge(id,read,(oldValue,newValue)->oldValue||newValue);
        pumpAcks();
    }
    private void pumpAcks() {
        if (ackRunning || !online() || acks.isEmpty()) return;
        var entry=acks.entrySet().iterator().next(); long id=entry.getKey(); boolean read=entry.getValue();
        acks.remove(id); ackRunning=true;
        operation(JsonCodec.object("MESSAGE_ACK").put("messageId",id).put("read",read)).whenComplete((v,error)-> {
            ackRunning=false;
            if (error!=null && !(error instanceof ChatService.ServerError se && se.code().equals("FORBIDDEN"))) {
                acks.merge(id,read,(a,b)->a||b); return;
            }
            if(error==null) confirmedAcks.merge(id,read,(a,b)->a||b);
            pumpAcks();
        });
    }
    private void readVisible() {
        if (!realAccount() || !visible || !online()) return;
        for(var line:conversation(current)) if(line.stored() && line.kind()==ChatLine.Kind.INCOMING) ack(line.messageId(),true);
    }
    public void deleteMessage(long id,boolean everyone) {
        operation(JsonCodec.object(everyone?"MESSAGE_DELETE":"MESSAGE_HIDE").put("messageId",id)).whenComplete((r,error)->{if(error!=null)status.set(UiText.describe(error));else{messageDeleted(id);status.set(everyone?"Message deleted for everyone":"Message deleted for you");}});
    }
    public void clearPrivateChat(String key){
        if(!isPrivateChat(key))return;long id=chatId(key);
        operation(JsonCodec.object("CHAT_CLEAR").put("chatId",id)).whenComplete((r,error)->{if(error!=null)status.set(UiText.describe(error));else{chatCleared(id,r.path("cutoff").asLong());status.set("Conversation deleted for you");}});
    }
    @Override public void chatCleared(long id,long cutoff){
        clearedThrough.merge(id,cutoff,Math::max);String key="#"+id;
        var lines=conversations.get(key);if(lines!=null){for(var line:new ArrayList<>(lines))if(line.stored()&&line.messageId()<=cutoff)messageDeleted(line.messageId());lines.removeIf(line->!line.stored());}
        quoteSelection.remove(key);unreadByConversation.remove(key);refreshUsers();
    }
    @Override public void messageDeleted(long id) {
        deleted.add(id);seen.add(id);receiptEligible.remove(id);acks.remove(id);confirmedAcks.remove(id);
        for(var lines:conversations.values())lines.removeIf(line->line.messageId()==id);
        quoteSelection.replaceAll((key,ids)->ids.stream().filter(i->i!=id).toList());
    }
    @Override public void chatChanged() { if(realAccount() && online()) refreshUsers(); }
    @Override public void receiptChanged(long id,String state) {
        for(var lines:conversations.values()) for(int i=0;i<lines.size();i++) {
            var line=lines.get(i); if(line.messageId()==id && line.kind()==ChatLine.Kind.OWN) {
                lines.set(i,line.withReceipt(state)); return;
            }
        }
    }

    @Override
    public void stateChanged(State next, Throwable cause) {
        state.set(next);
        status.set(UiText.state(next, cause));
        if (next == State.FAILED) add(current, ChatLine.error(UiText.state(next, cause)));
        if (next == State.ONLINE) {
            if(realAccount()) { for(var lines:conversations.values())lines.removeIf(ChatLine::stored);seen.clear();deleted.clear();clearedThrough.clear();receiptEligible.clear();acks.clear();confirmedAcks.clear(); }
            add(current, ChatLine.system("Signed in as " + name)); pumpAcks();
        }
        if (next != State.ONLINE) {
            refreshRun++; refreshing = false; refreshAgain = false; requestedChat = null; sendable.clear();
            historyRun++;
            online.clear();
            if (!realAccount()) rebuildRecipients();
        }
    }

    /** Protocol 1: a binary event; it cannot tell private from public, so it goes to "Everyone (general)". */
    @Override
    public void message(ChatConnection.Message message) {
        String author = message.author();
        if (author.equals(name)) add(EVERYONE, ChatLine.own(author, message.text()));
        else if (author.equals("server")) add(EVERYONE, ChatLine.system("[server] " + message.text()));
        else add(EVERYONE, ChatLine.incoming(author, message.text()));
        if (!author.equals(name)) countUnread(EVERYONE);
    }

    /** Protocol 2: a live MESSAGE event. */
    @Override
    public void chatMessage(ChatMessage message) {
        store(message, true);
    }

    private void store(ChatMessage message, boolean live) {
        if(deleted.contains(message.messageId())||message.messageId()<=clearedThrough.getOrDefault(message.chatId(),0L))return;
        if(realAccount() && message.extras()!=null && message.sender()!=null && !name.equals(message.sender())) receiptEligible.add(message.messageId());
        if (!seen.add(message.messageId())) {
            if(realAccount() && message.sender()!=null && !name.equals(message.sender())) ack(message.messageId(),visible && current.equals(conversationOf(message)));
            return;
        }   // already shown (history and live event overlap)
        String key = conversationOf(message);
        if(realAccount()) {
            if((!recipients.contains(key) || !sendable.contains(key)) && online()) refreshUsers();
            if(message.sender()!=null && !name.equals(message.sender())) ack(message.messageId(),visible && current.equals(key));
        } else if (!key.equals(EVERYONE) && partners.add(key)) rebuildRecipients();
        insert(conversation(key), ChatLine.stored(message, name), live);
        if (live && !name.equals(message.sender())) countUnread(key);
        if (live && message.extras()!=null && message.extras().mentions().contains(name) && !name.equals(message.sender()))
            status.set("You were mentioned by "+message.sender()+" in "+title(key));
    }

    private String conversationOf(ChatMessage message) {
        if(realAccount()) return "#"+message.chatId();
        if (!ChatMessage.PRIVATE.equals(message.chatType())) return EVERYONE;
        return name.equals(message.sender()) ? message.recipient() : message.sender();
    }

    /**
     * Stored lines are ordered by message id. A live message normally goes to the end, never above a
     * notice that came before it. A history message goes above newer messages and above trailing notices
     * such as "Signed in as …", because it is older than the connection.
     */
    private static void insert(ObservableList<ChatLine> lines, ChatLine line, boolean live) {
        int at = lines.size();
        while (at > 0) {
            ChatLine before = lines.get(at - 1);
            boolean skip = before.stored() ? before.messageId() > line.messageId() : !live;
            if (!skip) break;
            at--;
        }
        lines.add(at, line);
        if (lines.size() > MAX_LINES) lines.remove(0, lines.size() - MAX_LINES);
    }

    private void add(String key, ChatLine notice) {
        var lines = conversation(key);
        lines.add(notice);
        if (lines.size() > MAX_LINES) lines.remove(0, lines.size() - MAX_LINES);
    }

    private void countUnread(String key) {
        if (!visible) unread.set(unread.get() + 1);
        if (!visible || !key.equals(current)) unreadByConversation.merge(key, 1, Integer::sum);
    }

    private void rebuildRecipients() {
        var names = new TreeSet<>(online);
        names.addAll(partners);
        var list = new ArrayList<String>();
        list.add(EVERYONE);
        list.addAll(names);
        if (!list.equals(recipients)) recipients.setAll(list);
    }

    private static String preview(String text) {
        return text.length() <= 40 ? text : text.substring(0, 40) + "…";
    }

    /** The lines of one conversation ("Everyone (general)" or a username), created on first use. */
    public ObservableList<ChatLine> conversation(String key) {
        return conversations.computeIfAbsent(key == null ? EVERYONE : key, k -> FXCollections.observableArrayList());
    }

    /** The conversation on screen; its unread counter is cleared. */
    public void select(String key) {
        current = key == null ? EVERYONE : key;
        if (visible) unreadByConversation.remove(current);
        readVisible();
    }

    public void setVisible(boolean value) {
        visible = value;
        if (value) {
            unread.set(0);
            unreadByConversation.remove(current);
            readVisible();
        }
    }

    public void close() {
        for (var transfer : uploads) transfer.cancel();
        for (var transfer : downloads.values()) transfer.cancel();
        service.close();
    }

    public String name() { return name; }
    public String current() { return current; }
    public boolean online() { return state.get() == State.ONLINE; }
    public boolean isOnline(String user) { return online.contains(user); }
    public ReadOnlyObjectProperty<State> stateProperty() { return state; }
    public ReadOnlyStringProperty statusProperty() { return status; }
    public ReadOnlyIntegerProperty unreadProperty() { return unread; }
    public ReadOnlyIntegerProperty pendingProperty() { return pending; }
    public ObservableMap<String, Integer> unreadByConversation() { return unreadByConversation; }
    public ObservableList<String> recipients() { return recipients; }
}
