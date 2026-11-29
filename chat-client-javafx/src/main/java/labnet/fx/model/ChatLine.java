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
public record ChatLine(long messageId, LocalDateTime time, Kind kind, String text) {
    public enum Kind { INCOMING, OWN, PRIVATE_OUT, SYSTEM, ERROR }

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss"),
            DAY_AND_CLOCK = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");

    public static ChatLine incoming(String author, String text) { return now(Kind.INCOMING, author + ": " + text); }
    public static ChatLine own(String author, String text) { return now(Kind.OWN, author + ": " + text); }
    public static ChatLine privateOut(String author, String recipient, String text) {
        return now(Kind.PRIVATE_OUT, author + " → " + recipient + " (private): " + text);
    }
    public static ChatLine system(String text) { return now(Kind.SYSTEM, text); }
    public static ChatLine error(String text) { return now(Kind.ERROR, text); }

    /** A message stored by the server, seen by account {@code me}. */
    public static ChatLine stored(ChatMessage message, String me) {
        Kind kind;
        String text;
        if (message.sender() == null) { kind = Kind.SYSTEM; text = "[server] " + message.content(); }
        else if (message.sender().equals(me)) { kind = Kind.OWN; text = me + ": " + message.content(); }
        else { kind = Kind.INCOMING; text = message.sender() + ": " + message.content(); }
        return new ChatLine(message.messageId(), LocalDateTime.ofInstant(message.sentAt(), ZoneId.systemDefault()), kind, text);
    }

    private static ChatLine now(Kind kind, String text) { return new ChatLine(0, LocalDateTime.now(), kind, text); }

    public boolean stored() { return messageId != 0; }

    /** Today: time only; older lines (from the history) also show the date. */
    public String timeText() {
        return time.toLocalDate().equals(LocalDate.now()) ? CLOCK.format(time) : DAY_AND_CLOCK.format(time);
    }
}
