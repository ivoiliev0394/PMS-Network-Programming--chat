package labnet.db;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import labnet.protocol.AccountSettings;
import labnet.protocol.ChatMessage;
import labnet.protocol.JsonCodec;
import labnet.protocol.Notification;
import labnet.protocol.Presence;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static labnet.db.ConversationRepository.*;

/**
 * Step 10: notifications, settings and chat muting (NEP 4.1.20, 4.1.21). Called on the StoreGateway writer inside
 * the transaction of the request that caused them, so a notification exists exactly when its message, contact
 * request or group change was committed.
 *
 * <p>The server decides what each user is told, from that user's settings:
 * <ul>
 *   <li>a type that is turned off produces nothing, not even a stored notification;</li>
 *   <li>a muted chat stays silent (the messages are still stored, delivered and counted as unread), except for
 *       mentions, which come through muting as in Telegram;</li>
 *   <li>DO_NOT_DISTURB keeps everything silent;</li>
 *   <li>without previews the event carries no message text.</li>
 * </ul>
 * The client adds what only it knows: the quiet hours in its local time and whether the chat is on screen.
 */
public final class NotificationRepository {
    public static final int LIST_LIMIT = 50, MAX_LIST = 100, MAX_MUTE_MINUTES = 366 * 24 * 60;

    /** What the alert does for one user; null = nothing. */
    private record Alert(boolean sound, boolean visual) {}
    /** A user to notify, with what decides the alert. */
    private record Target(long id, String username, String state, boolean preview, boolean muted) {}

    // ------------------------------------------------------------------ requests

    /** Dispatches notification and preference request n for user me on connection c. */
    public Result execute(Connection c, long me, JsonNode n) throws SQLException {
        switch (n.path("type").asText()) {
            case "SETTINGS_GET" -> { fields(n); return reply(settingsReply(load(c, me))); }
            case "SETTINGS_SET" -> { return reply(settingsReply(save(c, me, n))); }
            case "NOTIFICATIONS" -> { return reply(list(c, me, n)); }
            case "NOTIFICATIONS_READ" -> { return reply(markRead(c, me, n)); }
            case "CHAT_MUTE", "CHAT_UNMUTE" -> { return reply(mute(c, me, n)); }
            default -> throw new Rejected("BAD_TYPE");
        }
    }

    /** Wraps reply as a result with no directed notifications. */
    private static Result reply(ObjectNode reply) { return Result.of(reply, List.of()); }

    /** Encodes the supplied account settings in a settings response. */
    private static ObjectNode settingsReply(AccountSettings settings) {
        var reply = JsonCodec.object("SETTINGS");
        reply.set("settings", JsonCodec.tree(settings));
        return reply;
    }

    /** Loads preferences for user me on c and supplies defaults for settings the account has never saved. */
    public AccountSettings load(Connection c, long me) throws SQLException {
        var defaults = AccountSettings.defaults();
        int away = defaults.awayAfterMinutes(), font = defaults.fontSize();
        boolean preview = defaults.showPreview();
        String from = null, to = null;
        try (var q = query(c, "SELECT away_after_minutes,show_preview,to_char(quiet_from,'HH24:MI'),to_char(quiet_to,'HH24:MI'),font_size FROM user_settings WHERE user_id=?", me);
             var rs = q.executeQuery()) {
            if (rs.next()) { away = rs.getInt(1); preview = rs.getBoolean(2); from = rs.getString(3); to = rs.getString(4); font = rs.getInt(5); }
        }
        var saved = settings(c, List.of(me)).getOrDefault(me, Map.of());
        var all = new ArrayList<AccountSettings.Setting>();
        for (String type : Notification.TYPES) all.add(saved.getOrDefault(type, AccountSettings.defaultSetting(type)));
        return new AccountSettings(away, preview, from, to, font, List.copyOf(all));
    }

    /** Replaces all settings for user me on c after validating the complete request n. Missing or invalid fields
     * reject the update. */
    private AccountSettings save(Connection c, long me, JsonNode n) throws SQLException {
        fields(n, "awayAfterMinutes", "showPreview", "quietFrom", "quietTo", "fontSize", "notifications");
        int away = small(n, "awayAfterMinutes", 0, 240), font = small(n, "fontSize", AccountSettings.MIN_FONT, AccountSettings.MAX_FONT);
        require(n.path("showPreview").isBoolean(), "BAD_PAYLOAD");
        LocalTime from = clock(n.get("quietFrom")), to = clock(n.get("quietTo"));
        require((from == null) == (to == null) && (from == null || !from.equals(to)), "BAD_PAYLOAD");
        var list = n.get("notifications");
        require(list != null && list.isArray() && list.size() <= Notification.TYPES.size(), "BAD_PAYLOAD");
        var seen = new HashSet<String>();
        var changes = new ArrayList<AccountSettings.Setting>();
        for (var item : list) {
            require(item.isObject() && JsonCodec.onlyFields(item, Set.of("type", "enabled", "sound", "visual")), "BAD_PAYLOAD");
            String type = item.path("type").asText();
            require(Notification.TYPES.contains(type) && seen.add(type), "BAD_PAYLOAD");
            for (String flag : List.of("enabled", "sound", "visual")) require(item.path(flag).isBoolean(), "BAD_PAYLOAD");
            changes.add(new AccountSettings.Setting(type, item.get("enabled").asBoolean(), item.get("sound").asBoolean(), item.get("visual").asBoolean()));
        }
        update(c, """
            INSERT INTO user_settings(user_id,away_after_minutes,show_preview,quiet_from,quiet_to,font_size) VALUES (?,?,?,?,?,?)
            ON CONFLICT(user_id) DO UPDATE SET away_after_minutes=excluded.away_after_minutes,show_preview=excluded.show_preview,
              quiet_from=excluded.quiet_from,quiet_to=excluded.quiet_to,font_size=excluded.font_size,updated_at=now()""",
                me, (short) away, n.get("showPreview").asBoolean(), from, to, (short) font);
        for (var setting : changes)
            update(c, """
                INSERT INTO notification_settings(user_id,type,enabled,sound,visual) VALUES (?,?,?,?,?)
                ON CONFLICT(user_id,type) DO UPDATE SET enabled=excluded.enabled,sound=excluded.sound,visual=excluded.visual""",
                    me, setting.type(), setting.enabled(), setting.sound(), setting.visual());
        return load(c, me);
    }

    /** Reads an integer field from n and enforces the inclusive min and max bounds. */
    private static int small(JsonNode n, String field, int min, int max) {
        var v = n.get(field);
        require(v != null && v.isInt() && v.intValue() >= min && v.intValue() <= max, "BAD_PAYLOAD");
        return v.intValue();
    }

    /** "HH:mm" or null; seconds are not accepted. */
    private static LocalTime clock(JsonNode v) {
        if (v == null || v.isNull()) return null;
        require(v.isTextual() && v.asText().matches("([01]\\d|2[0-3]):[0-5]\\d"), "BAD_PAYLOAD");
        return LocalTime.parse(v.asText());
    }

    /** Fetches the latest stored notifications for user me on c using the cursor in n and includes the unread
     * count. */
    private ObjectNode list(Connection c, long me, JsonNode n) throws SQLException {
        fields(n, "limit", "beforeId");
        long before = n.has("beforeId") ? number(n, "beforeId") : Long.MAX_VALUE;
        int limit = n.has("limit") ? small(n, "limit", 1, MAX_LIST) : LIST_LIMIT;
        var items = new ArrayList<Notification>();
        try (var q = query(c, """
                SELECT n.id,n.type,n.chat_id,n.message_id,a.username,n.payload->>'text',n.created_at,(n.read_at IS NOT NULL)
                FROM notifications n LEFT JOIN users a ON a.id=n.actor_id WHERE n.user_id=? AND n.id<? ORDER BY n.id DESC LIMIT ?""", me, before, limit+1);
             var rs = q.executeQuery()) {
            while (rs.next())
                items.add(new Notification(rs.getLong(1), rs.getString(2), (Long) rs.getObject(3, Long.class), (Long) rs.getObject(4, Long.class),
                        rs.getString(5), rs.getString(6), rs.getObject(7, OffsetDateTime.class).toInstant(), rs.getBoolean(8)));
        }
        boolean more = items.size() > limit;
        if (more) items.removeLast();
        var reply = JsonCodec.object("NOTIFICATIONS").put("unread", unread(c, me)).put("hasMore", more);
        reply.set("items", JsonCodec.tree(items));
        return reply;
    }

    /** Counts unread notifications for user me on c. */
    private static long unread(Connection c, long me) throws SQLException {
        return scalar(c, "SELECT count(*) FROM notifications WHERE user_id=? AND read_at IS NULL", me);
    }

    /** Marks the IDs in n or all notifications as read on c for user me only. Repeating the operation is safe. */
    private ObjectNode markRead(Connection c, long me, JsonNode n) throws SQLException {
        fields(n, "ids");
        if (n.has("ids")) {
            var ids = n.get("ids");
            require(ids.isArray() && !ids.isEmpty() && ids.size() <= MAX_LIST, "BAD_PAYLOAD");
            var values = new ArrayList<Long>();
            for (var id : ids) {
                require(id.isIntegralNumber() && id.canConvertToLong() && id.longValue() > 0, "BAD_PAYLOAD");
                values.add(id.longValue());
            }
            update(c, "UPDATE notifications SET read_at=now() WHERE user_id=? AND read_at IS NULL AND id=ANY(?)",
                    me, c.createArrayOf("bigint", values.toArray()));
        } else update(c, "UPDATE notifications SET read_at=now() WHERE user_id=? AND read_at IS NULL", me);
        return JsonCodec.object("OK").put("unread", unread(c, me));
    }

    /** Applies a timed mute, permanent mute or unmute from n on c for member me only. Other members and stored
     * messages are unaffected. */
    private ObjectNode mute(Connection c, long me, JsonNode n) throws SQLException {
        boolean unmute = "CHAT_UNMUTE".equals(n.path("type").asText());
        if (unmute) fields(n, "chatId"); else fields(n, "chatId", "minutes", "forever");
        long chat = number(n, "chatId");
        require(scalar(c, "SELECT count(*) FROM chat_members WHERE chat_id=? AND user_id=?", chat, me) == 1, "FORBIDDEN");
        String until = null;
        if (unmute) update(c, "UPDATE chat_settings SET muted_until=NULL,updated_at=now() WHERE chat_id=? AND user_id=?", chat, me);
        else {
            boolean forever = n.has("forever");
            require(forever != n.has("minutes"), "BAD_PAYLOAD");
            if (forever) {
                require(n.get("forever").isBoolean() && n.get("forever").asBoolean(), "BAD_PAYLOAD");
                upsertMute(c, chat, me, "infinity");
                until = "forever";
            } else {
                int minutes = small(n, "minutes", 1, MAX_MUTE_MINUTES);
                Instant end = Instant.now().plus(minutes, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS);
                upsertMute(c, chat, me, end.toString());
                until = end.toString();
            }
        }
        var reply = JsonCodec.object("OK").put("chatId", chat);
        if (until == null) reply.putNull("mutedUntil"); else reply.put("mutedUntil", until);
        return reply;
    }

    /** Stores the mute expiry for user me in chat on c, updating any existing deadline. */
    private static void upsertMute(Connection c, long chat, long me, String until) throws SQLException {
        update(c, """
            INSERT INTO chat_settings(chat_id,user_id,muted_until) VALUES (?,?,cast(? AS timestamptz))
            ON CONFLICT(chat_id,user_id) DO UPDATE SET muted_until=excluded.muted_until,updated_at=now()""", chat, me, until);
    }

    // ------------------------------------------------------------------ alerts

    /** Builds alerts for message on c, excluding sender and storing mentions for the users named in the message. */
    public List<Directed> forMessage(Connection c, ChatMessage message, long sender) throws SQLException {
        var others = new ArrayList<Long>();
        try (var q = query(c, "SELECT user_id FROM chat_members WHERE chat_id=? AND user_id<>?", message.chatId(), sender); var rs = q.executeQuery()) {
            while (rs.next()) others.add(rs.getLong(1));
        }
        if (others.isEmpty()) return List.of();
        var mentioned = new HashSet<Long>();
        try (var q = query(c, "SELECT user_id FROM message_mentions WHERE message_id=?", message.messageId()); var rs = q.executeQuery()) {
            while (rs.next()) mentioned.add(rs.getLong(1));
        }
        String base = switch (message.kind()) {
            case ChatMessage.VOICE -> Notification.VOICE_MESSAGE;
            case ChatMessage.FILE -> Notification.FILE;
            default -> Notification.MESSAGE;
        };
        String text = preview(message.content());
        var out = new ArrayList<Directed>();
        var settings = settings(c, others);
        for (Target target : targets(c, others, message.chatId())) {
            // A mention is its own type only while the user keeps mentions on; otherwise it is an ordinary
            // message for that user (its own setting, and silent in a muted chat).
            String type = base;
            var chosen = setting(settings, target, base);
            if (mentioned.contains(target.id())) {
                var forMention = setting(settings, target, Notification.MENTION);
                if (forMention.enabled()) { type = Notification.MENTION; chosen = forMention; }
            }
            Alert alert = decide(target, chosen, Notification.MENTION.equals(type));
            if (alert == null) continue;
            notify(c, out, target, type, message.chatId(), message.messageId(), sender, message.sender(), text, alert, true);
        }
        return out;
    }

    /** Stores a contact request or reply on c for target with the actor's ID, name and notification text. */
    public List<Directed> forContact(Connection c, long actor, String actorName, long target, String text) throws SQLException {
        var out = new ArrayList<Directed>();
        var settings = settings(c, List.of(target));
        for (Target t : targets(c, List.of(target), null)) {
            Alert alert = decide(t, setting(settings, t, Notification.CONTACT_REQUEST), false);
            if (alert != null) notify(c, out, t, Notification.CONTACT_REQUEST, null, null, actor, actorName, text, alert, false);
        }
        return out;
    }

    /** Builds call alerts on c for the chat recipients using the caller's ID and name, excluding the actor. */
    public List<Directed> forCall(Connection c,long chat,long actor,String name,Collection<String> recipients)throws SQLException {
        var ids=new ArrayList<Long>();
        try(var q=query(c,"SELECT id FROM users WHERE username=ANY(?) AND id<>?",c.createArrayOf("varchar",recipients.toArray()),actor);var rs=q.executeQuery()) {
            while(rs.next())ids.add(rs.getLong(1));
        }
        if(ids.isEmpty())return List.of();var out=new ArrayList<Directed>();var settings=settings(c,ids);
        for(Target target:targets(c,ids,chat)) {
            Alert alert=decide(target,setting(settings,target,Notification.CALL_INVITE),false);
            if(alert!=null)notify(c,out,target,Notification.CALL_INVITE,chat,null,actor,name,"Incoming call",alert,false);
        }
        return out;
    }

    /** Stores a group change for chat on c with the supplied text for all affected recipients except the actor. */
    public List<Directed> forGroup(Connection c, Long chat, long actor, String text, Collection<String> recipients) throws SQLException {
        var ids = new ArrayList<Long>();
        try (var q = query(c, "SELECT id FROM users WHERE username=ANY(?) AND id<>?", c.createArrayOf("varchar", recipients.toArray()), actor);
             var rs = q.executeQuery()) {
            while (rs.next()) ids.add(rs.getLong(1));
        }
        if (ids.isEmpty()) return List.of();
        String actorName = string(c, "SELECT username FROM users WHERE id=?", actor);
        var out = new ArrayList<Directed>();
        var settings = settings(c, ids);
        for (Target target : targets(c, ids, chat)) {
            Alert alert = decide(target, setting(settings, target, Notification.GROUP_CHANGE), false);
            if (alert != null) notify(c, out, target, Notification.GROUP_CHANGE, chat, null, actor, actorName, text, alert, false);
        }
        return out;
    }

    /** Builds events for the presence change on c, including the user's own view, changed public views and mutual
     * contacts' online or offline alerts. */
    public List<Directed> forPresence(Connection c, PresenceRepository.Change change) throws SQLException {
        var out = new ArrayList<Directed>();
        out.add(new Directed(change.self().username(), presenceEvent(change.self())));
        if (Objects.equals(change.before(), change.after())) return out;
        for (var viewer : change.audience()) out.add(new Directed(viewer.username(), presenceEvent(change.after())));
        if (change.before() == null || change.before().offline() == change.after().offline()) return out;
        String type = change.after().offline() ? Notification.CONTACT_OFFLINE : Notification.CONTACT_ONLINE;
        var contacts = change.audience().stream().filter(PresenceRepository.Viewer::contact).map(PresenceRepository.Viewer::id).toList();
        if (contacts.isEmpty()) return out;
        var settings = settings(c, contacts);
        for (Target target : targets(c, contacts, null)) {
            Alert alert = decide(target, setting(settings, target, type), false);
            if (alert == null || !(alert.sound() || alert.visual())) continue;
            var notification = new Notification(null, type, null, null, change.after().username(), null, Instant.now().truncatedTo(ChronoUnit.SECONDS), false);
            out.add(new Directed(target.username(), event(notification, alert)));
        }
        return out;
    }

    /** Wraps the supplied presence in a protocol event. */
    static ObjectNode presenceEvent(Presence presence) {
        var event = JsonCodec.object("PRESENCE");
        event.set("presence", JsonCodec.tree(presence));
        return event;
    }

    /** Uses c to persist eligible notifications and adds useful events to out. The target, type, chat, message,
     * actor identity, alert and preview rules determine delivery. */
    private void notify(Connection c, List<Directed> out, Target target, String type, Long chat, Long message, long actor,
                        String actorName, String text, Alert alert, boolean previewDependent) throws SQLException {
        Long id = null;
        Instant at = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        if (Notification.STORED.contains(type)) {
            var payload = new LinkedHashMap<String, String>();
            if (text != null) payload.put("text", text);
            try (var q = query(c, "INSERT INTO notifications(user_id,type,chat_id,message_id,actor_id,payload) VALUES (?,?,?,?,?,cast(? AS jsonb)) RETURNING id,created_at",
                    target.id(), type, chat, message, actor, new String(JsonCodec.encode(payload), java.nio.charset.StandardCharsets.UTF_8));
                 var rs = q.executeQuery()) {
                rs.next();
                id = rs.getLong(1);
                at = rs.getObject(2, OffsetDateTime.class).toInstant();
            }
        }
        if (id == null && !alert.sound() && !alert.visual()) return;   // nothing to show, nothing to list
        String shown = previewDependent && !target.preview() ? null : text;
        out.add(new Directed(target.username(), event(new Notification(id, type, chat, message, actorName, shown, at, false), alert)));
    }

    /** Combines a stored notification and its alert preferences in an event. */
    private static ObjectNode event(Notification notification, Alert alert) {
        var event = JsonCodec.object("NOTIFICATION");
        event.set("notification", JsonCodec.tree(notification));
        return event.put("sound", alert.sound()).put("visual", alert.visual());
    }

    /** Combines the target's status and setting with the throughMute flag to decide whether to suppress, store or
     * announce an alert. */
    private static Alert decide(Target target, AccountSettings.Setting setting, boolean throughMute) {
        if (!setting.enabled()) return null;
        boolean silent = Presence.DO_NOT_DISTURB.equals(target.state()) || (target.muted() && !throughMute);
        return new Alert(setting.sound() && !silent, setting.visual() && !silent);
    }

    /** Looks up the target's saved setting for type and falls back to the default. */
    private static AccountSettings.Setting setting(Map<Long, Map<String, AccountSettings.Setting>> settings, Target target, String type) {
        var saved = settings.get(target.id());
        var setting = saved == null ? null : saved.get(type);
        return setting != null ? setting : AccountSettings.defaultSetting(type);
    }

    /** The saved per-type settings of these users (one query). */
    private static Map<Long, Map<String, AccountSettings.Setting>> settings(Connection c, Collection<Long> users) throws SQLException {
        var result = new HashMap<Long, Map<String, AccountSettings.Setting>>();
        try (var q = query(c, "SELECT user_id,type,enabled,sound,visual FROM notification_settings WHERE user_id=ANY(?)",
                c.createArrayOf("bigint", users.toArray()));
             var rs = q.executeQuery()) {
            while (rs.next())
                result.computeIfAbsent(rs.getLong(1), id -> new HashMap<>())
                        .put(rs.getString(2), new AccountSettings.Setting(rs.getString(2), rs.getBoolean(3), rs.getBoolean(4), rs.getBoolean(5)));
        }
        return result;
    }

    /** Presence, preview setting and (for a chat) muting of these users (one query). */
    private static List<Target> targets(Connection c, Collection<Long> users, Long chat) throws SQLException {
        var result = new ArrayList<Target>();
        try (var q = query(c, """
                SELECT u.id,u.username,coalesce(p.state,'OFFLINE'),coalesce(us.show_preview,true),coalesce(cs.muted_until>now(),false)
                FROM users u LEFT JOIN user_presence p ON p.user_id=u.id LEFT JOIN user_settings us ON us.user_id=u.id
                LEFT JOIN chat_settings cs ON cs.chat_id=cast(? AS bigint) AND cs.user_id=u.id
                WHERE u.id=ANY(?) ORDER BY u.username""", chat, c.createArrayOf("bigint", users.toArray()));
             var rs = q.executeQuery()) {
            while (rs.next()) result.add(new Target(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getBoolean(4), rs.getBoolean(5)));
        }
        return result;
    }

    /** The message text cut for a notification; a file message already holds its file name, a voice message its label. */
    static String preview(String content) {
        if (content == null) return null;
        String flat = content.replaceAll("\\s+", " ").strip();
        if (flat.length() <= Notification.PREVIEW) return flat;
        int cut = Notification.PREVIEW - 1;
        // Never split an emoji (a surrogate pair): half of it is not valid text, and jsonb refuses it.
        if (Character.isHighSurrogate(flat.charAt(cut - 1))) cut--;
        return flat.substring(0, cut) + "…";
    }

    /** Deletes read notifications older than 30 days (the server's sweep); returns how many. */
    public int prune(Connection c) throws SQLException {
        return update(c, "DELETE FROM notifications WHERE read_at IS NOT NULL AND read_at < now() - interval '30 days'");
    }
}
