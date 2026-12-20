package labnet.fx;

import javafx.application.Platform;
import javafx.event.ActionEvent;
import javafx.geometry.Insets;
import javafx.scene.control.*;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Window;
import labnet.Frame;

import java.util.Optional;

/** One complete credential form per action. Passwords are never saved to preferences. */
final class AuthDialog {
    record Credentials(String username, byte[] password) {}

    /** Prevents construction of this credentials dialog utility. */
    private AuthDialog() {}

    /** Opens login under owner with a suggested username, optionally locking the name field. */
    static Optional<Credentials> login(Window owner, String username, boolean fixedName) {
        return login(owner, username, fixedName, null);
    }

    /** Opens login under owner with username and the optional problem from a previous attempt. The fixedName flag
     * prevents changing the account. */
    static Optional<Credentials> login(Window owner, String username, boolean fixedName, String problem) {
        return show(owner, false, username, fixedName, problem);
    }

    /** Opens a blank registration dialog attached to owner. */
    static Optional<Credentials> register(Window owner) {
        return register(owner, "", null);
    }

    /** Reopens registration under owner with the previous username and any validation problem. */
    static Optional<Credentials> register(Window owner, String username, String problem) {
        return show(owner, true, username, false, problem);
    }

    /** Builds the login or registration form under owner with the initial name, edit lock and any prior error. */
    private static Optional<Credentials> show(Window owner, boolean register, String initial, boolean fixedName, String failed) {
        Dialog<Credentials> dialog = new Dialog<>();
        dialog.initOwner(owner);
        dialog.initModality(Modality.WINDOW_MODAL);
        dialog.setTitle(register ? "Create account | Leafgram" : "Login | Leafgram");
        var pane = dialog.getDialogPane();
        pane.getStyleClass().add("auth-dialog");
        FontScale.style(pane);
        pane.setPrefWidth(480);
        dialog.setResizable(true);

        var title = new Label(register ? "Create your account" : "Welcome back");
        title.getStyleClass().add("auth-title");
        title.setGraphic(Leafgram.logo(34)); title.setGraphicTextGap(10);
        var subtitle = new Label(register ? "Register to start chatting securely." : "Leafgram remembers usernames on this computer. Passwords are never saved.");
        subtitle.getStyleClass().add("auth-subtitle"); subtitle.setWrapText(true);
        var username = new TextField(initial);
        username.setPromptText("Enter username"); username.setEditable(!fixedName);
        var password = new PasswordField(); password.setPromptText("Enter password");
        var confirm = new PasswordField(); confirm.setPromptText("Repeat password");
        var error = new Label(); error.getStyleClass().add("auth-error"); error.setWrapText(true);
        error.setMinHeight(javafx.scene.layout.Region.USE_PREF_SIZE);
        error.setPrefWidth(420);
        error.setMaxWidth(Double.MAX_VALUE);
        error.managedProperty().bind(error.visibleProperty());
        // The reason of the last refusal (the server's or the form's own) and a Caps Lock warning share this line.
        String[] problem = {failed};
        Runnable showProblem = () -> {
            boolean caps = (password.isFocused() || confirm.isFocused())
                    && Platform.isKeyLocked(KeyCode.CAPS).orElse(false);
            String text = problem[0] == null ? "" : problem[0];
            if (caps) text = text.isEmpty() ? "Caps Lock is on." : text + (text.endsWith(".") ? " " : ". ") + "Caps Lock is on.";
            error.setText(text);
            error.setVisible(!text.isEmpty());
            if (dialog.isShowing()) Platform.runLater(() -> {
                if (dialog.isShowing()) pane.getScene().getWindow().sizeToScene();
            });
        };
        showProblem.run();
        for (var field : new PasswordField[] {password, confirm}) {
            field.addEventHandler(KeyEvent.KEY_RELEASED, e -> { if(e.getCode()==KeyCode.CAPS) showProblem.run(); });
            field.focusedProperty().addListener((observable, before, now) -> showProblem.run());
        }
        var fields = new VBox(12, title, subtitle, field("Username", username));
        if (register) {
            var hint = new Label("1–24 English letters, digits, underscores or hyphens.");
            hint.getStyleClass().add("auth-hint"); hint.setWrapText(true); fields.getChildren().add(hint);
        }
        fields.getChildren().add(field("Password", password));
        if (register) {
            var hint = new Label("Use 12–128 characters."); hint.getStyleClass().add("auth-hint");
            fields.getChildren().addAll(hint, field("Confirm password", confirm));
        }
        fields.getChildren().add(error); fields.setPadding(new Insets(12, 20, 18, 20));
        pane.setContent(fields);
        var submit = new ButtonType(register ? "Register" : "Login", ButtonBar.ButtonData.OK_DONE);
        var cancel = new ButtonType("Cancel", ButtonBar.ButtonData.CANCEL_CLOSE);
        pane.getButtonTypes().setAll(submit, cancel);
        pane.lookupButton(submit).getStyleClass().add("primary-button");
        pane.lookupButton(cancel).getStyleClass().add("secondary-button");
        pane.lookupButton(submit).addEventFilter(ActionEvent.ACTION, e -> {
            String name = username.getText().strip();
            String secret = password.getText();
            String invalid = null;
            if (!Frame.validName(name) || "server".equals(name)) invalid = "Enter a valid username (1–24 letters, digits, _ or -).";
            else if (secret.length() < 12 || secret.length() > 128) invalid = "Password must contain 12–128 characters.";
            else if (register && !secret.equals(confirm.getText())) invalid = "Passwords do not match.";
            if (invalid != null) {
                problem[0] = invalid; showProblem.run(); e.consume();
            }
        });
        dialog.setResultConverter(button -> button == submit
                ? new Credentials(username.getText().strip(), Frame.bytes(password.getText())) : null);
        dialog.setOnShown(e -> Platform.runLater(() -> {
            pane.applyCss();
            pane.layout();
            pane.getScene().getWindow().sizeToScene();

            if (fixedName || !initial.isBlank()) {
                password.requestFocus();
            } else {
                username.requestFocus();
            }
        }));
        try { return dialog.showAndWait(); }
        finally { password.clear(); confirm.clear(); }
    }

    /** Pairs the caption with its input control for focus and accessibility. */
    private static VBox field(String caption, TextField control) {
        var label = new Label(caption); label.setLabelFor(control); label.getStyleClass().add("auth-field-label");
        control.setMaxWidth(Double.MAX_VALUE);
        return new VBox(5, label, control);
    }
}
