package labnet.db;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

/** Table {@code sessions}: one row per authenticated connection. */
public final class SessionRepository {
    /** Inserts session with userId, remoteAddress and transport using the supplied connection. */
    public void open(Connection connection, UUID session, long userId, String remoteAddress, String transport)
            throws SQLException {
        try (var insert = connection.prepareStatement(
                "INSERT INTO sessions (id, user_id, remote_address, transport) VALUES (?, ?, ?, ?)")) {
            insert.setObject(1, session);
            insert.setLong(2, userId);
            insert.setString(3, remoteAddress);
            insert.setString(4, transport);
            insert.executeUpdate();
        }
    }

    /** Records the close reason for session on connection only once, leaving an already closed session unchanged. */
    public int close(Connection connection, UUID session, String reason) throws SQLException {
        try (var update = connection.prepareStatement("""
                UPDATE sessions SET ended_at = GREATEST(now(), started_at), end_reason = ?
                WHERE id = ? AND ended_at IS NULL""")) {
            update.setString(1, reason);
            update.setObject(2, session);
            return update.executeUpdate();
        }
    }

    /** Uses connection to close sessions left open after a server interruption, recording reason for each. */
    public int closeDangling(Connection connection, String reason) throws SQLException {
        try (var update = connection.prepareStatement("""
                UPDATE sessions SET ended_at = GREATEST(now(), started_at), end_reason = ?
                WHERE ended_at IS NULL""")) {
            update.setString(1, reason);
            return update.executeUpdate();
        }
    }
}
