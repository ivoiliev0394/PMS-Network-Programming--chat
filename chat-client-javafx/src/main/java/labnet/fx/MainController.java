package labnet.fx;

import javafx.beans.InvalidationListener;
import javafx.collections.FXCollections;
import javafx.collections.ListChangeListener;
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
    @FXML private Label endpointLabel;
    @FXML private Button connectButton;
    @FXML private Button disconnectButton;
    @FXML private Button refreshButton;
    @FXML private Button sendButton;

    private final AccountManager accounts;
    private final InvalidationListener controlsChanged = observable -> updateControls();
    private final ListChangeListener<String> recipientsChanged = change -> keepRecipient();
    private final ListChangeListener<ChatLine> linesChanged = change -> scrollToEnd();
    private AccountContext active;

    public MainController(AccountManager accounts) {
        this.accounts = accounts;
    }

    @FXML
    private void initialize() {
        endpointLabel.setText("Сървър: " + accounts.endpoint());
        accountList.setItems(FXCollections.observableArrayList(accounts.accounts()));
        accountList.setCellFactory(list -> new AccountCell());
        messagesList.setCellFactory(list -> {
            var cell = new MessageCell();
            cell.prefWidthProperty().bind(list.widthProperty().subtract(36));
            return cell;
        });
        messagesList.setPlaceholder(new Label("Още няма съобщения"));
        messageInput.textProperty().addListener(controlsChanged);
        accountList.getSelectionModel().selectedItemProperty().addListener((observable, previous, selected) -> show(selected));
        accountList.getSelectionModel().selectFirst();
    }

    /** Switching accounts only swaps what is shown; the other connections keep running. */
    private void show(AccountContext next) {
        if (active != null) {
            active.setVisible(false);
            active.stateProperty().removeListener(controlsChanged);
            active.pendingProperty().removeListener(controlsChanged);
            active.recipients().removeListener(recipientsChanged);
            active.lines().removeListener(linesChanged);
            statusLabel.textProperty().unbind();
        }
        active = next;
        if (next != null) {
            next.setVisible(true);
            activeAccountLabel.setText(next.name());
            statusLabel.textProperty().bind(next.statusProperty());
            messagesList.setItems(next.lines());
            recipientChoice.setItems(next.recipients());
            next.stateProperty().addListener(controlsChanged);
            next.pendingProperty().addListener(controlsChanged);
            next.recipients().addListener(recipientsChanged);
            next.lines().addListener(linesChanged);
            keepRecipient();
            scrollToEnd();
        }
        updateControls();
    }

    @FXML
    private void connect() {
        if (active != null) active.connect();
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
        pendingLabel.setText(pending > 0 ? "Изпраща се… (" + pending + ")" : "");
        connectionStateLabel.setText(UiText.state(state));
        connectionStateLabel.getStyleClass().setAll("label", "state-badge", styleOf(state));
    }

    private void keepRecipient() {
        var items = recipientChoice.getItems();
        if (items.isEmpty()) return;
        if (recipientChoice.getValue() == null || !items.contains(recipientChoice.getValue()))
            recipientChoice.getSelectionModel().selectFirst();
    }

    private void scrollToEnd() {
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
