package labnet.fx.media;

import labnet.media.Wav;

import javax.sound.sampled.*;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

/**
 * Step 9: records the default microphone as 16 kHz, 16-bit mono PCM (32 KB per second) and writes a WAV
 * file. The line is read on a virtual thread, never on the JavaFX thread. A recording stops by itself
 * after {@link #MAX_SECONDS}.
 */
public final class VoiceRecorder {
    public static final int MAX_SECONDS = 600, MIN_MILLIS = 500;
    private static final AudioFormat FORMAT = new AudioFormat(Wav.SAMPLE_RATE, Wav.BITS, Wav.CHANNELS, true, false);
    private static final int BYTES_PER_SECOND = Wav.SAMPLE_RATE * Wav.BITS / 8 * Wav.CHANNELS;

    private final TargetDataLine line;
    private final CompletableFuture<byte[]> samples = new CompletableFuture<>();
    private final long started = System.nanoTime();
    private volatile boolean running = true, discarded;
    private boolean released;

    private VoiceRecorder(TargetDataLine line) { this.line = line; }

    /** Opens the microphone and starts recording; fails if there is no usable microphone. */
    public static VoiceRecorder start() throws LineUnavailableException {
        var info = new DataLine.Info(TargetDataLine.class, FORMAT);
        if (!AudioSystem.isLineSupported(info)) throw new LineUnavailableException("No microphone supports 16 kHz mono");
        var line = (TargetDataLine) AudioSystem.getLine(info);
        try { line.open(FORMAT, BYTES_PER_SECOND / 5); line.start(); }
        catch (LineUnavailableException | RuntimeException failure) { line.close(); throw failure; }
        var recorder = new VoiceRecorder(line);
        Thread.ofVirtual().name("voice-recorder").start(recorder::capture);
        return recorder;
    }

    private void capture() {
        var buffer = new byte[BYTES_PER_SECOND / 10];   // 100 ms
        var recorded = new ByteArrayOutputStream(BYTES_PER_SECOND * 10);
        long limit = (long) BYTES_PER_SECOND * MAX_SECONDS;
        try {
            while (running && recorded.size() < limit) {
                int read = line.read(buffer, 0, buffer.length);
                if (read <= 0) break;
                recorded.write(buffer, 0, read);
            }
        } finally {
            try { releaseLine(); samples.complete(discarded ? new byte[0] : recorded.toByteArray()); } catch(RuntimeException failure){samples.completeExceptionally(failure);}
        }
    }

    public long elapsedMillis() { return (System.nanoTime() - started) / 1_000_000; }

    /** True when the recording stopped by itself at the time limit. */
    public boolean finished() { return samples.isDone(); }

    /**
     * Stops and writes the WAV into {@code folder}. Completes with null when the recording is shorter than
     * {@link #MIN_MILLIS} (a click by mistake) or was discarded.
     */
    public CompletableFuture<Path> stop(Path folder) {
        running = false;
        releaseAsync();
        return samples.thenApplyAsync(pcm -> {
            if (discarded || pcm.length < BYTES_PER_SECOND * MIN_MILLIS / 1000) return null;
            try {
                labnet.media.PrivateFiles.directory(folder);
                Path file = Files.createTempFile(folder, "voice-", ".wav");
                labnet.media.PrivateFiles.file(file);
                Files.write(file, Wav.pcm16(pcm, Wav.SAMPLE_RATE, Wav.CHANNELS));
                return file;
            } catch (IOException failure) {
                throw new java.io.UncheckedIOException(failure);
            }
        }, runnable -> Thread.ofVirtual().start(runnable));
    }

    private synchronized void releaseLine() {
        if(released)return;
        try { line.stop(); } finally { line.close(); released=true; }
    }
    private void releaseAsync() {
        Thread.ofVirtual().name("release-voice-recorder").start(()->{try{releaseLine();}catch(RuntimeException failure){samples.completeExceptionally(failure);}});
    }
    /** Cancels without writing a file; waits for actual device release off the UI thread. */
    public CompletableFuture<Void> discardAndRelease() {
        discarded = true;
        running = false;
        releaseAsync();
        return samples.thenApply(ignored -> null);
    }
    public void discard() { discardAndRelease(); }
}
