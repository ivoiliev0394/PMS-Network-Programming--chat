package labnet.store;

import labnet.protocol.ChatMessage;
import labnet.protocol.HistoryPage;

import java.time.Instant;
import java.util.*;

import static labnet.protocol.ChatMessage.*;

/**
 * Default store when no database is configured, and the store of the automatic checks. Same rules as the
 * PostgreSQL store, but the history lives only as long as the server and keeps the newest messages.
 */
public final class MemoryChatStore implements ChatStore {
    public static final int MAX_MESSAGES = 10_000;
    private static final long GENERAL = 1;

    private final ArrayDeque<ChatMessage> messages = new ArrayDeque<>();
    private final Set<String> generalMembers = new HashSet<>();
    private final Map<String, Long> privateChats = new HashMap<>();
    private final Map<UUID, String> openSessions = new HashMap<>();
    private long nextMessageId = 1, nextChatId = GENERAL + 1;

    /** Returns the in-memory general chat identifier. */
    @Override public long generalChatId() { return GENERAL; }

    /** Describes the volatile store and its restart behavior. */
    @Override public String describe() { return "memory (no PMS_DB_URL: history is lost on restart)"; }

    /** Tracks session and adds user to the general room. The memory store omits remote address and transport
     * details. */
    @Override
    public synchronized void openSession(UUID session, String user, String remoteAddress, String transport) {
        generalMembers.add(user);
        openSessions.put(session, user);
    }

    /** Removes session from the active map without persisting the disconnect reason. */
    @Override
    public synchronized void closeSession(UUID session, String reason) {
        openSessions.remove(session);
    }

    /** Adds content to the general chat, treating a null sender as a system message. */
    @Override
    public synchronized ChatMessage saveGroupMessage(String sender, String content) {
        if (sender != null) generalMembers.add(sender);
        return add(new ChatMessage(nextMessageId++, GENERAL, GROUP, sender, null, content, Instant.now(),
                sender == null ? SYSTEM : TEXT));
    }

    /** Stores content in the private chat shared by sender and recipient regardless of direction. */
    @Override
    public synchronized ChatMessage savePrivateMessage(String sender, String recipient, String content) {
        String pair = sender.compareTo(recipient) <= 0 ? sender + '\n' + recipient : recipient + '\n' + sender;
        Long chat = privateChats.get(pair);
        if (chat == null) privateChats.put(pair, chat = nextChatId++);
        return add(new ChatMessage(nextMessageId++, chat, PRIVATE, sender, recipient, content, Instant.now(), TEXT));
    }

    /** Appends message and evicts the oldest entry when history exceeds its limit. */
    private ChatMessage add(ChatMessage message) {
        messages.addLast(message);
        if (messages.size() > MAX_MESSAGES) messages.removeFirst();
        return message;
    }

    /** Returns up to limit visible messages for user before the supplied message ID. */
    @Override
    public synchronized HistoryPage history(String user, long beforeMessageId, int limit) {
        var page = new ArrayList<ChatMessage>();
        boolean more = false;
        for (Iterator<ChatMessage> newest = messages.descendingIterator(); newest.hasNext(); ) {
            ChatMessage message = newest.next();
            if (message.messageId() >= beforeMessageId || !visible(message, user)) continue;
            if (page.size() == limit) { more = true; break; }
            page.add(message);
        }
        Collections.reverse(page);
        return new HistoryPage(page, more);
    }

    /** Checks whether user may see message based on its conversation and participants. */
    private boolean visible(ChatMessage message, String user) {
        if (PRIVATE.equals(message.chatType())) return user.equals(message.sender()) || user.equals(message.recipient());
        return generalMembers.contains(user);
    }
}
