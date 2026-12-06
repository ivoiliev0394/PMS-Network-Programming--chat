package labnet.fx.model;

import javafx.beans.property.*;
import labnet.client.FileTransfer;

/**
 * Step 9: one upload or download as the UI shows it. Changed only on the JavaFX thread (FileTransfer
 * reports there), so the cells can simply listen to the properties.
 */
public final class Transfer {
    public enum Direction { UPLOAD, DOWNLOAD }
    public enum Phase { RUNNING, DONE, FAILED }

    private final String fileName;
    private final Direction direction;
    private final long attachmentId;   // 0 for an upload until the server gives one
    private final DoubleProperty progress = new SimpleDoubleProperty(-1);   // -1: not known yet
    private final ObjectProperty<Phase> phase = new SimpleObjectProperty<>(Phase.RUNNING);
    private final StringProperty detail = new SimpleStringProperty("Preparing…");
    private FileTransfer<?> handle;

    Transfer(String fileName, Direction direction, long attachmentId) {
        this.fileName = fileName;
        this.direction = direction;
        this.attachmentId = attachmentId;
    }

    void attach(FileTransfer<?> handle) { this.handle = handle; }

    void progress(long done, long total) {
        progress.set(total <= 0 ? -1 : (double) done / total);
        detail.set(labnet.fx.UiText.size(done) + " of " + labnet.fx.UiText.size(total));
    }

    void done(String text) { progress.set(1); detail.set(text); phase.set(Phase.DONE); }
    void fail(String text) { detail.set(text); phase.set(Phase.FAILED); }

    /** Stops a running transfer; the result then ends with a cancellation. */
    public void cancel() { if (handle != null && phase.get() == Phase.RUNNING) handle.cancel(); }

    public String fileName() { return fileName; }
    public Direction direction() { return direction; }
    public long attachmentId() { return attachmentId; }
    public boolean running() { return phase.get() == Phase.RUNNING; }
    public ReadOnlyDoubleProperty progressProperty() { return progress; }
    public ReadOnlyObjectProperty<Phase> phaseProperty() { return phase; }
    public ReadOnlyStringProperty detailProperty() { return detail; }
}
