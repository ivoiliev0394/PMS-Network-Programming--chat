package labnet.fx;

import labnet.client.ChatService;
import labnet.client.ChatService.State;

import javax.net.ssl.SSLException;
import java.io.EOFException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

import static java.util.Map.entry;

/** English texts for states, server error codes and client-side failures. */
public final class UiText {
    private static final Map<String, String> CODES = Map.ofEntries(
            entry("TLS_REQUIRED", "A secure TLS connection is required"),
            entry("AUTH_FAILED", "Invalid username or password"),
            entry("PASSWORD_POLICY", "Password must contain 12–128 characters"),
            entry("PASSWORD_REQUIRED", "Password login is required"),
            entry("AUTH_LIMIT", "Too many login attempts"),
            entry("AUTH_REQUIRED", "Authentication required"),
            entry("AUTH_PENDING", "Authentication is still in progress"),
            entry("ALREADY_AUTHENTICATED", "Connection is already authenticated"),
            entry("NOT_LOGGED_IN", "You are not logged in"),
            entry("ALREADY_LOGGED_IN", "You are already logged in"),
            entry("NAME_IN_USE", "Username is already registered or this account is signed in elsewhere"),
            entry("FORBIDDEN", "You do not have permission for this action"),
            entry("NO_SUCH_USER", "User not found or account unavailable"),
            entry("CONTACT_REQUIRED", "This action requires an accepted contact or permission from a public profile. A block prevents messaging."),
            entry("CONTACT_EXISTS", "A contact or request already exists"),
            entry("CATEGORY_EXISTS", "A category with this name already exists"),
            entry("ALREADY_MEMBER", "This user is already a member"),
            entry("LAST_OWNER", "Transfer ownership before leaving"),
            entry("GROUP_FULL", "This group is full"),
            entry("CLIENT_ID_CONFLICT", "This message ID was already used for different content"),
            entry("SLOW_RECIPIENT", "Recipient cannot keep up (slow client)"),
            entry("EMAIL_EXISTS", "This email address is already in use"),
            entry("MESSAGE_DELETED", "This message has been deleted"),
            entry("BAD_PAYLOAD", "Invalid or incomplete information"),
            entry("BAD_TYPE", "Unknown command"),
            entry("BUSY", "Server is busy — try again"),
            entry("IN_FLIGHT", "Requests are still pending"),
            entry("SESSION_CLOSED", "Session is closed"),
            entry("EXPIRED", "Request expired before execution"),
            entry("FAILED", "Server could not process the request"),
            // Step 9: files and voice messages
            entry("FILE_TOO_LARGE", "The file is larger than the server allows"),
            entry("UPLOAD_LIMIT", "Two uploads are already running — wait for one to finish"),
            entry("UPLOAD_NOT_FOUND", "The upload is no longer active — send the file again"),
            entry("FILE_PART_INVALID", "A part of the file was rejected"),
            entry("FILE_INCOMPLETE", "The file was not uploaded completely"),
            entry("FILE_INTEGRITY", "File check failed (SHA-256 mismatch)"),
            entry("BAD_VOICE", "Not a valid voice recording (WAV)"),
            entry("FILE_NOT_READY", "The file is not ready yet"));

    private UiText() {}

    public static Path keyDirectory() { return Path.of(".local", "tls").toAbsolutePath(); }

    public static String state(State state) {
        return switch (state) {
            case DISCONNECTED -> "Disconnected";
            case CONNECTING -> "Connecting…";
            case ONLINE -> "Online";
            case FAILED -> "Error";
        };
    }

    public static String state(State state, Throwable cause) {
        return cause == null ? state(state) : state(state) + ": " + describe(cause);
    }

    public static String describe(Throwable error) {
        Throwable e = error;
        while ((e instanceof CompletionException || e instanceof ExecutionException) && e.getCause() != null)
            e = e.getCause();
        if (e instanceof java.util.concurrent.CancellationException) return "Cancelled";
        if (e instanceof java.nio.file.AccessDeniedException) return "Access denied to the file";
        if (e instanceof ChatService.ServerError server)
            return CODES.getOrDefault(server.code(), "Server error: " + server.code());
        if (e instanceof ChatService.UnknownOutcome) return "No confirmation — outcome unknown";
        if (e instanceof ChatService.LocalReject local) return local.getMessage();
        if (e instanceof ChatService.ConnectionLost) return "Connection lost";
        if (e instanceof ConnectException) return "Server unavailable";
        if (e instanceof SocketTimeoutException) return "Connection timed out";
        if (e instanceof SSLException) return "TLS verification failed (certificate or hostname)";
        if (e instanceof NoSuchFileException)
            return "Missing TLS keys in " + keyDirectory() + " — start ChatServer from the project root first";
        if (e instanceof TimeoutException) return "Server response timed out";
        if (e instanceof EOFException) return "Connection closed";
        String message = e.getMessage();
        if (message != null && message.startsWith("No demo credential"))
            return "No demo token for this account (create one using /user on the server console)";
        return "Unexpected error (" + e.getClass().getSimpleName() + ")";
    }

    /** 900 B, 12.5 KB, 3.4 MB (1 KB = 1024 bytes). */
    public static String size(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(java.util.Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024));
    }

    /** 75 000 ms → 1:15. */
    public static String duration(long millis) {
        long seconds = Math.max(0, millis) / 1000;
        return seconds / 60 + ":" + String.format(java.util.Locale.ROOT, "%02d", seconds % 60);
    }

    /** {@code delivered=3;failed=0} → “Delivered to 3, failed: 0”. */
    public static String delivery(String receipt) {
        var matcher = java.util.regex.Pattern.compile("delivered=(\\d+);failed=(\\d+)").matcher(receipt);
        return matcher.matches()
                ? "Delivered to " + matcher.group(1) + ", failed: " + matcher.group(2)
                : receipt;
    }
}
