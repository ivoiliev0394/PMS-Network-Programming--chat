package labnet.store;

import labnet.db.*;
import labnet.protocol.ChatMessage;
import labnet.protocol.HistoryPage;

import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static labnet.protocol.ChatMessage.*;

/**
 * The PostgreSQL store: every operation is one transaction through the repositories (PreparedStatement only).
 * User ids are cached only after the transaction that created them has committed.
 */
public final class PostgresChatStore implements ChatStore {
    private final Database database;
    private final String label;
    private final UserRepository users = new UserRepository();
    private final SessionRepository sessions = new SessionRepository();
    private final ChatRepository chats = new ChatRepository();
    private final MessageRepository messages = new MessageRepository();
    private final Map<String, Long> userIds = new ConcurrentHashMap<>();
    private final long general;

    /** Takes ownership of {@code database}; closes the sessions a previous run left open. */
    public PostgresChatStore(Database database, String label) throws SQLException {
        this.database = database;
        this.label = label;
        this.general = database.inTransaction(connection -> {
            sessions.closeDangling(connection, "SERVER_RESTART");
            return chats.generalChatId(connection);
        });
    }

    /** Connects with {@code config}, migrates the schema and opens the store. */
    public static PostgresChatStore open(DbConfig config) throws SQLException {
        var database = new Database(config);
        try {
            database.migrate();
            return new PostgresChatStore(database, "PostgreSQL " + config.safeUrl());
        } catch (RuntimeException | SQLException failure) {
            database.close();
            throw failure;
        }
    }

    private final ConversationRepository conversations = new ConversationRepository();
    public ConversationRepository.Result conversation(String user, com.fasterxml.jackson.databind.JsonNode request) throws SQLException {
        return database.inTransaction(c -> conversations.execute(c,user,request));
    }
    // Step 9: attachment metadata, one transaction per call, always on a store thread (StoreGateway).
    private final AttachmentRepository attachments = new AttachmentRepository();
    public long startUpload(String user, String fileName, String contentType, long size, String sha256, String storagePath) throws SQLException {
        return database.inTransaction(c -> attachments.create(c, user, fileName, contentType, size, sha256, storagePath));
    }
    public Void uploadReady(long id, labnet.media.Wav.Info voice) throws SQLException {
        return database.inTransaction(c -> { attachments.ready(c, id, voice); return null; });
    }
    public boolean uploadFailed(long id) throws SQLException {
        return database.inTransaction(c -> attachments.failed(c, id));
    }
    public AttachmentRepository.Ready finishedUpload(String user, long id) throws SQLException {
        return database.inTransaction(c -> attachments.finished(c, user, id));
    }
    public java.util.List<String> abandonUploads() throws SQLException {
        return database.inTransaction(attachments::abandon);
    }
    public java.util.List<String> expireFiles(int unsentMinutes) throws SQLException {
        return database.inTransaction(c -> attachments.expire(c, unsentMinutes));
    }
    public AttachmentRepository.Download download(String user, long id) throws SQLException {
        return database.inTransaction(c -> attachments.download(c, user, id));
    }
    // Step 10: presence and status messages, one transaction per call, always on the store writer (PresenceService).
    private final PresenceRepository presence = new PresenceRepository();
    public ConversationRepository.Result presence(String user, com.fasterxml.jackson.databind.JsonNode request, java.util.Set<String> live) throws SQLException {
        return database.inTransaction(c -> presence.execute(c, user, request, live));
    }
    public java.util.List<ConversationRepository.Directed> presenceConnected(String user) throws SQLException {
        return database.inTransaction(c -> presence.connected(c, user));
    }
    public java.util.List<ConversationRepository.Directed> presenceDisconnected(String user) throws SQLException {
        return database.inTransaction(c -> presence.disconnected(c, user));
    }
    public java.util.List<ConversationRepository.Directed> presenceSweep(java.util.Set<String> live) throws SQLException {
        return database.inTransaction(c -> presence.sweep(c, live));
    }
    private final AccountRepository accounts = new AccountRepository();

    public boolean registerAccount(String username, String hash) throws SQLException {
        return database.inTransaction(c -> accounts.register(c, username, hash));
    }
    public String passwordHash(String username) throws SQLException {
        return database.inTransaction(c -> accounts.hash(c, username));
    }

    @Override public long generalChatId() { return general; }

    @Override public String describe() { return label; }

    private long userId(String username) throws SQLException {
        Long cached = userIds.get(username);
        if (cached != null) return cached;
        long id = database.inTransaction(connection -> {
            long created = users.ensure(connection, username);
            chats.join(connection, general, created, "MEMBER");
            return created;
        });
        userIds.put(username, id);
        return id;
    }

    @Override
    public void openSession(UUID session, String user, String remoteAddress, String transport) throws SQLException {
        long id = userId(user);
        database.inTransaction(connection -> {
            sessions.open(connection, session, id, remoteAddress, transport);
            return null;
        });
    }

    @Override
    public void closeSession(UUID session, String reason) throws SQLException {
        database.inTransaction(connection -> sessions.close(connection, session, reason));
    }

    @Override
    public ChatMessage saveGroupMessage(String sender, String content) throws SQLException {
        Long senderId = sender == null ? null : userId(sender);
        String kind = sender == null ? SYSTEM : TEXT;
        var row = database.inTransaction(connection -> messages.insert(connection, general, senderId, kind, content));
        return new ChatMessage(row.id(), general, GROUP, sender, null, content, row.createdAt(), kind);
    }

    @Override
    public ChatMessage savePrivateMessage(String sender, String recipient, String content) throws SQLException {
        long from = userId(sender), to = userId(recipient);
        return database.inTransaction(connection -> {
            long chat = chats.findOrCreatePrivate(connection, from, to);
            var row = messages.insert(connection, chat, from, TEXT, content);
            return new ChatMessage(row.id(), chat, PRIVATE, sender, recipient, content, row.createdAt(), TEXT);
        });
    }

    public HistoryPage realHistory(String user,long before,int limit) throws SQLException {
        long id=userId(user);
        return database.inTransaction(c -> {
            var page=messages.page(c,id,before,limit);
            var result=new java.util.ArrayList<ChatMessage>();
            for(var message:page.messages()) result.add(ConversationRepository.decorate(c,message));
            return new HistoryPage(result,page.hasMore());
        });
    }
    @Override
    public HistoryPage history(String user, long beforeMessageId, int limit) throws SQLException {
        long id = userId(user);
        return database.inTransaction(connection -> messages.page(connection, id, beforeMessageId, limit));
    }

    @Override
    public void close() {
        database.close();
    }
}
