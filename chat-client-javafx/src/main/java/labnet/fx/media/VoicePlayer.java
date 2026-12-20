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
    private final ObjectProperty<double[]> waveform=new SimpleObjectProperty<>(new double[0]);
    private double speed=1.0;private Path currentFile;
    private final BooleanProperty ready = new SimpleBooleanProperty();
    private final DoubleProperty playbackSpeed = new SimpleDoubleProperty(1.0);
    private Clip clip;
    private int generation;   // a clip that finishes opening after another message was chosen is closed

    /** Configures the playback ticker and stores the error reporting callback. */
    public VoicePlayer(Consumer<String> errors) {
        this.errors = errors;
        ticker.setCycleCount(Animation.INDEFINITE);
    }

    /** Play or pause {@code attachmentId}; another message stops the current one first. */
    public void toggle(long attachmentId, Path file) {toggle(attachmentId,file,1.0);}
    /** Toggles playback for attachmentId or loads its file at the requested rate. */
    public void toggle(long attachmentId, Path file,double rate) {
        if (current.get() == attachmentId) {   // still opening (clip == null): wait for it
            if (clip != null && playing.get()) pause();
            else if (clip != null) resume();
            return;
        }
        stop();
        currentFile=file;speed=rate;playbackSpeed.set(rate);current.set(attachmentId);
        open(file, rate, 0, true);
    }

    /** Opens file in the background at rate and restores the requested position fraction and playback state. */
    private void open(Path file, double rate, double fraction, boolean resumeAfterOpen) {
        int run = ++generation;
        Thread.ofVirtual().name("voice-open").start(() -> {
            Clip opened = null;
            try (var audio = AudioSystem.getAudioInputStream(file.toFile())) {
                var original=audio.getFormat();int channels=original.getChannels();
                var pcmFormat=new javax.sound.sampled.AudioFormat(original.getSampleRate(),16,channels,true,false);
                byte[] pcm;try(var decoded=AudioSystem.getAudioInputStream(pcmFormat,audio)){pcm=decoded.readNBytes(32*1024*1024+1);}
                if(pcm.length>32*1024*1024)throw new java.io.IOException("Voice too large to play");
                double[] peaks=labnet.media.VoiceAnalysis.waveform(pcm,channels,48);
                byte[] adjusted=labnet.media.VoiceAnalysis.speed(pcm,channels,rate);
                opened = AudioSystem.getClip();opened.open(pcmFormat,adjusted,0,adjusted.length);
                Clip ready = opened;
                Platform.runLater(() -> {if(run==generation)waveform.set(peaks);started(run, ready, fraction, resumeAfterOpen);});
            } catch (Exception failure) {
                if (opened != null) opened.close();
                Platform.runLater(() -> {
                    if (run != generation) return;
                    stop();
                    errors.accept("Cannot play this voice message (" + failure.getClass().getSimpleName() + ")");
                });
            }
        });
    }

    /** Installs the opened clip only for the current run, seeks to fraction and resumes when requested. */
    private void started(int run, Clip opened, double fraction, boolean resumeAfterOpen) {
        if (run != generation) { opened.close(); return; }
        clip = opened;
        opened.addLineListener(event -> {
            if (event.getType() == LineEvent.Type.STOP) Platform.runLater(() -> stopped(opened));
        });
        seek(fraction);
        ready.set(true);
        if (resumeAfterOpen) resume();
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

    /** Starts the clip and resumes progress updates. */
    private void resume() {
        clip.start();
        playing.set(true);
        ticker.play();
    }

    /** Pauses playback and records the current position. */
    private void pause() {
        clip.stop();
        playing.set(false);
        ticker.stop();
        tick();
    }

    /** Updates elapsed time and playback position from the current clip. */
    private void tick() {
        if (clip == null) return;
        long length = clip.getMicrosecondLength();
        long now = Math.min(length, clip.getMicrosecondPosition());
        position.set(length <= 0 ? 0 : (double) now / length);
        elapsedMillis.set(Math.round(now * speed / 1000));
    }

    /** Stops and forgets the current clip. */
    public void stop() {
        generation++;
        ready.set(false);
        ticker.stop();
        if (clip != null) { clip.close(); clip = null; }
        current.set(0);currentFile=null;waveform.set(new double[0]);
        playing.set(false);
        position.set(0);
        elapsedMillis.set(0);
    }

    /** Changes playback rate while retaining the current position. */
    public void changeSpeed(double rate){
        if (clip == null || !ready.get() || !Double.isFinite(rate) || rate < 0.5 || rate > 2 || rate == speed) return;
        boolean wasPlaying = playing.get();
        double fraction = (double) clip.getFramePosition() / Math.max(1, clip.getFrameLength());
        ready.set(false);
        ticker.stop();
        Clip previous = clip;
        clip = null;
        previous.close();
        playing.set(false);
        speed = rate;
        playbackSpeed.set(rate);
        open(currentFile, rate, fraction, wasPlaying);
    }
    /** Seek in original-message time, independent of the selected playback rate. */
    public void seek(double fraction) {
        if (clip == null || !Double.isFinite(fraction)) return;
        int last = Math.max(0, clip.getFrameLength() - 1);
        clip.setFramePosition((int) Math.round(Math.max(0, Math.min(1, fraction)) * last));
        tick();
    }
    /** Exposes whether the current audio clip is ready. */
    public ReadOnlyBooleanProperty readyProperty() { return ready; }
    /** Exposes the selected playback speed. */
    public ReadOnlyDoubleProperty playbackSpeedProperty() { return playbackSpeed; }
    /** Exposes waveform samples for the voice message display. */
    public ReadOnlyObjectProperty<double[]> waveformProperty(){return waveform;}
    /** Stops playback and releases the current clip. */
    @Override public void close() { stop(); }

    /** Exposes the current voice attachment ID. */
    public ReadOnlyLongProperty currentProperty() { return current; }
    /** Exposes whether audio is actively playing. */
    public ReadOnlyBooleanProperty playingProperty() { return playing; }
    /** Exposes the fractional playback position for the seek control. */
    public ReadOnlyDoubleProperty positionProperty() { return position; }
    /** Exposes the elapsed playback time in milliseconds. */
    public ReadOnlyLongProperty elapsedMillisProperty() { return elapsedMillis; }
}
