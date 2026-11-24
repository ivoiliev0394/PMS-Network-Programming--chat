package labnet.fx.model;

import javafx.beans.property.*;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import labnet.blocking.ChatConnection;
import labnet.client.ChatService;
import labnet.client.ChatService.State;
import labnet.fx.UiText;

import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * UI state of one account. Every method runs on the JavaFX Application Thread: ChatService
 * delivers its callbacks and futures there, so nothing in this class blocks or needs locks.
 */
public final class AccountContext implements ChatService.Listener {
    public static final String EVERYONE = "Всички";
    private static final int MAX_LINES = 500;

    private final String name;
    private final ChatService service;
    private final ObjectProperty<State> state = new SimpleObjectProperty<>(State.DISCONNECTED);
    private final StringProperty status = new SimpleStringProperty("Натиснете „Свържи“");
    private final IntegerProperty unread = new SimpleIntegerProperty();
    private final IntegerProperty pending = new SimpleIntegerProperty();
    private final ObservableList<ChatLine> lines = FXCollections.observableArrayList();
    private final ObservableList<String> recipients = FXCollections.observableArrayList(EVERYONE);
    private boolean visible;

    public AccountContext(String name, Function<ChatService.Listener, ChatService> serviceFactory) {
        this.name = name;
        this.service = serviceFactory.apply(this);
    }

    public void connect() {
        service.connect().thenRun(this::refreshUsers).exceptionally(failure -> null);   // stateChanged shows the cause
    }

    public void disconnect() { service.disconnect(); }

    public void refreshUsers() {
        service.users().whenComplete((users, error) -> {
            if (error != null) { status.set(UiText.describe(error)); return; }
            var names = new ArrayList<String>();
            names.add(EVERYONE);
            users.stream().filter(user -> !user.equals(name)).forEach(names::add);
            recipients.setAll(names);
        });
    }

    /** Sends to everyone or to one user; the reply arrives later on the FX thread. */
    public void send(String recipient, String text) {
        boolean everyone = recipient == null || EVERYONE.equals(recipient);
        pending.set(pending.get() + 1);
        CompletableFuture<?> request = everyone ? service.broadcast(text) : service.sendPrivate(recipient, text);
        request.whenComplete((result, error) -> {
            pending.set(pending.get() - 1);
            if (error != null) add(ChatLine.error(UiText.describe(error) + " — „" + preview(text) + "“"));
            else if (everyone) status.set(UiText.delivery((String) result));
            else add(ChatLine.privateOut(name, recipient, text));
        });
    }

    @Override
    public void stateChanged(State next, Throwable cause) {
        state.set(next);
        status.set(UiText.state(next, cause));
        if (next == State.FAILED) add(ChatLine.error(UiText.state(next, cause)));
        if (next == State.ONLINE) add(ChatLine.system("Свързан като " + name));
        if (next != State.ONLINE) recipients.setAll(EVERYONE);
    }

    @Override
    public void message(ChatConnection.Message message) {
        String author = message.author();
        if (author.equals(name)) add(ChatLine.own(author, message.text()));
        else if (author.equals("server")) add(ChatLine.system("[сървър] " + message.text()));
        else add(ChatLine.incoming(author, message.text()));
        if (!visible) unread.set(unread.get() + 1);
    }

    private void add(ChatLine line) {
        lines.add(line);
        if (lines.size() > MAX_LINES) lines.remove(0, lines.size() - MAX_LINES);
    }

    private static String preview(String text) {
        return text.length() <= 40 ? text : text.substring(0, 40) + "…";
    }

    public void setVisible(boolean value) {
        visible = value;
        if (value) unread.set(0);
    }

    public void close() { service.close(); }

    public String name() { return name; }
    public boolean online() { return state.get() == State.ONLINE; }
    public ReadOnlyObjectProperty<State> stateProperty() { return state; }
    public ReadOnlyStringProperty statusProperty() { return status; }
    public ReadOnlyIntegerProperty unreadProperty() { return unread; }
    public ReadOnlyIntegerProperty pendingProperty() { return pending; }
    public ObservableList<ChatLine> lines() { return lines; }
    public ObservableList<String> recipients() { return recipients; }
}
