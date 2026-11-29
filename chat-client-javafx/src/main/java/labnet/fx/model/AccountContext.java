package labnet.fx.model;

import javafx.beans.property.*;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.collections.ObservableMap;
import labnet.blocking.ChatConnection;
import labnet.client.ChatService;
import labnet.client.ChatService.State;
import labnet.fx.UiText;
import labnet.protocol.ChatMessage;

import java.util.*;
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
    private final Set<Long> seen = new HashSet<>();
    private boolean visible;
    private String current = EVERYONE;
    private int historyRun;   // the history loading of the latest connection; an older one stops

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

    public void refreshUsers() {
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
            for (ChatMessage message : page.messages()) store(message, false);
            int total = loaded + page.messages().size();
            if (wanted && page.hasMore() && !page.messages().isEmpty() && total < HISTORY_LIMIT)
                loadHistory(page.messages().getFirst().messageId(), total, run);
        });
    }

    /** Sends to everyone or to one user; the reply arrives later on the FX thread. */

    public void send(String recipient, String text) {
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


    @Override
    public void stateChanged(State next, Throwable cause) {
        state.set(next);
        status.set(UiText.state(next, cause));
        if (next == State.FAILED) add(current, ChatLine.error(UiText.state(next, cause)));
        if (next == State.ONLINE) add(current, ChatLine.system("Signed in as " + name));
        if (next != State.ONLINE) {
            online.clear();
            rebuildRecipients();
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
        if (!seen.add(message.messageId())) return;   // already shown (history and live event overlap)
        String key = conversationOf(message);
        if (!key.equals(EVERYONE) && partners.add(key)) rebuildRecipients();
        insert(conversation(key), ChatLine.stored(message, name), live);
        if (live && !name.equals(message.sender())) countUnread(key);
    }

    private String conversationOf(ChatMessage message) {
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
    }

    public void setVisible(boolean value) {
        visible = value;
        if (value) {
            unread.set(0);
            unreadByConversation.remove(current);
        }
    }

    public void close() { service.close(); }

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
