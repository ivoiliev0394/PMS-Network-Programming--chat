package labnet.fx;

import javafx.beans.InvalidationListener;
import javafx.collections.FXCollections;
import javafx.collections.ListChangeListener;
import javafx.collections.MapChangeListener;
import javafx.collections.ObservableList;
import javafx.fxml.FXML;
import javafx.scene.control.*;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import labnet.client.ChatService.State;
import labnet.fx.model.AccountContext;
import labnet.fx.model.ChatLine;
import labnet.fx.service.AccountManager;

import java.util.Locale;
import java.util.stream.Collectors;

/**
 * Main window. Every handler only starts asynchronous work through AccountContext/ChatService;
 * results come back on the JavaFX Application Thread, so nothing here blocks or polls.
 */
public final class MainController {
    @FXML private ListView<AccountContext> accountList;
    @FXML private ListView<ChatLine> messagesList;
    @FXML private ComboBox<String> recipientChoice;
    @FXML private TextField messageInput;
    @FXML private Label activeAccountLabel;
    @FXML private Label connectionStateLabel;
    @FXML private Label statusLabel;
    @FXML private Label pendingLabel;
    @FXML private Label unreadLabel;
    @FXML private Label endpointLabel;
    @FXML private Button connectButton;
    @FXML private Button disconnectButton;
    @FXML private Button refreshButton;
    @FXML private Button sendButton;

    private final AccountManager accounts;
    private final InvalidationListener controlsChanged = observable -> updateControls();
    private final InvalidationListener stateChanged = observable -> { showConversation(); updateControls(); };
    private final ListChangeListener<String> recipientsChanged = change -> keepRecipient();
    private final ListChangeListener<ChatLine> linesChanged = change -> scrollToEnd();
    private final MapChangeListener<String, Integer> unreadChanged = change -> updateUnread();
    private AccountContext active;
    private ObservableList<ChatLine> shown;

    public MainController(AccountManager accounts) {
        this.accounts = accounts;
    }

    @FXML
    private void initialize() {
        endpointLabel.setText("Server: " + accounts.endpoint());
        accountList.setItems(accounts.accounts());
        accountList.setCellFactory(list -> new AccountCell());
        messagesList.setCellFactory(list -> {
            var cell = new MessageCell();
            cell.prefWidthProperty().bind(
                    list.widthProperty().subtract(60)
            );
            cell.maxWidthProperty().bind(
                    cell.prefWidthProperty()
            );
            return cell;
        });
        messagesList.setPlaceholder(new Label("No messages yet"));
        messageInput.textProperty().addListener(controlsChanged);
        accountList.getSelectionModel().selectedItemProperty().addListener((observable, previous, selected) -> show(selected));
        // "To:" also picks the conversation on screen: "Everyone (general)" or the private chat with that user.
        recipientChoice.valueProperty().addListener((observable, previous, selected) -> {
            if (active != null && selected != null) {
                active.select(selected);
                showConversation();
            }
        });
        accountList.getSelectionModel().selectFirst();
        if (active == null) show(null);
        updateControls();
    }

    /** Switching accounts only swaps what is shown; the other connections keep running. */
    private void show(AccountContext next) {
        if (active != null) {
            active.setVisible(false);
            active.stateProperty().removeListener(stateChanged);
            active.pendingProperty().removeListener(controlsChanged);
            active.recipients().removeListener(recipientsChanged);
            active.unreadByConversation().removeListener(unreadChanged);
            statusLabel.textProperty().unbind();
        }
        active = next;
        if (next != null) {
            next.setVisible(true);
            activeAccountLabel.setText(next.name());
            statusLabel.textProperty().bind(next.statusProperty());
            recipientChoice.setItems(next.recipients());
            next.stateProperty().addListener(stateChanged);
            next.pendingProperty().addListener(controlsChanged);
            next.recipients().addListener(recipientsChanged);
            next.unreadByConversation().addListener(unreadChanged);
            keepRecipient();
            showConversation();
        } else {
            activeAccountLabel.setText("Welcome"); statusLabel.setText("Log in or create an account to start chatting.");
            recipientChoice.setItems(FXCollections.observableArrayList()); showConversation();
        }
        updateControls();
        updateUnread();
    }

    /** Shows the conversation the active account has selected and follows its new lines. */
    private void showConversation() {
        if (shown != null) shown.removeListener(linesChanged);
        shown = active == null || !active.online() ? null : active.conversation(active.current());
        messagesList.setItems(shown == null ? FXCollections.observableArrayList() : shown);
        if (shown != null) {
            shown.addListener(linesChanged);
            scrollToEnd();
        }
        updateUnread();
    }

    /** Private chats with unread messages, for example "Unread: iva (2)". */
    private void updateUnread() {
        if (active == null || active.unreadByConversation().isEmpty()) {
            unreadLabel.setText("");
            return;
        }
        unreadLabel.setText("Unread: " + active.unreadByConversation().entrySet().stream()
                .sorted(java.util.Map.Entry.comparingByKey())
                .map(entry -> entry.getKey() + " (" + entry.getValue() + ")")
                .collect(Collectors.joining(", ")));
    }

    @FXML
    private void connect() {
        if (active == null) return;
        if (active.realAccount()) {
            AuthDialog.login(accountList.getScene().getWindow(), active.name(), true)
                    .ifPresent(credentials -> submitCredentials(credentials, false));
        } else active.connect();
    }

    @FXML private void addAccount() { accountDialog(false); }
    @FXML private void registerAccount() { accountDialog(true); }
    @FXML private void removeAccount() {
        if (active == null) return;
        if (active.stateProperty().get() == State.CONNECTING || active.online()) {
            showAccountError("Log out before forgetting this account.");
            return;
        }
        accounts.remove(active);
        if (accounts.accounts().isEmpty()) show(null);
        else accountList.getSelectionModel().selectFirst();
    }

    private void accountDialog(boolean register) {
        if (!accounts.real()) {
            if (register) { showAccountError("Registration requires the PostgreSQL server."); return; }
            var dialog = new TextInputDialog();
            dialog.initOwner(accountList.getScene().getWindow());
            dialog.setTitle("Demo login"); dialog.setHeaderText("Username");
            dialog.showAndWait().ifPresent(name -> {
                try {
                    var account = accounts.add(name.strip());
                    accountList.getSelectionModel().select(account);
                    if (!account.online()) account.connect();
                } catch (IllegalArgumentException invalid) { showAccountError(invalid.getMessage()); }
            });
            return;
        }
        var owner = accountList.getScene().getWindow();
        var result = register ? AuthDialog.register(owner) : AuthDialog.login(owner, "", false);
        result.ifPresent(credentials -> submitCredentials(credentials, register));
    }

    private void submitCredentials(AuthDialog.Credentials credentials, boolean register) {
        boolean handedOff = false;
        try {
            // AccountManager enforces the one-account limit in Step 5; Step 6 removes that limit.
            var account = accounts.add(credentials.username());
            accountList.getSelectionModel().select(account);
            if (account.online() || account.stateProperty().get() == State.CONNECTING) {
                showAccountError("This account is already online or connecting.");
                return;
            }
            account.connect(credentials.password(), register);
            handedOff = true;
        } catch (IllegalArgumentException invalid) { showAccountError(invalid.getMessage()); }
        finally { if (!handedOff) java.util.Arrays.fill(credentials.password(), (byte) 0); }
    }

    private void showAccountError(String message) {
        var alert = new Alert(Alert.AlertType.NONE);

        alert.initOwner(accountList.getScene().getWindow());
        alert.setTitle("PMS Chat");
        alert.setHeaderText(null);
        alert.setGraphic(null);
        alert.setResizable(true);

        var pane = alert.getDialogPane();

        pane.getStyleClass().add("auth-dialog");
        pane.getStylesheets().add(
                MainController.class
                        .getResource("style.css")
                        .toExternalForm()
        );

        pane.setPrefWidth(460);

        var title = new Label("Unable to continue");
        title.getStyleClass().add("auth-title");

        var description = new Label(message);
        description.setWrapText(true);
        description.getStyleClass().add("auth-subtitle");

        var content = new javafx.scene.layout.VBox(
                12, title, description
        );

        content.setPadding(
                new javafx.geometry.Insets(20)
        );

        pane.setContent(content);

        var close = new ButtonType(
                "Close",
                ButtonBar.ButtonData.CANCEL_CLOSE
        );

        pane.getButtonTypes().setAll(close);

        pane.lookupButton(close)
                .getStyleClass()
                .add("primary-button");

        alert.showAndWait();
    }

    @FXML
    private void disconnect() {
        if (active != null) active.disconnect();
    }

    @FXML
    private void refreshUsers() {
        if (active != null && active.online()) active.refreshUsers();
    }

    @FXML
    private void send() {
        if (active == null || !active.online()) return;
        String text = messageInput.getText();
        if (text == null || text.isBlank()) return;
        active.send(recipientChoice.getValue(), text.strip());
        messageInput.clear();
        messageInput.requestFocus();
    }

    private void updateControls() {
        State state = active == null ? State.DISCONNECTED : active.stateProperty().get();
        boolean online = state == State.ONLINE;
        connectButton.setDisable(active == null || online || state == State.CONNECTING);
        disconnectButton.setDisable(active == null || !(online || state == State.CONNECTING));
        refreshButton.setDisable(!online);
        recipientChoice.setDisable(!online);
        messageInput.setDisable(!online);
        String text = messageInput.getText();
        sendButton.setDisable(!online || text == null || text.isBlank());
        int pending = active == null ? 0 : active.pendingProperty().get();
        pendingLabel.setText(pending > 0 ? "Sending… (" + pending + ")" : "");
        connectionStateLabel.setText(UiText.state(state));
        connectionStateLabel.getStyleClass().setAll("label", "state-badge", styleOf(state));
    }

    private void keepRecipient() {
        var items = recipientChoice.getItems();
        if (items.isEmpty() || active == null) return;
        String wanted = active.current();
        if (!items.contains(wanted)) wanted = items.getFirst();
        if (!wanted.equals(recipientChoice.getValue())) recipientChoice.setValue(wanted);
    }

    private void scrollToEnd() {
        if (messagesList.getItems() == null) return;
        int size = messagesList.getItems().size();
        if (size > 0) messagesList.scrollTo(size - 1);
    }

    private static String styleOf(State state) {
        return "state-" + state.name().toLowerCase(Locale.ROOT);
    }

    /** Account row: state dot, name and unread badge, redrawn when that account changes. */
    private static final class AccountCell extends ListCell<AccountContext> {
        private final Label dot = new Label("●");
        private final Label name = new Label();
        private final Label badge = new Label();
        private final HBox row;
        private final InvalidationListener redraw = observable -> redraw();
        private AccountContext bound;

        AccountCell() {
            name.getStyleClass().add("account-name");
            badge.getStyleClass().add("unread-badge");
            var spacer = new Region();
            HBox.setHgrow(spacer, Priority.ALWAYS);
            row = new HBox(10, dot, name, spacer, badge);
            row.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
        }

        @Override
        protected void updateItem(AccountContext item, boolean empty) {
            super.updateItem(item, empty);
            if (bound != null) {
                bound.stateProperty().removeListener(redraw);
                bound.unreadProperty().removeListener(redraw);
            }
            bound = empty ? null : item;
            setText(null);
            if (bound == null) { setGraphic(null); return; }
            bound.stateProperty().addListener(redraw);
            bound.unreadProperty().addListener(redraw);
            redraw();
            setGraphic(row);
        }

        private void redraw() {
            name.setText(bound.name());
            dot.getStyleClass().setAll("label", "state-dot", styleOf(bound.stateProperty().get()));
            int unread = bound.unreadProperty().get();
            badge.setText(Integer.toString(unread));
            badge.setVisible(unread > 0);
        }
    }

    /** Message row with a style class per kind (own, incoming, private, system, error). */
    private static final class MessageCell extends ListCell<ChatLine> {
        @Override
        protected void updateItem(ChatLine line, boolean empty) {
            super.updateItem(line, empty);
            getStyleClass().removeIf(style -> style.startsWith("msg-"));
            if (empty || line == null) { setText(null); return; }
            setWrapText(true);
            setText("[" + line.timeText() + "] " + line.text());
            getStyleClass().add("msg-" + line.kind().name().toLowerCase(Locale.ROOT).replace('_', '-'));
        }
    }
}
