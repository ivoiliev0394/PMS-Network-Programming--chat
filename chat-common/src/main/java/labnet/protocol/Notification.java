package labnet.protocol;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * Step 10: something the server tells one user about (NEP 4.1.20). It arrives in a NOTIFICATION event together
 * with the alert flags {@code sound} and {@code visual}, which the server decided from the user's settings,
 * chat muting and presence. The {@link #STORED} types are also saved and listed by NOTIFICATIONS; the others
 * (messages, files, contacts coming online) are only alerts: the message itself is already in the history.
 *
 * @param id        the stored notification; absent for alert-only types
 * @param text      what to show: a preview of the message (absent when the user turned previews off) or a
 *                  description such as "ana added iva"
 */
public record Notification(@JsonInclude(JsonInclude.Include.NON_NULL) Long id,
                           String type,
                           @JsonInclude(JsonInclude.Include.NON_NULL) Long chatId,
                           @JsonInclude(JsonInclude.Include.NON_NULL) Long messageId,
                           @JsonInclude(JsonInclude.Include.NON_NULL) String actor,
                           @JsonInclude(JsonInclude.Include.NON_NULL) String text,
                           Instant createdAt,
                           boolean read) {
    public static final String CONTACT_ONLINE = "CONTACT_ONLINE", CONTACT_OFFLINE = "CONTACT_OFFLINE",
            MESSAGE = "MESSAGE", VOICE_MESSAGE = "VOICE_MESSAGE", FILE = "FILE", MENTION = "MENTION",
            CONTACT_REQUEST = "CONTACT_REQUEST", CALL_INVITE = "CALL_INVITE", GROUP_CHANGE = "GROUP_CHANGE";
    /** Every type, in the order of the notification_type domain (V2). */
    public static final List<String> TYPES = List.of(CONTACT_ONLINE, CONTACT_OFFLINE, MESSAGE, VOICE_MESSAGE, FILE,
            MENTION, CONTACT_REQUEST, CALL_INVITE, GROUP_CHANGE);
    /** Saved in the notifications table and shown in the notification list. */
    public static final Set<String> STORED = Set.of(MENTION, CONTACT_REQUEST, CALL_INVITE, GROUP_CHANGE);
    /** A message preview is cut to this many characters. */
    public static final int PREVIEW = 120;
}
