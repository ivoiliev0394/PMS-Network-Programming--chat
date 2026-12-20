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
            entry("CONTACT_REQUIRED", "This action requires a mutually accepted contact. A block prevents messaging."),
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

    /** Prevents construction of this UI formatting utility. */
    private UiText() {}

    /** Locates the local directory used for demo TLS keys. */
    public static Path keyDirectory() { return Path.of(".local", "tls").toAbsolutePath(); }

    /** Maps a connection state to a readable label. */
    public static String state(State state) {
        return switch (state) {
            case DISCONNECTED -> "Disconnected";
            case CONNECTING -> "Connecting…";
            case ONLINE -> "Connected"; // not "Online": that word is the presence state next to it
            case FAILED -> "Error";
        };
    }

    /** Combines the state label with an explanation when a failure cause is available. */
    public static String state(State state, Throwable cause) {
        return cause == null ? state(state) : state(state) + ": " + describe(cause);
    }

    /** Unwraps the error and selects an actionable message for the user. */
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
        if (e instanceof labnet.fx.model.AccountContext.NotPreviewable refused) return refused.getMessage();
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

    /** Formats bytes as a compact file size using 1024 bytes per kilobyte. */
    public static String size(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(java.util.Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024));
    }

    /** Formats a duration in milliseconds as minutes and seconds. */
    public static String duration(long millis) {
        long seconds = Math.max(0, millis) / 1000;
        return seconds / 60 + ":" + String.format(java.util.Locale.ROOT, "%02d", seconds % 60);
    }

    // ---------------------------------------------------------------- Step 10: presence and notifications

    /** ONLINE → "Online", DO_NOT_DISTURB → "Do not disturb". */
    public static String presence(String state) {
        return switch (state == null ? labnet.protocol.Presence.OFFLINE : state) {
            case labnet.protocol.Presence.ONLINE -> "Online";
            case labnet.protocol.Presence.AWAY -> "Away";
            case labnet.protocol.Presence.BUSY -> "Busy";
            case labnet.protocol.Presence.DO_NOT_DISTURB -> "Do not disturb";
            case labnet.protocol.Presence.INVISIBLE -> "Invisible";
            default -> "Offline";
        };
    }

    /** What others read under a name: "Away · In a meeting", "Last seen today at 14:05", "Offline". */
    public static String presenceLine(labnet.protocol.Presence presence) {
        if (presence == null) return "";
        String state = presence.offline() ? lastSeen(presence.lastSeenAt()) : presence(presence.state());
        return presence.statusText() == null || presence.statusText().isBlank() ? state : state + " · " + presence.statusText();
    }

    /** Formats the last-seen timestamp in local time or displays Offline when absent. */
    private static String lastSeen(java.time.Instant at) {
        if (at == null) return "Offline";
        var time = java.time.LocalDateTime.ofInstant(at, java.time.ZoneId.systemDefault());
        var today = java.time.LocalDate.now();
        String clock = time.toLocalTime().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
        if (time.toLocalDate().equals(today)) return "Last seen today at " + clock;
        if (time.toLocalDate().equals(today.minusDays(1))) return "Last seen yesterday at " + clock;
        return "Last seen " + time.toLocalDate().format(java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy", java.util.Locale.ENGLISH));
    }

    /** The style class of a presence dot: presence-online, presence-away, … */
    public static String presenceStyle(String state) {
        return "presence-" + (state == null ? "offline" : state.toLowerCase(java.util.Locale.ROOT).replace('_', '-'));
    }

    /** The name of a notification type in the settings: MESSAGE → "Messages". */
    public static String notificationType(String type) {
        return switch (type) {
            case labnet.protocol.Notification.CONTACT_ONLINE -> "Contact comes online";
            case labnet.protocol.Notification.CONTACT_OFFLINE -> "Contact goes offline";
            case labnet.protocol.Notification.MESSAGE -> "Messages";
            case labnet.protocol.Notification.VOICE_MESSAGE -> "Voice messages";
            case labnet.protocol.Notification.FILE -> "Files";
            case labnet.protocol.Notification.MENTION -> "Mentions (even in muted chats)";
            case labnet.protocol.Notification.CONTACT_REQUEST -> "Contact requests";
            case labnet.protocol.Notification.CALL_INVITE -> "Call invitations";
            case labnet.protocol.Notification.GROUP_CHANGE -> "Group changes";
            default -> type;
        };
    }

    /** Headline of a pop-up: "boris", "boris mentioned you", "Contact request". */
    public static String notificationTitle(labnet.protocol.Notification n, String chatTitle) {
        String actor = n.actor() == null ? "Someone" : n.actor();
        boolean group = chatTitle != null && !chatTitle.isBlank() && !chatTitle.equals(actor);
        return switch (n.type()) {
            case labnet.protocol.Notification.MENTION -> actor + " mentioned you" + (group ? " in " + chatTitle : "");
            case labnet.protocol.Notification.MESSAGE, labnet.protocol.Notification.FILE, labnet.protocol.Notification.VOICE_MESSAGE ->
                    group ? actor + " in " + chatTitle : actor;
            case labnet.protocol.Notification.CONTACT_ONLINE, labnet.protocol.Notification.CONTACT_OFFLINE -> "Contacts";
            case labnet.protocol.Notification.CONTACT_REQUEST -> "Contact request";
            case labnet.protocol.Notification.CALL_INVITE -> "Call";
            case labnet.protocol.Notification.GROUP_CHANGE -> group ? chatTitle : "Group";
            default -> "Notification";
        };
    }

    /** Body of a pop-up; without the message text (preview off) only what kind of message arrived. */
    public static String notificationText(labnet.protocol.Notification n) {
        String actor = n.actor() == null ? "Someone" : n.actor();
        String text = n.text() == null || n.text().isBlank() ? null : n.text();
        return switch (n.type()) {
            case labnet.protocol.Notification.MESSAGE, labnet.protocol.Notification.MENTION -> text != null ? text : "New message";
            case labnet.protocol.Notification.FILE -> text != null ? "Sent a file: " + text : "Sent a file";
            case labnet.protocol.Notification.VOICE_MESSAGE -> "Sent a voice message";
            case labnet.protocol.Notification.CONTACT_ONLINE -> actor + " is online";
            case labnet.protocol.Notification.CONTACT_OFFLINE -> actor + " went offline";
            case labnet.protocol.Notification.CALL_INVITE -> actor + " is calling";
            default -> text != null ? text : actor;
        };
    }

    /** {@code delivered=3;failed=0} → “Delivered to 3, failed: 0”. */
    public static String delivery(String receipt) {
        var matcher = java.util.regex.Pattern.compile("delivered=(\\d+);failed=(\\d+)").matcher(receipt);
        return matcher.matches()
                ? "Delivered to " + matcher.group(1) + ", failed: " + matcher.group(2)
                : receipt;
    }
}
