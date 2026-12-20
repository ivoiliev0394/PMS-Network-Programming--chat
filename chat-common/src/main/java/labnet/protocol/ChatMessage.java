package labnet.protocol;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;

/**
 * A stored chat message, as the server sends it in HISTORY pages and MESSAGE events (protocol v2).
 *
 * @param messageId  server-assigned id; ids grow in the order messages are stored
 * @param chatId     the conversation: the general group or a private chat
 * @param chatType   {@link #GROUP} or {@link #PRIVATE}
 * @param sender     author's username; {@code null} for {@link #SYSTEM} messages from the server console
 * @param recipient  the other participant of a private chat; {@code null} in a group
 * @param content    1 to 4096 bytes of UTF-8 text; for {@link #FILE} the file name, for {@link #VOICE} a short label
 * @param sentAt     time the server stored the message
 * @param kind       {@link #TEXT}, {@link #SYSTEM}, {@link #FILE} or {@link #VOICE}
 * @param extras     quotes, forwarding, mentions and delivery state (Step 8); absent for legacy messages
 * @param attachment the file of a {@link #FILE} or {@link #VOICE} message (Step 9); absent otherwise
 */
public record ChatMessage(long messageId, long chatId, String chatType, String sender, String recipient,
                          String content, Instant sentAt, String kind,
                          @JsonInclude(JsonInclude.Include.NON_NULL) Extras extras,
                          @JsonInclude(JsonInclude.Include.NON_NULL) Attachment attachment) {
    public record Extras(java.util.List<String> quotes, boolean forwarded, java.util.List<String> mentions, String state,
                         long revision, @JsonInclude(JsonInclude.Include.NON_NULL) Instant editedAt,
                         boolean pinned, @JsonInclude(JsonInclude.Include.NON_EMPTY) java.util.Map<String,Long> reactions) {
        /** Copies reaction counts into a stable map alongside quotes, forwarding, mentions, delivery state and
         * edit and pin metadata. */
        public Extras { reactions = reactions == null ? java.util.Map.of() : java.util.Map.copyOf(reactions); }
        /** Initializes quotes, forwarding, mentions and state for an unedited, unpinned message without reactions. */
        public Extras(java.util.List<String> quotes, boolean forwarded, java.util.List<String> mentions, String state) {
            this(quotes,forwarded,mentions,state,0,null,false,java.util.Map.of());
        }
    }

    /**
     * Step 9: what a client needs to show and download a file. The bytes are fetched separately, in chunks.
     *
     * @param sha256     lowercase hex SHA-256 of the whole file; the downloader checks it
     * @param durationMs voice messages only: length of the recording, read by the server from the WAV header
     */
    public record Attachment(long attachmentId, String fileName, String contentType, long size, String sha256,
                             @JsonInclude(JsonInclude.Include.NON_NULL) Integer durationMs,
                             @JsonInclude(JsonInclude.Include.NON_NULL) String codec,
                             @JsonInclude(JsonInclude.Include.NON_NULL) Integer sampleRate) {
        /** Identifies voice attachments by the presence of a duration. */
        public boolean voice() { return durationMs != null; }
    }

    /** Builds a message from its ID, chat ID and type, sender, recipient, content, time and kind with no extras or
     * attachment. */
    public ChatMessage(long messageId,long chatId,String chatType,String sender,String recipient,String content,Instant sentAt,String kind) {
        this(messageId,chatId,chatType,sender,recipient,content,sentAt,kind,null,null);
    }
    /** Returns the same message with the supplied metadata in extras. */
    public ChatMessage withExtras(Extras extras) { return new ChatMessage(messageId,chatId,chatType,sender,recipient,content,sentAt,kind,extras,attachment); }
    /** Returns the same message with the supplied attachment. */
    public ChatMessage withAttachment(Attachment attachment) { return new ChatMessage(messageId,chatId,chatType,sender,recipient,content,sentAt,kind,extras,attachment); }
    public static final String GROUP = "GROUP", PRIVATE = "PRIVATE";
    public static final String TEXT = "TEXT", SYSTEM = "SYSTEM", FILE = "FILE", VOICE = "VOICE";
}
