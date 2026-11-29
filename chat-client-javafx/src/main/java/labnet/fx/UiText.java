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
            entry("FAILED", "Server could not process the request"));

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

    /** {@code delivered=3;failed=0} → “Delivered to 3, failed: 0”. */
    public static String delivery(String receipt) {
        var matcher = java.util.regex.Pattern.compile("delivered=(\\d+);failed=(\\d+)").matcher(receipt);
        return matcher.matches()
                ? "Delivered to " + matcher.group(1) + ", failed: " + matcher.group(2)
                : receipt;
    }
}
