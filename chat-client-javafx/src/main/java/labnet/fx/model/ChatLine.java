package labnet.fx.model;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;

/** One line in a conversation, as the UI shows it. */
public record ChatLine(LocalTime time, Kind kind, String text) {
    public enum Kind { INCOMING, OWN, PRIVATE_OUT, SYSTEM, ERROR }

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss");

    public static ChatLine incoming(String author, String text) { return now(Kind.INCOMING, author + ": " + text); }
    public static ChatLine own(String author, String text) { return now(Kind.OWN, author + ": " + text); }
    public static ChatLine privateOut(String author, String recipient, String text) {
        return now(Kind.PRIVATE_OUT, author + " → " + recipient + " (лично): " + text);
    }
    public static ChatLine system(String text) { return now(Kind.SYSTEM, text); }
    public static ChatLine error(String text) { return now(Kind.ERROR, text); }

    private static ChatLine now(Kind kind, String text) { return new ChatLine(LocalTime.now(), kind, text); }

    public String timeText() { return CLOCK.format(time); }
}
