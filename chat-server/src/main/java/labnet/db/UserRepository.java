package labnet.db;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Optional;

/** Table {@code users} (+ the 1:1 {@code user_profiles}). */
public final class UserRepository {
    /** Resolves username on connection, creating the account and empty profile atomically on first use to handle
     * concurrent sign-ins. */
    public long ensure(Connection connection, String username) throws SQLException {
        long id;
        try (var upsert = connection.prepareStatement("""
                INSERT INTO users (username) VALUES (?)
                ON CONFLICT (username) DO UPDATE SET username = EXCLUDED.username
                RETURNING id""")) {
            upsert.setString(1, username);
            try (var row = upsert.executeQuery()) {
                row.next();
                id = row.getLong(1);
            }
        }
        try (var profile = connection.prepareStatement(
                "INSERT INTO user_profiles (user_id) VALUES (?) ON CONFLICT (user_id) DO NOTHING")) {
            profile.setLong(1, id);
            profile.executeUpdate();
        }
        return id;
    }

    /** Looks up the database ID for username using the supplied connection. */
    public Optional<Long> find(Connection connection, String username) throws SQLException {
        try (var query = connection.prepareStatement("SELECT id FROM users WHERE username = ?")) {
            query.setString(1, username);
            try (var row = query.executeQuery()) {
                return row.next() ? Optional.of(row.getLong(1)) : Optional.empty();
            }
        }
    }
}
