package labnet.fx;

import javafx.scene.Parent;
import javafx.scene.Scene;
import labnet.protocol.AccountSettings;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Step 10: the font size setting of the shown account. The theme (style.css) gives most style classes their
 * own size in px, so changing only the root size would not reach them. Instead every rule of style.css that
 * sets {@code -fx-font-size} is repeated in a second stylesheet with the same selectors and the size moved by
 * the same number of pixels; a later stylesheet with equal selectors wins, so the proportions stay the same.
 * The second stylesheet is a data: URI (JavaFX 17+), so nothing is written to disk.
 */
final class FontScale {
    private static final String BASE = Objects.requireNonNull(FontScale.class.getResource("style.css")).toExternalForm();
    private static final String DATA = "data:text/css;base64,";
    private static final Pattern COMMENT = Pattern.compile("/\\*.*?\\*/", Pattern.DOTALL);
    private static final Pattern RULE = Pattern.compile("([^{}]+)\\{([^{}]*)}");
    private static final Pattern SIZE = Pattern.compile("-fx-font-size\\s*:\\s*(\\d+(?:\\.\\d+)?)px");
    private static final List<Rule> RULES = parse();
    private static String current;   // override of the shown account; null at the default size (FX thread only)

    private record Rule(String selectors, double size) {}

    /** Prevents construction of this font scaling utility. */
    private FontScale() {}

    /** The theme plus the current size override, for a dialog or pop-up. */
    static void style(Parent root) { apply(root.getStylesheets()); }

    /** The same for a scene (the main window and context menus, which are shown again later). */
    static void style(Scene scene) { apply(scene.getStylesheets()); }

    /** Applies {@code fontSize} to the main window; dialogs and menus opened later get it too. */
    static void use(Scene scene, int fontSize) {
        current = stylesheet(fontSize);
        style(scene);
    }

    /** Replaces outdated font overrides in sheets and ensures the base styles are present. */
    private static void apply(List<String> sheets) {
        sheets.removeIf(sheet -> sheet.startsWith(DATA) && !sheet.equals(current));   // an older size
        if (!sheets.contains(BASE)) sheets.add(BASE);
        if (current != null && !sheets.contains(current)) sheets.add(current);
    }

    /** The override for {@code fontSize}, or null for the default size. */
    static String stylesheet(int fontSize) {
        int delta = Math.clamp(fontSize, AccountSettings.MIN_FONT, AccountSettings.MAX_FONT) - AccountSettings.DEFAULT_FONT;
        if (delta == 0) return null;
        var css = new StringBuilder("/* PMS Chat font size ").append(fontSize).append(" */\n");
        for (Rule rule : RULES)
            css.append(rule.selectors()).append(" { -fx-font-size: ")
               .append(String.format(Locale.ROOT, "%.1f", Math.max(8, rule.size() + delta))).append("px; }\n");
        return DATA + Base64.getEncoder().encodeToString(css.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** Reads the base stylesheet and extracts the font rules used to build size overrides. */
    private static List<Rule> parse() {
        String css;
        try (InputStream in = Objects.requireNonNull(FontScale.class.getResourceAsStream("style.css"))) {
            css = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException unreadable) {
            throw new UncheckedIOException(unreadable);
        }
        var rules = new ArrayList<Rule>();
        var matcher = RULE.matcher(COMMENT.matcher(css).replaceAll(""));
        while (matcher.find()) {
            var size = SIZE.matcher(matcher.group(2));
            String last = null;
            while (size.find()) last = size.group(1);   // the last declaration of a rule wins
            if (last != null) rules.add(new Rule(matcher.group(1).strip(), Double.parseDouble(last)));
        }
        return List.copyOf(rules);
    }
}
