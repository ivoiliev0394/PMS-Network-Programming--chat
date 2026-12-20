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

    /** Identifies the transferred file by name, direction and attachment ID. */
    Transfer(String fileName, Direction direction, long attachmentId) {
        this.fileName = fileName;
        this.direction = direction;
        this.attachmentId = attachmentId;
    }

    /** Stores the transfer handle so the UI can cancel the operation. */
    void attach(FileTransfer<?> handle) { this.handle = handle; }

    /** Updates the fraction and status from bytes done and total, using indeterminate progress for an unknown
     * total. */
    void progress(long done, long total) {
        progress.set(total <= 0 ? -1 : (double) done / total);
        detail.set(labnet.fx.UiText.size(done) + " of " + labnet.fx.UiText.size(total));
    }

    /** Marks progress complete and displays the supplied completion text. */
    void done(String text) { progress.set(1); detail.set(text); phase.set(Phase.DONE); }
    /** Sets the failed phase and displays the supplied error text. */
    void fail(String text) { detail.set(text); phase.set(Phase.FAILED); }

    /** Stops a running transfer; the result then ends with a cancellation. */
    public void cancel() { if (handle != null && phase.get() == Phase.RUNNING) handle.cancel(); }

    /** Returns the displayed filename. */
    public String fileName() { return fileName; }
    /** Returns whether the transfer is an upload or a download. */
    public Direction direction() { return direction; }
    /** Returns the attachment identifier associated with this transfer. */
    public long attachmentId() { return attachmentId; }
    /** Checks whether the transfer is still running. */
    public boolean running() { return phase.get() == Phase.RUNNING; }
    /** Exposes fractional progress for JavaFX controls. */
    public ReadOnlyDoubleProperty progressProperty() { return progress; }
    /** Exposes changes to the transfer's lifecycle phase. */
    public ReadOnlyObjectProperty<Phase> phaseProperty() { return phase; }
    /** Exposes the transfer's human-readable status text. */
    public ReadOnlyStringProperty detailProperty() { return detail; }
}
