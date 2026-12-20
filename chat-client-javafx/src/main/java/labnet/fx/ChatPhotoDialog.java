package labnet.fx;

import javafx.application.Platform;
import javafx.scene.control.*;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.beans.binding.Bindings;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.Screen;
import javafx.stage.Stage;
import javafx.stage.FileChooser;
import javafx.stage.Window;
import labnet.fx.model.AccountContext;
import labnet.media.PhotoPreparation;
import labnet.protocol.JsonCodec;
import java.io.ByteArrayInputStream;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;

/** Account-bound, on-demand photo management. No local paths are sent to the server. */
final class ChatPhotoDialog {
    /** Opens a portrait dialog under owner for username or a positive group chat ID. The edit flag enables changes
     * through account. */
    static void show(AccountContext account, Window owner, String username, long chat, boolean edit) {
        boolean group=chat>0;
        var d=new Dialog<Void>(); d.initOwner(owner); d.setTitle(group?"Group photo":"Profile photo"); d.setResizable(true);
        // Reserve the preview area even before the asynchronous GET returns. Only the image
        // shrinks when the window is resized; the status and action buttons keep their space.
        var image=new ImageView(); image.setPreserveRatio(true); image.setSmooth(true);
        var placeholder=new Label("Loading…");
        placeholder.visibleProperty().bind(image.imageProperty().isNull());
        var preview=new StackPane(placeholder,image);
        preview.setMinSize(0,0); preview.setPrefSize(320,280);
        image.fitWidthProperty().bind(Bindings.max(1,Bindings.min(320,preview.widthProperty().subtract(12))));
        image.fitHeightProperty().bind(Bindings.max(1,Bindings.min(280,preview.heightProperty().subtract(12))));
        var status=new Label("Loading…"); status.setWrapText(true);
        var choose=new Button("Choose PNG / JPEG"); var remove=new Button("Remove photo");
        var actions=new VBox(10,status); actions.setAlignment(Pos.CENTER);
        actions.setMinHeight(Region.USE_PREF_SIZE);
        var content=new BorderPane(); content.setPadding(new Insets(16));
        content.setCenter(preview); content.setBottom(actions);
        BorderPane.setMargin(actions,new Insets(10,0,0,0));
        status.setMaxWidth(Double.MAX_VALUE); status.setMinHeight(Region.USE_PREF_SIZE);
        image.visibleProperty().bind(image.imageProperty().isNotNull()); image.managedProperty().bind(image.visibleProperty());
        choose.getStyleClass().addAll("management-button","management-primary");
        remove.getStyleClass().addAll("management-button","management-danger");
        choose.setMaxWidth(Double.MAX_VALUE); remove.setMaxWidth(Double.MAX_VALUE);
        if(edit) actions.getChildren().addAll(choose,remove);
        d.getDialogPane().setPrefSize(440,edit?500:390);
        d.getDialogPane().setMinSize(340,edit?390:290);
        d.getDialogPane().setContent(content); d.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
        d.getDialogPane().getStyleClass().addAll("auth-dialog","management-dialog"); FontScale.style(d.getDialogPane());
        d.getDialogPane().lookupButton(ButtonType.CLOSE).getStyleClass().addAll("management-button","management-secondary");
        java.util.function.Consumer<Boolean> busy=value->{choose.setDisable(value);remove.setDisable(value || image.getImage() == null);};
        java.util.function.Consumer<com.fasterxml.jackson.databind.node.ObjectNode> call=request->{
            busy.accept(true);
            account.operation(request).whenComplete((reply,error)->{
                boolean saved=request.path("type").asText().endsWith("_SET");
                // A successful write must update the account even if its dialog was closed.
                if(error==null && saved && !group && edit && account.name().equals(username)) account.refreshOwnPhoto();
                if(!d.isShowing())return;
                busy.accept(false);
                if(error!=null){placeholder.setText("Photo unavailable");status.setText(UiText.describe(error));return;}
                try {
                    var photo=reply.path("photo");
                    image.setImage(photo.isTextual()?new Image(new ByteArrayInputStream(Base64.getDecoder().decode(photo.asText()))):null);
                    status.setText(photo.isTextual()?(saved?"Photo saved on server":"Photo loaded"):(saved?"Photo removed":"No photo"));
                    placeholder.setText("No photo");
                    remove.setDisable(!photo.isTextual());
                } catch(IllegalArgumentException ex){status.setText("Invalid photo response");}
            });
        };
        var get=JsonCodec.object(group?"GROUP_PHOTO_GET":"PROFILE_PHOTO_GET");
        if(group)get.put("chatId",chat);else get.put("username",username);
        java.util.function.Supplier<com.fasterxml.jackson.databind.node.ObjectNode> set=()->{
            var n=JsonCodec.object(group?"GROUP_PHOTO_SET":"PROFILE_PHOTO_SET");if(group)n.put("chatId",chat);return n;
        };
        remove.setOnAction(e->call.accept(set.get().putNull("photo")));
        choose.setOnAction(e->{
            var picker=new FileChooser();picker.getExtensionFilters().add(new FileChooser.ExtensionFilter("PNG / JPEG","*.png","*.jpg","*.jpeg"));
            var file=picker.showOpenDialog(d.getDialogPane().getScene().getWindow());if(file==null)return;
            busy.accept(true); status.setText("Checking photo…");
            CompletableFuture.supplyAsync(()->{
                try {
                    return PhotoPreparation.prepare(file.toPath());
                } catch(Exception ex){throw new java.util.concurrent.CompletionException(ex);}
            }).whenComplete((photo,error)->Platform.runLater(()->{
                if(!d.isShowing())return;
                if(error!=null){busy.accept(false);status.setText("Cannot prepare image. Choose a valid PNG or JPEG under 25 MiB (up to 40 megapixels).");}
                else call.accept(set.get().put("photo",photo));
            }));
        });
        d.setOnShown(e->{
            // Dialog's automatic initial size was based on an empty/unmanaged ImageView.
            // Set the actual window size after CSS and the native peer have been created.
            var screen=owner==null?Screen.getPrimary():Screen.getScreensForRectangle(owner.getX(),owner.getY(),owner.getWidth(),owner.getHeight())
                    .stream().findFirst().orElse(Screen.getPrimary());
            var bounds=screen.getVisualBounds();
            double maxWidth=Math.max(1,bounds.getWidth()-24), maxHeight=Math.max(1,bounds.getHeight()-24);
            if(d.getDialogPane().getScene().getWindow() instanceof Stage stage) {
                if(!stage.minWidthProperty().isBound()) stage.setMinWidth(Math.min(380,maxWidth));
                if(!stage.minHeightProperty().isBound()) stage.setMinHeight(Math.min(edit?445:345,maxHeight));
            }
            d.setWidth(Math.min(460,maxWidth)); d.setHeight(Math.min(edit?550:440,maxHeight));
            // Recenter inside the owner's monitor after setting the final size.
            d.setX(bounds.getMinX()+(bounds.getWidth()-d.getWidth())/2);
            d.setY(bounds.getMinY()+(bounds.getHeight()-d.getHeight())/2);
            call.accept(get);
        });d.show();
    }
}
