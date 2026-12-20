package labnet.db;

import labnet.media.Wav;
import labnet.protocol.ChatMessage;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * Step 9: tables {@code attachments} and {@code voice_messages}. Only metadata lives here; the bytes are files
 * on disk ({@link labnet.files.FileService}). Every method runs inside one transaction of the caller.
 *
 * <p>Life of an attachment: {@code UPLOADING} (row created, parts arriving) → {@code READY} (size and SHA-256
 * checked) → attached to a message by MESSAGE_SEND. {@code FAILED}: cancelled, interrupted or wrong checksum.
 * {@code DELETED}: never sent within the time limit, or every message that used it was deleted.
 */
public final class AttachmentRepository {
    /** A finished upload, for an idempotent repeat of FILE_UPLOAD_FINISH. */
    public record Ready(long id, String fileName, long size, String sha256, Integer durationMs) {}

    /** What a member needs for downloading; {@code storagePath} never leaves the server. */
    public record Download(long id, String fileName, String contentType, long size, String sha256, String storagePath) {}

    /** The message that MESSAGE_SEND creates for an attachment. */
    public record Attached(String kind, String content) {}

    /** Resolves username to an enabled registered uploader using connection c. */
    private static long userId(Connection c, String username) throws SQLException {
        try (var q = c.prepareStatement("SELECT id FROM users WHERE username=? AND password_hash IS NOT NULL AND disabled_at IS NULL")) {
            q.setString(1, username);
            try (var rs = q.executeQuery()) {
                if (!rs.next()) throw new ConversationRepository.Rejected("NO_SUCH_USER");
                return rs.getLong(1);
            }
        }
    }

    public record Started(long id,String storage,String status,boolean fresh){}
    /** Creates an upload on c with the owner's name, file metadata, byte size, SHA-256 digest and storage path. */
    public long create(Connection c,String username,String fileName,String contentType,long size,String sha256,String storagePath)throws SQLException{
        return create(c,username,fileName,contentType,size,sha256,storagePath,null,null).id();
    }
    /** Registers the uploader, file metadata, size, digest and storage path on c. The operation ID and fingerprint
     * identify matching retries. */
    public Started create(Connection c,String username,String fileName,String contentType,long size,String sha256,String storagePath,java.util.UUID operation,String fingerprint)throws SQLException{
        long uploader = userId(c, username);
        try(var lock=c.prepareStatement("SELECT id FROM users WHERE id=? FOR UPDATE")){lock.setLong(1,uploader);try(var row=lock.executeQuery()){if(!row.next())throw new ConversationRepository.Rejected("NO_SUCH_USER");}}
        if(operation!=null)try(var q=ConversationRepository.query(c,"SELECT id,storage_path,status,start_request_hash FROM attachments WHERE uploader_id=? AND start_operation_id=?",uploader,operation);var rs=q.executeQuery()){
            if(rs.next()){ConversationRepository.require(fingerprint.equals(rs.getString(4)),"CLIENT_ID_CONFLICT");return new Started(rs.getLong(1),rs.getString(2),rs.getString(3),false);}
        }
        long used=ConversationRepository.scalar(c,"SELECT coalesce(sum(size_bytes),0) FROM attachments WHERE uploader_id=? AND status IN ('UPLOADING','READY')",uploader);
        if(size>1073741824L-used)throw new ConversationRepository.Rejected("FILE_QUOTA");
        try (var q = c.prepareStatement("""
                INSERT INTO attachments (uploader_id, file_name, content_type, size_bytes, sha256, storage_path,start_operation_id,start_request_hash)
                VALUES (?, ?, ?, ?, ?, ?,?,?) RETURNING id""")) {
            q.setLong(1, uploader); q.setString(2, fileName); q.setString(3, contentType);
            q.setLong(4,size);q.setString(5,sha256);q.setString(6,storagePath);q.setObject(7,operation);q.setString(8,fingerprint);
            try(var rs=q.executeQuery()){rs.next();return new Started(rs.getLong(1),storagePath,"UPLOADING",true);}
        }
    }

    /** Marks upload id ready on c after size and digest checks, including voice metadata from the server's WAV
     * parser. */
    public void ready(Connection c, long id, Wav.Info voice) throws SQLException {
        try (var q = c.prepareStatement("UPDATE attachments SET status='READY' WHERE id=? AND status='UPLOADING'")) {
            q.setLong(1, id);
            if (q.executeUpdate() != 1) throw new ConversationRepository.Rejected("UPLOAD_NOT_FOUND");
        }
        if (voice == null) return;
        try (var q = c.prepareStatement("INSERT INTO voice_messages (attachment_id, duration_ms, codec, sample_rate) VALUES (?, ?, ?, ?)")) {
            q.setLong(1, id); q.setInt(2, voice.durationMs()); q.setString(3, voice.codec()); q.setInt(4, voice.sampleRate());
            q.executeUpdate();
        }
    }

    /** Marks upload id failed on c only if it is still uploading. A false result means the caller must keep the
     * file. */
    public boolean failed(Connection c, long id) throws SQLException {
        try (var q = c.prepareStatement("UPDATE attachments SET status='FAILED' WHERE id=? AND status='UPLOADING'")) {
            q.setLong(1, id); return q.executeUpdate() == 1;
        }
    }

    /** Looks up username's ready upload by id on c or rejects the request with UPLOAD_NOT_FOUND. */
    public Ready finished(Connection c, String username, long id) throws SQLException {
        long uploader = userId(c, username);
        try (var q = c.prepareStatement("""
                SELECT a.file_name, a.size_bytes, a.sha256, v.duration_ms FROM attachments a
                LEFT JOIN voice_messages v ON v.attachment_id = a.id
                WHERE a.id=? AND a.uploader_id=? AND a.status='READY'""")) {
            q.setLong(1, id); q.setLong(2, uploader);
            try (var rs = q.executeQuery()) {
                if (!rs.next()) throw new ConversationRepository.Rejected("UPLOAD_NOT_FOUND");
                return new Ready(id, rs.getString(1), rs.getLong(2), rs.getString(3), (Integer) rs.getObject(4));
            }
        }
    }

    /** At start-up: uploads a previous run left unfinished. Returns their storage names for deleting the files. */
    public List<String> abandon(Connection c) throws SQLException {
        return paths(c.prepareStatement("UPDATE attachments SET status='FAILED' WHERE status='UPLOADING' RETURNING storage_path"));
    }

    /** Marks attachments deleted on c when unsent for unsentMinutes or deleted from every message for everyone.
     * The caller removes their files. */
    public List<String> expire(Connection c, int unsentMinutes) throws SQLException {
        var q = c.prepareStatement("""
                UPDATE attachments a SET status='DELETED'
                WHERE a.status='READY' AND (
                    (a.message_id IS NULL AND a.created_at < now() - make_interval(mins => ?))
                    OR (a.message_id IS NOT NULL AND NOT EXISTS
                        (SELECT 1 FROM messages m WHERE m.attachment_id = a.id AND m.deleted_at IS NULL)))
                RETURNING a.storage_path""");
        q.setInt(1, unsentMinutes);
        return paths(q);
    }

    /** Executes query q, collects the returned storage paths and closes the statement. */
    private static List<String> paths(PreparedStatement q) throws SQLException {
        try (q; ResultSet rs = q.executeQuery()) {
            var result = new ArrayList<String>();
            while (rs.next()) result.add(rs.getString(1));
            return result;
        }
    }

    /** Resolves attachment id on c only when username can see a message using the ready file. Missing and
     * inaccessible IDs both return FORBIDDEN. */
    public Download download(Connection c, String username, long id) throws SQLException {
        long me = userId(c, username);
        try (var q = c.prepareStatement("""
                SELECT a.file_name, a.content_type, a.size_bytes, a.sha256, a.storage_path
                FROM attachments a CROSS JOIN (SELECT cast(? AS bigint) AS uid) actor
                WHERE a.id=? AND a.status='READY' AND EXISTS (
                    SELECT 1 FROM messages m JOIN chat_members cm ON cm.chat_id = m.chat_id AND cm.user_id = actor.uid
                    WHERE m.attachment_id = a.id AND %s)""".formatted(ConversationRepository.visibleMessage("m", "actor.uid")))) {
            q.setLong(1, me); q.setLong(2, id);
            try (var rs = q.executeQuery()) {
                if (!rs.next()) throw new ConversationRepository.Rejected("FORBIDDEN");
                return new Download(id, rs.getString(1), rs.getString(2), rs.getLong(3), rs.getString(4), rs.getString(5));
            }
        }
    }

    /** Verifies on c that user me uploaded attachmentId and that the file passed validation before sending. */
    public Attached forSend(Connection c, long me, long attachmentId) throws SQLException {
        try (var q = c.prepareStatement("""
                SELECT a.file_name, a.status, a.uploader_id, v.duration_ms FROM attachments a
                LEFT JOIN voice_messages v ON v.attachment_id = a.id WHERE a.id=?""")) {
            q.setLong(1, attachmentId);
            try (var rs = q.executeQuery()) {
                if (!rs.next() || rs.getLong(3) != me) throw new ConversationRepository.Rejected("FORBIDDEN");
                if (!"READY".equals(rs.getString(2))) throw new ConversationRepository.Rejected("FILE_NOT_READY");
                Integer duration = (Integer) rs.getObject(4);
                return duration == null ? new Attached(ChatMessage.FILE, rs.getString(1))
                        : new Attached(ChatMessage.VOICE, voiceLabel(duration));
            }
        }
    }

    /** For example "Voice message (0:12)": shown by quotes and by clients that cannot play audio. */
    public static String voiceLabel(int durationMs) {
        int seconds = Math.max(1, (durationMs + 500) / 1000);
        return "Voice message (%d:%02d)".formatted(seconds / 60, seconds % 60);
    }

    /** Links attachmentId to messageId on c, making the first referencing message the owner. */
    public void link(Connection c, long messageId, long attachmentId) throws SQLException {
        for (String sql : List.of("UPDATE attachments SET message_id=? WHERE id=? AND message_id IS NULL",
                "UPDATE voice_messages SET message_id=? WHERE attachment_id=? AND message_id IS NULL")) {
            try (var q = c.prepareStatement(sql)) { q.setLong(1, messageId); q.setLong(2, attachmentId); q.executeUpdate(); }
        }
    }

    /** Looks up the attachment metadata for messageId on c, returning null when no file or voice attachment
     * exists. */
    public ChatMessage.Attachment describe(Connection c, long messageId) throws SQLException {
        try (var q = c.prepareStatement("""
                SELECT a.id, a.file_name, a.content_type, a.size_bytes, a.sha256, v.duration_ms, v.codec, v.sample_rate
                FROM messages m JOIN attachments a ON a.id = m.attachment_id
                LEFT JOIN voice_messages v ON v.attachment_id = a.id WHERE m.id=?""")) {
            q.setLong(1, messageId);
            try (var rs = q.executeQuery()) {
                if (!rs.next()) return null;
                return new ChatMessage.Attachment(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                        rs.getString(5), (Integer) rs.getObject(6), rs.getString(7), (Integer) rs.getObject(8));
            }
        }
    }
}
