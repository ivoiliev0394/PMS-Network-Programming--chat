package labnet.fx;

import javafx.application.Application;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.stage.Stage;

import java.io.IOException;
import java.util.Objects;

/** Desktop shell for the future network chat client. */
public final class ChatApplication extends Application {
    @Override
    public void start(Stage stage) throws IOException {
        FXMLLoader loader = new FXMLLoader(
                Objects.requireNonNull(ChatApplication.class.getResource("main.fxml")));
        Parent content = loader.load();
        Scene scene = new Scene(content, 980, 640);
        scene.getStylesheets().add(Objects.requireNonNull(
                ChatApplication.class.getResource("style.css")).toExternalForm());

        stage.setTitle("PMS Chat - JavaFX preview");
        stage.setMinWidth(780);
        stage.setMinHeight(540);
        stage.setScene(scene);
        stage.show();
    }

    public static void main(String[] args) {
        launch(args);
    }
}
