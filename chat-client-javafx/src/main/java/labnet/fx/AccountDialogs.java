package labnet.fx;

import javafx.beans.binding.Bindings;
import javafx.event.ActionEvent;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.Window;
import javafx.util.StringConverter;
import labnet.fx.model.AccountContext;
import labnet.protocol.AccountSettings;
import labnet.protocol.Notification;
import labnet.protocol.Presence;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Step 10: the dialogs of one account — Settings (notifications, quiet hours, automatic Away, font size),
 * the status message and the list of stored notifications. Every account has its own settings on the
 * server, so each dialog says which account it belongs to and saves only for that account.
 */
final class AccountDialogs {
    /** Calls are Step 11: their setting is kept and saved unchanged, but not shown yet. */
    private static final List<String> SHOWN_TYPES = Notification.TYPES;
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm");

    /** Prevents construction of this dialog utility. */
    private AccountDialogs() {}

    // ---------------------------------------------------------------- settings

    /** Opens the account preferences under owner and submits confirmed changes. */
    static void settings(AccountContext account, Window owner) {
        var start = account.settingsProperty().get();
        var dialog = new Dialog<Void>();
        var pane = pane(dialog, owner, "Settings", 640);
        var status = label("");
        status.getStyleClass().add("muted-label");

        // Notifications: one row per type, with On / Pop-up / Sound
        var grid = new GridPane();
        grid.setHgap(18);
        grid.setVgap(9);
        grid.getStyleClass().add("settings-grid");
        var typeColumn = new ColumnConstraints();
        typeColumn.setHgrow(Priority.ALWAYS);
        grid.getColumnConstraints().addAll(typeColumn, new ColumnConstraints(), new ColumnConstraints(), new ColumnConstraints());
        String[] headings = {"Notify me about", "On", "Pop-up", "Sound"};
        for (int i = 0; i < headings.length; i++) {
            var heading = label(headings[i]);
            heading.getStyleClass().add("settings-column");
            grid.add(heading, i, 0);
            if (i > 0) GridPane.setHalignment(heading, javafx.geometry.HPos.CENTER);
        }
        var rows = new LinkedHashMap<String, CheckBox[]>();
        int row = 1;
        for (String type : SHOWN_TYPES) {
            var setting = start.setting(type);
            var enabled = new CheckBox(); var visual = new CheckBox(); var sound = new CheckBox();
            enabled.setSelected(setting.enabled()); visual.setSelected(setting.visual()); sound.setSelected(setting.sound());
            visual.disableProperty().bind(enabled.selectedProperty().not());
            sound.disableProperty().bind(enabled.selectedProperty().not());
            enabled.setAccessibleText(UiText.notificationType(type) + " on");
            visual.setAccessibleText(UiText.notificationType(type) + " pop-up");
            sound.setAccessibleText(UiText.notificationType(type) + " sound");
            grid.add(label(UiText.notificationType(type)), 0, row);
            CheckBox[] boxes = {enabled, visual, sound};
            for (int i = 0; i < boxes.length; i++) { grid.add(boxes[i], i + 1, row); GridPane.setHalignment(boxes[i], javafx.geometry.HPos.CENTER); }
            rows.put(type, boxes);
            row++;
        }
        var notifications = section("Notifications", grid,
                hint("Off: nothing is shown or kept. Muted chats and Do not disturb stay silent; mentions, contact requests and group changes are still listed under Notifications."));

        var preview = new CheckBox("Show the message text in pop-ups");
        preview.setSelected(start.showPreview());
        var privacy = section("Message text", preview, hint("Off: a pop-up only says that a message arrived and from whom."));

        // Quiet hours (this computer's clock)
        var quiet = new CheckBox("Silence notifications every day");
        var from = timeChoice(); var to = timeChoice();
        quiet.setSelected(start.quietFrom() != null);
        from.setValue(start.quietFrom() != null ? start.quietFrom() : "22:00");
        to.setValue(start.quietTo() != null ? start.quietTo() : "07:00");
        from.disableProperty().bind(quiet.selectedProperty().not());
        to.disableProperty().bind(quiet.selectedProperty().not());
        var times = new HBox(10, label("From"), from, label("to"), to);
        times.setAlignment(Pos.CENTER_LEFT);
        var quietHours = section("Quiet hours", quiet, times,
                hint("Uses this computer's clock and may span midnight. Notifications are still listed; only pop-ups and sounds stop."));

        // Automatic Away
        var away = new ComboBox<Integer>();
        away.getItems().setAll(AccountSettings.AWAY_CHOICES);
        if (!away.getItems().contains(start.awayAfterMinutes())) away.getItems().add(start.awayAfterMinutes());
        away.setValue(start.awayAfterMinutes());
        away.setConverter(new StringConverter<>() {
            /** Formats the idle timeout in minutes, displaying zero as Never. */
            @Override public String toString(Integer minutes) { return minutes == null ? "" : minutes == 0 ? "Never" : "After " + minutes + " minutes without activity"; }
            /** Returns null because the choice list does not accept typed text. */
            @Override public Integer fromString(String text) { return null; }
        });
        var automatic = section("Automatic Away", away,
                hint("Without mouse or keyboard input in this window, Online becomes Away and returns when you are back. A status you chose yourself is never changed."));

        // Font size
        var font = new Spinner<Integer>(AccountSettings.MIN_FONT, AccountSettings.MAX_FONT, start.fontSize());
        font.setEditable(false);
        font.setPrefWidth(110);
        var sample = label("The quick brown fox jumps over the lazy dog.");
        sample.styleProperty().bind(Bindings.createStringBinding(() -> "-fx-font-size: " + font.getValue() + "px;", font.valueProperty()));
        var fontRow = new HBox(14, label("Font size"), font, label("px"));
        fontRow.setAlignment(Pos.CENTER_LEFT);
        var appearance = section("Appearance", fontRow, sample, hint("Default " + AccountSettings.DEFAULT_FONT + " px. Applies to the main window and the dialogs while this account is shown."));

        var content = new VBox(12, heading("Settings"), subtitle("Notifications, status and appearance  •  " + account.name()),
                notifications, privacy, quietHours, automatic, appearance);
        content.setPadding(new Insets(20));
        var scroll = new ScrollPane(content);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.setPrefViewportHeight(560);
        scroll.getStyleClass().add("management-scroll");
        status.setPadding(new Insets(6, 20, 8, 20));
        var container = new VBox(scroll, status);
        VBox.setVgrow(scroll, Priority.ALWAYS);
        pane.setContent(container);

        var save = new ButtonType("Save settings", ButtonBar.ButtonData.OK_DONE);
        pane.getButtonTypes().addAll(ButtonType.CANCEL, save);
        styleButtons(pane);
        var saveButton = (Button) pane.lookupButton(save);
        saveButton.addEventFilter(ActionEvent.ACTION, event -> {
            event.consume();   // the dialog closes only after the server saved the settings
            if (!account.online()) { status.setText("Sign in first."); return; }
            if (quiet.isSelected() && from.getValue().equals(to.getValue())) { status.setText("Quiet hours need different start and end times."); return; }
            var changed = start;
            for (var entry : rows.entrySet()) {
                CheckBox[] b = entry.getValue();
                changed = changed.with(new AccountSettings.Setting(entry.getKey(), b[0].isSelected(), b[2].isSelected(), b[1].isSelected()));
            }
            changed = new AccountSettings(away.getValue(), preview.isSelected(),
                    quiet.isSelected() ? from.getValue() : null, quiet.isSelected() ? to.getValue() : null,
                    font.getValue(), changed.notifications());
            saveButton.setDisable(true);
            content.setDisable(true);
            status.setText("Saving…");
            account.saveSettings(changed).whenComplete((saved, error) -> {
                saveButton.setDisable(false);
                content.setDisable(false);
                if (!dialog.isShowing()) return;
                if (error != null) { status.setText(UiText.describe(error)); return; }
                account.notice("Settings saved for " + account.name());
                dialog.close();
            });
        });
        dialog.show();
    }

    /** Half-hour steps; an unusual saved time (for example 22:15) is added to the list. */
    /** Prompts under owner for a mute duration in minutes for the account's chat key, up to 366 days. */
    static void customMute(AccountContext account, Window owner, String key) {
        var dialog = new Dialog<Integer>();
        var pane = pane(dialog, owner, "Custom mute duration", 470);
        var value = new TextField("30");
        value.setPromptText("Minutes");
        var unit = new ComboBox<String>(); unit.getItems().addAll("Minutes", "Hours", "Days"); unit.setValue("Minutes");
        var hint = hint("Choose a positive whole number, up to 366 days. Mentions follow their own settings.");
        var body = new VBox(12, heading("Mute notifications"), subtitle(account.title(key) + "  •  " + account.name()), value, unit, hint);
        body.getStyleClass().add("messaging-body"); pane.setContent(body);
        var ok = new ButtonType("Mute", ButtonBar.ButtonData.OK_DONE);
        pane.getButtonTypes().addAll(ButtonType.CANCEL, ok); styleButtons(pane);
        java.util.function.Supplier<Integer> minutes = () -> {
            try {
                long n = Long.parseLong(value.getText().strip());
                long factor = "Days".equals(unit.getValue()) ? 1440 : "Hours".equals(unit.getValue()) ? 60 : 1;
                long total = Math.multiplyExact(n, factor);
                return total >= 1 && total <= 366L * 1440 ? (int) total : null;
            } catch (NumberFormatException | ArithmeticException invalid) { return null; }
        };
        pane.lookupButton(ok).disableProperty().bind(Bindings.createBooleanBinding(() -> minutes.get() == null, value.textProperty(), unit.valueProperty()));
        dialog.setResultConverter(button -> button == ok ? minutes.get() : null);
        dialog.showAndWait().ifPresent(n -> account.mute(key, n));
    }

    /** Builds quiet-hour choices at half-hour intervals across the day. */
    private static ComboBox<String> timeChoice() {
        var choice = new ComboBox<String>();
        for (int minutes = 0; minutes < 24 * 60; minutes += 30) choice.getItems().add(LocalTime.MIN.plusMinutes(minutes).format(CLOCK));
        choice.valueProperty().addListener((o, before, value) -> {
            if (value != null && !choice.getItems().contains(value)) { choice.getItems().add(value); choice.getItems().sort(null); }
        });
        choice.setVisibleRowCount(10);
        return choice;
    }

    // ---------------------------------------------------------------- status message

    /** Lets the account edit its status and expiry in a dialog attached to owner. */
    static void status(AccountContext account, Window owner) {
        Presence me = account.selfProperty().get();
        var dialog = new Dialog<Void>();
        var pane = pane(dialog, owner, "Status message", 480);
        var text = new TextField(me == null || me.statusText() == null ? "" : me.statusText());
        text.setPromptText("For example: In a meeting until 15:00");
        var counter = label("");
        counter.getStyleClass().add("auth-hint");
        counter.textProperty().bind(Bindings.createStringBinding(() -> text.getText().strip().length() + " / " + Presence.MAX_STATUS, text.textProperty()));
        var choices = new LinkedHashMap<String, Integer>();
        choices.put("Don't clear", null);
        choices.put("30 minutes", 30);
        choices.put("1 hour", 60);
        choices.put("4 hours", 240);
        choices.put("Today", untilMidnight());
        choices.put("This week", Presence.MAX_STATUS_MINUTES);
        var expiry = new ComboBox<String>();
        expiry.getItems().setAll(choices.keySet());
        expiry.setValue("Don't clear");
        var clearAfter = new HBox(10, label("Clear after"), expiry);
        clearAfter.setAlignment(Pos.CENTER_LEFT);
        String current = me == null || me.statusText() == null ? "No status message"
                : "Now: “" + me.statusText() + "”" + (me.statusExpiresAt() == null ? "" : " until " + when(me.statusExpiresAt()));
        var form = new VBox(10, label("What others see under your name"), text, counter, clearAfter, hint(current));
        form.getStyleClass().add("management-form");
        var content = new VBox(12, heading("Status message"), subtitle(account.name()), form);
        content.setPadding(new Insets(20));
        pane.setContent(content);

        var save = new ButtonType("Save", ButtonBar.ButtonData.OK_DONE);
        var clear = new ButtonType("Clear status", ButtonBar.ButtonData.LEFT);
        pane.getButtonTypes().addAll(clear, ButtonType.CANCEL, save);
        styleButtons(pane);
        pane.lookupButton(clear).setDisable(me == null || me.statusText() == null);
        pane.lookupButton(save).disableProperty().bind(Bindings.createBooleanBinding(() -> {
            String value = text.getText().strip();
            return value.isEmpty() || value.length() > Presence.MAX_STATUS;
        }, text.textProperty()));
        dialog.setResultConverter(button -> {
            if (button == save) account.setStatusMessage(text.getText().strip(), choices.get(expiry.getValue()));
            else if (button == clear) account.clearStatusMessage();
            return null;
        });
        dialog.setOnShown(e -> text.requestFocus());
        dialog.show();
    }

    /** Returns the minutes until local midnight, with a minimum of one. */
    private static int untilMidnight() {
        var now = LocalDateTime.now();
        long minutes = Duration.between(now, now.toLocalDate().plusDays(1).atStartOfDay()).toMinutes();
        return (int) Math.max(1, minutes);
    }

    // ---------------------------------------------------------------- stored notifications

    /** Shows the account's latest notifications under owner and marks them read. The open callback navigates to
     * the selected chat. */
    static void notifications(AccountContext account, Window owner, Consumer<Notification> open) {
        var dialog = new Dialog<Void>();
        var pane = pane(dialog, owner, "Notifications", 560);
        var list = new ListView<Notification>();
        list.getStyleClass().addAll("management-list", "notification-list");
        list.setPrefHeight(400);
        list.setPlaceholder(label("Loading…"));
        list.setCellFactory(view -> new ListCell<>() {
            /** Clears a reused cell and renders the notification item unless the cell is empty. */
            @Override protected void updateItem(Notification item, boolean empty) {
                super.updateItem(item, empty);
                setText(null);
                setGraphic(null);
                if (empty || item == null) return;
                String chat = item.chatId() == null ? null : account.title("#" + item.chatId());
                var title = label(UiText.notificationTitle(item, chat));
                title.getStyleClass().add("notification-title");
                var text = label(UiText.notificationText(item));
                text.getStyleClass().add("notification-text");
                var time = label(when(item.createdAt()));
                time.getStyleClass().add("bubble-time");
                var spacer = new Region();
                HBox.setHgrow(spacer, Priority.ALWAYS);
                var header = new HBox(8, title, spacer, time);
                header.setAlignment(Pos.CENTER_LEFT);
                var card = new VBox(3, header, text);
                card.getStyleClass().add(item.read() ? "notification-read" : "notification-unread");
                setGraphic(card);
            }
        });
        var summary = label("");
        summary.getStyleClass().add("muted-label");
        var newest = new Button("Newest / refresh"); var older = new Button("Older"); older.setDisable(true);
        var pages = new HBox(8, newest, older);
        var content = new VBox(10, heading("Notifications"), subtitle("Mentions, contact requests and group changes  •  " + account.name()), summary, pages, list);
        content.getStyleClass().add("messaging-body");
        VBox.setVgrow(list, Priority.ALWAYS);
        pane.setContent(content);
        var openType = new ButtonType("Open chat", ButtonBar.ButtonData.OK_DONE);
        pane.getButtonTypes().addAll(ButtonType.CLOSE, openType);
        styleButtons(pane);
        var openButton = (Button) pane.lookupButton(openType);
        openButton.disableProperty().bind(Bindings.createBooleanBinding(() -> {
            var n = list.getSelectionModel().getSelectedItem();
            return n == null || (n.chatId() == null && !Notification.CONTACT_REQUEST.equals(n.type()));
        }, list.getSelectionModel().selectedItemProperty()));
        list.getSelectionModel().selectedItemProperty().addListener((o,old,n) -> openButton.setText(n != null && Notification.CONTACT_REQUEST.equals(n.type()) ? "Open contacts" : "Open chat"));
        dialog.setResultConverter(button -> {
            var selected = list.getSelectionModel().getSelectedItem();
            if (button == openType && selected != null) open.accept(selected);
            return null;
        });
        list.setOnMouseClicked(e -> { if (e.getClickCount() == 2 && !openButton.isDisabled()) openButton.fire(); });
        java.util.function.Consumer<Long> load = before -> {
            newest.setDisable(true); older.setDisable(true);
            account.notifications(before).whenComplete((page, error) -> {
            if (!dialog.isShowing()) return;
            newest.setDisable(false);
            if (error != null) { summary.setText(UiText.describe(error)); list.setPlaceholder(label("Not available")); return; }
            var items = page.items(); older.setDisable(!page.hasMore() || items.isEmpty());
            list.setPlaceholder(label("No notifications yet"));
            list.getItems().setAll(items);
            long unread = items.stream().filter(n -> !n.read()).count();
            summary.setText(items.isEmpty() ? "" : items.size() + " shown" + (unread > 0 ? "  •  " + unread + " new" : ""));
            account.markNotificationsRead(items.stream().filter(n -> !n.read()).map(Notification::id).toList());
            });
        };
        newest.setOnAction(e -> load.accept(null));
        older.setOnAction(e -> { if (!list.getItems().isEmpty()) load.accept(list.getItems().getLast().id()); });
        dialog.setOnShown(e -> load.accept(null));
        dialog.show();
    }

    /** 14:05 today, "yesterday 14:05" or "3 Dec 14:05" in this computer's time zone. */
    static String when(java.time.Instant at) {
        if (at == null) return "";
        var time = LocalDateTime.ofInstant(at, ZoneId.systemDefault());
        String clock = time.toLocalTime().format(CLOCK);
        var today = LocalDate.now();
        if (time.toLocalDate().equals(today)) return clock;
        if (time.toLocalDate().equals(today.minusDays(1))) return "yesterday " + clock;
        return time.format(DateTimeFormatter.ofPattern("d MMM HH:mm", Locale.ENGLISH));
    }

    // ---------------------------------------------------------------- helpers (the management dialog look)

    /** Configures the dialog's owner, title, width and shared pane styles. */
    private static DialogPane pane(Dialog<?> dialog, Window owner, String title, double width) {
        if (owner != null) dialog.initOwner(owner);
        dialog.setTitle(title + " | Leafgram");
        dialog.setResizable(true);
        var pane = dialog.getDialogPane();
        pane.getStyleClass().addAll("auth-dialog", "management-dialog", "messaging-dialog");
        FontScale.style(pane);
        pane.setPrefWidth(width);
        return pane;
    }

    /** Applies the shared button styles to the actions in pane. */
    private static void styleButtons(DialogPane pane) {
        for (var type : pane.getButtonTypes()) {
            var node = pane.lookupButton(type);
            if (node != null) node.getStyleClass().addAll("management-button",
                    type.getButtonData() == ButtonBar.ButtonData.OK_DONE ? "management-primary" : "management-secondary");
        }
    }

    /** Groups the child controls under the supplied section title. */
    private static VBox section(String title, javafx.scene.Node... children) {
        var heading = label(title);
        heading.getStyleClass().add("management-section-title");
        var all = new ArrayList<javafx.scene.Node>();
        all.add(heading);
        all.addAll(List.of(children));
        var box = new VBox(10);
        box.getChildren().setAll(all);
        box.getStyleClass().add("management-section");
        return box;
    }

    /** Creates a wrapping title label for text. */
    private static Label heading(String text) { var l = label(text); l.getStyleClass().add("auth-title"); return l; }
    /** Creates a wrapping subtitle for text. */
    private static Label subtitle(String text) { var l = label(text); l.getStyleClass().add("auth-subtitle"); return l; }
    /** Styles text as guidance for a dialog field. */
    private static Label hint(String text) { var l = label(text); l.getStyleClass().add("auth-hint"); return l; }
    /** Creates a label that wraps long text. */
    private static Label label(String text) { var l = new Label(text); l.setWrapText(true); return l; }
}
