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
            new CallRepository().recover(connection);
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
    /** Runs the user's conversation request and its retry journal in one database transaction. */
    public ConversationRepository.Result conversation(String user, com.fasterxml.jackson.databind.JsonNode request) throws SQLException {
        return database.inTransaction(c -> labnet.db.OperationJournal.execute(c,user,request,n->conversations.execute(c,user,n)));
    }
    private final CallRepository calls=new CallRepository();
    /** Starts the requested media mode for user in chat without a retry identifier. */
    public CallRepository.Started startCall(String user,long chat,String media)throws SQLException{return startCall(user,chat,media,null);}
    /** Starts a call for user in chat with media mode and an optional operation ID for retries. */
    public CallRepository.Started startCall(String user,long chat,String media,UUID operation)throws SQLException{return database.inTransaction(c->calls.start(c,user,chat,media,operation));}
    /** Checks whether user may repeat a leave or end action on call. */
    public boolean callMayRepeat(String user,UUID call,boolean end)throws SQLException{return database.inTransaction(c->calls.mayRepeat(c,user,call,end));}
    /** Records user joining call in chat after checking access. */
    public void joinCall(String user,UUID call,long chat)throws SQLException {database.inTransaction(c->{calls.join(c,user,call,chat);return null;});}
    /** Records user leaving or declining call. */
    public void leaveCall(String user,UUID call)throws SQLException {database.inTransaction(c->{calls.leave(c,user,call);return null;});}
    /** Marks outstanding invitations for call as missed. */
    public void expireCallInvitations(UUID call)throws SQLException {database.inTransaction(c->{calls.expireInvitations(c,call);return null;});}
    /** Persists the end of call and updates participant states. */
    public void endCall(UUID call)throws SQLException {database.inTransaction(c->{calls.end(c,call);return null;});}

    /** Issues the resume hash for user in single-device mode, replacing all earlier tokens for that account. */
    public void issueResume(String user,byte[] hash)throws SQLException{issueResume(user,hash,null,false);}
    /** Stores the new resume hash for user, replacing the previous token or all device tokens according to
     * multiple. */
    public void issueResume(String user,byte[] hash,byte[] previous,boolean multiple)throws SQLException{
        database.inTransaction(c->{
            try(var lock=c.prepareStatement("SELECT id FROM users WHERE username=? AND disabled_at IS NULL AND password_hash IS NOT NULL FOR UPDATE")){
                lock.setString(1,user);try(var rs=lock.executeQuery()){if(!rs.next())throw new SQLException("Cannot issue resume credential");}
            }
            try(var q=c.prepareStatement("DELETE FROM session_resume_tokens WHERE user_id=(SELECT id FROM users WHERE username=?) AND (expires_at<=now() OR NOT ? OR token_hash=?)")){
                q.setString(1,user);q.setBoolean(2,multiple);q.setBytes(3,previous);q.executeUpdate();
            }
            try(var q=c.prepareStatement("INSERT INTO session_resume_tokens(user_id,token_hash,expires_at) SELECT id,?,now()+interval '12 hours' FROM users WHERE username=? ON CONFLICT(user_id,token_hash) DO UPDATE SET expires_at=excluded.expires_at")){
                q.setBytes(1,hash);q.setString(2,user);if(q.executeUpdate()!=1)throw new SQLException("Cannot issue resume credential");}
            return null;
        });
    }
    /** Checks that hash belongs to an enabled user's unexpired resume token. */
    public boolean verifyResume(String user,byte[] hash)throws SQLException{
        return database.inTransaction(c->{try(var q=c.prepareStatement("""
            SELECT r.token_hash FROM session_resume_tokens r JOIN users u ON u.id=r.user_id
            WHERE u.username=? AND u.disabled_at IS NULL AND u.password_hash IS NOT NULL AND r.expires_at>now() AND r.token_hash=?
            """)){q.setString(1,user);q.setBytes(2,hash);try(var rs=q.executeQuery()){return rs.next()&&java.security.MessageDigest.isEqual(hash,rs.getBytes(1));}}});
    }
    /** Revokes every resume token belonging to user. */
    public void revokeResume(String user)throws SQLException{revokeResume(user,null);}
    /** Deletes the user's token matching digest or all tokens when digest is null. */
    public void revokeResume(String user,byte[] digest)throws SQLException{
        database.inTransaction(c->{try(var q=c.prepareStatement("DELETE FROM session_resume_tokens WHERE user_id=(SELECT id FROM users WHERE username=?)"+(digest==null?"":" AND token_hash=?"))){q.setString(1,user);if(digest!=null)q.setBytes(2,digest);q.executeUpdate();}return null;});
    }

    // Step 9: attachment metadata, one transaction per call, always on a store thread (StoreGateway).
    private final AttachmentRepository attachments = new AttachmentRepository();
    /** Reserves an upload for user with filename, content type, size, digest and storage path. */
    public long startUpload(String user, String fileName, String contentType, long size, String sha256, String storagePath) throws SQLException {
        return database.inTransaction(c -> attachments.create(c, user, fileName, contentType, size, sha256, storagePath));
    }
    /** Registers the user's file metadata, size, digest and storage key with an operation ID and fingerprint for
     * retries. */
    public AttachmentRepository.Started startUpload(String user,String fileName,String contentType,long size,String sha256,String storage,UUID operation,String fingerprint)throws SQLException{
        return database.inTransaction(c->attachments.create(c,user,fileName,contentType,size,sha256,storage,operation,fingerprint));
    }
    /** Marks upload id ready and stores optional voice metadata in the same transaction. */
    public Void uploadReady(long id, labnet.media.Wav.Info voice) throws SQLException {
        return database.inTransaction(c -> { attachments.ready(c, id, voice); return null; });
    }
    /** Marks upload id failed and reports whether the row was still in the uploading state. */
    public boolean uploadFailed(long id) throws SQLException {
        return database.inTransaction(c -> attachments.failed(c, id));
    }
    /** Looks up a completed upload by user and attachment id for a repeated finish request. */
    public AttachmentRepository.Ready finishedUpload(String user, long id) throws SQLException {
        return database.inTransaction(c -> attachments.finished(c, user, id));
    }
    /** Reconciles abandoned uploads and returns storage paths for cleanup. */
    public java.util.List<String> abandonUploads() throws SQLException {
        return database.inTransaction(attachments::abandon);
    }
    /** Expires attachments using the unsent age threshold in minutes and returns cleanup paths. */
    public java.util.List<String> expireFiles(int unsentMinutes) throws SQLException {
        return database.inTransaction(c -> attachments.expire(c, unsentMinutes));
    }
    /** Checks user access to attachment id and resolves its download metadata. */
    public AttachmentRepository.Download download(String user, long id) throws SQLException {
        return database.inTransaction(c -> attachments.download(c, user, id));
    }
    // Step 10: presence and status messages, one transaction per call, always on the store writer (PresenceService).
    private final PresenceRepository presence = new PresenceRepository();
    /** Applies the user's presence request using the live roster and journals resulting changes. */
    public ConversationRepository.Result presence(String user, com.fasterxml.jackson.databind.JsonNode request, java.util.Set<String> live) throws SQLException {
        return database.inTransaction(c -> labnet.db.OperationJournal.execute(c,user,request,n->presence.execute(c,user,n,live)));
    }
    /** Records user coming online and journals the resulting presence notifications. */
    public java.util.List<ConversationRepository.Directed> presenceConnected(String user) throws SQLException {
        return database.inTransaction(c -> labnet.db.OperationJournal.journalPresence(c,presence.connected(c, user)));
    }
    /** Records user going offline and journals the resulting presence notifications. */
    public java.util.List<ConversationRepository.Directed> presenceDisconnected(String user) throws SQLException {
        return database.inTransaction(c -> labnet.db.OperationJournal.journalPresence(c,presence.disconnected(c, user)));
    }
    /** Reconciles timed presence changes against the live roster in one transaction. */
    public java.util.List<ConversationRepository.Directed> presenceSweep(java.util.Set<String> live) throws SQLException {
        return database.inTransaction(c -> labnet.db.OperationJournal.journalPresence(c,presence.sweep(c, live)));
    }
    private final AccountRepository accounts = new AccountRepository();

    /** Creates the account and profile for username using the supplied password hash. */
    public boolean registerAccount(String username, String hash) throws SQLException {
        return database.inTransaction(c -> accounts.register(c, username, hash));
    }
    /** Reads the password hash of the enabled account identified by username. */
    public String passwordHash(String username) throws SQLException {
        return database.inTransaction(c -> accounts.hash(c, username));
    }

    /** Returns the database ID of the general conversation. */
    @Override public long generalChatId() { return general; }

    /** Returns the configured storage label for status output. */
    @Override public String describe() { return label; }

    /** Resolves username to a database ID and caches the result. */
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

    /** Stores the session ID, user, remote address and transport in one transaction. */
    @Override
    public void openSession(UUID session, String user, String remoteAddress, String transport) throws SQLException {
        long id = userId(user);
        database.inTransaction(connection -> {
            sessions.open(connection, session, id, remoteAddress, transport);
            return null;
        });
    }

    /** Records the end of session and its disconnect reason. */
    @Override
    public void closeSession(UUID session, String reason) throws SQLException {
        database.inTransaction(connection -> sessions.close(connection, session, reason));
    }

    /** Persists content in the general conversation with an optional sender for system messages. */
    @Override
    public ChatMessage saveGroupMessage(String sender, String content) throws SQLException {
        Long senderId = sender == null ? null : userId(sender);
        String kind = sender == null ? SYSTEM : TEXT;
        var row = database.inTransaction(connection -> messages.insert(connection, general, senderId, kind, content));
        return new ChatMessage(row.id(), general, GROUP, sender, null, content, row.createdAt(), kind);
    }

    /** Resolves sender and recipient and stores content in their private conversation. */
    @Override
    public ChatMessage savePrivateMessage(String sender, String recipient, String content) throws SQLException {
        long from = userId(sender), to = userId(recipient);
        return database.inTransaction(connection -> {
            long chat = chats.findOrCreatePrivate(connection, from, to);
            var row = messages.insert(connection, chat, from, TEXT, content);
            return new ChatMessage(row.id(), chat, PRIVATE, sender, recipient, content, row.createdAt(), TEXT);
        });
    }

    /** Loads up to limit pending messages for user after the cursor and adds message metadata. */
    public HistoryPage pendingHistory(String user,long after,int limit) throws SQLException {
        long id=userId(user);
        return database.inTransaction(c->{
            var page=messages.pending(c,id,after,limit);var result=new java.util.ArrayList<ChatMessage>();
            for(var message:page.messages())result.add(ConversationRepository.decorate(c,message));
            return new HistoryPage(result,page.hasMore());
        });
    }
    /** Loads up to limit messages before the cursor for user and enriches each with stored details. */
    public HistoryPage realHistory(String user,long before,int limit) throws SQLException {
        long id=userId(user);
        return database.inTransaction(c -> {
            var page=messages.page(c,id,before,limit);
            var result=new java.util.ArrayList<ChatMessage>();
            for(var message:page.messages()) result.add(ConversationRepository.decorate(c,message));
            return new HistoryPage(result,page.hasMore());
        });
    }
    /** Loads a page of user history bounded by beforeMessageId and limit. */
    @Override
    public HistoryPage history(String user, long beforeMessageId, int limit) throws SQLException {
        long id = userId(user);
        return database.inTransaction(connection -> messages.page(connection, id, beforeMessageId, limit));
    }

    /** Closes the database and its connection pool. */
    @Override
    public void close() {
        database.close();
    }
}
