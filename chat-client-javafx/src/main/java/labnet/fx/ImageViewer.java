package labnet.fx;

import javafx.beans.binding.Bindings;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.stage.FileChooser;
import javafx.stage.Screen;
import javafx.stage.Stage;
import javafx.stage.Window;
import labnet.fx.model.AccountContext;
import labnet.protocol.ChatMessage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Step 9 extension: an image from the chat in its own window, scaled to fit, with "Save as…" (a copy of the
 * cached file, already checked by SHA-256, so nothing is downloaded again). Esc closes it.
 */
final class ImageViewer {
    /** Prevents construction of this image viewer utility. */
    private ImageViewer() {}

    /** Opens the cached image under owner using the attachment metadata in file and available screen area. */
    static void show(Window owner, ChatMessage.Attachment file, Path cached) {
        var screen = owner == null ? Screen.getPrimary().getVisualBounds()
                : Screen.getScreensForRectangle(owner.getX(), owner.getY(), owner.getWidth(), owner.getHeight()).stream()
                    .findFirst().orElse(Screen.getPrimary()).getVisualBounds();
        // A picture bigger than twice the screen is decoded at that size: enough to fill the window, far less memory
        // than a 40 MP original. A smaller one keeps its own size (asking for a bigger size would blow it up).
        AccountContext.ImageSize size = null;
        try { size = AccountContext.imageSize(cached); } catch (IOException unreadable) { /* shown as an error below */ }
        double maxWidth = screen.getWidth() * 2, maxHeight = screen.getHeight() * 2;
        var image = size != null && (size.width() > maxWidth || size.height() > maxHeight)
                ? new Image(cached.toUri().toString(), maxWidth, maxHeight, true, true, true)
                : new Image(cached.toUri().toString(), true);
        var view = new ImageView(image);
        view.setPreserveRatio(true);
        view.setSmooth(true);
        view.setAccessibleText("Image " + file.fileName());
        var canvas = new StackPane(view);
        canvas.getStyleClass().add("image-viewer");
        canvas.setMinSize(0, 0);
        // Never larger than the picture itself, never larger than the window.
        view.fitWidthProperty().bind(Bindings.min(image.widthProperty(), Bindings.max(1.0, canvas.widthProperty().subtract(24))));
        view.fitHeightProperty().bind(Bindings.min(image.heightProperty(), Bindings.max(1.0, canvas.heightProperty().subtract(24))));

        String about = file.fileName() + "  ·  " + UiText.size(file.size())
                + (size == null ? "" : "  ·  " + size.width() + " × " + size.height());
        var info = new Label(about);
        info.getStyleClass().add("image-viewer-info");
        info.setMinWidth(0);
        image.errorProperty().addListener((observable, before, failed) -> {
            if (failed) info.setText(about + "  ·  cannot be shown");
        });
        var stage = new Stage();
        var save = new Button("Save as…");
        save.getStyleClass().add("secondary-button");
        save.setOnAction(event -> saveCopy(stage, file, cached));
        var close = new Button("Close");
        close.getStyleClass().add("primary-button");
        close.setOnAction(event -> stage.close());
        var spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        var bar = new HBox(10, info, spacer, save, close);
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.setPadding(new Insets(10, 14, 10, 14));
        bar.getStyleClass().add("image-viewer-bar");

        var scene = new Scene(new BorderPane(canvas, null, null, bar, null),
                Math.min(1000, screen.getWidth() * 0.85), Math.min(760, screen.getHeight() * 0.85));
        FontScale.style(scene);
        scene.setOnKeyPressed(event -> { if (event.getCode() == KeyCode.ESCAPE) stage.close(); });
        if (owner != null) stage.initOwner(owner);
        stage.setTitle(file.fileName() + " | Leafgram");
        stage.setScene(scene);
        stage.show();
        close.requestFocus();
    }

    /** Prompts from stage for a destination and saves a copy of cached using file's suggested name. */
    private static void saveCopy(Stage stage, ChatMessage.Attachment file, Path cached) {
        var chooser = new FileChooser();
        chooser.setTitle("Save image");
        ConversationActions.configureSaveChooser(chooser, file.fileName().replaceAll("[<>:\"/\\\\|?*]", "_"));
        var target = chooser.showSaveDialog(stage);
        if (target == null) return;
        java.util.concurrent.CompletableFuture.runAsync(()-> {
            try { labnet.media.VerifiedFile.copy(cached, target.toPath(), file.size(), file.sha256()); }
            catch (IOException failure) { throw new java.util.concurrent.CompletionException(failure); }
        }).whenComplete((ignored,error)->javafx.application.Platform.runLater(()-> {
            if (error != null) ConversationActions.error("Image not saved", UiText.describe(error.getCause()));
        }));
    }
}
