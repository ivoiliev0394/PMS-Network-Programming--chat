package labnet.fx;

import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.fxml.FXML;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.TextField;

/** Local UI preview. Network actions are added in the next substep. */
public final class MainController {
    @FXML private ListView<String> accountList;
    @FXML private ListView<String> messagesList;
    @FXML private ComboBox<String> recipientChoice;
    @FXML private TextField messageInput;
    @FXML private Label activeAccountLabel;
    @FXML private Label previewStateLabel;

    private final ObservableList<String> messages = FXCollections.observableArrayList();

    @FXML
    private void initialize() {
        accountList.setItems(FXCollections.observableArrayList("ana", "boris", "iva"));
        messagesList.setItems(messages);
        recipientChoice.setItems(FXCollections.observableArrayList("Everyone", "ana", "boris", "iva"));
        recipientChoice.getSelectionModel().selectFirst();

        accountList.getSelectionModel().selectedItemProperty().addListener(
                (observable, previous, selected) -> {
                    activeAccountLabel.setText(selected == null ? "No account selected" : "Active: " + selected);
                    updatePreviewState();
                });
        accountList.getSelectionModel().select("ana");
        messages.add("[System] JavaFX interface is ready. These are LOCAL previews, not server messages.");
        messages.add("[System] Next: connect this interface to ChatServer (localhost:9000).");
        updatePreviewState();
    }

    private void updatePreviewState() {
        previewStateLabel.setText("PREVIEW ONLY  |  Not connected to server");
    }

    @FXML
    private void sendPreview() {
        String sender = accountList.getSelectionModel().getSelectedItem();
        String recipient = recipientChoice.getValue();
        String body = messageInput.getText().trim();
        if (sender == null || recipient == null || body.isEmpty()) return;
        messages.add("[Local preview] " + sender + " -> " + recipient + ": " + body);
        messageInput.clear();
        messagesList.scrollTo(messages.size() - 1);
        messageInput.requestFocus();
    }
}
