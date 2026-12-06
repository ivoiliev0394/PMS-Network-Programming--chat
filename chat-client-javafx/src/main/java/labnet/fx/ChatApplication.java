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
        try {
            remembered=java.util.Arrays.stream(java.util.prefs.Preferences.userNodeForPackage(ChatApplication.class).get("accounts", "").split(","))
                    .filter(labnet.Frame::validName).filter(n->!n.equals("server")).distinct().limit(20).toList();
        } catch (RuntimeException unavailable) { /* local preference storage is optional */ }
    }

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
        Scene scene = new Scene(content, 1100, 720);
        scene.getStylesheets().add(Objects.requireNonNull(
                ChatApplication.class.getResource("style.css")).toExternalForm());

        stage.setTitle("PMS Chat");
        stage.setMinWidth(940);
        stage.setMinHeight(600);
        stage.setScene(scene);
        stage.show();
    }

    @Override
    public void stop() {
        if (controller != null) controller.close();   // voice player and a running recording
        if (accounts != null) {
            if(accounts.real()) try {
                java.util.prefs.Preferences.userNodeForPackage(ChatApplication.class).put("accounts",String.join(",",accounts.accounts().stream().map(labnet.fx.model.AccountContext::name).toList()));
            } catch(RuntimeException unavailable) { /* credentials are never persisted */ }
            accounts.close();
        }   // closes the sockets without waiting
    }

    public static void main(String[] args) {
        launch(args);
    }
}
