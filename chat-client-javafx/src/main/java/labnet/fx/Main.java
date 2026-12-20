package labnet.fx;

/** Starts JavaFX through Maven or the IDE without custom VM arguments. */
public final class Main {
    /** Prevents construction of the launcher class. */
    private Main() {}

    /** Passes command-line arguments to the JavaFX application entry point. */
    public static void main(String[] args) {
        ChatApplication.main(args);
    }
}
