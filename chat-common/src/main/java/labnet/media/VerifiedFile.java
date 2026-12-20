package labnet.media;

import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.HexFormat;
import java.time.*;

/** Local media copies: verify the exact bytes that are copied, not just the source size. */
public final class VerifiedFile {
    /** Prevents construction of this file verification utility. */
    private VerifiedFile() {}
    /** Checks file against the expected byte size and SHA-256 digest. */
    public static boolean matches(Path file, long size, String sha256) {
        try {
            if (Files.size(file) != size) return false;
            try (var in = Files.newInputStream(file)) {
                var digest = digest(); byte[] buffer = new byte[65536]; long count = 0;
                for (int n; (n = in.read(buffer)) != -1;) { digest.update(buffer, 0, n); count += n; if (count > size) return false; }
                return count == size && HexFormat.of().formatHex(digest.digest()).equals(sha256);
            }
        } catch (IOException missing) { return false; }
    }
    /** Copies source to target through a temporary file and checks size and digest before publishing it. */
    public static void copy(Path source, Path target, long size, String sha256) throws IOException {
        Path destination = target.toAbsolutePath(); Files.createDirectories(destination.getParent());
        Path temporary = Files.createTempFile(destination.getParent(), ".pms-save-", ".part");
        try {
            var digest = digest(); long count = 0; byte[] buffer = new byte[65536];
            try (var in = Files.newInputStream(source); var out = Files.newOutputStream(temporary)) {
                for (int n; (n = in.read(buffer)) != -1;) {
                    count += n; if (count > size) throw new IOException("File integrity check failed");
                    digest.update(buffer, 0, n); out.write(buffer, 0, n);
                }
            }
            if (count != size || !HexFormat.of().formatHex(digest.digest()).equals(sha256)) throw new IOException("File integrity check failed");
            try { Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException fallback) { Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temporary); }
    }
    /** Creates a fresh SHA-256 digest for streaming file verification. */
    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    /** Deletes old generated files matching extension and olderThan in the account cache folder without descending
     * into subdirectories. */
    public static void prune(Path folder, String extension, Instant olderThan) throws IOException {
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) return;
        try (var files = Files.list(folder)) {
            for (Path file : files.toList()) {
                String name = file.getFileName().toString();
                if (!name.matches("[0-9]+\\." + java.util.regex.Pattern.quote(extension)) && !name.matches("\\.pms-[A-Za-z0-9_-]+\\.part")) continue;
                if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(olderThan)) Files.deleteIfExists(file);
            }
        }
    }
}
