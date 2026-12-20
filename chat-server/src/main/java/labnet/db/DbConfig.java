package labnet.db;

import java.util.Optional;

/**
 * Database settings from environment variables, so no password is ever in the code or in git:
 * {@code PMS_DB_URL}, {@code PMS_DB_USER}, {@code PMS_DB_PASSWORD} for the server and
 * {@code PMS_TEST_DB_*} for the checks (a separate database, because the checks erase it).
 */
public record DbConfig(String url, String user, String password) {
    public static final String SERVER = "PMS_DB", TESTS = "PMS_TEST_DB";

    /** Reads connection settings under the given environment prefix, returning empty when no URL is configured. */
    public static Optional<DbConfig> fromEnvironment(String prefix) {
        String url = System.getenv(prefix + "_URL");
        if (url == null || url.isBlank()) return Optional.empty();
        return Optional.of(new DbConfig(url.trim(), System.getenv(prefix + "_USER"), System.getenv(prefix + "_PASSWORD")));
    }

    /** The URL without its query string (which could hold a password); never the password itself. */
    public String safeUrl() {
        int query = url.indexOf('?');
        return query < 0 ? url : url.substring(0, query);
    }

    /** Describes the connection with a sanitized URL and redacted password. */
    @Override
    public String toString() {
        return "DbConfig[url=" + safeUrl() + ", user=" + user + ", password=" + (password == null ? "none" : "***") + "]";
    }
}
