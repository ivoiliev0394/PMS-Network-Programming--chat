package labnet.fx.model;

import labnet.protocol.ChatMessage;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * One line in a conversation, as the UI shows it. Stored messages keep their server id (protocol v2);
 * local notices such as "connected" or errors have {@code messageId == 0}.
 */
public record ChatLine(long messageId, LocalDateTime time, Kind kind, String text, String sender, String body, String receipt, boolean forwarded, java.util.List<String> quotes,
                       ChatMessage.Attachment attachment, long revision, boolean edited, boolean pinned, java.util.Map<String,Long> reactions) {
    public ChatLine(long messageId, LocalDateTime time, Kind kind, String text, String sender, String body, String receipt, boolean forwarded, java.util.List<String> quotes, ChatMessage.Attachment attachment) {
        this(messageId,time,kind,text,sender,body,receipt,forwarded,quotes,attachment,0,false,false,java.util.Map.of());
    }
    public ChatLine { quotes = quotes == null ? java.util.List.of() : java.util.List.copyOf(quotes); reactions=reactions==null?java.util.Map.of():java.util.Map.copyOf(reactions); }
    public ChatLine(long messageId, LocalDateTime time, Kind kind, String text, String sender, String body, String receipt, boolean forwarded, java.util.List<String> quotes) {
        this(messageId, time, kind, text, sender, body, receipt, forwarded, quotes, null);
    }
    public ChatLine(long messageId, LocalDateTime time, Kind kind, String text, String sender, String body, String receipt) {
        this(messageId, time, kind, text, sender, body, receipt, false, java.util.List.of());
    }
    public enum Kind { INCOMING, OWN, PRIVATE_OUT, SYSTEM, ERROR }

    public ChatLine(long messageId, LocalDateTime time, Kind kind, String text) {
        this(messageId, time, kind, text, "", text, "");
    }

    public ChatLine withReceipt(String state) {
        return new ChatLine(messageId, time, kind, text, sender, body,
                kind == Kind.OWN ? java.util.Objects.toString(state, "") : "", forwarded, quotes, attachment,revision,edited,pinned,reactions);
    }

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss"),
            DAY_AND_CLOCK = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");

    public static ChatLine incoming(String author, String text) { return new ChatLine(0, LocalDateTime.now(), Kind.INCOMING, author + ": " + text, author, text, ""); }
    public static ChatLine own(String author, String text) { return new ChatLine(0, LocalDateTime.now(), Kind.OWN, author + ": " + text, author, text, ""); }
    public static ChatLine privateOut(String author, String recipient, String text) {
        return now(Kind.PRIVATE_OUT, author + " → " + recipient + " (private): " + text);
    }
    public static ChatLine system(String text) { return now(Kind.SYSTEM, text); }
    public static ChatLine error(String text) { return now(Kind.ERROR, text); }

    /** A message stored by the server, seen by account {@code me}. */
    public static ChatLine stored(ChatMessage message, String me) {
        Kind kind = message.sender() == null ? Kind.SYSTEM :
                message.sender().equals(me) ? Kind.OWN : Kind.INCOMING;
        String sender = java.util.Objects.toString(message.sender(), "");
        String body = message.content();
        String receipt = "";
        boolean forwarded = false;
        java.util.List<String> quotes = java.util.List.of();
        String display = body;
        if (message.extras() != null) {
            var extra = message.extras();
            forwarded = extra.forwarded();
            quotes = extra.quotes() == null ? java.util.List.of() : java.util.List.copyOf(extra.quotes());
            StringBuilder prefix = new StringBuilder();
            if (extra.forwarded()) prefix.append("Forwarded\n");
            for (String quote : quotes) prefix.append("› ").append(quote).append("\n");
            display = prefix + body;
            if (kind == Kind.OWN) receipt = java.util.Objects.toString(extra.state(), "");
        }
        String text = sender.isEmpty() ? display : sender + ": " + display;
        return new ChatLine(message.messageId(), LocalDateTime.ofInstant(message.sentAt(), ZoneId.systemDefault()),
                kind, text, sender, body, receipt, forwarded, quotes, message.attachment(),
                message.extras()==null?0:message.extras().revision(),message.extras()!=null&&message.extras().editedAt()!=null,
                message.extras()!=null&&message.extras().pinned(),message.extras()==null?java.util.Map.of():message.extras().reactions());
    }

    private static ChatLine now(Kind kind, String text) { return new ChatLine(0, LocalDateTime.now(), kind, text); }

    public boolean stored() { return messageId != 0; }

    /** Step 9: a file or a voice message (the body then only describes it). */
    public boolean hasAttachment() { return attachment != null; }

    /** Today: time only; older lines (from the history) also show the date. */
    public String timeText() {
        return time.toLocalDate().equals(LocalDate.now()) ? CLOCK.format(time) : DAY_AND_CLOCK.format(time);
    }
}
