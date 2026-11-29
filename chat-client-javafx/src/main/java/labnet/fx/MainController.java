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
import java.util.List;
import javafx.util.StringConverter;
import labnet.protocol.JsonCodec;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.stream.Collectors;

/**
 * Main window. Every handler only starts asynchronous work through AccountContext/ChatService;
 * results come back on the JavaFX Application Thread, so nothing here blocks or polls.
 */
public final class MainController {
    @FXML private ListView<AccountContext> accountList;
    @FXML private ListView<ChatLine> messagesList;
    @FXML private ListView<String> recipientChoice;
    @FXML private Label conversationTitle;
    @FXML private Button findButton, groupsButton, profileButton;
    private boolean switching;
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
    @FXML private Button manageButton;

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
        var delete=new MenuItem("Delete for everyone");delete.setOnAction(e->deleteSelectedMessage(true));var hide=new MenuItem("Delete for me");hide.setOnAction(e->deleteSelectedMessage(false));var messageMenu=new ContextMenu(hide,delete);
        messageMenu.setOnShowing(e->{var line=messagesList.getSelectionModel().getSelectedItem();boolean available=active!=null&&active.online()&&active.realAccount()&&line!=null&&line.stored()&&line.kind()!=ChatLine.Kind.SYSTEM;hide.setDisable(!available);delete.setDisable(!available||line.kind()!=ChatLine.Kind.OWN);});messagesList.setContextMenu(messageMenu);
        recipientChoice.setCellFactory(list -> new ListCell<>() {
            @Override protected void updateItem(String key, boolean empty) {
                super.updateItem(key, empty);
                setText(empty || key == null || active == null ? null : active.title(key)
                        + (active.unreadByConversation().containsKey(key) ? "  • " + active.unreadByConversation().get(key) : ""));
            }
        });
        var clearChat=new MenuItem("Delete conversation for me");clearChat.setOnAction(e->{var account=active;String key=recipientChoice.getSelectionModel().getSelectedItem();if(account!=null&&account.isPrivateChat(key)&&ConversationActions.confirm(recipientChoice.getScene().getWindow(),"Delete conversation?","Your existing history will be hidden and the chat removed from your list. The other participant keeps their messages. New messages can reopen the chat.","Delete conversation"))account.clearPrivateChat(key);});
        var chatMenu=new ContextMenu(clearChat);chatMenu.setOnShowing(e->clearChat.setDisable(active==null||!active.online()||!active.realAccount()||!active.isPrivateChat(recipientChoice.getSelectionModel().getSelectedItem())));recipientChoice.setContextMenu(chatMenu);
        recipientChoice.setPlaceholder(new Label("No conversations"));
        messagesList.setPlaceholder(new Label("No messages yet"));
        messageInput.textProperty().addListener(controlsChanged);
        accountList.getSelectionModel().selectedItemProperty().addListener((observable, previous, selected) -> show(selected));
        // "To:" also picks the conversation on screen: "Everyone (general)" or the private chat with that user.
        recipientChoice.getSelectionModel().selectedItemProperty().addListener((observable, previous, selected) -> {
            if (!switching && active != null && selected != null) {
                active.select(selected);
                showConversation();
                updateControls();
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
        messageInput.clear();
        if (next != null) {
            next.setVisible(true);
            activeAccountLabel.setText(next.name());
            statusLabel.textProperty().bind(next.statusProperty());
            next.stateProperty().addListener(stateChanged);
            next.pendingProperty().addListener(controlsChanged);
            next.recipients().addListener(recipientsChanged);
            next.unreadByConversation().addListener(unreadChanged);
            keepRecipient();
            showConversation();
        } else {
            activeAccountLabel.setText("Welcome"); statusLabel.setText("Log in or create an account to start chatting.");
            keepRecipient(); showConversation();
        }
        updateControls();
        updateUnread();
    }

    /** Shows the conversation the active account has selected and follows its new lines. */
    private void showConversation() {
        if (shown != null) shown.removeListener(linesChanged);
        shown = active == null || !active.online() || active.current() == null ? null : active.conversation(active.current());
        messagesList.setItems(shown == null ? FXCollections.observableArrayList() : shown);
        if (shown != null) {
            shown.addListener(linesChanged);
            scrollToEnd();
        }
        conversationTitle.setText(active == null || !active.online() || active.current() == null ? "Select a conversation" : active.title(active.current()));
        updateUnread();
    }

    /** Private chats with unread messages, for example "Unread: iva (2)". */
    private void updateUnread() {
        recipientChoice.refresh();
        if (active == null || active.unreadByConversation().isEmpty()) {
            unreadLabel.setText("");
            return;
        }
        unreadLabel.setText("Unread: " + active.unreadByConversation().entrySet().stream()
                .sorted(java.util.Map.Entry.comparingByKey())
                .map(entry -> active.title(entry.getKey()) + " (" + entry.getValue() + ")")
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
        if (active == null || !active.canSend(active.current())) return;
        String text = messageInput.getText();
        if (text == null || text.isBlank()) return;
        active.send(active.current(), text.strip());
        messageInput.clear();
        messageInput.requestFocus();
    }

    @FXML private void manage() {
        if(active!=null && active.online() && active.realAccount()) ConversationActions.contacts(active, accountList.getScene().getWindow());
    }
    @FXML private void findPeople() { if (active != null && active.online()) ConversationActions.find(active, accountList.getScene().getWindow()); }
    @FXML private void groups() { if (active != null && active.online()) ConversationActions.groups(active, accountList.getScene().getWindow()); }
    @FXML private void profile() { if (active != null && active.online()) ConversationActions.profile(active, accountList.getScene().getWindow(), active.name(), true); }
    private void deleteSelectedMessage(boolean everyone) {
        var account=active;var line=messagesList.getSelectionModel().getSelectedItem();
        if(account==null||!account.online()||!account.realAccount()||line==null||!line.stored()||line.kind()==ChatLine.Kind.SYSTEM||(everyone&&line.kind()!=ChatLine.Kind.OWN))return;
        if(ConversationActions.confirm(messagesList.getScene().getWindow(),"Delete message?",everyone?"This removes your selected message for everyone in the conversation.":"This hides the selected message only for you. Other participants keep their copy.","Delete"))account.deleteMessage(line.messageId(),everyone);
    }
    private void updateControls() {
        State state = active == null ? State.DISCONNECTED : active.stateProperty().get();
        boolean online = state == State.ONLINE;
        connectButton.setDisable(active == null || online || state == State.CONNECTING);
        disconnectButton.setDisable(active == null || !(online || state == State.CONNECTING));
        refreshButton.setDisable(!online);
        manageButton.setDisable(!online || !active.realAccount());
        boolean real = online && active.realAccount();
        findButton.setDisable(!real); groupsButton.setDisable(!real); profileButton.setDisable(!real);
        recipientChoice.setDisable(!online);
        messageInput.setDisable(!online || !active.canSend(active.current()));
        messageInput.setPromptText(!online ? "Sign in to chat" : !active.canSend(active.current()) ? "Choose a conversation you can message" : "Type a message…");
        String text = messageInput.getText();
        sendButton.setDisable(!online || text == null || text.isBlank() || !active.canSend(active.current()));
        int pending = active == null ? 0 : active.pendingProperty().get();
        pendingLabel.setText(pending > 0 ? "Sending… (" + pending + ")" : "");
        connectionStateLabel.setText(UiText.state(state));
        connectionStateLabel.getStyleClass().setAll("label", "state-badge", styleOf(state));
    }

    private void keepRecipient() {
        switching = true;
        try {
            recipientChoice.getItems().setAll(active == null ? List.of() : active.recipients());
            if (active != null && !active.recipients().isEmpty()) {
                String wanted = active.current();
                if (!active.recipients().contains(wanted)) wanted = active.recipients().getFirst();
                recipientChoice.getSelectionModel().select(wanted);
                active.select(wanted);
            } else recipientChoice.getSelectionModel().clearSelection();
        } finally { switching = false; }
        recipientChoice.refresh();
        showConversation(); updateControls();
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

    /** Message bubble with receipt metadata separate from user-entered content. */
    private static final class MessageCell extends ListCell<ChatLine> {
        private final HBox row = new HBox();
        private final javafx.scene.layout.VBox bubble = new javafx.scene.layout.VBox(4);
        private final Label author = new Label();
        private final Label content = new Label();
        private final Label time = new Label();
        private final Label receipt = new Label();
        private final HBox meta = new HBox(7, time, receipt);

        MessageCell() {
            row.getStyleClass().add("bubble-row");
            row.prefWidthProperty().bind(javafx.beans.binding.Bindings.max(0.0, widthProperty().subtract(20)));
            author.getStyleClass().add("bubble-author");
            content.getStyleClass().add("bubble-content");
            content.setWrapText(true);
            content.setMinWidth(0);
            author.setWrapText(true);
            time.getStyleClass().add("bubble-time");
            receipt.getStyleClass().add("bubble-receipt");
            meta.setAlignment(javafx.geometry.Pos.CENTER_RIGHT);
            bubble.getChildren().addAll(author, content, meta);
            bubble.setMinWidth(0);
            bubble.setMaxWidth(javafx.scene.layout.Region.USE_PREF_SIZE);
            bubble.prefWidthProperty().bind(javafx.beans.binding.Bindings.max(120.0,
                    widthProperty().multiply(0.72).subtract(22)));
            content.setMaxWidth(Double.MAX_VALUE);
            row.getChildren().add(bubble);
            setContentDisplay(ContentDisplay.GRAPHIC_ONLY);
        }

        @Override
        protected void updateItem(ChatLine line, boolean empty) {
            super.updateItem(line, empty);
            getStyleClass().removeIf(style -> style.startsWith("msg-"));
            setText(null);
            if (empty || line == null) { setGraphic(null); receipt.setTooltip(null); return; }
            boolean own = line.kind() == ChatLine.Kind.OWN || line.kind() == ChatLine.Kind.PRIVATE_OUT;
            boolean notice = line.kind() == ChatLine.Kind.SYSTEM || line.kind() == ChatLine.Kind.ERROR;
            row.setAlignment(notice ? javafx.geometry.Pos.CENTER : own ? javafx.geometry.Pos.CENTER_RIGHT : javafx.geometry.Pos.CENTER_LEFT);
            bubble.getStyleClass().setAll("message-bubble", notice ? (line.kind() == ChatLine.Kind.ERROR ? "bubble-error" : "bubble-system") : own ? "bubble-own" : "bubble-incoming");
            author.setText(line.sender());
            author.setVisible(!own && !notice && !line.sender().isBlank());
            author.setManaged(author.isVisible());
            content.setText(line.body());
            time.setText(line.timeText());
            String state = own ? line.receipt() : "";
            String glyph = switch (state) {
                case "Accepted", "Awaiting delivery" -> "✓";
                case "Delivered", "Read" -> "✓✓";
                case "Partially delivered" -> "✓·";
                case "Partially read" -> "✓✓·";
                default -> "";
            };
            receipt.setText(glyph);
            receipt.setVisible(!glyph.isEmpty());
            receipt.setManaged(receipt.isVisible());
            receipt.getStyleClass().setAll("label", "bubble-receipt", state.equals("Read") ? "receipt-read" : "receipt-neutral");
            receipt.setTooltip(glyph.isEmpty() ? null : new Tooltip(state.equals("Accepted") ? "Accepted by server" : state));
            receipt.setAccessibleText(state);
            getStyleClass().add("msg-" + line.kind().name().toLowerCase(Locale.ROOT).replace('_', '-'));
            setGraphic(row);
        }
    }
}
