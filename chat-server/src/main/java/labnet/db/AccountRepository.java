package labnet.db;

import java.sql.*;

/** Registration never claims an existing demo username, even when its hash is NULL. */
public final class AccountRepository {
    /** Inserts username and its password hash on connection c, creating a profile only for a new user. */
    public boolean register(Connection c, String username, String hash) throws SQLException {
        long id;
        try (var q = c.prepareStatement("INSERT INTO users(username,password_hash) VALUES (?,?) ON CONFLICT(username) DO NOTHING RETURNING id")) {
            q.setString(1, username); q.setString(2, hash);
            try (var rs = q.executeQuery()) { if (!rs.next()) return false; id = rs.getLong(1); }
        }
        try (var q = c.prepareStatement("INSERT INTO user_profiles(user_id) VALUES (?)")) {
            q.setLong(1,id); q.executeUpdate();
        }
        return true;
    }
    /** Sets the password hash on c only if username belongs to an enabled legacy account without a password. */
    public boolean enrollLegacy(Connection c,String username,String hash) throws SQLException {
        try(var q=c.prepareStatement("UPDATE users SET password_hash=? WHERE username=? AND password_hash IS NULL AND disabled_at IS NULL")) {
            q.setString(1,hash); q.setString(2,username); return q.executeUpdate()==1;
        }
    }
    /** Looks up the enabled user's password hash by name on connection c, returning null if unavailable. */
    public String hash(Connection c, String name) throws SQLException {
        try (var q = c.prepareStatement("SELECT password_hash FROM users WHERE username=? AND disabled_at IS NULL")) {
            q.setString(1,name);
            try (var rs=q.executeQuery()) { return rs.next()?rs.getString(1):null; }
        }
    }
}
