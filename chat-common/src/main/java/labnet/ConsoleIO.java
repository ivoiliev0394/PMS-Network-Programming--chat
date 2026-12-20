package labnet;

import java.io.*;
import java.nio.charset.StandardCharsets;

public final class ConsoleIO {
    private static final PrintWriter UTF8_OUTPUT = new PrintWriter(System.out, true, StandardCharsets.UTF_8);
    /** Prevents construction of this console utility. */
    private ConsoleIO() {}
    /** Opens a buffered reader for the console or redirected standard input. */
    public static BufferedReader input() {
        return new BufferedReader(System.console() == null
                ? new InputStreamReader(System.in, StandardCharsets.UTF_8) : System.console().reader());
    }
    /** Prints value as a line using the console or UTF-8 output when redirected. */
    public static void line(String value) {
        if (System.console() == null) { UTF8_OUTPUT.println(value); return; }
        PrintWriter out = System.console().writer();
        out.println(value);
        out.flush();   // Java 21: Console.writer() does not flush on println, so a terminal showed nothing
    }
}
