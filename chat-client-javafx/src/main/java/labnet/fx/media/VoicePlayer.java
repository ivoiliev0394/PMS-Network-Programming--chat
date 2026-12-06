package labnet.fx.media;

import javafx.animation.Animation;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.beans.property.*;
import javafx.util.Duration;

import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.Clip;
import javax.sound.sampled.LineEvent;
import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * Step 9: plays one voice message at a time with javax.sound (the same API that records it, no extra
 * library). Opening the clip reads the file, so it happens on a virtual thread; the properties change only
 * on the JavaFX thread, where the message cells listen to them.
 */
public final class VoicePlayer implements AutoCloseable {
    private final LongProperty current = new SimpleLongProperty();      // attachment id; 0 = nothing loaded
    private final BooleanProperty playing = new SimpleBooleanProperty();
    private final DoubleProperty position = new SimpleDoubleProperty();  // 0..1
    private final LongProperty elapsedMillis = new SimpleLongProperty();
    private final Timeline ticker = new Timeline(new KeyFrame(Duration.millis(100), e -> tick()));
    private final Consumer<String> errors;
    private Clip clip;
    private int generation;   // a clip that finishes opening after another message was chosen is closed

    public VoicePlayer(Consumer<String> errors) {
        this.errors = errors;
        ticker.setCycleCount(Animation.INDEFINITE);
    }

    /** Play or pause {@code attachmentId}; another message stops the current one first. */
    public void toggle(long attachmentId, Path file) {
        if (current.get() == attachmentId) {   // still opening (clip == null): wait for it
            if (clip != null && playing.get()) pause();
            else if (clip != null) resume();
            return;
        }
        stop();
        current.set(attachmentId);
        int run = ++generation;
        Thread.ofVirtual().name("voice-open").start(() -> {
            Clip opened = null;
            try (var audio = AudioSystem.getAudioInputStream(file.toFile())) {
                opened = AudioSystem.getClip();
                opened.open(audio);
                Clip ready = opened;
                Platform.runLater(() -> started(run, ready));
            } catch (Exception failure) {
                if (opened != null) opened.close();
                Platform.runLater(() -> {
                    if (run != generation) return;
                    current.set(0);
                    errors.accept("Cannot play this voice message (" + failure.getClass().getSimpleName() + ")");
                });
            }
        });
    }

    private void started(int run, Clip opened) {
        if (run != generation) { opened.close(); return; }
        clip = opened;
        opened.addLineListener(event -> {
            if (event.getType() == LineEvent.Type.STOP) Platform.runLater(() -> stopped(opened));
        });
        resume();
    }

    /** STOP comes after pause() and at the end; only the end rewinds. */
    private void stopped(Clip source) {
        if (source != clip || source.getFramePosition() < source.getFrameLength()) return;
        source.setFramePosition(0);
        playing.set(false);
        ticker.stop();
        position.set(0);
        elapsedMillis.set(0);
    }

    private void resume() {
        clip.start();
        playing.set(true);
        ticker.play();
    }

    private void pause() {
        clip.stop();
        playing.set(false);
        ticker.stop();
        tick();
    }

    private void tick() {
        if (clip == null) return;
        long length = clip.getMicrosecondLength();
        long now = clip.getMicrosecondPosition() % Math.max(1, length);
        position.set(length <= 0 ? 0 : (double) now / length);
        elapsedMillis.set(now / 1000);
    }

    /** Stops and forgets the current clip. */
    public void stop() {
        generation++;
        ticker.stop();
        if (clip != null) { clip.close(); clip = null; }
        current.set(0);
        playing.set(false);
        position.set(0);
        elapsedMillis.set(0);
    }

    @Override public void close() { stop(); }

    public ReadOnlyLongProperty currentProperty() { return current; }
    public ReadOnlyBooleanProperty playingProperty() { return playing; }
    public ReadOnlyDoubleProperty positionProperty() { return position; }
    public ReadOnlyLongProperty elapsedMillisProperty() { return elapsedMillis; }
}
