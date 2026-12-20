package labnet.protocol;

import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Step 10: the settings of one account, kept on the server (user_settings and notification_settings), so every
 * account in a window has its own and they follow the account to another computer. SETTINGS_GET returns them,
 * SETTINGS_SET replaces them.
 *
 * @param awayAfterMinutes minutes without mouse or keyboard input before the client sets AWAY; 0 = never
 * @param showPreview      pop-up notifications show the message text; false = only "New message"
 * @param quietFrom        start of the daily quiet hours ("22:00", the client's local time); null = no quiet hours
 * @param quietTo          end of the quiet hours ("07:00"); null exactly when quietFrom is null
 * @param fontSize         base font size of the main window in pixels
 * @param notifications    one entry for every {@link Notification#TYPES type}
 */
public record AccountSettings(int awayAfterMinutes, boolean showPreview, String quietFrom, String quietTo,
                              int fontSize, List<Setting> notifications) {
    /**
     * What happens for one notification type. {@code enabled} false: nothing at all (nothing is stored either);
     * otherwise {@code visual} shows a pop-up and {@code sound} plays a sound.
     */
    public record Setting(String type, boolean enabled, boolean sound, boolean visual) {}

    public static final List<Integer> AWAY_CHOICES = List.of(0, 5, 10, 15, 30, 60);
    public static final int MIN_FONT = 11, MAX_FONT = 20, DEFAULT_FONT = 13, DEFAULT_AWAY = 10;
    private static final Map<String, Setting> DEFAULTS = Map.of(
            Notification.CONTACT_ONLINE, new Setting(Notification.CONTACT_ONLINE, true, false, true),
            Notification.CONTACT_OFFLINE, new Setting(Notification.CONTACT_OFFLINE, false, false, true),
            Notification.GROUP_CHANGE, new Setting(Notification.GROUP_CHANGE, true, false, true));

    /** The setting used while the account has saved none for {@code type}. */
    public static Setting defaultSetting(String type) {
        return DEFAULTS.getOrDefault(type, new Setting(type, true, true, true));
    }

    /** Builds the initial account preferences with a setting for each notification type. */
    public static AccountSettings defaults() {
        var all = new ArrayList<Setting>();
        for (String type : Notification.TYPES) all.add(defaultSetting(type));
        return new AccountSettings(DEFAULT_AWAY, true, null, null, DEFAULT_FONT, List.copyOf(all));
    }

    /** The setting for {@code type}; the default when the list has none. */
    public Setting setting(String type) {
        if (notifications != null) for (var setting : notifications) if (setting.type().equals(type)) return setting;
        return defaultSetting(type);
    }

    /** A copy with {@code changed} in place of the setting of the same type. */
    public AccountSettings with(Setting changed) {
        var all = new ArrayList<Setting>();
        for (String type : Notification.TYPES) all.add(type.equals(changed.type()) ? changed : setting(type));
        return new AccountSettings(awayAfterMinutes, showPreview, quietFrom, quietTo, fontSize, List.copyOf(all));
    }

    /** True inside the quiet hours; they may span midnight (22:00 to 07:00). */
    public boolean quiet(LocalTime now) {
        LocalTime from = time(quietFrom), to = time(quietTo);
        if (from == null || to == null || from.equals(to)) return false;
        return from.isBefore(to) ? !now.isBefore(from) && now.isBefore(to) : !now.isBefore(from) || now.isBefore(to);
    }

    /** "HH:mm", or null for null, blank or malformed text. */
    public static LocalTime time(String text) {
        if (text == null || text.isBlank()) return null;
        try { return LocalTime.parse(text.strip()); }
        catch (DateTimeParseException malformed) { return null; }
    }
}
