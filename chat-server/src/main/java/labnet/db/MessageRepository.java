package labnet.db;

import labnet.protocol.ChatMessage;
import labnet.protocol.HistoryPage;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;

/** Table {@code messages}. */
public final class MessageRepository {
    public record Inserted(long id, Instant createdAt) {}

    /** {@code senderId == null} only for SYSTEM messages (a CHECK constraint enforces it). */
    public Inserted insert(Connection connection, long chatId, Long senderId, String kind, String content)
            throws SQLException {
        try (var insert = connection.prepareStatement("""
                INSERT INTO messages (chat_id, sender_id, kind, content) VALUES (?, ?, ?, ?)
                RETURNING id, created_at""")) {
            insert.setLong(1, chatId);
            if (senderId == null) insert.setNull(2, Types.BIGINT);
            else insert.setLong(2, senderId);
            insert.setString(3, kind);
            insert.setString(4, content);
            try (var row = insert.executeQuery()) {
                row.next();
                return new Inserted(row.getLong(1), row.getObject(2, OffsetDateTime.class).toInstant());
            }
        }
    }

    /** Undelivered backlog, ordered by id; does not depend on the 1000-row recent-history cap. */
    public HistoryPage pending(Connection connection,long userId,long afterId,int limit) throws SQLException {
        try(var q=connection.prepareStatement("""
            SELECT m.id,m.chat_id,c.type,sender.username,low.username,high.username,
                   m.sender_id,c.private_low,m.content,m.created_at,m.kind
            FROM message_receipts r JOIN messages m ON m.id=r.message_id
            JOIN chat_members member ON member.chat_id=m.chat_id AND member.user_id=r.user_id
            JOIN chats c ON c.id=m.chat_id
            LEFT JOIN users sender ON sender.id=m.sender_id
            LEFT JOIN users low ON low.id=c.private_low LEFT JOIN users high ON high.id=c.private_high
            LEFT JOIN chat_settings settings ON settings.chat_id=m.chat_id AND settings.user_id=r.user_id
            WHERE r.user_id=? AND r.delivered_at IS NULL AND m.id>? AND m.deleted_at IS NULL
              AND m.id>coalesce(settings.cleared_through_id,0)
              AND NOT EXISTS(SELECT 1 FROM message_hidden h WHERE h.message_id=m.id AND h.user_id=r.user_id)
            ORDER BY m.id LIMIT ?
            """)) {
            q.setLong(1,userId);q.setLong(2,afterId);q.setInt(3,limit+1);
            var result=new ArrayList<ChatMessage>();boolean more=false;
            try(var row=q.executeQuery()) {while(row.next()) {
                if(result.size()==limit){more=true;break;}
                String type=row.getString(3);
                String recipient=ChatMessage.PRIVATE.equals(type)?(row.getLong(7)==row.getLong(8)?row.getString(6):row.getString(5)):null;
                result.add(new ChatMessage(row.getLong(1),row.getLong(2),type,row.getString(4),recipient,row.getString(9),row.getObject(10,OffsetDateTime.class).toInstant(),row.getString(11)));
            }}
            return new HistoryPage(result,more);
        }
    }

    /**
     * Newest {@code limit} messages before {@code beforeId}, only from chats the user is a member of,
     * returned oldest first. Reads one extra row to know whether older messages exist.
     */
    public HistoryPage page(Connection connection, long userId, long beforeId, int limit) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT m.id, m.chat_id, c.type, sender.username, low.username, high.username,
                       m.sender_id, c.private_low, m.content, m.created_at, m.kind
                FROM messages m
                JOIN chat_members member ON member.chat_id = m.chat_id AND member.user_id = ?
                JOIN chats c ON c.id = m.chat_id
                LEFT JOIN users sender ON sender.id = m.sender_id
                LEFT JOIN users low ON low.id = c.private_low
                LEFT JOIN users high ON high.id = c.private_high
                LEFT JOIN chat_settings settings ON settings.chat_id=m.chat_id AND settings.user_id=member.user_id
                WHERE m.id < ? AND m.deleted_at IS NULL AND m.id>coalesce(settings.cleared_through_id,0)
                  AND NOT EXISTS (SELECT 1 FROM message_hidden h WHERE h.message_id=m.id AND h.user_id=member.user_id)
                ORDER BY m.id DESC
                LIMIT ?""")) {
            query.setLong(1, userId);
            query.setLong(2, beforeId);
            query.setInt(3, limit + 1);
            var messages = new ArrayList<ChatMessage>();
            boolean more = false;
            try (var row = query.executeQuery()) {
                while (row.next()) {
                    if (messages.size() == limit) { more = true; break; }
                    String type = row.getString(3), sender = row.getString(4);
                    String recipient = null;
                    if (ChatMessage.PRIVATE.equals(type))   // the member of the pair who is not the sender
                        recipient = row.getLong(7) == row.getLong(8) ? row.getString(6) : row.getString(5);
                    messages.add(new ChatMessage(row.getLong(1), row.getLong(2), type, sender, recipient,
                            row.getString(9), row.getObject(10, OffsetDateTime.class).toInstant(), row.getString(11)));
                }
            }
            Collections.reverse(messages);
            return new HistoryPage(messages, more);
        }
    }
}
