package labnet.demo;

import labnet.*;
import labnet.blocking.ChatConnection;
import labnet.db.DbConfig;
import labnet.store.PostgresChatStore;
import labnet.tls.DemoKeys;
import java.sql.DriverManager;
import java.util.UUID;

import static labnet.Frame.*;

public final class AuthIntegrationDemo {
    /** Exercises authentication against the configured test database and skips the run when it is absent. */
    public static void main(String[] args) throws Exception {
        var optional = DbConfig.fromEnvironment(DbConfig.TESTS);

        if (optional.isEmpty()) {
            System.out.println("SKIP password TLS/DB check: no test DB");
            return;
        }

        var config = optional.get();

        if (!"YES".equals(System.getenv("PMS_TEST_DB_RESET"))
                || config.url().equals(System.getenv("PMS_DB_URL"))) {
            throw new IllegalStateException("Disposable test DB required");
        }

        // Explicit PostgreSQL JDBC driver initialization.
        Class.forName("org.postgresql.Driver");

        try (var c = DriverManager.getConnection(
                config.url(), config.user(), config.password());
             var s = c.createStatement();
             var rs = s.executeQuery("SELECT current_database()")) {

            rs.next();

            if (!"pms_chat_test".equals(rs.getString(1))) {
                throw new IllegalStateException("Wrong test DB");
            }
        }

        String username = "auth_" + UUID.randomUUID()
                .toString().substring(0, 8);

        String password = "integration-password-123";

        byte[] credential = new Named(username, bytes(password)).pack();

        try (var server = new ChatServer(
                0, 0, PostgresChatStore.open(config), true)) {

            var tls = new DemoKeys().clientContext(true);

            try (var c = new ChatConnection(
                    "localhost", server.port(), tls, e -> {})) {

                check(c.request(AUTH, credential).type() == ERROR,
                        "demo bypass");

                check(c.request(REGISTER, credential).type() == OK,
                        "registration");

                check(c.request(PASSWORD_AUTH, credential).type() == OK,
                        "password auth");

                check(c.request(LOGIN, bytes(username)).type() == OK,
                        "login");
            }

            try (var c = new ChatConnection(
                    "localhost", server.port(), tls, e -> {})) {

                check(c.request(REGISTER, credential).type() == ERROR,
                        "duplicate");

                check(c.request(PASSWORD_AUTH,
                                new Named(username,
                                        bytes("wrong-password-123")).pack())
                        .type() == ERROR, "wrong password");
            }
        }

        try (var c = DriverManager.getConnection(
                config.url(), config.user(), config.password());
             var q = c.prepareStatement(
                     "SELECT u.password_hash, "
                             + "(SELECT count(*) FROM sessions s "
                             + "WHERE s.user_id=u.id "
                             + "AND s.ended_at IS NOT NULL) "
                             + "FROM users u WHERE username=?")) {

            q.setString(1, username);

            try (var rs = q.executeQuery()) {
                check(rs.next(), "account persisted");

                check(rs.getString(1).startsWith("pbkdf2-sha256$")
                                && !rs.getString(1).contains(password),
                        "hash stored");

                check(rs.getLong(2) > 0, "session ended");
            }
        }

        System.out.println(
                "PASS TLS registration/authentication and persisted session");
    }

    /** Raises an assertion with the supplied description when ok is false. */
    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError(what);
        }
    }
}