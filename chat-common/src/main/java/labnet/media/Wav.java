package labnet.media;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Step 9: the WAV format of voice messages, uncompressed PCM. The server reads the header to check that an
 * upload marked as voice really is audio and to compute its duration itself instead of trusting the client.
 */
public final class Wav {
    /** The client records 16 kHz, 16-bit, mono: about 32 KB per second. */
    public static final int SAMPLE_RATE = 16_000, BITS = 16, CHANNELS = 1;
    public static final String CONTENT_TYPE = "audio/wav";
    /** The header must be found in the first bytes of the file; larger extra chunks are not accepted. */
    public static final int HEADER_LIMIT = 4096;
    /** Same bounds as the CHECK constraints of {@code voice_messages}. */
    public static final int MIN_RATE = 8_000, MAX_RATE = 192_000, MAX_DURATION_MS = 900_000;

    /** What the header says. {@code dataBytes} is the size of the audio samples. */
    public record Info(int sampleRate, int channels, int bits, long dataBytes, int durationMs, String codec) {}

    /** Prevents construction of this WAV format utility. */
    private Wav() {}

    /** Parses head against the declared file size and validates mono or stereo PCM with 8 or 16 bits, 8 to 192 kHz
     * and a duration from 1 ms to 15 minutes. */
    public static Info parse(byte[] head, long fileSize) throws IOException {
        var in = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
        if (head.length < 12 || in.getInt(0) != 0x46464952 || in.getInt(8) != 0x45564157)   // "RIFF", "WAVE"
            throw new IOException("Not a WAV file");
        int position = 12, rate = 0, channels = 0, bits = 0, format = 0;
        while (position + 8 <= head.length) {
            int id = in.getInt(position);
            long size = Integer.toUnsignedLong(in.getInt(position + 4));
            int body = position + 8;
            if (id == 0x20746d66) {   // "fmt "
                if (size < 16 || body + 16 > head.length) throw new IOException("Short fmt chunk");
                format = Short.toUnsignedInt(in.getShort(body));
                channels = Short.toUnsignedInt(in.getShort(body + 2));
                rate = in.getInt(body + 4);
                bits = Short.toUnsignedInt(in.getShort(body + 14));
            } else if (id == 0x61746164) {   // "data"
                if (format != 1) throw new IOException("Only PCM audio is accepted");
                if (channels < 1 || channels > 2 || (bits != 8 && bits != 16) || rate < MIN_RATE || rate > MAX_RATE)
                    throw new IOException("Unsupported audio format");
                if (size == 0 || body + size > fileSize) throw new IOException("Audio data does not match the file size");
                long bytesPerSecond = (long) rate * channels * (bits / 8);
                long duration = size * 1000 / bytesPerSecond;
                if (duration < 1 || duration > MAX_DURATION_MS) throw new IOException("Voice message must last 1 ms to 15 minutes");
                return new Info(rate, channels, bits, size, (int) duration, bits == 16 ? "pcm_s16le" : "pcm_u8");
            }
            position = body + (int) Math.min(size + (size & 1), HEADER_LIMIT);   // chunks are padded to an even size
        }
        throw new IOException("No audio data in the first " + HEADER_LIMIT + " bytes");
    }

    /** Wraps 16-bit little-endian PCM samples in a 44-byte WAV header using the supplied sample rate and channel
     * count. */
    public static byte[] pcm16(byte[] samples, int sampleRate, int channels) {
        var out = ByteBuffer.allocate(44 + samples.length).order(ByteOrder.LITTLE_ENDIAN);
        out.putInt(0x46464952).putInt(36 + samples.length).putInt(0x45564157);
        out.putInt(0x20746d66).putInt(16).putShort((short) 1).putShort((short) channels).putInt(sampleRate)
                .putInt(sampleRate * channels * 2).putShort((short) (channels * 2)).putShort((short) 16);
        out.putInt(0x61746164).putInt(samples.length).put(samples);
        return out.array();
    }
}
