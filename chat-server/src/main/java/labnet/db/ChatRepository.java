package labnet.db;

import java.sql.Connection;
import java.sql.SQLException;

/** Tables {@code chats} and {@code chat_members}. */
public final class ChatRepository {
    public static final String GENERAL_KEY = "general";

    /** The seeded group of migration V1 that receives BROADCAST and console messages. */
    public long generalChatId(Connection connection) throws SQLException {
        try (var query = connection.prepareStatement("SELECT id FROM chats WHERE system_key = ?")) {
            query.setString(1, GENERAL_KEY);
            try (var row = query.executeQuery()) {
                if (!row.next()) throw new SQLException("The general chat is missing; run the migrations");
                return row.getLong(1);
            }
        }
    }

    /** Adds userId to chatId with the given role using the caller's connection. */
    public void join(Connection connection, long chatId, long userId, String role) throws SQLException {
        try (var insert = connection.prepareStatement("""
                INSERT INTO chat_members (chat_id, user_id, role) VALUES (?, ?, ?)
                ON CONFLICT (chat_id, user_id) DO NOTHING""")) {
            insert.setLong(1, chatId);
            insert.setLong(2, userId);
            insert.setString(3, role);
            insert.executeUpdate();
        }
    }

    /** Finds or creates the private conversation for userA and userB on connection. The unique ordered pair and
     * conflict handling keep concurrent first messages in one chat. */
    public long findOrCreatePrivate(Connection connection, long userA, long userB) throws SQLException {
        long low = Math.min(userA, userB), high = Math.max(userA, userB);
        Long existing = findPrivate(connection, low, high);
        if (existing != null) return existing;
        try (var insert = connection.prepareStatement("""
                INSERT INTO chats (type, private_low, private_high, created_by) VALUES ('PRIVATE', ?, ?, ?)
                ON CONFLICT (private_low, private_high) DO NOTHING
                RETURNING id""")) {
            insert.setLong(1, low);
            insert.setLong(2, high);
            insert.setLong(3, userA);
            try (var row = insert.executeQuery()) {
                if (!row.next()) return findPrivate(connection, low, high);   // another transaction created it
                long chat = row.getLong(1);
                join(connection, chat, low, "MEMBER");
                if (high != low) join(connection, chat, high, "MEMBER");
                return chat;
            }
        }
    }

    /** Finds the private chat for the ordered user IDs low and high on the supplied connection. */
    private Long findPrivate(Connection connection, long low, long high) throws SQLException {
        try (var query = connection.prepareStatement(
                "SELECT id FROM chats WHERE private_low = ? AND private_high = ?")) {
            query.setLong(1, low);
            query.setLong(2, high);
            try (var row = query.executeQuery()) {
                return row.next() ? row.getLong(1) : null;
            }
        }
    }

    /** Checks membership of userId in chatId using the supplied connection. */
    public boolean isMember(Connection connection, long chatId, long userId) throws SQLException {
        try (var query = connection.prepareStatement(
                "SELECT 1 FROM chat_members WHERE chat_id = ? AND user_id = ?")) {
            query.setLong(1, chatId);
            query.setLong(2, userId);
            try (var row = query.executeQuery()) {
                return row.next();
            }
        }
    }
}
