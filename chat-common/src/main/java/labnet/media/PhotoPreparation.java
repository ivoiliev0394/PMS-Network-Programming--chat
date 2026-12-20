package labnet.media;

import javax.imageio.*;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.util.Base64;

/** Client-side portrait preparation. The server still validates the original protocol limits. */
public final class PhotoPreparation {
    /** Prevents construction of this photo preparation utility. */
    private PhotoPreparation() {}
    /** Loads the image at path and returns validated Base64, resizing or recompressing when needed. */
    public static String prepare(Path path) throws IOException {
        final int max = 25 * 1024 * 1024;
        byte[] raw;
        try (var in = Files.newInputStream(path)) { raw = in.readNBytes(max + 1); }
        if (raw.length == 0 || raw.length > max) throw new IOException("Choose a PNG or JPEG under 25 MiB.");
        if (raw.length <= ChatPhoto.MAX_BYTES) {
            try { return ChatPhoto.validate(Base64.getEncoder().encodeToString(raw)); }
            catch (IOException invalidOrLargeDimensions) { /* inspect below */ }
        }
        BufferedImage source;
        try (var in = new MemoryCacheImageInputStream(new ByteArrayInputStream(raw))) {
            var readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) throw new IOException("Invalid image.");
            var reader = readers.next();
            try {
                reader.setInput(in, true, true);
                String format = reader.getFormatName();
                if (!format.equalsIgnoreCase("PNG") && !format.equalsIgnoreCase("JPEG")) throw new IOException("PNG or JPEG only.");
                int w = reader.getWidth(0), h = reader.getHeight(0);
                if (w < 1 || h < 1 || (long) w * h > 40_000_000L) throw new IOException("Image dimensions are too large.");
                int sample = Math.max(1, Math.max(w, h) / 1024);
                var param = reader.getDefaultReadParam(); param.setSourceSubsampling(sample, sample, 0, 0);
                source = reader.read(0, param);
            } finally { reader.dispose(); }
        }
        if (source == null) throw new IOException("Invalid image.");
        for (int side : new int[]{512, 400, 320, 256, 192, 128, 96, 64}) {
            double ratio = Math.min(1, (double) side / Math.max(source.getWidth(), source.getHeight()));
            int w = Math.max(1, (int) Math.round(source.getWidth() * ratio));
            int h = Math.max(1, (int) Math.round(source.getHeight() * ratio));
            var scaled = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            var g = scaled.createGraphics();
            try { g.setColor(Color.WHITE); g.fillRect(0, 0, w, h); g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC); g.drawImage(source, 0, 0, w, h, null); }
            finally { g.dispose(); }
            for (float quality : new float[]{0.9f, 0.75f, 0.6f, 0.45f, 0.3f}) {
                var bytes = new ByteArrayOutputStream(); var writer = ImageIO.getImageWritersByFormatName("jpeg").next();
                try (var out = new MemoryCacheImageOutputStream(bytes)) {
                    writer.setOutput(out); var param = writer.getDefaultWriteParam();
                    param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT); param.setCompressionQuality(quality);
                    writer.write(null, new IIOImage(scaled, null, null), param); out.flush();
                } finally { writer.dispose(); }
                if (bytes.size() <= ChatPhoto.MAX_BYTES) return ChatPhoto.validate(Base64.getEncoder().encodeToString(bytes.toByteArray()));
            }
        }
        throw new IOException("Cannot prepare this image.");
    }
}
