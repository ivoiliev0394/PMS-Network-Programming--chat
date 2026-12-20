package labnet.fx.media;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.SourceDataLine;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Step 10: the notification sound, a short two-note chime made in code (16-bit PCM, no sound file). It plays
 * on a virtual thread, so the JavaFX thread never waits for the sound card; several notifications within
 * MIN_GAP_MS give one sound. A computer without an audio device stays silent.
 */
public final class NotificationSound {
    private static final float RATE = 44_100f;
    private static final long MIN_GAP_MS = 1_200;
    private static final AudioFormat FORMAT = new AudioFormat(RATE, 16, 1, true, false);
    private final byte[] chime = chime();
    private final AtomicLong last = new AtomicLong(System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(MIN_GAP_MS));

    /** Schedules a sound unless another notification played too recently. */
    public void play() {
        long now = System.nanoTime(), before = last.get();
        if (now - before < TimeUnit.MILLISECONDS.toNanos(MIN_GAP_MS) || !last.compareAndSet(before, now)) return;
        Thread.ofVirtual().name("notification-sound").start(this::playNow);
    }

    /** Opens an audio output line and plays the notification tone. */
    private void playNow() {
        try (SourceDataLine line = AudioSystem.getSourceDataLine(FORMAT)) {
            line.open(FORMAT, chime.length);
            line.start();
            line.write(chime, 0, chime.length);
            line.drain();
        } catch (LineUnavailableException | IllegalArgumentException | SecurityException noAudio) {
            // no sound device (or it is busy): the pop-up still shows
        }
    }

    /** A5 (880 Hz) for 90 ms, then E6 (1318.5 Hz) for 160 ms; each note starts softly and fades out. */
    private static byte[] chime() {
        double[][] notes = {{880.0, 0.090}, {1318.5, 0.160}};
        int total = 0;
        for (double[] note : notes) total += (int) (RATE * note[1]);
        byte[] pcm = new byte[total * 2];
        int at = 0;
        for (double[] note : notes) {
            int samples = (int) (RATE * note[1]);
            for (int i = 0; i < samples; i++) {
                double t = i / RATE;
                double attack = Math.min(1.0, i / (RATE * 0.004));   // 4 ms, no click at the start
                double decay = Math.exp(-t / (note[1] * 0.45));
                double tail = Math.min(1.0, (samples - i) / (RATE * 0.004));   // 4 ms, no click at the end
                double value = Math.sin(2 * Math.PI * note[0] * t) * attack * decay * tail * 0.35;
                short sample = (short) Math.round(value * Short.MAX_VALUE);
                pcm[at++] = (byte) sample;           // little-endian
                pcm[at++] = (byte) (sample >> 8);
            }
        }
        return pcm;
    }
}
