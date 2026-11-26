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

    /** Runs on the launcher thread before start(), so reading .local/tls never holds the JavaFX thread. */
    @Override
    public void init() {
        try { names = new DemoKeys().accounts(); }
        catch (IOException unreadable) { /* keep ana, boris and iva */ }
    }

    @Override
    public void start(Stage stage) throws IOException {
        var options = new Options(getParameters().getRaw().toArray(String[]::new));
        accounts = new AccountManager(options.get("host", "localhost"),
                options.number("port", 9000, 1, 65535), names, Platform::runLater);

        FXMLLoader loader = new FXMLLoader(
                Objects.requireNonNull(ChatApplication.class.getResource("main.fxml")));
        loader.setControllerFactory(type -> {
            if (type == MainController.class) return new MainController(accounts);
            throw new IllegalArgumentException("Unexpected controller " + type);
        });
        Parent content = loader.load();
        Scene scene = new Scene(content, 1020, 660);
        scene.getStylesheets().add(Objects.requireNonNull(
                ChatApplication.class.getResource("style.css")).toExternalForm());

        stage.setTitle("PMS Chat");
        stage.setMinWidth(820);
        stage.setMinHeight(560);
        stage.setScene(scene);
        stage.show();
    }

    @Override
    public void stop() {
        if (accounts != null) accounts.close();   // closes the sockets without waiting
    }

    public static void main(String[] args) {
        launch(args);
    }
}
