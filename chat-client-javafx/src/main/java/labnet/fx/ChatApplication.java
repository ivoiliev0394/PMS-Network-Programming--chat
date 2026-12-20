package labnet.fx;

import javafx.application.Application;
import javafx.application.Platform;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.stage.Stage;
import labnet.Options;
import labnet.fx.service.AccountManager;
import labnet.tls.DemoKeys;

import java.io.IOException;
import java.util.List;
import java.util.Objects;

/**
 * Desktop client. Options: {@code --host localhost --port 9000}. Run it from the project root
 * (the javafx:run goal does) so the trust store and demo tokens in .local/tls are found.
 */
public final class ChatApplication extends Application {
    private List<String> names = DemoKeys.NAMES;
    private AccountManager accounts;
    private MainController controller;
    private List<String> remembered=List.of();

    /** Runs on the launcher thread before start(), so reading .local/tls never holds the JavaFX thread. */
    @Override
    public void init() {
        java.util.Locale.setDefault(java.util.Locale.ENGLISH);
        try { names = new DemoKeys().accounts(); }
        catch (IOException unreadable) { /* keep ana, boris and iva */ }
        remembered = SavedAccounts.load();
    }

    /** Reads launch options, prepares the accounts and displays the chat UI on stage. */
    @Override
    public void start(Stage stage) throws IOException {
        var options = new Options(getParameters().getRaw().toArray(String[]::new));
        accounts = new AccountManager(options.get("host", "localhost"),
                options.number("port", 9000, 1, 65535),
                "true".equals(options.get("demo", "false")) ? names : remembered, Platform::runLater,
                !"true".equals(options.get("demo", "false")));

        FXMLLoader loader = new FXMLLoader(
                Objects.requireNonNull(ChatApplication.class.getResource("main.fxml")));
        loader.setControllerFactory(type -> {
            if (type == MainController.class) return controller = new MainController(accounts);
            throw new IllegalArgumentException("Unexpected controller " + type);
        });
        Parent content = loader.load();
        Scene scene = new Scene(content, 1160, 760);
        FontScale.style(scene);   // the theme; the account's font size is added when it is shown

        Leafgram.install(stage);
        stage.setMinWidth(940);
        stage.setMinHeight(600);
        stage.setScene(scene);
        stage.show();
    }

    /** Closes the window controller and account resources when JavaFX exits. */
    @Override
    public void stop() {
        if (controller != null) controller.close();   // voice player and a running recording
        if (accounts != null) {
            accounts.close();
        }   // closes the sockets without waiting
    }

    /** Passes command-line arguments to the JavaFX launcher. */
    public static void main(String[] args) {
        launch(args);
    }
}
