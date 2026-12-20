package labnet.fx;

import javafx.collections.ListChangeListener;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.stage.Stage;
import javafx.stage.Window;
import java.util.Objects;

/** Keep the OS caption and window controls, including Snap and keyboard shortcuts. */
final class Leafgram {
    private static final String LOGO = Objects.requireNonNull(Leafgram.class.getResource("leafgram.png")).toExternalForm();
    private static final Image ICON = new Image(LOGO);
    /** Prevents construction of this branding utility. */
    private Leafgram() {}

    /** Creates a logo view fitted to the requested size. */
    static ImageView logo(int size) {
        var view = new ImageView(ICON);
        view.setFitWidth(size);
        view.setFitHeight(size);
        view.setSmooth(true);
        return view;
    }

    /** Installs the Leafgram title and application icon on the primary stage. */
    static void install(Stage primary) {
        primary.setTitle("Leafgram");
        primary.getIcons().setAll(ICON);
        // DialogPane and the call / image viewers also create their own stages.
        Window.getWindows().addListener((ListChangeListener<Window>) changes -> {
            while (changes.next()) for (Window w : changes.getAddedSubList()) {
                if (w instanceof Stage stage && stage != primary) stage.getIcons().setAll(ICON);
            }
        });
    }
}
