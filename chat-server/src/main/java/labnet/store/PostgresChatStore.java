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
    public ConversationRepository.Result conversation(String user, com.fasterxml.jackson.databind.JsonNode request) throws SQLException {
        return database.inTransaction(c -> labnet.db.OperationJournal.execute(c,user,request,n->conversations.execute(c,user,n)));
    }
    private final CallRepository calls=new CallRepository();
    public CallRepository.Started startCall(String user,long chat,String media)throws SQLException{return startCall(user,chat,media,null);}
    public CallRepository.Started startCall(String user,long chat,String media,UUID operation)throws SQLException{return database.inTransaction(c->calls.start(c,user,chat,media,operation));}
    public boolean callMayRepeat(String user,UUID call,boolean end)throws SQLException{return database.inTransaction(c->calls.mayRepeat(c,user,call,end));}
    public void joinCall(String user,UUID call,long chat)throws SQLException {database.inTransaction(c->{calls.join(c,user,call,chat);return null;});}
    public void leaveCall(String user,UUID call)throws SQLException {database.inTransaction(c->{calls.leave(c,user,call);return null;});}
    public void expireCallInvitations(UUID call)throws SQLException {database.inTransaction(c->{calls.expireInvitations(c,call);return null;});}
    public void endCall(UUID call)throws SQLException {database.inTransaction(c->{calls.end(c,call);return null;});}

    /** Legacy single-device mode replaces all prior tokens; multi-device mode replaces only this device's old digest. */
    public void issueResume(String user,byte[] hash)throws SQLException{issueResume(user,hash,null,false);}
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
    public boolean verifyResume(String user,byte[] hash)throws SQLException{
        return database.inTransaction(c->{try(var q=c.prepareStatement("""
            SELECT r.token_hash FROM session_resume_tokens r JOIN users u ON u.id=r.user_id
            WHERE u.username=? AND u.disabled_at IS NULL AND u.password_hash IS NOT NULL AND r.expires_at>now() AND r.token_hash=?
            """)){q.setString(1,user);q.setBytes(2,hash);try(var rs=q.executeQuery()){return rs.next()&&java.security.MessageDigest.isEqual(hash,rs.getBytes(1));}}});
    }
    public void revokeResume(String user)throws SQLException{revokeResume(user,null);}
    public void revokeResume(String user,byte[] digest)throws SQLException{
        database.inTransaction(c->{try(var q=c.prepareStatement("DELETE FROM session_resume_tokens WHERE user_id=(SELECT id FROM users WHERE username=?)"+(digest==null?"":" AND token_hash=?"))){q.setString(1,user);if(digest!=null)q.setBytes(2,digest);q.executeUpdate();}return null;});
    }

    // Step 9: attachment metadata, one transaction per call, always on a store thread (StoreGateway).
    private final AttachmentRepository attachments = new AttachmentRepository();
    public long startUpload(String user, String fileName, String contentType, long size, String sha256, String storagePath) throws SQLException {
        return database.inTransaction(c -> attachments.create(c, user, fileName, contentType, size, sha256, storagePath));
    }
    public AttachmentRepository.Started startUpload(String user,String fileName,String contentType,long size,String sha256,String storage,UUID operation,String fingerprint)throws SQLException{
        return database.inTransaction(c->attachments.create(c,user,fileName,contentType,size,sha256,storage,operation,fingerprint));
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
        return database.inTransaction(c -> labnet.db.OperationJournal.execute(c,user,request,n->presence.execute(c,user,n,live)));
    }
    public java.util.List<ConversationRepository.Directed> presenceConnected(String user) throws SQLException {
        return database.inTransaction(c -> labnet.db.OperationJournal.journalPresence(c,presence.connected(c, user)));
    }
    public java.util.List<ConversationRepository.Directed> presenceDisconnected(String user) throws SQLException {
        return database.inTransaction(c -> labnet.db.OperationJournal.journalPresence(c,presence.disconnected(c, user)));
    }
    public java.util.List<ConversationRepository.Directed> presenceSweep(java.util.Set<String> live) throws SQLException {
        return database.inTransaction(c -> labnet.db.OperationJournal.journalPresence(c,presence.sweep(c, live)));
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

    public HistoryPage pendingHistory(String user,long after,int limit) throws SQLException {
        long id=userId(user);
        return database.inTransaction(c->{
            var page=messages.pending(c,id,after,limit);var result=new java.util.ArrayList<ChatMessage>();
            for(var message:page.messages())result.add(ConversationRepository.decorate(c,message));
            return new HistoryPage(result,page.hasMore());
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
