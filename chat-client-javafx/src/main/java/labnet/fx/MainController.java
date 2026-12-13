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
import javafx.animation.Animation;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.util.Duration;
import labnet.client.ChatService.State;
import labnet.fx.media.VoicePlayer;
import labnet.fx.media.VoiceRecorder;
import labnet.fx.model.AccountContext;
import labnet.fx.model.ChatLine;
import labnet.fx.model.Transfer;
import labnet.fx.service.AccountManager;
import labnet.protocol.Notification;
import labnet.protocol.Presence;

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
public final class MainController implements AutoCloseable {
    @FXML private ListView<AccountContext> accountList;
    @FXML private ListView<ChatLine> messagesList;
    @FXML private ListView<String> recipientChoice;
    @FXML private Label conversationTitle;
    @FXML private Button findButton, groupsButton, profileButton;
    private boolean switching;
    private long mediaEpoch;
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
    @FXML private Button mentionButton, historyButton;
    @FXML private Button attachButton, recordButton, discardButton;   // Step 9
    @FXML private VBox transfersBox;
    // Step 10: presence, notifications and settings
    @FXML private Button presenceButton, settingsButton, notificationsButton;
    @FXML private Label conversationPresence;
    @FXML private VBox toastLayer;
    private final Label presenceDot = new Label("●");
    private final ContextMenu presenceMenu = new ContextMenu();
    private final ToggleGroup presenceChoices = new ToggleGroup();
    private final MapChangeListener<String, Presence> presenceChanged = change -> { recipientChoice.refresh(); updatePresenceLine(); };
    private final MapChangeListener<String, String> muteChanged = change -> { recipientChoice.refresh(); updatePresenceLine(); };
    private final MapChangeListener<String, javafx.scene.image.Image> groupPhotoChanged = change -> recipientChoice.refresh();
    private final InvalidationListener selfChanged = observable -> updatePresenceButton();
    private final InvalidationListener notificationsChanged = observable -> updateNotificationsButton();
    private final InvalidationListener settingsChanged = observable -> applyFont();
    /** Auto-Away: input anywhere in the window is activity; every 10 s each account compares with its own limit. */
    private final Timeline idleClock = new Timeline(new KeyFrame(Duration.seconds(10), e -> idleTick()));
    private long lastInput = System.nanoTime();
    private boolean idleNoticed;
    private Alerts alerts;

    private final AccountManager accounts;
    private final InvalidationListener controlsChanged = observable -> updateControls();
    private final InvalidationListener stateChanged = observable -> { this.mediaEpoch++; this.thumbnails.clear(); this.previewWanted.clear(); this.player.stop(); showConversation(); updateControls(); };
    private final ListChangeListener<String> recipientsChanged = change -> keepRecipient();
    private final ListChangeListener<ChatLine> linesChanged = change -> scrollToEnd();
    private final MapChangeListener<String, Integer> unreadChanged = change -> updateUnread();
    private final ListChangeListener<Transfer> uploadsChanged = change -> renderUploads();
    // Step 9 extension: decoded previews of image attachments (the newest 60), and big images the user asked for.
    private final java.util.Map<Long, javafx.scene.image.Image> thumbnails = new java.util.LinkedHashMap<>(32, 0.75f, true) {
        @Override protected boolean removeEldestEntry(java.util.Map.Entry<Long, javafx.scene.image.Image> eldest) { return size() > 60; }
    };
    private final java.util.Set<Long> previewWanted = new java.util.HashSet<>();

    /**
     * Decodes a preview in the background at most 640 × 520 pixels (a smaller picture keeps its own size); the
     * list is laid out again when it is ready.
     */
    private javafx.scene.image.Image thumbnail(long id, java.nio.file.Path file) {
        double width = 640, height = 520;
        try {
            var size = AccountContext.imageSize(file);
            width = Math.min(width, size.width());
            height = Math.min(height, size.height());
        } catch (java.io.IOException unreadable) { /* JavaFX then reports an error image: "cannot be shown" */ }
        var image = new javafx.scene.image.Image(file.toUri().toString(), width, height, true, true, true);
        thumbnails.put(id, image);
        image.progressProperty().addListener((observable, before, progress) -> { if (progress.doubleValue() >= 1) messagesList.refresh(); });
        return image;
    }

    private static Throwable unwrap(Throwable error) {
        return error instanceof java.util.concurrent.CompletionException && error.getCause() != null ? error.getCause() : error;
    }

    private final VoicePlayer player = new VoicePlayer(text -> { if (this.active != null) this.active.notice(text); });
    private final Timeline recordingClock = new Timeline(new KeyFrame(Duration.millis(200), e -> recordingTick()));
    private VoiceRecorder recorder;               // non-null while recording
    private AccountContext recordingAccount;      // the recording goes to the chat that was open when it started
    private String recordingChat;
    private AccountContext active;
    private ObservableList<ChatLine> shown;

    public MainController(AccountManager accounts) {
        this.accounts = accounts;
    }

    @FXML
    private void initialize() {
        endpointLabel.setText("Server: " + accounts.endpoint());
        recordingClock.setCycleCount(Animation.INDEFINITE);
        attachButton.setTooltip(new Tooltip("Send a file (up to the server's size limit)"));
        recordButton.setTooltip(new Tooltip("Record a voice message; press again to send it"));
        discardButton.setVisible(false); discardButton.managedProperty().bind(discardButton.visibleProperty());
        transfersBox.managedProperty().bind(transfersBox.visibleProperty());
        accountList.setItems(accounts.accounts());
        accountList.setCellFactory(list -> new AccountCell());
        initPresence();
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
        messagesList.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);
        var menu = new ContextMenu();
        var quote = new MenuItem("Quote selected");
        var forward = new MenuItem("Forward");
        var details = new MenuItem("Message details");
        var retry = new MenuItem("Retry sending");
        for (var item : List.of(quote, forward, details, retry)) item.setOnAction(e -> messageAction(item.getText()));
        var hide = new MenuItem("Delete for me"); hide.setOnAction(e -> deleteSelectedMessage(false));
        var delete = new MenuItem("Delete for everyone"); delete.setOnAction(e -> deleteSelectedMessage(true));
        hide.getStyleClass().add("danger-menu-item"); delete.getStyleClass().add("danger-menu-item");
        menu.getItems().setAll(quote, forward, new SeparatorMenuItem(), details, retry, new SeparatorMenuItem(), hide, delete);
        menu.setOnShowing(e -> {
            ConversationActions.styleMenu(menu);
            var line = messagesList.getSelectionModel().getSelectedItem();
            boolean online = active != null && active.online() && active.realAccount();
            boolean available = online && line != null && line.stored() && line.kind() != ChatLine.Kind.SYSTEM;
            quote.setDisable(!available); forward.setDisable(!available); details.setDisable(!available);
            retry.setDisable(!online || active.failedMessages().isEmpty());
            hide.setDisable(!available); delete.setDisable(!available || line.kind() != ChatLine.Kind.OWN);
        });
        messagesList.setContextMenu(menu);
        for (var label : List.of(statusLabel, pendingLabel, unreadLabel)) {
            label.visibleProperty().bind(label.textProperty().isNotEmpty());
            label.managedProperty().bind(label.visibleProperty());
        }
        mentionButton.setTooltip(new Tooltip("Insert a participant's username"));
        historyButton.setTooltip(new Tooltip("Browse conversation history"));
        recipientChoice.setCellFactory(list -> new ChatCell());
        var clearChat=new MenuItem("Delete conversation for me");clearChat.setOnAction(e->{var account=active;String key=recipientChoice.getSelectionModel().getSelectedItem();if(account!=null&&account.isPrivateChat(key)&&ConversationActions.confirm(recipientChoice.getScene().getWindow(),"Delete conversation?","Your existing history will be hidden and the chat removed from your list. The other participant keeps their messages. New messages can reopen the chat.","Delete conversation"))account.clearPrivateChat(key);});
        clearChat.getStyleClass().add("danger-menu-item");
        // Step 10: muting is per account and per chat; mentions still come through
        var mute = new Menu("Mute notifications");
        String[][] durations = {{"For 15 minutes", "15"}, {"For 1 hour", "60"}, {"For 8 hours", "480"}, {"For 24 hours", "1440"}, {"For 1 week", "10080"}, {"Until I turn them back on", ""}};
        for (String[] choice : durations) {
            var item = new MenuItem(choice[0]);
            Integer minutes = choice[1].isEmpty() ? null : Integer.valueOf(choice[1]);
            item.setOnAction(e -> { String key = recipientChoice.getSelectionModel().getSelectedItem(); if (active != null && key != null) active.mute(key, minutes); });
            mute.getItems().add(item);
        }
        var custom = new MenuItem("Custom duration…");
        custom.setOnAction(e -> {
            var account = active;
            String key = recipientChoice.getSelectionModel().getSelectedItem();
            if (account != null && key != null && account.chatId(key) > 0)
                AccountDialogs.customMute(account, recipientChoice.getScene().getWindow(), key);
        });
        mute.getItems().addAll(new SeparatorMenuItem(), custom);
        var unmute = new MenuItem("Unmute notifications");
        unmute.setOnAction(e -> { String key = recipientChoice.getSelectionModel().getSelectedItem(); if (active != null && key != null) active.unmute(key); });
        var chatMenu = new ContextMenu(mute, unmute, new SeparatorMenuItem(), clearChat);
        chatMenu.setOnShowing(e -> {
            ConversationActions.styleMenu(chatMenu);
            String key = recipientChoice.getSelectionModel().getSelectedItem();
            boolean real = active != null && active.online() && active.realAccount() && active.chatId(key) > 0;
            clearChat.setDisable(!real || !active.isPrivateChat(key));
            String until = real ? active.mutedUntil(key) : null;
            mute.setDisable(!real);
            unmute.setDisable(until == null);
            unmute.setText(until == null ? "Unmute notifications" : "Unmute notifications (" + mutedText(until) + ")");
        });
        recipientChoice.setContextMenu(chatMenu);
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
            active.uploads().removeListener(uploadsChanged);
            active.presence().removeListener(presenceChanged);
            active.mutedChats().removeListener(muteChanged);
            active.groupPhotos().removeListener(groupPhotoChanged);
            active.selfProperty().removeListener(selfChanged);
            active.notificationsUnreadProperty().removeListener(notificationsChanged);
            active.settingsProperty().removeListener(settingsChanged);
            statusLabel.textProperty().unbind();
        }
        mediaEpoch++; thumbnails.clear(); previewWanted.clear(); player.stop();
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
            next.uploads().addListener(uploadsChanged);
            next.presence().addListener(presenceChanged);
            next.mutedChats().addListener(muteChanged);
            next.groupPhotos().addListener(groupPhotoChanged);
            next.selfProperty().addListener(selfChanged);
            next.notificationsUnreadProperty().addListener(notificationsChanged);
            next.settingsProperty().addListener(settingsChanged);
            keepRecipient();
            showConversation();
        } else {
            activeAccountLabel.setText("Welcome"); statusLabel.setText("Log in or create an account to start chatting.");
            keepRecipient(); showConversation();
        }
        renderUploads();
        updateControls();
        updateUnread();
        updatePresenceButton();
        updateNotificationsButton();
        applyFont();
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
        updatePresenceLine();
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
                    .ifPresent(credentials -> submitCredentials(credentials, false, true));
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
        result.ifPresent(credentials -> submitCredentials(credentials, register, false));
    }

    private void submitCredentials(AuthDialog.Credentials credentials, boolean register, boolean fixedName) {
        boolean handedOff = false;
        try {
            boolean known = accounts.accounts().stream().anyMatch(account -> account.name().equals(credentials.username()));
            // AccountManager enforces the one-account limit in Step 5; Step 6 removes that limit.
            var account = accounts.add(credentials.username());
            accountList.getSelectionModel().select(account);
            if (account.online() || account.stateProperty().get() == State.CONNECTING) {
                showAccountError("This account is already online or connecting.");
                return;
            }
            account.connect(credentials.password(), register).whenComplete((signedIn, failure) -> {
                if (failure != null) signInFailed(account, known, register, fixedName, failure);
            });
            handedOff = true;
        } catch (IllegalArgumentException invalid) { showAccountError(invalid.getMessage()); }
        finally { if (!handedOff) java.util.Arrays.fill(credentials.password(), (byte) 0); }
    }

    /**
     * A refused sign-in opens the same form again with the reason in it, instead of a line in the chat. An entry
     * that only this attempt added (a mistyped name, a name already taken) leaves the list.
     */
    private void signInFailed(AccountContext account, boolean known, boolean register, boolean fixedName, Throwable failure) {
        if (account.online()) return;   // signed in; only loading the lists after it failed
        String reason = UiText.describe(failure);
        if (!known && !account.online() && account.stateProperty().get() != State.CONNECTING
                && accounts.accounts().contains(account)) {
            accounts.remove(account);
            if (accounts.accounts().isEmpty()) show(null);
            else accountList.getSelectionModel().selectFirst();
        }
        var owner = accountList.getScene().getWindow();
        javafx.application.Platform.runLater(() -> {
            var again = register ? AuthDialog.register(owner, account.name(), reason)
                    : AuthDialog.login(owner, account.name(), fixedName, reason);
            again.ifPresent(credentials -> submitCredentials(credentials, register, fixedName));
        });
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
        FontScale.style(pane);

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
        if(active.outboxFull()){active.notice("Outbox is full — retry saved messages first.");return;}
        active.send(active.current(), text.strip());
        messageInput.clear();
        messageInput.requestFocus();
    }

    // ---------------------------------------------------------------- Step 9: files and voice messages

    @FXML private void attachFile() {
        if (active == null || !active.filesSupported() || !active.canSend(active.current())) return;
        var chooser = new FileChooser();
        chooser.setTitle("Send a file to " + active.title(active.current()));
        var file = chooser.showOpenDialog(messagesList.getScene().getWindow());
        if (file == null) return;
        // Refused here, in a dialog: the server would refuse it too, and a line in the status bar is easy to miss.
        long size = file.length();
        if (size == 0) {
            ConversationActions.error("Empty file", "“" + file.getName() + "” is empty, so there is nothing to send.");
            return;
        }
        if (size > active.maxFileBytes()) {
            ConversationActions.error("File too large", "“" + file.getName() + "” is " + UiText.size(size) + ". Files up to "
                    + UiText.size(active.maxFileBytes()) + " can be sent.");
            return;
        }
        active.sendFile(active.current(), file.toPath(), false);
    }

    @FXML private void recordVoice() {
        if (recorder != null) { finishRecording(false); return; }
        if (active == null || !active.filesSupported() || !active.canSend(active.current())) return;
        try {
            recorder = VoiceRecorder.start();
        } catch (Exception noMicrophone) {   // LineUnavailableException, IllegalArgumentException, SecurityException
            ConversationActions.error("No microphone", "Recording needs a microphone that Windows lets Java use. Check that one is connected"
                    + " and allowed in Settings → Privacy & security → Microphone (" + noMicrophone.getClass().getSimpleName() + ").");
            return;
        }
        player.stop();
        recordingAccount = active;
        recordingChat = active.current();
        recordingClock.play();
        recordingTick();
        updateControls();
    }

    @FXML private void discardVoice() { if (recorder != null) finishRecording(true); }

    private void recordingTick() {
        if (recorder == null) return;
        if (recorder.finished()) { finishRecording(false); return; }   // the 10-minute limit
        recordButton.setText("■ Send " + UiText.duration(recorder.elapsedMillis()));
    }

    private void finishRecording(boolean discard) {
        var stopped = recorder;
        var account = recordingAccount;
        String chat = recordingChat;
        recorder = null;
        recordingClock.stop();
        recordButton.setText("Record voice");
        updateControls();
        if (discard) { stopped.discard(); account.notice("Recording discarded"); return; }
        stopped.stop(AccountContext.recordings()).whenComplete((file, error) -> javafx.application.Platform.runLater(() -> {
            if (error != null) ConversationActions.error("Recording not saved", "The recording could not be saved: " + UiText.describe(error));
            else if (file == null) account.notice("The recording was too short");
            else account.sendFile(chat, file, true);
        }));
    }

    /** Running and failed uploads of the active account, above the message box. */
    private void renderUploads() {
        transfersBox.getChildren().clear();
        if (active != null) for (Transfer transfer : active.uploads()) transfersBox.getChildren().add(uploadRow(active, transfer));
        transfersBox.setVisible(!transfersBox.getChildren().isEmpty());
    }

    private static HBox uploadRow(AccountContext account, Transfer transfer) {
        var name = new Label(transfer.fileName());
        name.getStyleClass().add("transfer-name");
        name.setMaxWidth(220);
        var bar = new ProgressBar();
        bar.progressProperty().bind(transfer.progressProperty());
        bar.setPrefWidth(180);
        var detail = new Label();
        detail.textProperty().bind(transfer.detailProperty());
        detail.getStyleClass().add("transfer-detail");
        var action = new Button();
        action.getStyleClass().add("transfer-action");
        Runnable draw = () -> {
            boolean running = transfer.running();
            bar.setVisible(running); bar.setManaged(running);
            action.setText(running ? "Cancel" : "Dismiss");
            detail.getStyleClass().removeAll("transfer-failed");
            if (transfer.phaseProperty().get() == Transfer.Phase.FAILED) detail.getStyleClass().add("transfer-failed");
        };
        transfer.phaseProperty().addListener(observable -> draw.run());
        draw.run();
        action.setOnAction(e -> { if (transfer.running()) transfer.cancel(); else account.dismiss(transfer); });
        var row = new HBox(10, name, bar, detail, new Region(), action);
        HBox.setHgrow(row.getChildren().get(3), Priority.ALWAYS);
        row.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
        row.getStyleClass().add("transfer-row");
        return row;
    }

    /** Stops the voice player and a running recording (application exit). */
    @Override public void close() {
        idleClock.stop();
        if (alerts != null) alerts.close();   // removes the Windows tray icon
        recordingClock.stop();
        if (recorder != null) { recorder.discard(); recorder = null; }
        player.close();
    }

    // ---------------------------------------------------------------- Step 10: presence, notifications, settings

    private void initPresence() {
        presenceButton.setGraphic(presenceDot);
        presenceButton.setTooltip(new Tooltip("Your status, as your contacts see it"));
        presenceButton.managedProperty().bind(presenceButton.visibleProperty());
        for (String state : Presence.CHOICES) {
            var item = new RadioMenuItem(UiText.presence(state) + (Presence.INVISIBLE.equals(state) ? "  (appear offline)" : ""));
            item.setUserData(state);
            item.setToggleGroup(presenceChoices);
            item.setOnAction(e -> { if (active != null && active.online()) active.setPresence(state); });
            presenceMenu.getItems().add(item);
        }
        var statusItem = new MenuItem("Set status message…");
        statusItem.setOnAction(e -> { if (active != null && active.online()) AccountDialogs.status(active, presenceButton.getScene().getWindow()); });
        var clearItem = new MenuItem("Clear status message");
        clearItem.setOnAction(e -> { if (active != null && active.online()) active.clearStatusMessage(); });
        presenceMenu.getItems().addAll(new SeparatorMenuItem(), statusItem, clearItem);
        presenceMenu.setOnShowing(e -> {
            ConversationActions.styleMenu(presenceMenu);
            var me = active == null ? null : active.selfProperty().get();
            clearItem.setDisable(me == null || me.statusText() == null);
        });
        settingsButton.setTooltip(new Tooltip("Notifications, quiet hours, automatic Away and font size of this account"));
        notificationsButton.setTooltip(new Tooltip("Mentions, contact requests and group changes"));
        conversationPresence.visibleProperty().bind(conversationPresence.textProperty().isNotEmpty());
        conversationPresence.managedProperty().bind(conversationPresence.visibleProperty());

        alerts = new Alerts(toastLayer, this::stage, () -> active, this::openNotification);
        accounts.setNotifier(alerts);
        idleClock.setCycleCount(Animation.INDEFINITE);
        messagesList.sceneProperty().addListener((observable, before, scene) -> {
            if (scene == null) return;
            scene.addEventFilter(javafx.scene.input.InputEvent.ANY, e -> input());
            applyFont();
            idleClock.play();
        });
    }

    private javafx.stage.Stage stage() {
        var scene = messagesList.getScene();
        return scene != null && scene.getWindow() instanceof javafx.stage.Stage stage ? stage : null;
    }

    @FXML private void presenceMenu() {
        if (active == null || !active.online() || !active.realAccount()) return;
        presenceMenu.show(presenceButton, javafx.geometry.Side.BOTTOM, 0, 4);
    }

    @FXML private void settings() {
        if (active != null && active.online() && active.realAccount()) AccountDialogs.settings(active, accountList.getScene().getWindow());
    }

    @FXML private void notifications() {
        if (active == null || !active.online() || !active.realAccount()) return;
        var account = active;
        AccountDialogs.notifications(account, accountList.getScene().getWindow(), n -> openNotification(account, n));
    }

    /** A click on a pop-up or in the list: show that account, then the chat, the contacts or the list. */
    private void openNotification(AccountContext account, Notification notification) {
        if (!accounts.accounts().contains(account)) return;
        accountList.getSelectionModel().select(account);
        if (!account.online()) return;
        var owner = accountList.getScene().getWindow();
        if (notification.chatId() != null) account.openChat(notification.chatId());
        else if (Notification.CONTACT_REQUEST.equals(notification.type())) ConversationActions.contacts(account, owner);
        else if (notification.id() != null) AccountDialogs.notifications(account, owner, n -> openNotification(account, n));
    }

    private void updatePresenceButton() {
        boolean real = active != null && active.realAccount();
        presenceButton.setVisible(real);
        var me = active != null && active.online() ? active.selfProperty().get() : null;
        presenceButton.setDisable(me == null);
        String state = me == null ? Presence.OFFLINE : me.state();
        presenceDot.getStyleClass().setAll("label", "presence-dot", UiText.presenceStyle(state));
        String text = me == null || me.statusText() == null ? UiText.presence(state) : UiText.presence(state) + " · " + me.statusText();
        presenceButton.setText(text);
        presenceButton.setAccessibleText("Your status: " + text);
        for (var toggle : presenceChoices.getToggles()) toggle.setSelected(toggle.getUserData().equals(state));
        if (me != null && me.statusExpiresAt() != null)
            presenceButton.setTooltip(new Tooltip("Status message until " + AccountDialogs.when(me.statusExpiresAt())));
        else presenceButton.setTooltip(new Tooltip("Your status, as your contacts see it"));
    }

    private void updateNotificationsButton() {
        int unread = active == null ? 0 : active.notificationsUnreadProperty().get();
        notificationsButton.setText(unread > 0 ? "Notifications (" + unread + ")" : "Notifications");
        notificationsButton.getStyleClass().remove("notify-active");
        if (unread > 0) notificationsButton.getStyleClass().add("notify-active");
    }

    /** Under the conversation name: the other participant's presence and whether the chat is muted. */
    private void updatePresenceLine() {
        String key = active == null || !active.online() ? null : active.current();
        if (key == null || !active.realAccount()) { conversationPresence.setText(""); return; }
        String peer = active.peer(key);
        String line = peer == null ? "" : UiText.presenceLine(active.presenceOf(peer));
        String until = active.mutedUntil(key);
        if (until != null) line = (line.isEmpty() ? "" : line + "  ·  ") + "Notifications muted (" + mutedText(until) + ")";
        conversationPresence.setText(line);
    }

    /** "until 14:30", "until tomorrow 09:00" or "until you turn them back on". */
    private static String mutedText(String until) {
        if ("forever".equals(until)) return "until you turn them back on";
        try { return "until " + AccountDialogs.when(java.time.Instant.parse(until)).replace("yesterday", "").strip(); }
        catch (java.time.format.DateTimeParseException malformed) { return "for a while"; }
    }

    private void applyFont() {
        var scene = messagesList.getScene();
        if (scene == null) return;
        int size = active == null ? labnet.protocol.AccountSettings.DEFAULT_FONT : active.settingsProperty().get().fontSize();
        FontScale.use(scene, size);
    }

    /** Any mouse or keyboard input; after a quiet spell the accounts hear about it at once, not on the next tick. */
    private void input() {
        lastInput = System.nanoTime();
        if (idleNoticed) { idleNoticed = false; idleTick(); }
    }

    private void idleTick() {
        long idle = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastInput);
        for (var account : accounts.accounts()) account.idle(idle);
        idleNoticed = idle >= 30_000;
        recipientChoice.refresh();   // a mute that just ended
        updatePresenceLine();
    }

    /** Conversation row: presence dot (private chats), name, "Muted" and the unread counter. */
    private final class ChatCell extends ListCell<String> {
        private final Label dot = new Label("●"), title = new Label(), muted = new Label("Muted"), badge = new Label();
        private final javafx.scene.image.ImageView avatar = new javafx.scene.image.ImageView();
        private final Label groupFallback = new Label("G");
        private final javafx.scene.layout.StackPane groupIcon = new javafx.scene.layout.StackPane(groupFallback,avatar);
        private final HBox row = new HBox(groupIcon, dot, title, muted, badge);

        ChatCell() {
            row.getStyleClass().add("chat-cell");
            row.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
            groupIcon.setMinSize(28,28); groupIcon.setPrefSize(28,28); groupIcon.setMaxSize(28,28);
            groupIcon.setStyle("-fx-background-color: #d8ebdf; -fx-background-radius: 14;");
            groupIcon.setClip(new javafx.scene.shape.Circle(14,14,14));
            groupIcon.managedProperty().bind(groupIcon.visibleProperty());
            groupFallback.setStyle("-fx-text-fill: #24543c; -fx-font-size: 13px; -fx-font-weight: bold;");
            groupFallback.visibleProperty().bind(avatar.imageProperty().isNull());
            avatar.setFitWidth(28); avatar.setFitHeight(28); avatar.setPreserveRatio(true); avatar.setSmooth(true);
            title.getStyleClass().add("chat-cell-title");
            title.setMinWidth(0);
            title.setMaxWidth(Double.MAX_VALUE);
            HBox.setHgrow(title, Priority.ALWAYS);
            muted.getStyleClass().add("chat-muted");
            for (var label : List.of(dot, muted, badge)) {
                label.managedProperty().bind(label.visibleProperty());
                label.setMinWidth(Region.USE_PREF_SIZE);
            }
            // The cell takes the list's width, so a long title (or a bigger font) ends in "…" while the
            // Muted tag and the counter stay visible, instead of a horizontal scroll bar.
            setPrefWidth(0);
            setContentDisplay(ContentDisplay.GRAPHIC_ONLY);
        }

        @Override protected void updateItem(String key, boolean empty) {
            super.updateItem(key, empty);
            setText(null);
            if (empty || key == null || active == null) { avatar.setImage(null); groupIcon.setVisible(false); setGraphic(null); setTooltip(null); return; }
            boolean group=active.isGroupChat(key);
            groupIcon.setVisible(group);
            avatar.setImage(group?active.groupPhotos().get(key):null);
            title.setText(active.title(key));
            String peer = active.peer(key);
            var presence = active.presenceOf(peer);
            dot.setVisible(peer != null);
            String state = presence == null || presence.offline() ? Presence.OFFLINE : presence.state();
            dot.getStyleClass().setAll("label", "presence-dot", UiText.presenceStyle(state));
            setTooltip(new Tooltip(active.title(key) + (presence == null ? "" : " · " + UiText.presenceLine(presence))));
            boolean isMuted = active.isMuted(key);
            muted.setVisible(isMuted);
            Integer unread = active.unreadByConversation().get(key);
            badge.setVisible(unread != null && unread > 0);
            badge.setText(unread == null ? "" : unread > 99 ? "99+" : unread.toString());
            badge.getStyleClass().setAll("label", "chat-unread");
            if (isMuted) badge.getStyleClass().add("chat-unread-muted");
            setAccessibleText(active.title(key) + (presence == null ? "" : ", " + UiText.presenceLine(presence))
                    + (isMuted ? ", muted" : "") + (unread == null ? "" : ", " + unread + " unread"));
            setGraphic(row);
        }
    }

    @FXML private void manage() {
        if(active!=null && active.online() && active.realAccount()) ConversationActions.contacts(active, accountList.getScene().getWindow());
    }
    @FXML private void findPeople() { if (active != null && active.online()) ConversationActions.find(active, accountList.getScene().getWindow()); }
    @FXML private void groups() { if (active != null && active.online()) ConversationActions.groups(active, accountList.getScene().getWindow()); }
    @FXML private void profile() { if (active != null && active.online()) ConversationActions.profile(active, accountList.getScene().getWindow(), active.name(), true); }
    @FXML private void history() { if(active!=null && active.online()) ConversationActions.history(active); }
    @FXML private void mention() {
        if(active==null || !active.online() || active.chatId(active.current())==0) return;
        var account=active;
        String conversation = account.current();
        account.operation(JsonCodec.object("GROUP_MEMBERS").put("chatId",account.chatId(conversation))).whenComplete((result,error)-> {
            if(error!=null) { ConversationActions.error(error); return; }
            if(active!=account || !java.util.Objects.equals(conversation, account.current())) return;
            var names=new java.util.ArrayList<String>();
            for(var item:result.path("items")) names.add(item.path("username").asText());
            if(names.isEmpty()) return;
            ConversationActions.selectOption(messageInput.getScene().getWindow(), "Mention someone", "Choose a participant to mention in this conversation.", "Mention", names, name -> "@" + name)
                    .ifPresent(name -> { if(active==account && java.util.Objects.equals(conversation, account.current())) { messageInput.insertText(messageInput.getCaretPosition(), "@"+name+" "); messageInput.requestFocus(); } });
        });
    }
    private void messageAction(String action) {
        if(active==null || !active.realAccount() || !active.online()) return;
        var account=active;
        var selected=messagesList.getSelectionModel().getSelectedItem();
        if(action.equals("Retry sending")) {
            var ids=new java.util.ArrayList<>(account.failedMessages().keySet());
            if(ids.isEmpty()) return;
            ConversationActions.selectOption(messagesList.getScene().getWindow(), "Retry sending", "Choose a message to resend with its original client ID.", "Retry", ids, id -> {
                return account.describeRequest(id) + "  •  " + id.toString().substring(0,8);
            }).ifPresent(account::retry); return;
        }
        if(selected==null || !selected.stored()) return;
        switch(action) {
            case "Message details" -> ConversationActions.show(account,JsonCodec.object("MESSAGE_DETAILS").put("messageId",selected.messageId()));
            case "Quote selected" -> account.quote(messagesList.getSelectionModel().getSelectedItems().stream().filter(ChatLine::stored).map(ChatLine::messageId).limit(5).toList());
            case "Forward" -> {
                var destinations=account.recipients().stream().filter(k->account.chatId(k)>0).toList();
                if(destinations.isEmpty()) return;
                var choices=new java.util.LinkedHashMap<String,String>();
                for(String key:destinations) { String title=account.title(key); while(choices.containsKey(title))title+=" •"; choices.put(title,key); }
                ConversationActions.selectOption(messagesList.getScene().getWindow(), "Forward message", "Choose the destination conversation.", "Forward", List.copyOf(choices.keySet()), label -> label)
                        .ifPresent(label -> account.forward(selected.messageId(), choices.get(label)));
            }
        }
    }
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
        historyButton.setDisable(!real || active.chatId(active.current())==0);
        mentionButton.setDisable(!real || active.chatId(active.current()) == 0 || !active.canSend(active.current()));
        findButton.setDisable(!real); groupsButton.setDisable(!real); profileButton.setDisable(!real);
        settingsButton.setDisable(!real); notificationsButton.setDisable(!real);
        updatePresenceButton();
        recipientChoice.setDisable(!online);
        messageInput.setDisable(!online || !active.canSend(active.current()));
        messageInput.setPromptText(!online ? "Sign in to chat" : !active.canSend(active.current()) ? "Choose a conversation you can message" : "Type a message…");
        String text = messageInput.getText();
        sendButton.setDisable(!online || text == null || text.isBlank() || !active.canSend(active.current()));
        boolean files = real && active.filesSupported() && active.canSend(active.current());
        attachButton.setDisable(!files);
        if (files) attachButton.getTooltip().setText("Send a file (up to " + UiText.size(active.maxFileBytes()) + ")");
        recordButton.setDisable(recorder == null && !files);
        discardButton.setVisible(recorder != null);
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
        private final javafx.scene.image.ImageView avatar = new javafx.scene.image.ImageView();
        private final HBox row;
        private final InvalidationListener redraw = observable -> redraw();
        private AccountContext bound;
        private String renderedPhoto;

        AccountCell() {
            name.getStyleClass().add("account-name");
            badge.getStyleClass().add("unread-badge");
            name.setMinWidth(0); name.setMaxWidth(Double.MAX_VALUE);
            name.setTextOverrun(OverrunStyle.ELLIPSIS);
            HBox.setHgrow(name, Priority.ALWAYS);
            dot.setMinWidth(Region.USE_PREF_SIZE); badge.setMinWidth(Region.USE_PREF_SIZE);
            badge.managedProperty().bind(badge.visibleProperty());
            avatar.setFitWidth(26); avatar.setFitHeight(26); avatar.setPreserveRatio(true);
            avatar.visibleProperty().bind(avatar.imageProperty().isNotNull()); avatar.managedProperty().bind(avatar.visibleProperty());
            row = new HBox(6, avatar, dot, name, badge);
            row.prefWidthProperty().bind(javafx.beans.binding.Bindings.max(60, widthProperty().subtract(24)));
            row.setMinWidth(0); row.setMaxWidth(Region.USE_PREF_SIZE);
            row.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
        }

        @Override
        protected void updateItem(AccountContext item, boolean empty) {
            super.updateItem(item, empty);
            if (bound != null) {
                bound.stateProperty().removeListener(redraw);
                bound.unreadProperty().removeListener(redraw);
                bound.selfProperty().removeListener(redraw);
                bound.ownPhotoProperty().removeListener(redraw);
            }
            bound = empty ? null : item;
            setText(null);
            if (bound == null) { setGraphic(null); return; }
            bound.stateProperty().addListener(redraw);
            bound.unreadProperty().addListener(redraw);
            bound.selfProperty().addListener(redraw);
            bound.ownPhotoProperty().addListener(redraw);
            redraw();
            setGraphic(row);
        }

        private void redraw() {
            name.setText(bound.name());
            String data = bound.ownPhotoProperty().get();
            if (!java.util.Objects.equals(renderedPhoto, data)) {
                renderedPhoto = data;
                try { avatar.setImage(data == null ? null : new javafx.scene.image.Image(new java.io.ByteArrayInputStream(java.util.Base64.getDecoder().decode(data)))); }
                catch (IllegalArgumentException invalid) { avatar.setImage(null); }
            }
            // Step 10: while online the dot shows the account's presence (Away, Busy, …), otherwise the connection
            var self = bound.online() ? bound.selfProperty().get() : null;
            dot.getStyleClass().setAll("label", "state-dot", self == null ? styleOf(bound.stateProperty().get()) : UiText.presenceStyle(self.state()));
            setTooltip(new Tooltip(bound.name() + " · " + (self == null ? UiText.state(bound.stateProperty().get()) : UiText.presence(self.state()))));
            int unread = bound.unreadProperty().get();
            badge.setText(unread > 99 ? "99+" : Integer.toString(unread));
            badge.setVisible(unread > 0);
        }
    }

    /** Message bubble with receipt metadata separate from user-entered content; files and voice as cards. */
    private final class MessageCell extends ListCell<ChatLine> {
        private final HBox row = new HBox();
        private final javafx.scene.layout.VBox bubble = new javafx.scene.layout.VBox(4);
        private final Label author = new Label();
        private final Label content = new Label();
        private final javafx.scene.layout.VBox references = new javafx.scene.layout.VBox(4);
        private final Label time = new Label();
        private final Label receipt = new Label();
        private final HBox meta = new HBox(7, time, receipt);
        // Step 9: file card (type badge, name, size, download) and voice card (play, position, time)
        private final Label fileBadge = new Label(), fileName = new Label(), fileMeta = new Label();
        private final ProgressBar fileProgress = new ProgressBar();
        private final Button fileAction = new Button();
        private final HBox fileCard;
        private final Button playButton = new Button("▶");
        private final Button voiceSave = new Button("Download");
        private final ProgressBar voiceProgress = new ProgressBar(0);
        private final Label voiceTime = new Label();
        private final HBox voiceCard;
        // Step 9 extension: an image attachment shows the picture itself above its file card
        private final javafx.scene.image.ImageView preview = new javafx.scene.image.ImageView();
        private final Label previewNote = new Label();
        private final Button previewButton = new Button();
        private final VBox previewStatus = new VBox(6, previewNote, previewButton);
        private final javafx.scene.layout.StackPane previewBox = new javafx.scene.layout.StackPane(preview, previewStatus);
        // the decoded picture's size, so a small image is never blown up to the full preview size
        private final javafx.beans.property.DoubleProperty pictureWidth = new javafx.beans.property.SimpleDoubleProperty(320);
        private final javafx.beans.property.DoubleProperty pictureHeight = new javafx.beans.property.SimpleDoubleProperty(260);
        private final InvalidationListener attachmentChanged = observable -> drawAttachment();
        private ChatLine line;
        private Transfer transfer;   // download of this cell's attachment, if one runs or ran

        MessageCell() {
            fileBadge.getStyleClass().add("file-badge");
            fileName.getStyleClass().add("file-name");
            fileName.setWrapText(true);
            fileMeta.getStyleClass().add("file-meta");
            fileProgress.setMaxWidth(Double.MAX_VALUE);
            fileAction.getStyleClass().add("file-action");
            fileAction.setOnAction(e -> fileAction());
            var fileText = new VBox(3, fileName, fileMeta, fileProgress);
            HBox.setHgrow(fileText, Priority.ALWAYS);
            fileCard = new HBox(10, fileBadge, fileText, fileAction);
            fileCard.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
            fileCard.getStyleClass().add("file-card");
            playButton.getStyleClass().add("voice-play");
            playButton.setOnAction(e -> play());
            voiceProgress.setMaxWidth(Double.MAX_VALUE);
            voiceProgress.getStyleClass().add("voice-progress");
            voiceTime.getStyleClass().add("file-meta");
            var voiceText = new VBox(4, voiceProgress, voiceTime);
            HBox.setHgrow(voiceText, Priority.ALWAYS);
            voiceSave.getStyleClass().add("file-action");
            voiceSave.setOnAction(e -> fileAction());
            voiceCard = new HBox(10, playButton, voiceText, voiceSave);
            voiceCard.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
            voiceCard.getStyleClass().add("voice-card");
            preview.setPreserveRatio(true);
            preview.setSmooth(true);
            preview.fitWidthProperty().bind(javafx.beans.binding.Bindings.min(pictureWidth, javafx.beans.binding.Bindings.max(80.0,
                    javafx.beans.binding.Bindings.min(320.0, widthProperty().multiply(0.72).subtract(50)))));
            preview.fitHeightProperty().bind(javafx.beans.binding.Bindings.min(pictureHeight, 260.0));
            preview.setCursor(javafx.scene.Cursor.HAND);
            preview.setOnMouseClicked(e -> openImage());
            previewNote.getStyleClass().add("image-note");
            previewNote.setWrapText(true);
            previewButton.getStyleClass().add("file-action");
            previewButton.setOnAction(e -> loadPreview());
            previewStatus.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
            previewBox.getStyleClass().add("image-preview");
            previewBox.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
            for (var property : List.of(player.currentProperty(), player.playingProperty(), player.positionProperty(), player.elapsedMillisProperty()))
                property.addListener(observable -> { if (line != null && line.hasAttachment() && line.attachment().voice()) drawAttachment(); });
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
            bubble.getChildren().addAll(author, references, content, previewBox, fileCard, voiceCard, meta);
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
            this.line = empty ? null : line;
            bindTransfer(this.line == null || !this.line.hasAttachment() || active == null ? null : active.transfer(this.line.attachment().attachmentId()));
            if (empty || line == null) { setGraphic(null); receipt.setTooltip(null); return; }
            boolean own = line.kind() == ChatLine.Kind.OWN || line.kind() == ChatLine.Kind.PRIVATE_OUT;
            boolean notice = line.kind() == ChatLine.Kind.SYSTEM || line.kind() == ChatLine.Kind.ERROR;
            row.setAlignment(notice ? javafx.geometry.Pos.CENTER : own ? javafx.geometry.Pos.CENTER_RIGHT : javafx.geometry.Pos.CENTER_LEFT);
            bubble.getStyleClass().setAll("message-bubble", notice ? (line.kind() == ChatLine.Kind.ERROR ? "bubble-error" : "bubble-system") : own ? "bubble-own" : "bubble-incoming");
            author.setText(line.sender());
            author.setVisible(!own && !notice && !line.sender().isBlank());
            author.setManaged(author.isVisible());
            ConversationActions.renderReferences(references, line);
            content.setText(line.body());
            content.setVisible(!line.hasAttachment()); content.setManaged(content.isVisible());
            drawAttachment();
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
            if(!line.hasAttachment() && line.body().matches("(?s).*@[A-Za-z0-9_-]{1,24}.*")) getStyleClass().add("msg-mention");
            setGraphic(row);
        }

        private void bindTransfer(Transfer next) {
            if (transfer != null) {
                transfer.progressProperty().removeListener(attachmentChanged);
                transfer.phaseProperty().removeListener(attachmentChanged);
                transfer.detailProperty().removeListener(attachmentChanged);
            }
            transfer = next;
            if (next != null) {
                next.progressProperty().addListener(attachmentChanged);
                next.phaseProperty().addListener(attachmentChanged);
                next.detailProperty().addListener(attachmentChanged);
            }
        }

        private void drawAttachment() {
            var file = line == null ? null : line.attachment();
            boolean isVoice = file != null && file.voice();
            fileCard.setVisible(file != null && !isVoice); fileCard.setManaged(fileCard.isVisible());
            voiceCard.setVisible(isVoice); voiceCard.setManaged(isVoice);
            boolean picture = AccountContext.isImage(file);
            previewBox.setVisible(picture); previewBox.setManaged(picture);
            if (file == null) return;
            if (picture) drawPreview(file);
            fileBadge.setVisible(!picture || preview.getImage() == null); fileBadge.setManaged(fileBadge.isVisible());
            boolean running = transfer != null && transfer.running();
            boolean online = active != null && active.filesSupported();
            if (isVoice) {
                boolean mine = player.currentProperty().get() == file.attachmentId();
                boolean loading = active != null && active.voiceLoading(file.attachmentId());
                playButton.setText(mine && player.playingProperty().get() ? "❚❚" : running || loading ? "…" : "▶");
                playButton.setDisable(running || !online || active.voiceLoading(file.attachmentId()));
                voiceProgress.setProgress(running ? transfer.progressProperty().get() : mine ? player.positionProperty().get() : 0);
                String length = UiText.duration(file.durationMs());
                voiceTime.setText(running ? transfer.detailProperty().get() : loading ? "Checking voice…"
                        : mine ? UiText.duration(player.elapsedMillisProperty().get()) + " / " + length : "Voice message · " + length);
                voiceSave.setText(running ? "Cancel" : "Download");
                voiceSave.setDisable(!running && (!online || active.voiceLoading(file.attachmentId())));
                playButton.setAccessibleText(mine && player.playingProperty().get() ? "Pause voice message" : "Play voice message");
                return;
            }
            String name = file.fileName();
            int dot = name.lastIndexOf('.');
            String extension = dot > 0 && name.length() - dot <= 5 ? name.substring(dot + 1).toUpperCase(Locale.ROOT) : "FILE";
            fileBadge.setText(extension);
            fileName.setText(name);
            String size = UiText.size(file.size());
            fileMeta.setText(transfer == null ? size : size + " · " + transfer.detailProperty().get());
            fileMeta.getStyleClass().remove("transfer-failed");
            if (transfer != null && transfer.phaseProperty().get() == Transfer.Phase.FAILED) fileMeta.getStyleClass().add("transfer-failed");
            fileProgress.setVisible(running); fileProgress.setManaged(running);
            if (running) fileProgress.setProgress(transfer.progressProperty().get());
            fileAction.setText(running ? "Cancel" : transfer != null && transfer.phaseProperty().get() == Transfer.Phase.DONE ? "Save again" : "Download");
            fileAction.setDisable(!running && !online);
        }

        /**
         * The picture, a note while it loads or why it cannot be shown, or a button for a big image (over
         * IMAGE_AUTO_BYTES nothing is downloaded until the user asks).
         */
        private void drawPreview(labnet.protocol.ChatMessage.Attachment file) {
            long id = file.attachmentId();
            var image = thumbnails.get(id);
            if (image == null && active != null && (file.size() <= AccountContext.IMAGE_AUTO_BYTES || previewWanted.contains(id))) {
                var loading = active.imageFile(line, false);
                if (!loading.isDone()) {
                    var target = line;
                    var account = active; long epoch = mediaEpoch;
                    loading.whenComplete((path, error) -> {
                        if (active != account || !account.online() || epoch != mediaEpoch) return;
                        if (error == null && !thumbnails.containsKey(id)) thumbnail(id, path);
                        if (line == target) drawAttachment();
                    });
                    showPreview(null, "Loading image…", null);
                    return;
                }
                if (loading.isCompletedExceptionally()) {
                    var error = loading.handle((path, failure) -> unwrap(failure)).join();
                    if (error instanceof AccountContext.NotPreviewable) showPreview(null, error.getMessage(), null);
                    else showPreview(null, "No preview: " + UiText.describe(error), "Try again");
                    return;
                }
                image = thumbnail(id, loading.join());
            }
            if (image == null) showPreview(null, null, "Show image · " + UiText.size(file.size()));
            else if (image.isError()) showPreview(null, "No preview: the file cannot be shown as an image", null);
            else showPreview(image, null, null);
        }

        private void showPreview(javafx.scene.image.Image image, String note, String button) {
            preview.setImage(image);
            boolean decoded = image != null && image.getWidth() > 0;
            pictureWidth.set(decoded ? image.getWidth() : 320);
            pictureHeight.set(decoded ? image.getHeight() : 260);
            preview.setVisible(image != null); preview.setManaged(image != null);
            preview.setAccessibleText(image == null || line == null ? null : "Image " + line.attachment().fileName() + ", click to open");
            previewNote.setText(note == null ? "" : note);
            previewNote.setVisible(note != null); previewNote.setManaged(note != null);
            previewButton.setText(button == null ? "" : button);
            previewButton.setVisible(button != null); previewButton.setManaged(button != null);
            previewStatus.setVisible(note != null || button != null); previewStatus.setManaged(previewStatus.isVisible());
            previewBox.getStyleClass().setAll("image-preview", image == null ? "image-preview-empty" : "image-preview-shown");
        }

        /** "Show image" for a big file, "Try again" after a failure. */
        private void loadPreview() {
            if (line == null || !line.hasAttachment() || active == null) return;
            previewWanted.add(line.attachment().attachmentId());
            active.imageFile(line, true);
            drawAttachment();
        }

        private void openImage() {
            if (line == null || !line.hasAttachment() || active == null) return;
            var file = line.attachment(); var account = active; long epoch = mediaEpoch;
            account.imageFile(line, true).whenComplete((path, error) -> {
                if (active != account || !account.online() || epoch != mediaEpoch) return;
                if (error != null) ConversationActions.error("Cannot open the image", UiText.describe(unwrap(error)));
                else ImageViewer.show(messagesList.getScene().getWindow(), file, path);
            });
        }

        /**
         * БЪДЕЩО НАДГРАЖДАНЕ (заготовка, не е част от 9та стъпка; засега никой не я извиква).
         * Идеята: бутон „Open“ върху изтеглено видео (тип video/*) дава файла, вече проверен със SHA-256,
         * на плейъра на системата чрез HostServices.showDocument (в Windows: Media Player или Films and TV).
         * Само за видео типове, за да не се стартира като програма файл, изпратен от друг потребител.
         * Сега видеото се изпраща и изтегля като всеки друг файл — това иска NEP 4.1.18. Плейър в самия чат
         * би изисквал модула javafx-media (само H.264/AAC) и е оставен нарочно.
         */
        private void openVideo() {
            throw new UnsupportedOperationException("Future upgrade: open a downloaded video in the system player");
        }

        private void fileAction() {
            if (line == null || !line.hasAttachment() || active == null) return;
            if (transfer != null && transfer.running()) { transfer.cancel(); return; }
            var chooser = new FileChooser();
            chooser.setTitle(line.attachment().voice() ? "Save voice message" : "Save file");
            ConversationActions.configureSaveChooser(chooser, line.attachment().fileName().replaceAll("[<>:\"/\\\\|?*]", "_"));
            var target = chooser.showSaveDialog(getScene().getWindow());
            if (target == null) return;
            bindTransfer(active.download(line, target.toPath()));
            drawAttachment();
        }

        private void play() {
            if (line == null || !line.hasAttachment() || active == null) return;
            var account = active;
            long id = line.attachment().attachmentId();
            if (player.currentProperty().get() == id) { player.toggle(id, null); return; }
            var target = line; long epoch = mediaEpoch;
            var loading = account.voiceFile(line);
            bindTransfer(account.transfer(id));
            drawAttachment();
            loading.whenComplete((file, error) -> {
                if (active != account || !account.online() || epoch != mediaEpoch) return;
                if (error != null) ConversationActions.error("Cannot play the voice message", UiText.describe(error));
                else player.toggle(id, file);
                if (line == target) { bindTransfer(account.transfer(id)); drawAttachment(); }
            });
        }
    }
}
