package labnet.protocol;

import java.time.Instant;

/**
 * A stored chat message, as the server sends it in HISTORY pages and MESSAGE events (protocol v2).
 *
 * @param messageId server-assigned id; ids grow in the order messages are stored
 * @param chatId    the conversation: the general group or a private chat
 * @param chatType  {@link #GROUP} or {@link #PRIVATE}
 * @param sender    author's username; {@code null} for {@link #SYSTEM} messages from the server console
 * @param recipient the other participant of a private chat; {@code null} in a group
 * @param content   1 to 4096 bytes of UTF-8 text
 * @param sentAt    time the server stored the message
 * @param kind      {@link #TEXT} or {@link #SYSTEM}
 */
public record ChatMessage(long messageId, long chatId, String chatType, String sender, String recipient,
                          String content, Instant sentAt, String kind,
                          @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Extras extras) {
    public record Extras(java.util.List<String> quotes, boolean forwarded, java.util.List<String> mentions, String state) {}
    public ChatMessage(long messageId,long chatId,String chatType,String sender,String recipient,String content,Instant sentAt,String kind) {
        this(messageId,chatId,chatType,sender,recipient,content,sentAt,kind,null);
    }
    public ChatMessage withExtras(Extras extras) { return new ChatMessage(messageId,chatId,chatType,sender,recipient,content,sentAt,kind,extras); }
    public static final String GROUP = "GROUP", PRIVATE = "PRIVATE";
    public static final String TEXT = "TEXT", SYSTEM = "SYSTEM";
}
