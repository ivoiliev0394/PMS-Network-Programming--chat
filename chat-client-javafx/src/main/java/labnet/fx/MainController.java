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
    @FXML private Button audioCallButton,videoCallButton;
    @FXML private Label activityLabel;
    private CallWindows callWindows;
    private boolean openingRecorder,controllerClosed;
    private long recordingEpoch;
    private AccountContext openingAccount;
    private String openingChat;
    private long typingAt,recordingAt;
    private final ContextMenu mentionSuggestions=new ContextMenu();
    private final javafx.animation.PauseTransition mentionDelay=new javafx.animation.PauseTransition(Duration.millis(200));
    private final Timeline activityClock=new Timeline(new KeyFrame(Duration.millis(500),e->{if(activityLabel!=null)activityLabel.setText(this.active==null?"":this.active.activityText(this.active.current()));}));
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
    private final ListChangeListener<ChatLine> linesChanged = change -> {
        // The list change is delivered before VirtualFlow has laid out its new cells.
        // Never reset the items or force the reader away from older messages on receipt/reaction changes.
        boolean follow = this.chatSkin != null && this.chatSkin.atEnd();
        boolean ownAppend = false;
        while (change.next()) {
            if (change.wasAdded() && !change.wasReplaced() && change.getTo() == change.getList().size()) {
                ownAppend |= change.getAddedSubList().stream().anyMatch(l ->
                        l.kind() == ChatLine.Kind.OWN || l.kind() == ChatLine.Kind.PRIVATE_OUT);
            }
        }
        if (follow || ownAppend || this.tailQueued) scrollToEnd();
    };
    private final MapChangeListener<String, Integer> unreadChanged = change -> updateUnread();
    private final ListChangeListener<Transfer> uploadsChanged = change -> renderUploads();
    // Step 9 extension: decoded previews of image attachments (the newest 60), and big images the user asked for.
    private final java.util.Map<Long, javafx.scene.image.Image> thumbnails = new java.util.LinkedHashMap<>(32, 0.75f, true) {
        /** Evicts the eldest preview when the cache grows beyond 60 images. */
        @Override protected boolean removeEldestEntry(java.util.Map.Entry<Long, javafx.scene.image.Image> eldest) { return size() > 60; }
    };
    private final java.util.Set<Long> previewWanted = new java.util.HashSet<>();

    /** Decodes file in the background for preview id at up to 640 by 520 pixels without upscaling, then refreshes
     * the list layout. */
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

    /** Extracts the underlying cause of a completion error when available. */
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
    private final ObservableList<ChatLine> emptyMessages = FXCollections.observableArrayList();
    private ChatListSkin chatSkin;
    private boolean tailQueued;
    private long tailGeneration;

    /** Stores the account manager used by the main window. */
    public MainController(AccountManager accounts) {
        this.accounts = accounts;
    }

    /** Wires the injected JavaFX controls, listeners and window actions after FXML loading. */
    @FXML
    private void initialize() {
        brand.setGraphic(Leafgram.logo(36));
        palette.attach(emojiButton,messageInput);
        pinBar.managedProperty().bind(pinBar.visibleProperty());
        pinClose.setTooltip(new Tooltip("Unpin message"));
        pinDelay.setOnFinished(e -> loadPin());
        retryButton.managedProperty().bind(retryButton.visibleProperty());
        endpointLabel.setText("Server: " + accounts.endpoint());
        callWindows=new CallWindows(accounts.host(),()->accountList.getScene()==null?null:accountList.getScene().getWindow());
        accounts.setCallHandler(callWindows::event);
        activityClock.setCycleCount(Animation.INDEFINITE);activityClock.play();
        activityLabel.visibleProperty().bind(activityLabel.textProperty().isNotEmpty());activityLabel.managedProperty().bind(activityLabel.visibleProperty());
        mentionDelay.setOnFinished(e->suggestMentions());
        recordingClock.setCycleCount(Animation.INDEFINITE);
        attachButton.setTooltip(new Tooltip("Send a file (up to the server's size limit)"));
        recordButton.setTooltip(new Tooltip("Record a voice message; press again to send it"));
        discardButton.setVisible(false); discardButton.managedProperty().bind(discardButton.visibleProperty());
        transfersBox.managedProperty().bind(transfersBox.visibleProperty());
        accountList.setItems(accounts.accounts());
        accountList.setCellFactory(list -> new AccountCell());
        initPresence();
        messagesList.setCellFactory(list -> new MessageCell());
        chatSkin = new ChatListSkin(messagesList);
        messagesList.setSkin(chatSkin);
        messagesList.widthProperty().addListener((obs, old, width) -> {
            if (chatSkin.atEnd()) scrollToEnd();
        });
        messagesList.heightProperty().addListener((obs, old, height) -> {
            if (chatSkin.atEnd()) scrollToEnd();
        });
        messagesList.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);
        var menu = new ContextMenu();
        var quote = new MenuItem("Quote selected");
        var forward = new MenuItem("Forward");
        var details = new MenuItem("Message details");
        var retry = new MenuItem("Retry sending");
        var edit = new MenuItem("Edit message");var react=new MenuItem("Add reaction");var unreact=new MenuItem("Remove reaction");
        var pin=new MenuItem("Pin / unpin message");var pinned=new MenuItem("Show pinned message");
        for (var item : List.of(quote, forward, details, retry,edit,react,unreact,pin,pinned)) item.setOnAction(e -> messageAction(item.getText()));
        var hide = new MenuItem("Delete for me"); hide.setOnAction(e -> deleteSelectedMessage(false));
        var delete = new MenuItem("Delete for everyone"); delete.setOnAction(e -> deleteSelectedMessage(true));
        hide.getStyleClass().add("danger-menu-item"); delete.getStyleClass().add("danger-menu-item");
        menu.getItems().setAll(quote, forward,edit,react,unreact,pin,pinned,new SeparatorMenuItem(), details, retry, new SeparatorMenuItem(), hide, delete);
        menu.setOnShowing(e -> {
            ConversationActions.styleMenu(menu);
            var line = messagesList.getSelectionModel().getSelectedItem();
            boolean online = active != null && active.online() && active.realAccount();
            boolean available = online && line != null && line.stored() && line.kind() != ChatLine.Kind.SYSTEM;
            quote.setDisable(!available); forward.setDisable(!available); details.setDisable(!available);
            edit.setDisable(!available || line.kind()!=ChatLine.Kind.OWN || line.hasAttachment());
            react.setDisable(!available);unreact.setDisable(!available);pin.setDisable(!available);pinned.setDisable(!online||active.chatId(active.current())==0);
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
        messageInput.textProperty().addListener((o,old,value)->{
            if(!openingRecorder&&recorder==null&&active!=null&&active.online()&&active.realAccount()){
                long now=System.nanoTime();if(!value.isBlank()&&now-typingAt>2_000_000_000L){typingAt=now;active.signalActivity(active.current(),"TYPING");}
                else if(value.isBlank()&&!old.isBlank()){stopTyping();}
            }
            mentionDelay.playFromStart();if(!value.contains("@"))mentionSuggestions.hide();
        });

        accountList.getSelectionModel().selectedItemProperty().addListener((observable, previous, selected) -> show(selected));
        // "To:" also picks the conversation on screen: "Everyone (general)" or the private chat with that user.
        recipientChoice.getSelectionModel().selectedItemProperty().addListener((observable, previous, selected) -> {
            if (!switching && active != null && selected != null) {
                if (!java.util.Objects.equals(active.current(),selected)) { cancelVoiceForNavigation(); stopTyping(); }
                mentionSuggestions.hide();mentionDelay.stop();typingAt=0;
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
        if (active != next) { cancelVoiceForNavigation(); stopTyping(); }
        mentionSuggestions.hide();mentionDelay.stop();typingAt=0;
        if (active != null) {
            active.setVisible(false);
            active.stateProperty().removeListener(stateChanged);
            active.pinVersionProperty().removeListener(pinChanged);
            active.retryVersionProperty().removeListener(retryChanged);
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
        palette.reset();
        active = next;
        messageInput.clear();
        if (next != null) {
            next.setVisible(true);
            activeAccountLabel.setText(next.name());
            statusLabel.textProperty().bind(next.statusProperty());

            next.stateProperty().addListener(stateChanged);
            next.pinVersionProperty().addListener(pinChanged);
            next.retryVersionProperty().addListener(retryChanged);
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
        if ((recorder != null && !recordingMatches(recordingAccount,recordingChat))
                || (openingAccount != null && !recordingMatches(openingAccount,openingChat))) cancelVoiceForNavigation();
        var next = active == null || !active.online() || active.current() == null ? null : active.conversation(active.current());
        // CHAT_LIST refreshes may reselect the same conversation. Keep its flow, selection and position.
        if (next != shown || messagesList.getItems() != (next == null ? emptyMessages : next)) {
            palette.hide();
            cancelTailScroll();
            if (shown != null) shown.removeListener(linesChanged);
            shown = next;
            messagesList.getSelectionModel().clearSelection();
            messagesList.setItems(shown == null ? emptyMessages : shown);
            if (shown != null) {
                shown.addListener(linesChanged);
                scrollToEnd();
            }
        }
        queuePin();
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

    /** Connects the selected account, requesting a password for a registered username. */
    @FXML
    private void connect() {
        if (active == null) return;
        if (active.realAccount()) {
            AuthDialog.login(accountList.getScene().getWindow(), active.name(), true)
                    .ifPresent(credentials -> submitCredentials(credentials, false, true));
        } else active.connect();
    }

    /** Opens the flow for adding an existing account to this window. */
    @FXML private void addAccount() { accountDialog(false); }
    /** Opens the new account registration flow. */
    @FXML private void registerAccount() { accountDialog(true); }
    /** Checks the selected account's state before removing it from this window. */
    @FXML private void removeAccount() {
        if (active == null) return;
        if (active.stateProperty().get() == State.CONNECTING || active.online()) {
            showAccountError("Log out before forgetting this account.");
            return;
        }
        if (accounts.real()) SavedAccounts.remember(active.name(),false);
        accounts.remove(active);
        if (accounts.accounts().isEmpty()) show(null);
        else accountList.getSelectionModel().selectFirst();
    }

    /** Chooses the demo or real account dialog and switches to registration when requested. */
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

    /** Submits credentials for login or registration and keeps the username fixed when requested. */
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
                else if (accounts.accounts().contains(account)) SavedAccounts.remember(account.name(),true);
            });
            handedOff = true;
        } catch (IllegalArgumentException invalid) { showAccountError(invalid.getMessage()); }
        finally { if (!handedOff) java.util.Arrays.fill(credentials.password(), (byte) 0); }
    }

    /** Reopens login or registration with the failure and name lock. Removes the account if this attempt added it. */
    private void signInFailed(AccountContext account, boolean known, boolean register, boolean fixedName, Throwable failure) {
        if (account.online()) return;   // signed in; only loading the lists after it failed
        String reason = loginReason(failure,register);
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

    /** Maps a login failure to feedback appropriate for sign-in or registration. */
    static String loginReason(Throwable failure,boolean register) {
        Throwable cause=unwrap(failure);
        if(cause instanceof labnet.client.ChatService.ServerError server) return switch(server.code()){
            case "NAME_IN_USE" -> register ? "That username is already registered. Choose another or use Login."
                    : "This account is already signed in elsewhere. Log out there or check the server’s multi-device setting.";
            case "AUTH_LIMIT" -> "Too many attempts. Wait a little before trying again.";
            case "AUTH_FAILED" -> "Incorrect username or password. Check the spelling and Caps Lock.";
            default -> UiText.describe(cause);
        };
        if(cause instanceof java.net.ConnectException) return "Cannot reach the server. Check that it is running and try again.";
        return UiText.describe(cause);
    }

    /** Shows message in the account error dialog. */
    private void showAccountError(String message) {
        var alert = new Alert(Alert.AlertType.NONE);

        alert.initOwner(accountList.getScene().getWindow());
        alert.setTitle("Leafgram");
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

    /** Stops active media and disconnects the selected account. */
    @FXML
    private void disconnect() {
        if (active != null) { cancelVoiceForNavigation(); stopTyping(); active.disconnect(); }
    }

    /** Refreshes available recipients when the selected account is online. */
    @FXML
    private void refreshUsers() {
        if (active != null && active.online()) active.refreshUsers();
    }

    /** Sends the composed message to the selected chat when posting is allowed. */
    @FXML
    private void send() {
        if (active == null || !active.canSend(active.current())) return;
        String text = messageInput.getText();
        if (text == null || text.isBlank()) return;
        if (active.realAccount() && labnet.Frame.bytes(text.strip()).length>4096) {
            active.notice("Message exceeds 4096 UTF-8 bytes. Shorten it before sending.");return;
        }
        if(active.outboxFull()){active.notice("Outbox is full — retry saved messages first.");return;}
        scrollToEnd();
        active.send(active.current(), text.strip());
        messageInput.clear();
        messageInput.requestFocus();
    }

    // ---------------------------------------------------------------- Step 9: files and voice messages

    /** Prompts for an attachment and starts an upload for the current conversation. */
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

    /** Starts or finishes voice capture for the selected account and conversation. */
    @FXML private void recordVoice() {
        if(recorder!=null){finishRecording(!recordingMatches(recordingAccount,recordingChat));return;}
        if(openingRecorder||active==null||!active.filesSupported()||!active.canSend(active.current()))return;
        stopTyping();var account=active;String chat=account.current();long epoch=++recordingEpoch;
        openingAccount=account;openingChat=chat;openingRecorder=true;updateControls();
        Thread.ofVirtual().name("open-voice-recorder").start(()->{
            try{var opened=VoiceRecorder.start();javafx.application.Platform.runLater(()->{
                openingAccount=null;openingChat=null;
                if(epoch!=recordingEpoch||!recordingMatches(account,chat)){
                    opened.discardAndRelease().whenComplete((v,e)->javafx.application.Platform.runLater(()->{openingRecorder=false;updateControls();}));return;
                }
                openingRecorder=false;recorder=opened;player.stop();recordingAccount=account;recordingChat=chat;recordingAt=0;recordingClock.play();recordingTick();updateControls();
            });}catch(Exception failure){javafx.application.Platform.runLater(()->{openingAccount=null;openingChat=null;openingRecorder=false;updateControls();if(epoch==recordingEpoch&&recordingMatches(account,chat))ConversationActions.error("No microphone","Cannot open microphone: "+failure.getClass().getSimpleName());});}
        });
    }

    /** Checks that the recording still belongs to the active account and chat. */
    private boolean recordingMatches(AccountContext account,String chat) {
        return !controllerClosed && account!=null && active==account && account.online() && account.canSend(chat) && java.util.Objects.equals(chat,account.current());
    }
    /** Clears the typing indicator and signals the active conversation when needed. */
    private void stopTyping(){if(typingAt!=0&&active!=null)active.signalActivity(active.current(),"STOP");typingAt=0;}
    /** Invalidates pending microphone startup and cancels capture on navigation. */
    private void cancelVoiceForNavigation(){
        recordingEpoch++;openingAccount=null;openingChat=null;
        if(recorder!=null)finishRecording(true);
    }

    /** Finishes any active voice capture without sending it. */
    @FXML private void discardVoice() { if (recorder != null) finishRecording(true); }

    /** Updates recording progress and stops capture when the target changes or a limit is reached. */
    private void recordingTick() {
        if (recorder == null) return;
        if (!recordingMatches(recordingAccount,recordingChat)) { finishRecording(true); return; }
        if (recorder.finished()) { finishRecording(false); return; }   // the 10-minute limit
        recordButton.setText("■ Send " + UiText.duration(recorder.elapsedMillis()));
        long now=System.nanoTime();if(recordingAccount!=null&&now-recordingAt>2_000_000_000L){recordingAt=now;recordingAccount.signalActivity(recordingChat,"RECORDING");}
    }

    /** Stops the current capture and either discards it or prepares the voice message for sending. */
    private void finishRecording(boolean discard) {
        var stopped = recorder;
        var account = recordingAccount;
        String chat = recordingChat;
        recorder = null; recordingAccount=null; recordingChat=null; recordingAt=0;
        if(account!=null)account.signalActivity(chat,"STOP");
        recordingClock.stop();
        recordButton.setText("Record voice");
        updateControls();
        openingRecorder=true;updateControls();
        if (discard) {
            stopped.discardAndRelease().whenComplete((v,e)->javafx.application.Platform.runLater(()->{openingRecorder=false;updateControls();}));
            account.notice("Recording discarded"); return;
        }
        stopped.stop(AccountContext.recordings()).whenComplete((file, error) -> javafx.application.Platform.runLater(() -> {
            openingRecorder=false;updateControls();
            if (error != null) ConversationActions.error("Recording not saved", "The recording could not be saved: " + UiText.describe(error));
            else if (file == null) account.notice("The recording was too short");
            else if(!controllerClosed && account.online() && account.canSend(chat)) account.sendFile(chat, file, true);
            else if(file!=null) try{java.nio.file.Files.deleteIfExists(file);}catch(java.io.IOException ignored){}
        }));
    }

    /** Running and failed uploads of the active account, above the message box. */
    private void renderUploads() {
        transfersBox.getChildren().clear();
        if (active != null) for (Transfer transfer : active.uploads()) transfersBox.getChildren().add(uploadRow(active, transfer));
        transfersBox.setVisible(!transfersBox.getChildren().isEmpty());
    }

    /** Builds a progress row with actions for the account's outgoing transfer. */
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
        pinRequest++;pinDelay.stop();palette.reset();playbackRequest++;
        controllerClosed=true;activityClock.stop();mentionDelay.stop();mentionSuggestions.hide();if(callWindows!=null)callWindows.close();
        idleClock.stop();
        if (alerts != null) alerts.close();   // removes the Windows tray icon
        recordingClock.stop();
        cancelVoiceForNavigation();
        player.close();
    }

    // ---------------------------------------------------------------- Step 10: presence, notifications, settings

    /** Configures the presence indicator and its status controls. */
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

    /** Returns the window stage associated with the message list when available. */
    private javafx.stage.Stage stage() {
        var scene = messagesList.getScene();
        return scene != null && scene.getWindow() instanceof javafx.stage.Stage stage ? stage : null;
    }

    /** Opens status choices for the connected registered account. */
    @FXML private void presenceMenu() {
        if (active == null || !active.online() || !active.realAccount()) return;
        presenceMenu.show(presenceButton, javafx.geometry.Side.BOTTOM, 0, 4);
    }

    /** Opens the active account's preferences in the current window. */
    @FXML private void settings() {
        if (active != null && active.online() && active.realAccount()) AccountDialogs.settings(active, accountList.getScene().getWindow());
    }

    /** Opens stored notifications for the active account. */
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

    /** Reflects the active account's availability and status in the presence button. */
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

    /** Updates the notification button using the active account's unread count. */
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

    /** Applies the active font preference to the current scene. */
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

    /** Computes time since the last input and updates idle presence. */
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

        /** Configures the layout and style of a reusable conversation cell. */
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

        /** Renders the chat at key or clears the cell when empty. */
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

    /** Opens contact management for the active registered account. */
    @FXML private void manage() {
        if(active!=null && active.online() && active.realAccount()) ConversationActions.contacts(active, accountList.getScene().getWindow());
    }
    /** Opens username search for the connected account. */
    @FXML private void findPeople() { if (active != null && active.online()) ConversationActions.find(active, accountList.getScene().getWindow()); }
    /** Opens group management for the connected account. */
    @FXML private void groups() { if (active != null && active.online()) ConversationActions.groups(active, accountList.getScene().getWindow()); }
    /** Opens the active user's own profile for editing. */
    @FXML private void profile() { if (active != null && active.online()) ConversationActions.profile(active, accountList.getScene().getWindow(), active.name(), true); }
    @FXML private Label brand;
    @FXML private HBox pinBar;
    @FXML private Button emojiButton, pinJump, pinClose, retryButton;
    private final EmojiPalette palette=new EmojiPalette();
    private final javafx.animation.PauseTransition pinDelay=new javafx.animation.PauseTransition(Duration.millis(100));
    private long pinRequest, pinnedId, pinnedChat, playbackRequest;
    private AccountContext pinOwner;
    private final InvalidationListener pinChanged=v -> queuePin();
    private final InvalidationListener retryChanged=v -> updateControls();

    /** Schedules a pin refresh and invalidates requests for the previous conversation. */
    private void queuePin() {
        pinRequest++;
        pinDelay.stop();
        long chat = active==null || !active.online() || !active.realAccount() ? 0 : active.chatId(active.current());
        if (pinOwner!=active || pinnedChat!=chat || chat==0) {
            pinnedId=0; pinBar.setVisible(false); pinJump.setText(""); pinJump.setGraphic(null); pinJump.setTooltip(null);
            pinnedChat=chat; pinOwner=active;
        }
        if (chat>0 && !controllerClosed) pinDelay.playFromStart();
    }

    /** Loads the pinned message and ignores replies for an outdated account or request. */
    private void loadPin() {
        var account=active;
        long chat=pinnedChat, version=pinRequest;
        if(chat<=0 || account==null || !account.online() || !account.recipients().contains("#"+chat)) return;
        account.operation(JsonCodec.object("CHAT_PINNED").put("chatId",chat)).whenComplete((reply,error)->{
            if(controllerClosed || version!=pinRequest || account!=active || !account.online() ||
                    chat!=account.chatId(account.current())) return;
            if(error!=null || !reply.hasNonNull("message")) {
                pinnedId=0; pinBar.setVisible(false); pinJump.setText(""); pinJump.setGraphic(null); pinJump.setTooltip(null);
                if(error!=null) account.notice("Pinned message unavailable • "+UiText.describe(error));
                return;
            }
            try {
                var m=JsonCodec.read(reply.get("message"),labnet.protocol.ChatMessage.class);
                if(m.chatId()!=chat) throw new java.io.IOException();
                var f=m.attachment();
                String preview=f==null?m.content():f.voice()?"Voice message · "+UiText.duration(f.durationMs()):f.fileName();
                preview=preview.replaceAll("\\s+"," ").strip();
                if(preview.codePointCount(0,preview.length())>110)preview=preview.substring(0,preview.offsetByCodePoints(0,110))+"…";
                pinnedId=m.messageId();
                String text="Pinned  ·  "+m.sender()+"   "+preview;
                pinJump.setText(text);pinJump.setTooltip(new Tooltip(text));
                pinJump.setAccessibleText(text);
                var inline=new javafx.scene.text.TextFlow();
                var plain=new Label();
                EmojiPalette.render(plain,inline,text);
                boolean rich=inline.isVisible();
                if (rich) {
                    var clip=new javafx.scene.shape.Rectangle();
                    clip.widthProperty().bind(pinJump.widthProperty().subtract(24));
                    clip.setHeight(24);
                    inline.setClip(clip);
                    inline.setMaxHeight(24); inline.setPrefHeight(24); inline.setMinHeight(24);
                    inline.setMouseTransparent(true);
                }
                pinJump.setContentDisplay(rich?ContentDisplay.GRAPHIC_ONLY:ContentDisplay.TEXT_ONLY);
                pinJump.setGraphic(rich?inline:null);
                pinBar.setVisible(true);
                pinClose.setDisable(!account.canSend(account.current()));
            } catch(java.io.IOException invalid) {
                pinnedId=0;pinBar.setVisible(false);account.notice("Invalid pinned message.");
            }
        });
    }

    /** Locates the current pinned message in the conversation or its history. */
    @FXML private void jumpToPin() {
        if(pinnedId<=0 || shown==null || active!=pinOwner || pinnedChat!=active.chatId(active.current())) return;
        for(int i=0;i<shown.size();i++) if(shown.get(i).messageId()==pinnedId) {
            cancelTailScroll();
            messagesList.getSelectionModel().clearAndSelect(i);messagesList.scrollTo(i);messagesList.requestFocus();
            return;
        }
        // Server pagination is exclusive. Start at id + 1 to include the original and its context.
        openHistory(pinnedId);
    }
    /** Starts confirmation for removing the active chat's pin. */
    @FXML private void removePin(){confirmUnpin(active,pinnedId);}
    /** Confirms removal of message id only if account is still active. */
    private void confirmUnpin(AccountContext account,long id) {
        if(id<=0 || account==null || active!=account) return;
        long chat=account.chatId(account.current());
        if(ConversationActions.confirm(stage(),"Unpin message?","This removes the pin for everyone in this conversation. The message stays in the chat.","Unpin")
                && active==account && chat==account.chatId(account.current()))
            enhanceMessage(account,JsonCodec.object("MESSAGE_PIN").put("messageId",id).put("active",false));
    }
    /** Opens the action for retrying saved outgoing messages. */
    @FXML private void retrySending(){messageAction("Retry sending");}
    /** Shows delivery states and the active account's latest send progress. */
    @FXML private void messageStates(){ConversationActions.states(stage(),active);}
    /** Opens the current conversation's history without targeting a message. */
    @FXML private void history(){openHistory(0);}
    /** Opens history for the active chat and optionally positions it at focusId. */
    private void openHistory(long focusId){
        if(active==null || !active.online()) return;
        playbackRequest++; player.stop();
        ConversationActions.history(active,stage(),()->new MessageCell(true),focusId,()->{
            playbackRequest++; player.stop(); messagesList.refresh();
        });
    }

    /** Starts an audio call for the active account. */
    @FXML private void audioCall(){if(active!=null)callWindows.start(active,"AUDIO");}
    /** Starts a video call for the active account. */
    @FXML private void videoCall(){if(active!=null)callWindows.start(active,"VIDEO");}
    /** Looks up mention candidates for the current input and conversation. */
    private void suggestMentions(){
        if(active==null||!active.online()||!active.realAccount()||!messageInput.isFocused()||!active.canSend(active.current())){mentionSuggestions.hide();return;}
        var account=active;String chat=account.current(),value=messageInput.getText();int caret=messageInput.getCaretPosition();
        var matcher=java.util.regex.Pattern.compile("(?:^|\\s)@([A-Za-z0-9_-]{0,24})$").matcher(value.substring(0,caret));
        if(!matcher.find()||account.chatId(chat)<=0){mentionSuggestions.hide();return;}
        String prefix=matcher.group(1);int start=caret-prefix.length()-1;
        account.operation(JsonCodec.object("MENTION_SUGGEST").put("chatId",account.chatId(chat)).put("prefix",prefix)).whenComplete((reply,error)->{
            if(error!=null||active!=account||!java.util.Objects.equals(chat,account.current())||!value.equals(messageInput.getText())||caret!=messageInput.getCaretPosition()||!messageInput.isFocused())return;
            mentionSuggestions.getItems().clear();for(var item:reply.path("items")){String name=item.path("username").asText();var choice=new MenuItem("@"+name);choice.setOnAction(e->{if(active==account&&value.equals(messageInput.getText()))messageInput.replaceText(start,caret,"@"+name+" ");messageInput.requestFocus();});mentionSuggestions.getItems().add(choice);}
            if(mentionSuggestions.getItems().isEmpty())mentionSuggestions.hide();else if(!mentionSuggestions.isShowing())mentionSuggestions.show(messageInput,javafx.geometry.Side.TOP,0,0);
        });
    }
    /** Loads group members so the user can insert a mention. */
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
    /** Dispatches the chosen message action for the connected account. */
    private void messageAction(String action) {
        if(active==null || !active.realAccount() || !active.online()) return;
        var account=active;
        var selected=messagesList.getSelectionModel().getSelectedItem();
        if(action.equals("Retry sending")) {
            var ids=new java.util.ArrayList<>(account.failedMessages().keySet());
            if(ids.isEmpty()) return;
            ConversationActions.selectOption(messagesList.getScene().getWindow(), "Retry sending", "Review the conversation and delivery status. Retry preserves the original client ID.", "Retry", ids, account::describeRetry).ifPresent(account::retry); return;
        }
        if(action.equals("Show pinned message")){
            if(pinnedId>0) {jumpToPin();return;}
            long chat=account.chatId(account.current());if(chat<=0)return;
            account.operation(JsonCodec.object("CHAT_PINNED").put("chatId",chat)).whenComplete((r,error)->{
                if(error!=null){ConversationActions.error(error);return;}if(active!=account || chat!=account.chatId(account.current()))return;
                var m=r.path("message");var alert=new Alert(Alert.AlertType.INFORMATION,m.isMissingNode()?"No visible pinned message.":m.path("sender").asText()+": "+m.path("content").asText());
                alert.initOwner(messagesList.getScene().getWindow());alert.setHeaderText("Pinned message");alert.show();
            });return;
        }
        if(selected==null || !selected.stored()) return;
        switch(action) {
            case "Edit message" -> {
                if(selected.kind()!=ChatLine.Kind.OWN||selected.hasAttachment())return;
                ConversationActions.edit(stage(),selected.body()).filter(v->!v.isBlank()).ifPresent(v->enhanceMessage(account,JsonCodec.object("MESSAGE_EDIT").put("messageId",selected.messageId()).put("revision",selected.revision()).put("content",v)));
            }
            case "Add reaction", "Remove reaction" -> ConversationActions.reaction(stage(),action)
                    .ifPresent(v->enhanceMessage(account,JsonCodec.object("MESSAGE_REACTION").put("messageId",selected.messageId()).put("emoji",v).put("active",action.equals("Add reaction"))));
            case "Pin / unpin message" -> {
                if(selected.pinned()) confirmUnpin(account,selected.messageId());
                else enhanceMessage(account,JsonCodec.object("MESSAGE_PIN").put("messageId",selected.messageId()).put("active",true));
            }
            case "Message details" -> ConversationActions.show(account,JsonCodec.object("MESSAGE_DETAILS").put("messageId",selected.messageId()));
            case "Quote selected" -> account.quote(messagesList.getSelectionModel().getSelectedItems().stream().filter(ChatLine::stored).map(ChatLine::messageId).limit(5).toList());
            case "Forward" -> {
                var messageIds=messagesList.getSelectionModel().getSelectedItems().stream()
                        .filter(ChatLine::stored).map(ChatLine::messageId).distinct().toList();
                if(messageIds.isEmpty()) return;
                var destinations=account.recipients().stream().filter(k->account.chatId(k)>0).toList();
                if(destinations.isEmpty()) return;
                var choices=new java.util.LinkedHashMap<String,String>();
                for(String key:destinations) { String title=account.title(key); while(choices.containsKey(title))title+=" •"; choices.put(title,key); }
                ConversationActions.selectOptions(messagesList.getScene().getWindow(), "Forward messages", "Forward " + messageIds.size() + " selected message(s). Select one or more destination conversations.", "Forward", List.copyOf(choices.keySet()), label -> label)
                        .ifPresent(labels -> { if(active==account && account.online()) account.forwardMany(messageIds, labels.stream().map(choices::get).toList()); });
            }
        }
    }
    /** Submits a message change request only while account remains active and online. */
    private void enhanceMessage(AccountContext account,com.fasterxml.jackson.databind.node.ObjectNode request){
        if(active!=account||!account.online())return;
        account.operation(request).whenComplete((r,error)->{if(error!=null){
            if (unwrap(error) instanceof labnet.client.ChatService.ServerError se && "EDIT_CONFLICT".equals(se.code()))
                ConversationActions.error("Message changed","Open the latest version and try your edit again.");
            else ConversationActions.error(error);
        } else {account.notice("Message updated");if(active==account)queuePin();}});
    }
    /** Deletes the selected message locally for the account or for everyone after confirmation. */
    private void deleteSelectedMessage(boolean everyone) {
        var account=active;var line=messagesList.getSelectionModel().getSelectedItem();
        if(account==null||!account.online()||!account.realAccount()||line==null||!line.stored()||line.kind()==ChatLine.Kind.SYSTEM||(everyone&&line.kind()!=ChatLine.Kind.OWN))return;
        if(ConversationActions.confirm(messagesList.getScene().getWindow(),"Delete message?",everyone?"This removes your selected message for everyone in the conversation.":"This hides the selected message only for you. Other participants keep their copy.","Delete"))account.deleteMessage(line.messageId(),everyone);
    }
    /** Enables window actions according to connection, recipient and transfer state. */
    private void updateControls() {
        State state = active == null ? State.DISCONNECTED : active.stateProperty().get();
        boolean online = state == State.ONLINE;
        connectButton.setDisable(active == null || online || state == State.CONNECTING);
        disconnectButton.setDisable(active == null || !(online || state == State.CONNECTING));
        refreshButton.setDisable(!online);
        manageButton.setDisable(!online || !active.realAccount());
        boolean real = online && active.realAccount();
        int retries=real?active.retryCount():0;
        retryButton.setVisible(retries>0);
        retryButton.setText("Retry sending ("+retries+")");
        historyButton.setDisable(!real || active.chatId(active.current())==0);
        boolean canCall=real&&active.callsSupported()&&active.chatId(active.current())>0&&active.canSend(active.current());
        audioCallButton.setDisable(!canCall);videoCallButton.setDisable(!canCall);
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
        recordButton.setDisable(openingRecorder || (recorder == null && !files));
        discardButton.setVisible(recorder != null);
        int pending = active == null ? 0 : active.pendingProperty().get();
        pendingLabel.setText(pending > 0 ? "Sending… (" + pending + ")" : "");
        connectionStateLabel.setText(UiText.state(state));
        connectionStateLabel.getStyleClass().setAll("label", "state-badge", styleOf(state));
    }

    /** Refreshes recipient choices while preserving the current selection when possible. */
    private void keepRecipient() {
        switching = true;
        try {
            var recipients = active == null ? List.<String>of() : active.recipients();
            if (!recipientChoice.getItems().equals(recipients)) recipientChoice.getItems().setAll(recipients);
            if (active != null && !active.recipients().isEmpty()) {
                String wanted = active.current();
                if (!active.recipients().contains(wanted)) wanted = active.recipients().getFirst();
                if (!java.util.Objects.equals(recipientChoice.getSelectionModel().getSelectedItem(), wanted))
                    recipientChoice.getSelectionModel().select(wanted);
                if (!java.util.Objects.equals(active.current(), wanted) || shown != active.conversation(wanted)) active.select(wanted);
            } else recipientChoice.getSelectionModel().clearSelection();
        } finally { switching = false; }
        recipientChoice.refresh();
        showConversation(); updateControls();
    }

    /** Invalidates a pending scroll so it cannot move a newly selected chat. */
    private void cancelTailScroll() {
        tailGeneration++;
        tailQueued = false;
    }

    /** Schedules a single scroll to the latest message after layout. */
    private void scrollToEnd() {
        if (tailQueued || shown == null || controllerClosed) return;
        tailQueued = true;
        var target = shown;
        long generation = tailGeneration;
        javafx.application.Platform.runLater(() -> {
            if (generation != tailGeneration) return;
            tailQueued = false;
            if (controllerClosed || target != shown || target.isEmpty()) return;
            messagesList.applyCss();
            messagesList.layout();
            chatSkin.toEnd();
        });
    }

    /** Maps the connection state to its lowercase CSS class. */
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

        /** Creates the account row with name, connection status and unread badge. */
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

        /** Unbinds the previous account before showing item or clearing an empty cell. */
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

        /** Refreshes the bound account's name, avatar and status indicators. */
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
        private final javafx.scene.layout.FlowPane meta = new javafx.scene.layout.FlowPane(8,3,time,receipt);
        private final javafx.scene.layout.FlowPane reactions = new javafx.scene.layout.FlowPane(5,4);
        private final javafx.scene.text.TextFlow rich=new javafx.scene.text.TextFlow();
        private final boolean history;
        private final javafx.beans.property.DoubleProperty layoutWidth = new javafx.beans.property.SimpleDoubleProperty(420);
        private final Button openFile=new Button("Open");
        // Step 9: file card (type badge, name, size, download) and voice card (play, position, time)
        private final Label fileBadge = new Label(), fileName = new Label(), fileMeta = new Label();
        private final ProgressBar fileProgress = new ProgressBar();
        private final Button fileAction = new Button();
        private final HBox fileCard;
        private final Button playButton = new Button();
        private final javafx.scene.shape.SVGPath playSymbol = new javafx.scene.shape.SVGPath();
        private final Button voiceSave = new Button("Download");
        private final ProgressBar voiceProgress = new ProgressBar(0);
        private final Label voiceTime = new Label();
        private final javafx.scene.canvas.Canvas wave=new javafx.scene.canvas.Canvas(145,26);
        private final ComboBox<String> voiceSpeed=new ComboBox<>();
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

        private final InvalidationListener playbackChanged = observable -> {
            if(line!=null && line.hasAttachment() && line.attachment().voice()) drawAttachment();
        };
        private final javafx.beans.WeakInvalidationListener weakAttachment=new javafx.beans.WeakInvalidationListener(attachmentChanged);
        /** Creates a message cell for the live conversation. */
        MessageCell() { this(false); }
        /** Configures message and attachment actions, adapting controls for history mode. */
        MessageCell(boolean history) {
            this.history=history;
            openFile.getStyleClass().add("file-action");
            openFile.setOnAction(e -> openDocument());
            fileBadge.getStyleClass().add("file-badge");
            fileName.getStyleClass().add("file-name");
            fileName.setWrapText(true);
            fileMeta.getStyleClass().add("file-meta");
            fileProgress.setMaxWidth(Double.MAX_VALUE);
            fileAction.getStyleClass().add("file-action");
            fileAction.setOnAction(e -> fileAction());
            var fileText = new VBox(3, fileName, fileMeta, fileProgress);
            HBox.setHgrow(fileText, Priority.ALWAYS);
            var fileButtons=new VBox(5,openFile,fileAction);
            fileText.setMinWidth(0);
            fileCard = new HBox(10, fileBadge, fileText, fileButtons);
            fileCard.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
            fileCard.getStyleClass().add("file-card");
            playButton.getStyleClass().add("voice-play");
            playSymbol.setFill(javafx.scene.paint.Color.WHITE);
            playSymbol.setMouseTransparent(true);
            playButton.setGraphic(playSymbol);
            playButton.setOnAction(e -> play());
            voiceProgress.setMaxWidth(Double.MAX_VALUE);
            voiceProgress.getStyleClass().add("voice-progress");
            voiceProgress.setOnMousePressed(e -> seekVoice(e.getX(), voiceProgress.getWidth()));
            voiceProgress.setOnMouseDragged(e -> seekVoice(e.getX(), voiceProgress.getWidth()));
            wave.setOnMousePressed(e -> seekVoice(e.getX(), wave.getWidth()));
            wave.setOnMouseDragged(e -> seekVoice(e.getX(), wave.getWidth()));
            voiceTime.getStyleClass().add("file-meta");
            voiceSpeed.getItems().setAll("0.75×","1×","1.25×","1.5×","2×");voiceSpeed.setValue("1×");
            voiceSpeed.setOnAction(e->{if(line!=null&&line.hasAttachment()&&player.currentProperty().get()==line.attachment().attachmentId())player.changeSpeed(playbackRate());});
            var voiceText = new VBox(4,wave,voiceProgress,voiceTime);
            voiceText.setMinWidth(52);
            // The waveform participates in the layout; deriving its width from its own parent caused extra layout passes.
            wave.widthProperty().bind(javafx.beans.binding.Bindings.max(48,
                    javafx.beans.binding.Bindings.min(145, layoutWidth.multiply(.83).subtract(250))));
            wave.widthProperty().addListener(playbackChanged);
            HBox.setHgrow(voiceText, Priority.ALWAYS);
            voiceSave.getStyleClass().add("file-action");
            voiceSave.setOnAction(e -> fileAction());
            voiceCard = new HBox(10, playButton, voiceText,voiceSpeed, voiceSave);
            voiceCard.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
            voiceCard.getStyleClass().add("voice-card");
            preview.setPreserveRatio(true);
            preview.setSmooth(true);
            preview.fitWidthProperty().bind(javafx.beans.binding.Bindings.min(pictureWidth, javafx.beans.binding.Bindings.max(80.0,
                    javafx.beans.binding.Bindings.min(320.0, layoutWidth.multiply(0.72).subtract(50)))));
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
            for (var property : List.of(player.currentProperty(), player.playingProperty(), player.positionProperty(), player.elapsedMillisProperty(),player.waveformProperty(), player.readyProperty(), player.playbackSpeedProperty()))
                property.addListener(new javafx.beans.WeakInvalidationListener(playbackChanged));
            row.getStyleClass().add("bubble-row");
            listViewProperty().addListener((obs, old, list) -> {
                layoutWidth.unbind();
                if (list != null) layoutWidth.bind(javafx.beans.binding.Bindings.max(140, list.widthProperty().subtract(history ? 54 : 70)));
            });
            row.prefWidthProperty().bind(layoutWidth);
            row.minWidthProperty().bind(layoutWidth);
            row.maxWidthProperty().bind(layoutWidth);
            setMinWidth(0);
            prefWidthProperty().bind(layoutWidth.add(18));
            maxWidthProperty().bind(prefWidthProperty());
            author.getStyleClass().add("bubble-author");
            content.getStyleClass().add("bubble-content");
            content.setWrapText(true);
            content.setMinWidth(0);
            author.setWrapText(true);
            time.getStyleClass().add("bubble-time");
            receipt.getStyleClass().add("bubble-receipt");
            meta.setAlignment(javafx.geometry.Pos.CENTER_RIGHT);
            meta.prefWrapLengthProperty().bind(bubble.prefWidthProperty().subtract(28));
            reactions.prefWrapLengthProperty().bind(bubble.prefWidthProperty().subtract(28));
            bubble.getChildren().addAll(author, references, content, rich, previewBox, fileCard, voiceCard, reactions, meta);
            bubble.setMinWidth(0);
            bubble.setMinHeight(Region.USE_PREF_SIZE);
            reactions.setMinHeight(Region.USE_PREF_SIZE);
            meta.setMinHeight(Region.USE_PREF_SIZE);
            bubble.setMaxWidth(javafx.scene.layout.Region.USE_PREF_SIZE);
            bubble.prefWidthProperty().bind(javafx.beans.binding.Bindings.max(120.0,
                    javafx.beans.binding.Bindings.min(920, layoutWidth.multiply(history?.93:.83).subtract(8))));
            // Compute height against the intended row width rather than the previous reused cell's width.
            rich.prefWidthProperty().bind(bubble.prefWidthProperty().subtract(28));
            rich.setMinWidth(0);
            content.setMaxWidth(Double.MAX_VALUE);
            row.getChildren().add(bubble);
            setContentDisplay(ContentDisplay.GRAPHIC_ONLY);
        }

        /** Measures the message row at the supplied width so wrapped content fits. */
        @Override protected double computePrefHeight(double width) {
            if (getGraphic() != row) return super.computePrefHeight(width);
            return snappedTopInset() + row.prefHeight(layoutWidth.get()) + snappedBottomInset();
        }

        /** Clears recycled styles and renders line when the cell is populated. */
        @Override
        protected void updateItem(ChatLine line, boolean empty) {
            super.updateItem(line, empty);
            getStyleClass().removeIf(style -> style.startsWith("msg-"));
            setText(null);
            var previous=this.line;
            this.line = empty ? null : line;
            if (line!=null && line.hasAttachment() && line.attachment().voice() &&
                    (previous==null || !previous.hasAttachment() || previous.attachment().attachmentId()!=line.attachment().attachmentId()) &&
                    player.currentProperty().get()!=line.attachment().attachmentId()) voiceSpeed.setValue("1×");
            bindTransfer(this.line == null || !this.line.hasAttachment() || active == null ? null : active.transfer(this.line.attachment().attachmentId()));
            if (empty || line == null) { setGraphic(null); receipt.setTooltip(null); return; }
            boolean own = line.kind() == ChatLine.Kind.OWN || line.kind() == ChatLine.Kind.PRIVATE_OUT;
            boolean notice = line.kind() == ChatLine.Kind.SYSTEM || line.kind() == ChatLine.Kind.ERROR;
            row.setAlignment(notice ? javafx.geometry.Pos.CENTER : own ? javafx.geometry.Pos.CENTER_RIGHT : javafx.geometry.Pos.CENTER_LEFT);
            bubble.getStyleClass().setAll("message-bubble", notice ? (line.kind() == ChatLine.Kind.ERROR ? "bubble-error" : "bubble-system") : own ? "bubble-own" : "bubble-incoming");
            author.setText(line.sender());
            author.setVisible((history || !own) && !notice && !line.sender().isBlank());
            author.setManaged(author.isVisible());
            ConversationActions.renderReferences(references, line);
            EmojiPalette.render(content,rich,line.hasAttachment()?"":line.body());
            if(line.hasAttachment()){content.setVisible(false);content.setManaged(false);}
            drawAttachment();
            boolean updated=previous!=null && previous.messageId()==line.messageId() && !previous.reactions().equals(line.reactions());
            EmojiPalette.reactions(reactions,line.reactions(),updated);
            time.setText(line.timeText()+(line.edited()?" · edited":"")+(line.pinned()?" · pinned":""));
            String state = own ? line.receipt() : "";
            if ("Awaiting delivery".equals(state)) state="Pending delivery";
            String glyph = switch (state) {
                case "Accepted", "Pending delivery" -> "✓";
                case "Delivered", "Read" -> "✓✓";
                case "Partially delivered" -> "✓·";
                case "Partially read" -> "✓✓·";
                default -> "";
            };
            receipt.setText(glyph.isEmpty()?"":glyph+"  "+state);
            receipt.setVisible(!glyph.isEmpty());
            receipt.setManaged(receipt.isVisible());
            receipt.getStyleClass().setAll("label", "bubble-receipt", state.equals("Read") ? "receipt-read" : "receipt-neutral");
            receipt.setTooltip(glyph.isEmpty() ? null : new Tooltip(state.equals("Accepted") ? "Accepted by server" : state));
            receipt.setAccessibleText(state);
            getStyleClass().add("msg-" + line.kind().name().toLowerCase(Locale.ROOT).replace('_', '-'));
            if(!line.hasAttachment() && line.body().matches("(?s).*@[A-Za-z0-9_-]{1,24}.*")) getStyleClass().add("msg-mention");
            setGraphic(row);
        }

        /** Detaches the previous transfer listeners and binds progress to next. */
        private void bindTransfer(Transfer next) {
            if (transfer != null) {
                transfer.progressProperty().removeListener(weakAttachment);
                transfer.phaseProperty().removeListener(weakAttachment);
                transfer.detailProperty().removeListener(weakAttachment);
            }
            transfer = next;
            if (next != null) {
                next.progressProperty().addListener(weakAttachment);
                next.phaseProperty().addListener(weakAttachment);
                next.detailProperty().addListener(weakAttachment);
            }
        }

        /** Selects the file, image or voice controls for the current attachment. */
        private void drawAttachment() {
            var file = line == null ? null : line.attachment();
            boolean isVoice = file != null && file.voice();
            fileCard.setVisible(file != null && !isVoice); fileCard.setManaged(fileCard.isVisible());
            voiceCard.setVisible(isVoice); voiceCard.setManaged(isVoice);
            boolean picture = AccountContext.isImage(file);
            previewBox.setVisible(picture); previewBox.setManaged(picture);
            if (file == null) return;
            String lower=file.fileName().toLowerCase(Locale.ROOT);
            openFile.setVisible(history && (picture || lower.endsWith(".pdf") || lower.endsWith(".txt")));
            openFile.setManaged(openFile.isVisible());
            if (picture) drawPreview(file);
            fileBadge.setVisible(!picture || preview.getImage() == null); fileBadge.setManaged(fileBadge.isVisible());
            boolean running = transfer != null && transfer.running();
            boolean online = active != null && active.filesSupported();
            if (isVoice) {
                boolean mine = player.currentProperty().get() == file.attachmentId();
                var gc=wave.getGraphicsContext2D();gc.clearRect(0,0,wave.getWidth(),wave.getHeight());
                double[] peaks=mine?player.waveformProperty().get():new double[0];gc.setFill(javafx.scene.paint.Color.web("#269568"));
                for(int i=0;i<peaks.length;i++){double h=Math.max(2,peaks[i]*wave.getHeight());double x=i*wave.getWidth()/peaks.length;gc.fillRect(x,(wave.getHeight()-h)/2,Math.max(1,wave.getWidth()/peaks.length-1),h);}
                wave.setVisible(peaks.length>0);wave.setManaged(wave.isVisible());
                boolean loading = active != null && active.voiceLoading(file.attachmentId());
                boolean seeking = mine && player.readyProperty().get() && !running;
                voiceProgress.setCursor(seeking ? javafx.scene.Cursor.HAND : javafx.scene.Cursor.DEFAULT);
                wave.setCursor(seeking ? javafx.scene.Cursor.HAND : javafx.scene.Cursor.DEFAULT);
                voiceSpeed.setDisable(running || loading || (mine && !player.readyProperty().get()));
                if (mine) {
                    String rate = java.math.BigDecimal.valueOf(player.playbackSpeedProperty().get()).stripTrailingZeros().toPlainString() + "×";
                    if (!rate.equals(voiceSpeed.getValue())) voiceSpeed.setValue(rate);
                }
                String symbol=mine && player.playingProperty().get()
                        ? "M0 0 H5 V16 H0 Z M9 0 H14 V16 H9 Z"
                        : running || loading ? "M0 0 h4 v4 h-4 Z M7 0 h4 v4 h-4 Z M14 0 h4 v4 h-4 Z"
                        : "M1 0 L15 8 L1 16 Z";
                if(!symbol.equals(playSymbol.getContent()))playSymbol.setContent(symbol);
                playButton.setDisable(running || !online || loading || (mine && !player.readyProperty().get()));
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
            fileName.setTooltip(new Tooltip(name));
            openFile.setDisable(!online || running);
            String size = UiText.size(file.size());
            fileMeta.setText(transfer == null ? size : size + " · " + transfer.detailProperty().get());
            fileMeta.getStyleClass().remove("transfer-failed");
            if (transfer != null && transfer.phaseProperty().get() == Transfer.Phase.FAILED) fileMeta.getStyleClass().add("transfer-failed");
            fileProgress.setVisible(running); fileProgress.setManaged(running);
            if (running) fileProgress.setProgress(transfer.progressProperty().get());
            fileAction.setText(running ? "Cancel" : transfer != null && transfer.phaseProperty().get() == Transfer.Phase.DONE ? "Save again" : "Download");
            fileAction.setDisable(!running && !online);
        }

        /** Shows a preview or status for file. Images above the automatic size limit require an explicit download. */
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

        /** Displays image when decoded or shows the fallback note and button. */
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

        /** Opens the current image attachment after resolving its local file. */
        private void openImage() {
            if (line == null || !line.hasAttachment() || active == null) return;
            var file = line.attachment(); var account = active; long epoch = mediaEpoch;
            var owner=getScene().getWindow();
            account.imageFile(line, true).whenComplete((path, error) -> {
                if (active != account || !account.online() || epoch != mediaEpoch) return;
                if (error != null) ConversationActions.error("Cannot open the image", UiText.describe(unwrap(error)));
                else if(owner.isShowing()) ImageViewer.show(owner, file, path);
            });
        }

        /** Reserved for opening a verified video in the system player. This unused method always throws. Video
         * attachments currently use the normal download flow. */
        private void openVideo() {
            throw new UnsupportedOperationException("Future upgrade: open a downloaded video in the system player");
        }

        /** Obtains a verified document for the current line before opening it. */
        private void openDocument() {
            if(line==null || !line.hasAttachment() || active==null || !active.filesSupported()) return;
            if(AccountContext.isImage(line.attachment())) {openImage();return;}
            var owner=getScene().getWindow();
            var source=line; var account=active; long epoch=mediaEpoch;
            var loading=account.document(source);
            bindTransfer(account.transfer(source.attachment().attachmentId()));
            drawAttachment();
            loading.whenComplete((path,failure)->{
                if(epoch!=mediaEpoch || active!=account || !account.online() || !owner.isShowing()) return;
                if(source==line){bindTransfer(null);drawAttachment();}
                if(failure!=null) { ConversationActions.error("Cannot open file",UiText.describe(failure));return; }
                java.util.concurrent.CompletableFuture.runAsync(()->{
                    try {
                        if(path.toString().endsWith(".pdf")) try(var stream=java.nio.file.Files.newInputStream(path)){
                            if(!java.util.Arrays.equals(stream.readNBytes(5),labnet.Frame.bytes("%PDF-")))
                                throw new java.io.IOException("Not a PDF");
                        }
                        java.awt.Desktop.getDesktop().open(path.toFile());
                    } catch(Exception error){ throw new java.util.concurrent.CompletionException(error); }
                }).exceptionally(error->{
                    javafx.application.Platform.runLater(()->{
                        if(epoch==mediaEpoch && owner.isShowing()) ConversationActions.error("Cannot open document","Check the file type and default viewer, or choose Download.");
                    });return null;
                });
            });
        }

        /** Cancels an active download or prompts for a destination to save the attachment. */
        private void fileAction() {
            if (line == null || !line.hasAttachment() || active == null) return;
            if (transfer != null && transfer.running()) { transfer.cancel(); return; }
            var chooser = new FileChooser();
            chooser.setTitle(line.attachment().voice() ? "Save voice message" : "Save file");
            ConversationActions.configureSaveChooser(chooser, line.attachment().fileName().replaceAll("[<>:\"/\\\\|?*]", "_"));
            var source=line;var account=active;long epoch=mediaEpoch;
            var target = chooser.showSaveDialog(getScene().getWindow());
            if (target == null || account!=active || source!=line || epoch!=mediaEpoch || !account.filesSupported()) return;
            bindTransfer(active.download(line, target.toPath()));
            drawAttachment();
        }

        /** Converts horizontal position x within width into a voice playback position. */
        private void seekVoice(double x, double width) {
            if (line != null && line.hasAttachment() && line.attachment().voice()
                    && player.currentProperty().get() == line.attachment().attachmentId()
                    && player.readyProperty().get() && (transfer == null || !transfer.running()) && width > 0) {
                player.seek(x / width);
            }
        }

        /** Parses the selected voice speed as a playback multiplier. */
        private double playbackRate(){return Double.parseDouble(voiceSpeed.getValue().replace("×",""));}
        /** Resolves the current voice attachment and controls its playback. */
        private void play() {
            if (line == null || !line.hasAttachment() || active == null) return;
            var account = active;
            long id = line.attachment().attachmentId();
            if (player.currentProperty().get() == id) { playbackRequest++; player.toggle(id, null); return; }
            var target = line; long epoch = mediaEpoch, request = ++playbackRequest;
            double requestedRate=playbackRate();
            var loading = account.voiceFile(line);
            bindTransfer(account.transfer(id));
            drawAttachment();
            loading.whenComplete((file, error) -> {
                if (active != account || !account.online() || epoch != mediaEpoch) return;
                if (request==playbackRequest) {
                    if (error != null) ConversationActions.error("Cannot play the voice message", UiText.describe(error));
                    else player.toggle(id,file,requestedRate);
                }
                if (line == target) { bindTransfer(account.transfer(id)); drawAttachment(); }
            });
        }
    }
}
