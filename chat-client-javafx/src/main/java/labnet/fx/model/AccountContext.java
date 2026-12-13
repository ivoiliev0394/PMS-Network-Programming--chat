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
import labnet.protocol.AccountSettings;
import labnet.protocol.ChatMessage;
import labnet.protocol.JsonCodec;
import labnet.protocol.Notification;
import labnet.protocol.Presence;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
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
    // Per-session, per-account group avatars. The queue keeps at most one photo GET in flight.
    private final Set<String> groupChats = new HashSet<>(), photoGroups = new HashSet<>(), loadedGroupPhotos = new HashSet<>();
    private final Set<String> queuedGroupPhotos = new LinkedHashSet<>();
    private final ObservableMap<String, javafx.scene.image.Image> groupPhotos = FXCollections.observableHashMap();
    private String loadingGroupPhoto;
    public boolean isGroupChat(String key) { return groupChats.contains(key); }
    public ObservableMap<String, javafx.scene.image.Image> groupPhotos() { return groupPhotos; }

    private void updatePhotoGroups(Set<String> groups) {
        photoGroups.clear(); photoGroups.addAll(groups);
        loadedGroupPhotos.retainAll(groups); queuedGroupPhotos.retainAll(groups);
        groupPhotos.keySet().retainAll(groups);
        for(String key:groups) if(!loadedGroupPhotos.contains(key) && !key.equals(loadingGroupPhoto)) queuedGroupPhotos.add(key);
        pumpGroupPhotos();
    }

    private void pumpGroupPhotos() {
        if(closed || !online() || loadingGroupPhoto!=null || queuedGroupPhotos.isEmpty()) return;
        String key=queuedGroupPhotos.iterator().next(); queuedGroupPhotos.remove(key);
        loadingGroupPhoto=key;
        int run=refreshRun;
        operation(JsonCodec.object("GROUP_PHOTO_GET").put("chatId",chatId(key))).whenComplete((reply,error)->{
            if(closed || run!=refreshRun || !online()) return;
            loadingGroupPhoto=null;
            // A newer invalidation or a loss of membership makes this response obsolete.
            if(photoGroups.contains(key) && !queuedGroupPhotos.contains(key)) {
                if(error==null) {
                    var data=reply.path("photo");
                    javafx.scene.image.Image avatar=null;
                    if(data.isTextual()) try {
                        avatar=new javafx.scene.image.Image(new java.io.ByteArrayInputStream(java.util.Base64.getDecoder().decode(data.asText())),56,56,true,true);
                        if(avatar.isError()) avatar=null;
                    } catch(IllegalArgumentException invalid) { /* invalid preview: use placeholder */ }
                    if(avatar==null) groupPhotos.remove(key); else groupPhotos.put(key,avatar);
                    loadedGroupPhotos.add(key); // an absent photo is also a valid answer
                } else { groupPhotos.remove(key); loadedGroupPhotos.remove(key); }
            }
            javafx.application.Platform.runLater(this::pumpGroupPhotos);
        });
    }

    private void clearGroupPhotos() {
        groupChats.clear(); photoGroups.clear(); loadedGroupPhotos.clear(); queuedGroupPhotos.clear();
        loadingGroupPhoto=null; groupPhotos.clear();
    }
    private final Map<Long,Long> clearedThrough = new HashMap<>();
    public boolean isPrivateChat(String key){return privateChats.contains(key);}
    public boolean canSend(String key) { return online() && (!realAccount() || (outboxReady && sendable.contains(key))); }
    private final Map<UUID,ObjectNode> failed = new LinkedHashMap<>();
    private final Map<UUID,ChatLine> retryNotices = new HashMap<>();
    private final Set<UUID> sending = new HashSet<>();
    private UUID outboxScope;
    private final StringProperty ownPhoto = new SimpleStringProperty();
    public ReadOnlyStringProperty ownPhotoProperty() { return ownPhoto; }
    public void refreshOwnPhoto() {
        if (!online() || !realAccount()) return;
        int run = refreshRun;
        operation(JsonCodec.object("PROFILE_PHOTO_GET").put("username", name)).whenComplete((reply,error)-> {
            if (run == refreshRun && error == null && online()) ownPhoto.set(reply.path("photo").isTextual() ? reply.path("photo").asText() : null);
        });
    }
    private labnet.client.LocalOutbox durableOutbox;
    private boolean outboxReady, scopeReady;
    private int outboxRun;
    private final Map<String,List<Long>> quoteSelection = new HashMap<>();
    private final Map<Long,Boolean> acks = new LinkedHashMap<>();
    private boolean ackRunning;
    private boolean closed;
    private int ackBackoff;
    private final javafx.animation.PauseTransition ackRetry = new javafx.animation.PauseTransition();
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
    // Step 10: presence, notifications, muting and the account's own settings (kept on the server).
    private final ObjectProperty<Presence> self = new SimpleObjectProperty<>();
    private final ObservableMap<String, Presence> presence = FXCollections.observableHashMap();   // username -> presence
    private final ObjectProperty<AccountSettings> settings = new SimpleObjectProperty<>(AccountSettings.defaults());
    private final IntegerProperty notificationsUnread = new SimpleIntegerProperty();
    private final ObservableMap<String, String> mutedUntil = FXCollections.observableHashMap();  // chat key -> "forever" or ISO time
    private final Map<String, String> peers = new HashMap<>();          // private chat key -> the other participant
    private final Set<String> presenceTouched = new HashSet<>();        // changed by events while PRESENCE_LIST runs
    private final javafx.animation.PauseTransition unreadSync = new javafx.animation.PauseTransition(javafx.util.Duration.millis(350));
    private long unreadVersion;
    private boolean unreadSyncBusy;
    private boolean firstList;      // the first CHAT_LIST of a connection brings the unread counters
    private boolean autoAway;       // this client set AWAY because of inactivity; activity sets ONLINE again
    private boolean presenceBusy;   // an automatic PRESENCE_SET is running
    private boolean countBusy;      // a NOTIFICATIONS count request is running (deletions in a row share it)
    private Notifier notifier = (account, notification, sound, popup) -> {};

    /** What the window does with a notification that passed the settings: a pop-up, a sound, a Windows notification. */
    @FunctionalInterface
    public interface Notifier { void notify(AccountContext account, Notification notification, boolean sound, boolean popup); }

    public AccountContext(String name, Function<ChatService.Listener, ChatService> serviceFactory) {
        this.name = name;
        this.service = serviceFactory.apply(this);
        ackRetry.setOnFinished(e -> pumpAcks());
        unreadSync.setOnFinished(e -> refreshUnread());
    }

    public boolean realAccount() { return service.realAccount(); }
    public void connect() { connect(null, false); }
    /**
     * Signs in; the result completes on the UI thread. A refused sign-in of a real account is shown by the login
     * window that started it (MainController), not as a line in the chat.
     */
    public CompletableFuture<Void> connect(byte[] password, boolean register) {
        var signedIn = service.connect(password, register).thenRun(() -> {
            if(realAccount()) loadOutbox();
            else { refreshUsers(); loadHistory(); loadAccountState(); }
        });
        signedIn.exceptionally(failure -> null);   // the status line shows the cause as well
        return signedIn;
    }

    private void loadOutbox() {
        int run=++outboxRun;
        outboxReady=false;scopeReady=false;
        operation(JsonCodec.object("OUTBOX_SCOPE")).whenComplete((reply,error)->{
            if(closed||!online()||run!=outboxRun)return;
            if(error!=null){status.set("Cannot load saved retries: "+UiText.describe(error));refreshUsers();loadHistory();loadAccountState();return;}
            final UUID scope;
            try { scope=UUID.fromString(reply.path("scope").asText()); }
            catch(IllegalArgumentException invalid){status.set("Invalid outbox account scope");refreshUsers();loadHistory();loadAccountState();return;}
            if(!scope.equals(outboxScope)) {
                for(UUID id:new ArrayList<>(retryNotices.keySet()))clearRetryNotice(id);
                failed.clear(); sending.clear(); pending.set(0); attachmentLabels.clear(); acks.clear(); confirmedAcks.clear();
                durableOutbox=new labnet.client.LocalOutbox(Path.of(".local","outbox").toAbsolutePath(),scope);
                outboxScope=scope;
                imageLoads.clear(); voiceLoads.clear(); downloads.clear();
                var voiceFolder=voiceCache(); var imageFolder=imageCache();
                CompletableFuture.runAsync(()-> {
                    try { var cutoff=Instant.now().minus(java.time.Duration.ofDays(30));
                        labnet.media.VerifiedFile.prune(voiceFolder,"wav",cutoff);
                        labnet.media.VerifiedFile.prune(imageFolder,"img",cutoff);
                    } catch(IOException ignored) { /* cache eviction is optional */ }
                });
            }
            scopeReady=true;
            for(long id:new ArrayList<>(receiptEligible))ack(id,false);
            readVisible();pumpAcks();
            var disk=durableOutbox;
            CompletableFuture.supplyAsync(()->{
                try{return disk.load();}catch(IOException ex){throw new java.util.concurrent.CompletionException(ex);}
            }).whenComplete((saved,failure)->javafx.application.Platform.runLater(()->{
                if(closed||!online()||run!=outboxRun)return;
                if(failure!=null)status.set("Saved retry queue unavailable; check .local/outbox before sending.");
                else { saved.forEach(failed::putIfAbsent);outboxReady=true; if(!failed.isEmpty())status.set("Saved messages available in Retry sending");pumpAcks(); }
                refreshUsers();loadHistory();loadAccountState();
            }));
        });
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
                var keys = new ArrayList<String>(); chatTitles.clear(); sendable.clear(); privateChats.clear(); peers.clear();
                groupChats.clear(); var groupsWithPhotoAccess=new LinkedHashSet<String>();
                var muted = new HashMap<String, String>(); var serverUnread = new HashMap<String, Integer>();
                for (var item:result.path("items")) {
                    String key="#"+item.path("id").asLong(); keys.add(key);
                    chatTitles.put(key,item.path("is_system").asBoolean() ? "General" : item.path("title").asText(key));
                    if("PRIVATE".equals(item.path("type").asText()))privateChats.add(key);
                    if("GROUP".equals(item.path("type").asText())) {
                        groupChats.add(key);
                        if(!item.path("is_system").asBoolean()) groupsWithPhotoAccess.add(key);
                    }
                    if(item.path("can_send").asBoolean()) sendable.add(key);
                    if (item.path("peer").isTextual()) peers.put(key, item.path("peer").asText());           // Step 10
                    if (item.path("muted_until").isTextual()) muted.put(key, item.path("muted_until").asText());
                    if (item.path("unread").asInt() > 0) serverUnread.put(key, item.path("unread").asInt());
                }
                if (!muted.equals(mutedUntil)) { mutedUntil.keySet().retainAll(muted.keySet()); mutedUntil.putAll(muted); }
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
                if (firstList) { firstList = false; applyServerUnread(serverUnread); }
                recipients.setAll(keys);
                updatePhotoGroups(groupsWithPhotoAccess);
                scheduleUnread();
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

    public boolean outboxFull() { return realAccount() && failed.size()>=labnet.client.LocalOutbox.LIMIT; }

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


    // ---------------------------------------------------------------- Step 10: presence, notifications, settings

    /** After connecting: the account's settings, who is online and how many stored notifications are unread. */
    private void loadAccountState() {
        if (!realAccount() || service.protocol() != 2) return;
        refreshOwnPhoto();
        int run = refreshRun;   // refreshRun changes when the connection ends: late replies are dropped
        operation(JsonCodec.object("SETTINGS_GET")).whenComplete((reply, error) -> {
            if (run != refreshRun) return;
            if (error != null) { status.set("Could not load settings: " + UiText.describe(error)); return; }
            readSettings(reply);
        });
        presenceTouched.clear();
        operation(JsonCodec.object("PRESENCE_LIST")).whenComplete((reply, error) -> {
            if (run != refreshRun || error != null) return;   // PRESENCE events still arrive
            try {
                var me = JsonCodec.read(reply.get("self"), Presence.class);
                if (!presenceTouched.contains(name)) self.set(me);
                for (var item : reply.path("items")) {
                    var other = JsonCodec.read(item, Presence.class);
                    if (!presenceTouched.contains(other.username())) presence.put(other.username(), other);
                }
            } catch (IOException invalid) { status.set("Invalid presence list"); }
        });
        operation(JsonCodec.object("NOTIFICATIONS").put("limit", 1)).whenComplete((reply, error) -> {
            if (run == refreshRun && error == null) notificationsUnread.set(reply.path("unread").asInt());
        });
    }

    /** Reads the unread count again after deletions: the server removes the stored mentions of deleted messages. */
    private void refreshNotificationCount() {
        if (countBusy || notificationsUnread.get() == 0 || !online() || !realAccount() || service.protocol() != 2) return;
        countBusy = true;
        int run = refreshRun;
        operation(JsonCodec.object("NOTIFICATIONS").put("limit", 1)).whenComplete((reply, error) -> {
            if (run != refreshRun) return;
            countBusy = false;
            if (error == null) notificationsUnread.set(reply.path("unread").asInt());
        });
    }

    private void readSettings(JsonNode reply) {
        try { settings.set(JsonCodec.read(reply.get("settings"), AccountSettings.class)); }
        catch (IOException invalid) { status.set("Invalid settings from the server"); }
    }

    /** The unread counters of the first CHAT_LIST; a counter already counted live is never lowered. */
    private void applyServerUnread(Map<String, Integer> counts) {
        int badge = 0;
        for (var entry : counts.entrySet()) {
            String key = entry.getKey();
            if (!(visible && key.equals(current))) unreadByConversation.merge(key, entry.getValue(), Math::max);
            if (!isMuted(key)) badge += entry.getValue();
        }
        if (!visible) unread.set(Math.max(unread.get(), badge));
    }

    /** Reconcile with durable receipts, including unread messages outside the loaded history window. */
    private void scheduleUnread() {
        if (!closed && realAccount() && online() && scopeReady) unreadSync.playFromStart();
    }
    private void refreshUnread() {
        if (closed || !online() || !scopeReady || unreadSyncBusy) return;
        unreadSyncBusy = true; int run = refreshRun; long version = unreadVersion;
        operation(JsonCodec.object("CHAT_LIST")).whenComplete((reply, error) -> {
            if (run != refreshRun) return;
            unreadSyncBusy = false;
            if (error != null || !online()) return;
            if (version != unreadVersion) { scheduleUnread(); return; }
            var counts = new HashMap<String, Integer>(); long badge = 0;
            for (var item : reply.path("items")) {
                String key = "#" + item.path("id").asLong(); int count = item.path("unread").asInt();
                if (count > 0) { counts.put(key, count); if (!isMuted(key)) badge += count; }
            }
            unreadByConversation.keySet().retainAll(counts.keySet());
            counts.forEach((key, count) -> { if (!Objects.equals(unreadByConversation.get(key), count)) unreadByConversation.put(key, count); });
            unread.set(visible ? 0 : (int)Math.min(Integer.MAX_VALUE, badge));
        });
    }

    @Override public void presenceChanged(Presence changed) {
        presenceTouched.add(changed.username());
        if (!changed.username().equals(name)) { presence.put(changed.username(), changed); return; }
        self.set(changed);
        if (!Presence.AWAY.equals(changed.state())) autoAway = false;
    }

    /** The server applied the per-type settings, muting and DO_NOT_DISTURB; the quiet hours are local time. */
    @Override public void notification(Notification notification, boolean sound, boolean visual) {
        if (notification.id() != null && !notification.read()) notificationsUnread.set(notificationsUnread.get() + 1);
        if (settings.get().quiet(LocalTime.now())) return;
        if (sound || visual) notifier.notify(this, notification, sound, visual);
    }

    /** The other participant of a private chat, or null. */
    public String peer(String key) { return peers.get(key); }

    /** What this account sees of {@code username}: null when unknown (not related or not visible). */
    public Presence presenceOf(String username) { return username == null ? null : presence.get(username); }

    public void setPresence(String state) {
        autoAway = false;
        presenceRequest(JsonCodec.object("PRESENCE_SET").put("state", state), "Status: " + UiText.presence(state));
    }

    /** STATUS_SET; {@code minutes} null keeps the text until it is cleared. */
    public void setStatusMessage(String text, Integer minutes) {
        var request = JsonCodec.object("STATUS_SET").put("text", text);
        if (minutes != null) request.put("expiresInMinutes", minutes);
        presenceRequest(request, "Status message saved");
    }

    public void clearStatusMessage() { presenceRequest(JsonCodec.object("STATUS_CLEAR"), "Status message cleared"); }

    private void presenceRequest(ObjectNode request, String done) {
        if (!online()) return;
        operation(request).whenComplete((reply, error) -> {
            if (error != null) { status.set(UiText.describe(error)); return; }
            readSelf(reply);
            status.set(done);
        });
    }

    private void readSelf(JsonNode reply) {
        try { self.set(JsonCodec.read(reply.get("presence"), Presence.class)); }
        catch (IOException invalid) { status.set("Invalid presence from the server"); }
    }

    /**
     * Called by the window every few seconds with the time since the last mouse or keyboard input. After the
     * account's awayAfterMinutes the state becomes AWAY (only from ONLINE); input sets ONLINE again, but only
     * when this client chose AWAY. The server applies the same rules ("auto": true).
     */
    public void idle(long idleMillis) {
        var me = self.get();
        if (!online() || !realAccount() || me == null || presenceBusy) return;
        int minutes = settings.get().awayAfterMinutes();
        boolean away = minutes > 0 && idleMillis >= minutes * 60_000L;
        String wanted = away && Presence.ONLINE.equals(me.state()) ? Presence.AWAY
                : !away && autoAway && Presence.AWAY.equals(me.state()) ? Presence.ONLINE : null;
        if (wanted == null) return;
        presenceBusy = true;
        int run = refreshRun;
        operation(JsonCodec.object("PRESENCE_SET").put("state", wanted).put("auto", true)).whenComplete((reply, error) -> {
            if (run != refreshRun) return;
            presenceBusy = false;
            if (error != null) return;   // tried again on the next tick
            readSelf(reply);
            autoAway = Presence.AWAY.equals(wanted) && self.get() != null && Presence.AWAY.equals(self.get().state());
        });
    }

    /** SETTINGS_SET; the server returns what it saved, which becomes the account's settings. */
    public CompletableFuture<AccountSettings> saveSettings(AccountSettings changed) {
        var request = (ObjectNode) JsonCodec.tree(changed);
        request.put("type", "SETTINGS_SET");
        return operation(request).thenApply(reply -> {
            readSettings(reply);
            return settings.get();
        });
    }

    /** The newest stored notifications (read or not). */
    public record NotificationPage(List<Notification> items, boolean hasMore) {}
    public CompletableFuture<NotificationPage> notifications(Long before) {
        var request = JsonCodec.object("NOTIFICATIONS").put("limit", 100);
        if (before != null) request.put("beforeId", before);
        return operation(request).thenApply(reply -> {
            notificationsUnread.set(reply.path("unread").asInt());
            var items = new ArrayList<Notification>();
            for (var item : reply.path("items")) {
                try { items.add(JsonCodec.read(item, Notification.class)); }
                catch (IOException invalid) { throw new java.io.UncheckedIOException(invalid); }
            }
            return new NotificationPage(List.copyOf(items), reply.path("hasMore").asBoolean());
        });
    }

    public void markNotificationsRead(List<Long> ids) {
        if (!online() || ids.isEmpty()) return;
        var request = JsonCodec.object("NOTIFICATIONS_READ"); request.set("ids", JsonCodec.tree(ids));
        operation(request).whenComplete((reply, error) -> {
            if (error != null) status.set(UiText.describe(error));
            else notificationsUnread.set(reply.path("unread").asInt());
        });
    }

    /** True while the chat is muted for this account (forever or until a time in the future). */
    public boolean isMuted(String key) {
        String until = mutedUntil.get(key);
        if (until == null) return false;
        if ("forever".equals(until)) return true;
        try { return Instant.parse(until).isAfter(Instant.now()); }
        catch (DateTimeParseException malformed) { return false; }
    }

    /** "forever", the end of the mute as an Instant text, or null. */
    public String mutedUntil(String key) { return isMuted(key) ? mutedUntil.get(key) : null; }

    /** CHAT_MUTE for {@code minutes}, or forever when null; only this account stops hearing the chat. */
    public void mute(String key, Integer minutes) {
        long chat = chatId(key);
        if (chat == 0 || !online()) return;
        var request = JsonCodec.object("CHAT_MUTE").put("chatId", chat);
        if (minutes == null) request.put("forever", true); else request.put("minutes", minutes);
        muteRequest(key, request, "Notifications muted for " + title(key));
    }

    public void unmute(String key) {
        long chat = chatId(key);
        if (chat == 0 || !online()) return;
        muteRequest(key, JsonCodec.object("CHAT_UNMUTE").put("chatId", chat), "Notifications on for " + title(key));
    }

    private void muteRequest(String key, ObjectNode request, String done) {
        operation(request).whenComplete((reply, error) -> {
            if (error != null) { status.set(UiText.describe(error)); return; }
            if (reply.path("mutedUntil").isTextual()) mutedUntil.put(key, reply.path("mutedUntil").asText());
            else mutedUntil.remove(key);
            unreadVersion++; scheduleUnread(); status.set(done);
        });
    }

    // ---------------------------------------------------------------- Step 9: files and voice messages

    /** Downloaded voice messages; under .local (ignored by Git), one folder per account. */
    private String cacheScope() { return outboxScope == null ? "unverified-" + name : outboxScope.toString(); }
    public Path voiceCache() { return Path.of(".local", "cache", "voice", cacheScope()).toAbsolutePath(); }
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
        UUID uploadScope=outboxScope;
        var handle = FileTransfer.upload(service, file, null, voice, transfer::progress);
        transfer.attach(handle);
        uploads.add(transfer);
        handle.result().whenComplete((uploaded, error) -> {
            if(closed||!Objects.equals(uploadScope,outboxScope)){uploads.remove(transfer);if(voice)deleteQuietly(file);return;}
            if (error != null) {
                if (voice) deleteQuietly(file);
                if (error instanceof CancellationException) { uploads.remove(transfer); status.set("Upload cancelled"); }
                else { transfer.fail(UiText.describe(error)); status.set("Upload failed: " + UiText.describe(error)); }
                return;
            }
            uploads.remove(transfer);
            // The server already has the verified bytes. Do not copy/move user files on the FX thread.
            if (voice) CompletableFuture.runAsync(() -> deleteQuietly(file));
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
        var handle = FileTransfer.download(service, file.attachmentId(), target, transfer::progress, file.size(), file.sha256());
        transfer.attach(handle);
        int run = refreshRun;
        handle.result().whenComplete((saved, error) -> {
            if(run != refreshRun) { transfer.fail("Connection changed"); return; }
            if (error == null) { transfer.done("Saved to " + saved.getFileName()); status.set("File saved: " + saved.getFileName()); }
            else if (error instanceof CancellationException) { transfer.fail("Download cancelled"); downloads.remove(file.attachmentId(), transfer); status.set("Download cancelled"); }
            else { transfer.fail(UiText.describe(error)); status.set("Download failed: " + UiText.describe(error)); }
        });
        return transfer;
    }

    /** A cache entry is trusted only after checking both size and content, off the FX thread. */
    private static boolean verified(Path path, ChatMessage.Attachment file) {
        return labnet.media.VerifiedFile.matches(path, file.size(), file.sha256());
    }
    public boolean voiceLoading(long id) {
        var result = voiceLoads.get(id); return result != null && !result.isDone();
    }
    public CompletableFuture<Path> voiceFile(ChatLine line) {
        var voice = line.attachment(); long id = voice.attachmentId();
        var previous = voiceLoads.get(id);
        if (previous != null && !previous.isDone()) return previous;
        if (!scopeReady || !filesSupported()) return CompletableFuture.failedFuture(new IOException("Sign in to play the voice message"));
        if (downloads.containsKey(id) && downloads.get(id).running()) return CompletableFuture.failedFuture(new IOException("Finish the current download first"));
        Path cached = voiceCache().resolve(id + ".wav");
        var result = new CompletableFuture<Path>(); voiceLoads.put(id, result);
        int run = refreshRun;
        CompletableFuture.supplyAsync(() -> verified(cached, voice)).whenComplete((valid,error) -> javafx.application.Platform.runLater(() -> {
            if (run != refreshRun || !scopeReady || !online()) { result.completeExceptionally(new IOException("Connection changed")); return; }
            if (Boolean.TRUE.equals(valid)) { result.complete(cached); return; }
            var transfer = new Transfer(voice.fileName(), Transfer.Direction.DOWNLOAD, id);
            downloads.put(id, transfer);
            var handle = FileTransfer.download(service, id, cached, transfer::progress, voice.size(), voice.sha256());
            transfer.attach(handle);
            handle.result().whenComplete((saved,failed)-> {
                if(run != refreshRun) { transfer.fail("Connection changed"); result.completeExceptionally(new IOException("Connection changed")); return; }
                if (failed != null) { transfer.fail(UiText.describe(failed)); result.completeExceptionally(failed); }
                else { transfer.done("Voice ready"); result.complete(saved); }
                downloads.remove(id, transfer);
            });
        }));
        return result;
    }

    // ---------------------------------------------------------------- images in the chat (Step 9 extension)

    /** Images up to this size load by themselves as a preview in their message; bigger ones on request. */
    public static final long IMAGE_AUTO_BYTES = 5L * 1024 * 1024;
    /** A preview is refused above this many pixels, so a small file cannot unpack into gigabytes of memory. */
    public static final long IMAGE_MAX_PIXELS = 40_000_000L;
    /**
     * Still pictures JavaFX can show. GIF stays an ordinary file: JavaFX keeps every frame of an animation in
     * memory, and the pixel limit sees only the first one. WebP, HEIC or SVG stay ordinary files as well.
     */
    private static final Set<String> IMAGE_TYPES = Set.of("image/png", "image/jpeg", "image/bmp");
    private static final Set<String> IMAGE_EXTENSIONS = Set.of("png", "jpg", "jpeg", "bmp");
    /** The real format from the header (ImageIO names), so a GIF renamed to .png gets no preview either. */
    private static final Set<String> IMAGE_FORMATS = Set.of("png", "jpeg", "bmp");
    private final Map<Long, CompletableFuture<Path>> imageLoads = new HashMap<>();

    public Path imageCache() { return Path.of(".local", "cache", "images", cacheScope()).toAbsolutePath(); }

    /** True for an attachment the chat shows as a picture (PNG, JPEG, BMP). */
    public static boolean isImage(ChatMessage.Attachment file) {
        return file != null && !file.voice() && file.contentType() != null && IMAGE_TYPES.contains(file.contentType().toLowerCase(Locale.ROOT));
    }

    /**
     * The local copy of an image attachment: the cached one when it is complete, otherwise downloaded once (the
     * download checks SHA-256 and replaces the file atomically). A failed load stays failed for this connection
     * unless {@code retry}, so redrawing the message does not ask the server again and again.
     */
    public CompletableFuture<Path> imageFile(ChatLine line, boolean retry) {
        var image = line.attachment(); long id = image.attachmentId();
        var loading = imageLoads.get(id);
        if (loading != null && (!loading.isDone() || !retry)) return loading;
        if (!scopeReady || !filesSupported()) return CompletableFuture.failedFuture(new ChatService.LocalReject("Not connected to server"));
        Path cached = imageCache().resolve(id + ".img");
        var result = new CompletableFuture<Path>(); imageLoads.put(id, result);
        int run = refreshRun;
        CompletableFuture.supplyAsync(() -> verified(cached, image)).whenComplete((valid,error) -> javafx.application.Platform.runLater(() -> {
            if (run != refreshRun || !scopeReady || !online()) { result.completeExceptionally(new IOException("Connection changed")); return; }
            if (Boolean.TRUE.equals(valid)) { checkedImageAsync(cached, result); return; }
            FileTransfer.download(service, id, cached, (done,total)->{}, image.size(), image.sha256()).result().whenComplete((saved,failed)-> {
                if (run != refreshRun) { result.completeExceptionally(new IOException("Connection changed")); return; }
                if (failed != null) result.completeExceptionally(failed); else checkedImageAsync(saved, result);
            });
        }));
        return result;
    }
    private static void checkedImageAsync(Path file, CompletableFuture<Path> result) {
        CompletableFuture.supplyAsync(()-> {
            try { return checkedImage(file); } catch (IOException error) { throw new java.util.concurrent.CompletionException(error); }
        }).whenComplete((path,error)->javafx.application.Platform.runLater(()-> {
            if (error == null) result.complete(path); else result.completeExceptionally(error.getCause() == null ? error : error.getCause());
        }));
    }

    /** The file arrived intact but gets no preview: it is not an image, or it is too big. Trying again cannot help. */
    public static final class NotPreviewable extends IOException {
        NotPreviewable(String reason) { super(reason); }
    }

    /** Width, height and format (ImageIO's name, lower case) as the image header states them. */
    public record ImageSize(int width, int height, String format) {}

    /** Reads only the header (nothing is decoded), so it is quick even for a big picture. */
    public static ImageSize imageSize(Path file) throws IOException {
        try (var input = javax.imageio.ImageIO.createImageInputStream(file.toFile())) {
            var readers = input == null ? null : javax.imageio.ImageIO.getImageReaders(input);
            if (readers == null || !readers.hasNext()) throw new NotPreviewable(NOT_AN_IMAGE);
            var reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                if (width <= 0 || height <= 0) throw new NotPreviewable(NOT_AN_IMAGE);
                return new ImageSize(width, height, reader.getFormatName().toLowerCase(Locale.ROOT));
            } catch (javax.imageio.IIOException | RuntimeException broken) {
                throw new NotPreviewable(NOT_AN_IMAGE);   // a damaged header
            } finally { reader.dispose(); }
        }
    }

    private static final String NOT_AN_IMAGE = "Not an image, so there is no preview";

    /** Refuses files that are not images or that would need too much memory to decode. */
    private static Path checkedImage(Path file) throws IOException {
        var size = imageSize(file);
        if (!IMAGE_FORMATS.contains(size.format()))
            throw new NotPreviewable("No preview for " + size.format().toUpperCase(Locale.ROOT) + " pictures");
        if ((long) size.width() * size.height() > IMAGE_MAX_PIXELS)
            throw new NotPreviewable("Too big to preview (" + size.width() + " × " + size.height() + " pixels)");
        return file;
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
    public Map<UUID,ObjectNode> failedMessages() {
        if(!outboxReady)return Map.of();
        var available=new LinkedHashMap<>(failed);sending.forEach(available::remove);return Map.copyOf(available);
    }
    public void retry(UUID id) { var request=failed.get(id); if(request!=null && online()) submitReliable(request); }
    private void clearRetryNotice(UUID id) {
        ChatLine old=retryNotices.remove(id);
        if(old!=null) for(var lines:conversations.values()) lines.removeIf(line -> line==old);
    }
    private void submitReliable(ObjectNode request) {
        if(closed||durableOutbox==null||(!outboxReady&&online())){status.set("Sign in and wait for the saved retry queue before sending.");return;}
        UUID id=UUID.fromString(request.path("clientMessageId").asText());
        if (failed.size()>=100 && !failed.containsKey(id)) { status.set("Outbox is full"); return; }
        if(!sending.add(id)) return;
        failed.put(id,request); pending.set(pending.get()+1);
        status.set("Saving to outbox…");
        var disk=durableOutbox; var scope=outboxScope; int run=outboxRun;
        CompletableFuture.runAsync(()->{
            try{disk.save(request);}catch(IOException ex){throw new java.util.concurrent.CompletionException(ex);}
        }).whenComplete((ignored,saveError)->javafx.application.Platform.runLater(()->{
            if(!scope.equals(outboxScope))return;
            if(saveError!=null || closed || !online() || run!=outboxRun) {
                sending.remove(id); pending.set(Math.max(0,pending.get()-1));
                if(saveError!=null)status.set("Outbox write failed — nothing sent. Retry after checking local storage.");
                return;
            }
            clearRetryNotice(id);
            status.set("Queued / sending…");
            operation(request).whenComplete((result,error)->{
                if(!scope.equals(outboxScope))return;
                Throwable cause=error;
                while(cause instanceof java.util.concurrent.CompletionException && cause.getCause()!=null)cause=cause.getCause();
                boolean terminal=cause instanceof ChatService.ServerError se&&!Set.of("FAILED","BUSY","EXPIRED").contains(se.code());
                boolean accepted=false;
                if(error==null)try {
                    if(!"MESSAGE_ACCEPTED".equals(result.path("type").asText()))throw new IOException("Unexpected response");
                    if(online()&&run==outboxRun)store(JsonCodec.read(result.get("message"),ChatMessage.class),true);
                    accepted=true;
                }catch(IOException invalid){status.set("Invalid acknowledgement — retry with the same ID");}
                if(error!=null){
                    status.set(UiText.describe(error));if(online()&&cause instanceof ChatService.ServerError)refreshUsers();
                    ChatLine notice=ChatLine.error(UiText.describe(error)+" — "+preview(attachmentLabels.getOrDefault(id,request.path("content").asText("Message"))));
                    add("#"+request.path("chatId").asLong(),notice);if(!terminal)retryNotices.put(id,notice);
                }
                if(accepted||terminal){
                    final boolean success=accepted;
                    CompletableFuture.runAsync(()->{
                        try{disk.remove(id);}catch(IOException ex){throw new java.util.concurrent.CompletionException(ex);}
                    }).whenComplete((v,removeError)->javafx.application.Platform.runLater(()->{
                        if(!scope.equals(outboxScope))return;
                        sending.remove(id);pending.set(Math.max(0,pending.get()-1));
                        if(removeError==null){failed.remove(id);attachmentLabels.remove(id);if(success){clearRetryNotice(id);status.set("Accepted and stored by the server");}}
                        else status.set("Could not remove saved retry; the original ID is preserved.");
                    }));
                }else{sending.remove(id);pending.set(Math.max(0,pending.get()-1));}
            });
        }));
    }
    private void ack(long id,boolean read) {
        if (!realAccount() || !scopeReady || !receiptEligible.contains(id) || Boolean.TRUE.equals(confirmedAcks.get(id)) || (!read && confirmedAcks.containsKey(id))) return;
        acks.merge(id,read,(oldValue,newValue)->oldValue||newValue);
        pumpAcks();
    }
    private void pumpAcks() {
        if (closed || (realAccount() && !scopeReady) || ackRunning || !online() || acks.isEmpty() || ackRetry.getStatus()==javafx.animation.Animation.Status.RUNNING) return;
        var entry=acks.entrySet().iterator().next(); long id=entry.getKey(); boolean read=entry.getValue();
        acks.remove(id); ackRunning=true; UUID scope=outboxScope;
        operation(JsonCodec.object("MESSAGE_ACK").put("messageId",id).put("read",read)).whenComplete((v,error)-> {
            ackRunning=false;
            if(closed) return;
            if(!Objects.equals(scope,outboxScope)){pumpAcks();return;}
            Throwable cause=error;
            while(cause instanceof java.util.concurrent.CompletionException && cause.getCause()!=null) cause=cause.getCause();
            boolean permanent=cause instanceof ChatService.ServerError se && !Set.of("FAILED","BUSY","EXPIRED").contains(se.code());
            if(error!=null && !permanent) {
                acks.merge(id,read,(a,b)->a||b);
                if(online()) {
                    long delay=Math.min(8000L,250L << Math.min(ackBackoff++,5));
                    ackRetry.setDuration(javafx.util.Duration.millis(delay)); ackRetry.playFromStart();
                }
                return;
            }
            ackBackoff=0;
            if(error==null) { confirmedAcks.merge(id,read,(a,b)->a||b); if(read){unreadVersion++;scheduleUnread();} }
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
        unreadVersion++; scheduleUnread();
        refreshNotificationCount();   // Step 10: a stored mention of the message is gone too
    }
    @Override public void chatChanged() { if(realAccount() && online()) refreshUsers(); }
    @Override public void groupPhotoChanged(long chatId) {
        if(closed || !realAccount() || !online()) return;
        String key="#"+chatId;
        if(!photoGroups.contains(key)) { refreshUsers(); return; }
        loadedGroupPhotos.remove(key); queuedGroupPhotos.add(key);
        pumpGroupPhotos();
    }
    @Override public void receiptChanged(long id,String state) {
        for(var lines:conversations.values()) for(int i=0;i<lines.size();i++) {
            var line=lines.get(i); if(line.messageId()==id && line.kind()==ChatLine.Kind.OWN) {
                lines.set(i,line.withReceipt(state)); return;
            }
        }
    }

    @Override
    public void stateChanged(State next, Throwable cause) {
        boolean signingIn = state.get() == State.CONNECTING;
        state.set(next);
        status.set(UiText.state(next, cause));
        // A real account signs in only from the login window, which shows why it failed; a lost connection
        // (and a demo account) still gets the line in the chat.
        if (next == State.FAILED && !realAccount()) add(current, ChatLine.error(UiText.state(next, cause)));
        if (next == State.ONLINE) {
            if(realAccount()) { for(var lines:conversations.values())lines.removeIf(ChatLine::stored);seen.clear();deleted.clear();clearedThrough.clear();receiptEligible.clear();confirmedAcks.clear(); }
            if (!realAccount()) add(current, ChatLine.system("Signed in as " + name));
            pumpAcks();
            firstList = true;
        }
        if (next != State.ONLINE) {
            outboxReady=false; scopeReady=false; outboxRun++;
            ackRetry.stop(); ackBackoff=0; unreadSync.stop(); unreadSyncBusy=false; unreadVersion++;
            refreshRun++; refreshing = false; refreshAgain = false; requestedChat = null; sendable.clear();
            historyRun++;
            online.clear();
            presence.clear(); self.set(null); notificationsUnread.set(0); presenceTouched.clear();   // Step 10
            autoAway = false; presenceBusy = false; countBusy = false; firstList = false;
            for (var transfer : new ArrayList<>(downloads.values())) transfer.cancel();
            downloads.clear(); imageLoads.clear(); voiceLoads.clear(); ownPhoto.set(null);   // never reuse a prior session preview
            clearGroupPhotos();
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
        unreadVersion++; scheduleUnread();
        if (!visible && !isMuted(key)) unread.set(unread.get() + 1);   // Step 10: a muted chat does not count on the badge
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
        if (visible && !realAccount()) unreadByConversation.remove(current);
        readVisible();
    }

    public void setVisible(boolean value) {
        visible = value;
        if (value) {
            unread.set(0);
            if (!realAccount()) unreadByConversation.remove(current);
            readVisible(); scheduleUnread();
        }
    }

    public void close() {
        closed=true; ackRetry.stop(); unreadSync.stop(); clearGroupPhotos();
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
    public ReadOnlyObjectProperty<Presence> selfProperty() { return self; }
    public ObservableMap<String, Presence> presence() { return presence; }
    public ReadOnlyObjectProperty<AccountSettings> settingsProperty() { return settings; }
    public ReadOnlyIntegerProperty notificationsUnreadProperty() { return notificationsUnread; }
    public ObservableMap<String, String> mutedChats() { return mutedUntil; }
    public void setNotifier(Notifier value) { notifier = Objects.requireNonNull(value); }
}
