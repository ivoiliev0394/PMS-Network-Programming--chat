package labnet.store;

import labnet.protocol.ChatMessage;
import labnet.protocol.HistoryPage;

import java.util.UUID;

/**
 * Synchronous storage used by the server. Calls may block (JDBC), so the server reaches the store only
 * through {@link StoreGateway}, never from the selector thread.
 */
public interface ChatStore extends AutoCloseable {
    /** The shared group that receives BROADCAST and console messages. Known at start, no I/O. */
    long generalChatId();

    /** Records session after authentication with user, remote address and transport, ensuring membership in the
     * general group. */
    void openSession(UUID session, String user, String remoteAddress, String transport) throws Exception;

    /** Records the end of session with the supplied disconnect reason. */
    void closeSession(UUID session, String reason) throws Exception;

    /** Stores a message of the general group; {@code sender == null} stores a SYSTEM message. */
    ChatMessage saveGroupMessage(String sender, String content) throws Exception;

    /** Saves content from sender to recipient, creating their private chat on first use. */
    ChatMessage savePrivateMessage(String sender, String recipient, String content) throws Exception;

    /** Returns up to limit messages with IDs below beforeMessageId from chats accessible to user, oldest first. */
    HistoryPage history(String user, long beforeMessageId, int limit) throws Exception;

    /** A short label for the console, never containing credentials. */
    String describe();

    /** Releases resources owned by the chat store. */
    @Override
    default void close() throws Exception {}
}
