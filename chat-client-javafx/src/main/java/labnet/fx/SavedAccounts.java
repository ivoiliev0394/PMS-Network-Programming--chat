package labnet.fx;

import labnet.Frame;
import java.util.*;
import java.util.prefs.Preferences;

/** Preferences are per Windows user. One key per name prevents stale windows rewriting a whole list. */
final class SavedAccounts {
    /** Prevents construction of this saved-account utility. */
    private SavedAccounts() {}
    /** Returns the application preferences node used for remembered usernames. */
    private static Preferences prefs() { return Preferences.userNodeForPackage(ChatApplication.class); }
    /** Encodes name into a URL-safe preferences key. */
    private static String key(String name) {
        return "user-" + Base64.getUrlEncoder().withoutPadding().encodeToString(Frame.bytes(name));
    }
    /** Checks the username format and excludes the reserved server name. */
    private static boolean valid(String name) { return Frame.validName(name) && !"server".equals(name); }

    /** Synchronizes preferences and loads valid saved account names. */
    static List<String> load() {
        try {
            Preferences p = prefs();
            p.sync();
            Set<String> names = new LinkedHashSet<>();
            for (String n : p.get("accounts", "").split(","))
                if (valid(n) && p.getBoolean(key(n), true)) names.add(n);
            for (String k : p.keys()) if (k.startsWith("user-") && p.getBoolean(k, false)) {
                try {
                    String n = new String(Base64.getUrlDecoder().decode(k.substring(5)), java.nio.charset.StandardCharsets.UTF_8);
                    if (valid(n)) names.add(n);
                } catch (IllegalArgumentException malformed) { /* ignore unrelated keys */ }
            }
            return names.stream().limit(20).toList();
        } catch (Exception unavailable) { return List.of(); }
    }

    /** Stores or removes name in preferences according to the save flag. */
    static void remember(String name, boolean save) {
        if (!valid(name)) return;
        try {
            Preferences p = prefs();
            if (save) p.putBoolean(key(name), true);
            else {
                p.remove(key(name));
                // Remove the name from the legacy list too. A stale window never writes it back.
                p.sync();
                var legacy = new ArrayList<>(Arrays.asList(p.get("accounts","").split(",")));
                if (legacy.removeIf(name::equals)) p.put("accounts", String.join(",",legacy));
            }
            p.flush();
        } catch (Exception unavailable) { /* login works without local preferences */ }
    }
}
