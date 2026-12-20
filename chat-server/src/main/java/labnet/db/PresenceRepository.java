package labnet.db;

import com.fasterxml.jackson.databind.JsonNode;
import labnet.protocol.JsonCodec;
import labnet.protocol.Presence;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static labnet.db.ConversationRepository.*;
import static labnet.protocol.Presence.*;

/**
 * Step 10: presence and personal status messages (NEP 4.1.3, 4.1.4). Called on the StoreGateway writer, one
 * transaction per call.
 *
 * <p>Who may see a user's presence follows the profile visibility of Step 7: EVERYONE (anybody who is not
 * blocked), CONTACTS (mutual accepted contacts, the default) or NOBODY. Live PRESENCE events go only to the
 * related users among them: mutual contacts and private chat partners. An INVISIBLE user looks OFFLINE to all of
 * them, and the "last seen" time does not move while the user is invisible.
 */
public final class PresenceRepository {
    /** A user who is told about a presence change; {@code contact}: a mutual contact (gets CONTACT_ONLINE/OFFLINE). */
    public record Viewer(long id, String username, boolean contact) {}

    /**
     * One user's presence change. {@code before}/{@code after}: what the others see; {@code before} is null when it
     * is unknown, so the others are told in any case. {@code self}: the user's own copy.
     */
    public record Change(Presence before, Presence after, Presence self, List<Viewer> audience) {}

    private record Row(long id, String username, String state, String preferred, boolean manual, Instant lastSeen,
                       String status, Instant statusExpires) {}

    private final NotificationRepository notifications = new NotificationRepository();

    /** May {@code viewer} see the presence of {@code target}? SQL over two user id expressions. */
    static String visible(String viewer, String target) {
        return """
            (%1$s=%2$s OR (
              NOT EXISTS (SELECT 1 FROM contact_blocks vb WHERE (vb.blocker_id=%1$s AND vb.blocked_id=%2$s) OR (vb.blocker_id=%2$s AND vb.blocked_id=%1$s))
              AND CASE coalesce((SELECT pv.profile_visibility FROM user_profiles pv WHERE pv.user_id=%2$s),'CONTACTS')
                    WHEN 'EVERYONE' THEN true
                    WHEN 'CONTACTS' THEN EXISTS (SELECT 1 FROM contacts v1 WHERE v1.owner_id=%1$s AND v1.contact_id=%2$s AND v1.status='ACCEPTED')
                                     AND EXISTS (SELECT 1 FROM contacts v2 WHERE v2.owner_id=%2$s AND v2.contact_id=%1$s AND v2.status='ACCEPTED')
                    ELSE false END))
            """.formatted(viewer, target);
    }

    /** The users related to {@code user}: accepted contacts and private chat partners. SQL over one user id expression. */
    private static String related(String user) {
        return """
            (SELECT co.contact_id FROM contacts co WHERE co.owner_id=%1$s AND co.status='ACCEPTED'
             UNION SELECT CASE WHEN pc.private_low=%1$s THEN pc.private_high ELSE pc.private_low END
                   FROM chats pc WHERE pc.type='PRIVATE' AND (pc.private_low=%1$s OR pc.private_high=%1$s))
            """.formatted(user);
    }

    // ------------------------------------------------------------------ requests (PresenceService)

    /** PRESENCE_SET, STATUS_SET, STATUS_CLEAR and PRESENCE_LIST of {@code username}; {@code live}: who has a session now. */
    public Result execute(Connection c, String username, JsonNode n, Set<String> live) throws SQLException {
        long me = user(c, username);
        switch (n.path("type").asText()) {
            case "PRESENCE_LIST" -> {
                fields(n);
                var reply = JsonCodec.object("PRESENCE_LIST");
                reply.set("self", JsonCodec.tree(self(load(c, me))));
                reply.set("items", JsonCodec.tree(list(c, me, live)));
                return Result.of(reply, List.of());
            }
            case "PRESENCE_SET" -> {
                fields(n, "state", "auto");
                String state = text(n, "state", 16);
                require(CHOICES.contains(state), "BAD_PAYLOAD");
                boolean auto = n.has("auto");
                require(!auto || (n.get("auto").isBoolean() && n.get("auto").asBoolean() && (AWAY.equals(state) || ONLINE.equals(state))), "BAD_PAYLOAD");
                return changed(c, set(c, me, state, auto));
            }
            case "STATUS_SET" -> {
                fields(n, "text", "expiresInMinutes");
                String text = text(n, "text", MAX_STATUS).strip();
                require(text.codePoints().noneMatch(Character::isISOControl), "BAD_PAYLOAD");
                require(text.codePoints().anyMatch(PresenceRepository::shows), "BAD_PAYLOAD");   // not only NBSP or zero-width
                Integer minutes = null;
                if (n.has("expiresInMinutes")) {
                    var v = n.get("expiresInMinutes");
                    require(v.isInt() && v.intValue() >= 1 && v.intValue() <= MAX_STATUS_MINUTES, "BAD_PAYLOAD");
                    minutes = v.intValue();
                }
                return changed(c, status(c, me, text, minutes));
            }
            case "STATUS_CLEAR" -> {
                fields(n);
                return changed(c, status(c, me, null, null));
            }
            default -> throw new Rejected("BAD_TYPE");
        }
    }

    /** The reply is the user's own presence; the events go to the user and the audience. */
    private Result changed(Connection c, Change change) throws SQLException {
        var reply = JsonCodec.object("PRESENCE");
        reply.set("presence", JsonCodec.tree(change.self()));
        return Result.of(reply, notifications.forPresence(c, change));
    }

    // ------------------------------------------------------------------ transitions

    /** A protocol-2 session started: the state chosen last (preferred_state) becomes the current one. */
    public List<Directed> connected(Connection c, String username) throws SQLException {
        long me = user(c, username);
        Row before = load(c, me);
        write(c, me, before.preferred(), !ONLINE.equals(before.preferred()), before.preferred(), before.lastSeen());
        return notifications.forPresence(c, change(c, before, load(c, me)));
    }

    /** The session ended. Nothing changes if the database already says OFFLINE. */
    public List<Directed> disconnected(Connection c, String username) throws SQLException {
        long me = scalar(c, "SELECT id FROM users WHERE username=?", username);
        return me == 0 ? List.of() : disconnected(c, me);
    }

    /** Marks user me offline on c while preserving the previous last-seen time for invisible users. */
    private List<Directed> disconnected(Connection c, long me) throws SQLException {
        Row before = load(c, me);
        if (OFFLINE.equals(before.state())) return List.of();
        Instant seen = INVISIBLE.equals(before.state()) ? before.lastSeen() : Instant.now();
        write(c, me, OFFLINE, false, before.preferred(), seen);
        return notifications.forPresence(c, change(c, before, load(c, me)));
    }

    /** Reconciles stored presence on c with live sessions, clearing expired statuses, stale online states and old
     * read notifications. */
    public List<Directed> sweep(Connection c, Set<String> live) throws SQLException {
        var out = new ArrayList<Directed>();
        var expired = new ArrayList<Long>();
        try (var q = query(c, "UPDATE user_status_messages SET cleared_at=now() WHERE cleared_at IS NULL AND expires_at<=now() RETURNING user_id");
             var rs = q.executeQuery()) {
            while (rs.next()) expired.add(rs.getLong(1));
        }
        for (long id : expired) {
            Row row = load(c, id);
            out.addAll(notifications.forPresence(c, change(c, null, row)));   // "before" unknown: tell everybody
        }
        var stale = new ArrayList<Long>();
        try (var q = query(c, "SELECT u.id,u.username FROM user_presence p JOIN users u ON u.id=p.user_id WHERE p.state<>'OFFLINE'");
             var rs = q.executeQuery()) {
            while (rs.next()) if (!live.contains(rs.getString(2))) stale.add(rs.getLong(1));
        }
        for (long id : stale) out.addAll(disconnected(c, id));
        notifications.prune(c);
        return out;
    }

    /** Updates state for user me on c. Manual choices persist across logins, while automatic changes only set away
     * from online or reverse an automatic away. */
    private Change set(Connection c, long me, String state, boolean auto) throws SQLException {
        Row before = load(c, me);
        if (auto) {
            boolean toAway = AWAY.equals(state) && ONLINE.equals(before.state());
            boolean back = ONLINE.equals(state) && AWAY.equals(before.state()) && !before.manual();
            if (toAway || back) write(c, me, state, false, before.preferred(), before.lastSeen());
        } else {
            Instant seen = INVISIBLE.equals(state) && !INVISIBLE.equals(before.state()) && !OFFLINE.equals(before.state()) ? Instant.now() : before.lastSeen();
            write(c, me, state, !ONLINE.equals(state), state, seen);
        }
        return change(c, before, load(c, me));
    }

    /** Sets the status text and optional expiry in minutes for user me on c. Null text clears it. */
    private Change status(Connection c, long me, String text, Integer minutes) throws SQLException {
        Row before = load(c, me);
        update(c, "UPDATE user_status_messages SET cleared_at=now() WHERE user_id=? AND cleared_at IS NULL", me);
        if (text != null) {
            Instant expires = minutes == null ? null : Instant.now().plus(minutes, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS);
            update(c, "INSERT INTO user_status_messages(user_id,text,expires_at) VALUES (?,?,?)", me, text,
                    expires == null ? null : OffsetDateTime.ofInstant(expires, java.time.ZoneOffset.UTC));
        }
        return change(c, before, load(c, me));
    }

    /** The audience of each of these users now, taken before a change that can show or hide them ({@link #revealed}). */
    public Map<Long, List<Viewer>> audiences(Connection c, long... users) throws SQLException {
        var result = new LinkedHashMap<Long, List<Viewer>>();
        for (long user : users) result.put(user, audience(c, user));
        return result;
    }

    /** Compares prior visibility in before with current access on c. Newly allowed viewers get current presence
     * and former viewers get offline status without private details. */
    public List<Directed> revealed(Connection c, Map<Long, List<Viewer>> before) throws SQLException {
        var out = new ArrayList<Directed>();
        for (var entry : before.entrySet()) {
            var after = audience(c, entry.getKey());
            var earlier = new HashSet<Long>();
            for (var viewer : entry.getValue()) earlier.add(viewer.id());
            var now = new HashSet<Long>();
            for (var viewer : after) now.add(viewer.id());
            if (earlier.equals(now)) continue;
            Row row = load(c, entry.getKey());
            var hidden = NotificationRepository.presenceEvent(new Presence(row.username(), OFFLINE, null, null, null));
            var shown = NotificationRepository.presenceEvent(others(row));
            for (var viewer : entry.getValue()) if (!now.contains(viewer.id())) out.add(new Directed(viewer.username(), hidden));
            for (var viewer : after) if (!earlier.contains(viewer.id())) out.add(new Directed(viewer.username(), shown));
        }
        return out;
    }

    /** Builds the before and after presence views and resolves their audience on c. */
    private Change change(Connection c, Row before, Row after) throws SQLException {
        return new Change(before == null ? null : others(before), others(after), self(after), audience(c, after.id()));
    }

    /** Stores state, manual override, preferred status and last-seen time for user me on c. */
    private static void write(Connection c, long me, String state, boolean manual, String preferred, Instant lastSeen) throws SQLException {
        update(c, """
            INSERT INTO user_presence(user_id,state,manual,preferred_state,last_seen_at) VALUES (?,?,?,?,?)
            ON CONFLICT(user_id) DO UPDATE SET state=excluded.state,manual=excluded.manual,preferred_state=excluded.preferred_state,
              last_seen_at=excluded.last_seen_at,updated_at=now()""",
                me, state, manual, preferred, lastSeen == null ? null : OffsetDateTime.ofInstant(lastSeen, java.time.ZoneOffset.UTC));
    }

    // ------------------------------------------------------------------ reading

    /** Reads the presence record and profile fields for user me on c. */
    private static Row load(Connection c, long me) throws SQLException {
        try (var q = query(c, """
                SELECT u.id,u.username,coalesce(p.state,'OFFLINE'),coalesce(p.preferred_state,'ONLINE'),coalesce(p.manual,false),
                       p.last_seen_at,s.text,s.expires_at
                FROM users u LEFT JOIN user_presence p ON p.user_id=u.id
                LEFT JOIN user_status_messages s ON s.user_id=u.id AND s.cleared_at IS NULL AND (s.expires_at IS NULL OR s.expires_at>now())
                WHERE u.id=?""", me);
             var rs = q.executeQuery()) {
            require(rs.next(), "NO_SUCH_USER");
            return new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getBoolean(5),
                    instant(rs.getObject(6, OffsetDateTime.class)), rs.getString(7), instant(rs.getObject(8, OffsetDateTime.class)));
        }
    }

    /** Converts a non-null database time to an instant, preserving missing values. */
    private static Instant instant(OffsetDateTime time) { return time == null ? null : time.toInstant(); }

    /** A character that shows: not a space of any kind (NBSP included) and not an invisible format character (U+200B). */
    private static boolean shows(int cp) {
        return !Character.isWhitespace(cp) && !Character.isSpaceChar(cp) && Character.getType(cp) != Character.FORMAT;
    }

    /** The user's own copy: the real state, INVISIBLE included. */
    private static Presence self(Row row) {
        return new Presence(row.username(), row.state(), row.status(), row.statusExpires(), OFFLINE.equals(row.state()) ? row.lastSeen() : null);
    }

    /** What everybody else sees, from the stored state alone (used right after a write). */
    private static Presence others(Row row) {
        boolean hidden = OFFLINE.equals(row.state()) || INVISIBLE.equals(row.state());
        return new Presence(row.username(), hidden ? OFFLINE : row.state(), row.status(), row.statusExpires(), hidden ? row.lastSeen() : null);
    }

    /** The related users who may see {@code user}, mutual contacts marked. */
    private static List<Viewer> audience(Connection c, long user) throws SQLException {
        var result = new ArrayList<Viewer>();
        try (var q = query(c, """
                SELECT u.id,u.username,
                       EXISTS (SELECT 1 FROM contacts a WHERE a.owner_id=u.id AND a.contact_id=t.id AND a.status='ACCEPTED')
                       AND EXISTS (SELECT 1 FROM contacts b WHERE b.owner_id=t.id AND b.contact_id=u.id AND b.status='ACCEPTED')
                FROM users u CROSS JOIN (SELECT cast(? AS bigint) AS id) t
                WHERE u.id<>t.id AND u.id IN %s AND %s
                ORDER BY u.username LIMIT 500""".formatted(related("t.id"), visible("u.id", "t.id")), user);
             var rs = q.executeQuery()) {
            while (rs.next()) result.add(new Viewer(rs.getLong(1), rs.getString(2), rs.getBoolean(3)));
        }
        return result;
    }

    /** PRESENCE_LIST: the related users {@code me} may see; without a live session they are OFFLINE whatever is stored. */
    private static List<Presence> list(Connection c, long me, Set<String> live) throws SQLException {
        var result = new ArrayList<Presence>();
        try (var q = query(c, """
                SELECT u.username,coalesce(p.state,'OFFLINE'),p.last_seen_at,s.text,s.expires_at
                FROM users u CROSS JOIN (SELECT cast(? AS bigint) AS id) me
                LEFT JOIN user_presence p ON p.user_id=u.id
                LEFT JOIN user_status_messages s ON s.user_id=u.id AND s.cleared_at IS NULL AND (s.expires_at IS NULL OR s.expires_at>now())
                WHERE u.id<>me.id AND u.id IN %s AND %s
                ORDER BY u.username LIMIT 500""".formatted(related("me.id"), visible("me.id", "u.id")), me);
             var rs = q.executeQuery()) {
            while (rs.next()) {
                String name = rs.getString(1), state = rs.getString(2);
                boolean hidden = !live.contains(name) || OFFLINE.equals(state) || INVISIBLE.equals(state);
                result.add(new Presence(name, hidden ? OFFLINE : state, rs.getString(4), instant(rs.getObject(5, OffsetDateTime.class)),
                        hidden ? instant(rs.getObject(3, OffsetDateTime.class)) : null));
            }
        }
        return result;
    }
}
