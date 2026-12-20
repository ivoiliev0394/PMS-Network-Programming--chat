package labnet.fx;

import javafx.animation.FadeTransition;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import javafx.util.Duration;
import labnet.fx.media.NotificationSound;
import labnet.fx.model.AccountContext;
import labnet.protocol.Notification;

import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * Step 10: what the window does with a notification of any of its accounts. The server already applied the
 * account's settings (type off, pop-up, sound), the muting and DO_NOT_DISTURB; AccountContext applied the quiet
 * hours. Here only the window decides:
 * <ul>
 *   <li>a message of the conversation that is on screen in the focused window gives nothing (it is seen);</li>
 *   <li>the sound plays when the notification asks for it;</li>
 *   <li>the pop-up is a toast in the bottom-right corner of the window while the window is in front, and a
 *       branded desktop notification while it is minimised or another program is in front.</li>
 * </ul>
 * Every method runs on the JavaFX Application Thread.
 */
final class Alerts implements AccountContext.Notifier, AutoCloseable {
    private static final int MAX_TOASTS = 4;
    private static final Duration SHOWN = Duration.seconds(6);
    private static final Set<String> CHAT = Set.of(Notification.MESSAGE, Notification.FILE, Notification.VOICE_MESSAGE, Notification.MENTION);

    private final VBox layer;
    private final Supplier<Stage> stage;
    private final Supplier<AccountContext> active;
    private final BiConsumer<AccountContext, Notification> open;
    private final NotificationSound sound = new NotificationSound();
    private final DesktopNotifier desktop;
    private AccountContext lastAccount;      // the last Windows notification, opened by a click on it
    private Notification lastNotification;

    /** Displays toasts in layer using stage and active to check window focus and the selected account. The open
     * callback handles clicks. */
    Alerts(VBox layer, Supplier<Stage> stage, Supplier<AccountContext> active, BiConsumer<AccountContext, Notification> open) {
        this.layer = layer;
        this.stage = stage;
        this.active = active;
        this.open = open;
        this.desktop = new DesktopNotifier(() -> Platform.runLater(this::openLast));
    }

    /** Routes the account notification according to window focus and the sound and popup flags. */
    @Override
    public void notify(AccountContext account, Notification notification, boolean withSound, boolean popup) {
        Stage window = stage.get();
        boolean inFront = window != null && window.isShowing() && window.isFocused() && !window.isIconified();
        if (inFront && account == active.get() && CHAT.contains(notification.type()) && notification.chatId() != null
                && ("#" + notification.chatId()).equals(account.current())) return;   // already on screen
        if (withSound) sound.play();
        if (!popup) return;
        String chat = notification.chatId() == null ? null : account.title("#" + notification.chatId());
        String title = UiText.notificationTitle(notification, chat), text = UiText.notificationText(notification);
        if (inFront || !desktop.available()) { toast(account, notification, title, text); return; }
        lastAccount = account;
        lastNotification = notification;
        desktop.show(title, text + "\n" + "To: " + account.name());
    }

    /** Restores the window and opens the destination of the last desktop alert. */
    private void openLast() {
        Stage window = stage.get();
        if (window != null) {
            if (window.isIconified()) window.setIconified(false);
            window.toFront();
            window.requestFocus();
        }
        if (lastAccount != null) open.accept(lastAccount, lastNotification);
    }

    /** Displays the account's notification title and text in a toast. Clicking opens it, while dismissal or a
     * six-second timeout removes it. */
    private void toast(AccountContext account, Notification notification, String title, String text) {
        var to = new Label(account.name());
        to.getStyleClass().add("toast-account");
        var close = new Button("×");
        close.getStyleClass().add("toast-close");
        close.setFocusTraversable(false);
        var spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        var header = new HBox(8, to, spacer, close);
        header.setAlignment(Pos.CENTER_LEFT);
        var headline = new Label(title);
        headline.getStyleClass().add("toast-title");
        var body = new Label(text);
        body.getStyleClass().add("toast-text");
        body.setWrapText(true);
        var card = new VBox(3, header, headline, body);
        card.getStyleClass().addAll("toast", "toast-" + notification.type().toLowerCase(java.util.Locale.ROOT).replace('_', '-'));
        card.setPrefWidth(330);
        card.setMaxWidth(330);
        card.setOpacity(0);

        var timer = new PauseTransition(SHOWN);
        Runnable dismiss = () -> {
            timer.stop();
            var fade = new FadeTransition(Duration.millis(180), card);
            fade.setToValue(0);
            fade.setOnFinished(e -> layer.getChildren().remove(card));
            fade.play();
        };
        timer.setOnFinished(e -> dismiss.run());
        card.setOnMouseEntered(e -> timer.pause());     // reading it: it stays
        card.setOnMouseExited(e -> timer.playFromStart());
        close.setOnAction(e -> dismiss.run());
        card.setOnMouseClicked(e -> {
            if (e.getTarget() == close) return;
            dismiss.run();
            open.accept(account, notification);
        });

        layer.getChildren().add(card);
        while (layer.getChildren().size() > MAX_TOASTS) layer.getChildren().removeFirst();
        var show = new FadeTransition(Duration.millis(160), card);
        show.setToValue(1);
        show.play();
        timer.play();
    }

    /** Clears visible toasts and releases the desktop notifier. */
    @Override public void close() {
        layer.getChildren().clear();
        desktop.close();
    }
}
