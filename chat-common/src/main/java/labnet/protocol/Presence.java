package labnet.protocol;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;

/**
 * Step 10: the presence of one user as one viewer may see it (NEP 4.1.3 and 4.1.4). Sent in PRESENCE_LIST
 * replies and PRESENCE events.
 *
 * @param state           ONLINE, AWAY, BUSY, DO_NOT_DISTURB or OFFLINE; INVISIBLE only in the user's own copy,
 *                        everybody else sees an invisible user as OFFLINE
 * @param statusText      the personal status message; absent when there is none or it has expired
 * @param statusExpiresAt when the server clears the status message; absent = it stays until changed
 * @param lastSeenAt      when the user was last visibly online; only with OFFLINE
 */
public record Presence(String username, String state,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String statusText,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Instant statusExpiresAt,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Instant lastSeenAt) {
    public static final String ONLINE = "ONLINE", AWAY = "AWAY", BUSY = "BUSY", DO_NOT_DISTURB = "DO_NOT_DISTURB",
            INVISIBLE = "INVISIBLE", OFFLINE = "OFFLINE";
    /** The states a user can choose. OFFLINE is never chosen: it means "no live session". */
    public static final List<String> CHOICES = List.of(ONLINE, AWAY, BUSY, DO_NOT_DISTURB, INVISIBLE);
    /** Matches the VARCHAR(140) of user_status_messages. */
    public static final int MAX_STATUS = 140;
    /** A status message expires after at most a week. */
    public static final int MAX_STATUS_MINUTES = 7 * 24 * 60;

    /** True when others see no live session: OFFLINE, or INVISIBLE in the user's own copy. */
    public boolean offline() { return OFFLINE.equals(state) || INVISIBLE.equals(state); }
}
