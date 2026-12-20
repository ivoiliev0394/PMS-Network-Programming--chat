package labnet.demo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import labnet.ChatServer;
import labnet.ConsoleIO;
import labnet.Frame;
import labnet.Room;
import labnet.blocking.ChatConnection;
import labnet.client.ChatService;
import labnet.db.DbConfig;
import labnet.protocol.AccountSettings;
import labnet.protocol.JsonCodec;
import labnet.protocol.Notification;
import labnet.protocol.Presence;
import labnet.store.PostgresChatStore;
import labnet.tls.DemoKeys;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Predicate;

import static labnet.Frame.*;

/**
 * Step 10 checks: online states, heartbeat, status messages, notifications, unread counters, muting and the
 * settings of three accounts, over TLS with PostgreSQL on the disposable test database. The protocol is driven
 * request by request, and the heartbeat also through ChatService, the API of the JavaFX client.
 */
public final class PresenceDemo {
    private static final String PASSWORD = "presence-test-password-2026";
    private static int checks;

    /** Counts a successful check or fails with reason when ok is false. */
    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
        checks++;
    }

    /** A raw protocol-2 client that keeps every JSON event. */
    private static final class Client implements AutoCloseable {
        final ChatConnection conn;
        final String name;
        final BlockingQueue<JsonNode> events = new LinkedBlockingQueue<>();
        JsonNode hello;

        /** Opens a named test connection to the local TLS port. */
        Client(int port, String name) throws Exception {
            this.name = name;
            conn = new ChatConnection("localhost", port, new DemoKeys().clientContext(true), e -> {}, e -> {
                try { events.add(JsonCodec.parse(bytes(e))); } catch (Exception bad) { throw new IllegalStateException(bad); }
            });
        }

        /** Optionally creates the account before signing in. */
        Client login(boolean create) throws Exception {
            if (create) check(conn.request(REGISTER, new Named(name, bytes(PASSWORD)).pack()).type() == OK, "register " + name);
            check(conn.request(PASSWORD_AUTH, new Named(name, bytes(PASSWORD)).pack()).type() == OK, "auth " + name);
            check(conn.request(LOGIN, bytes(name)).type() == OK, "login " + name);
            hello = op(JsonCodec.object("HELLO").put("protocol", 2));
            return this;
        }

        /** Sends request n and returns the decoded JSON reply. */
        JsonNode op(ObjectNode n) throws Exception {
            Frame response = conn.request(JSON, JsonCodec.encode(n));
            if (response.type() != DATA) throw new AssertionError(name + " " + n.path("type").asText() + ": " + text(response.body()));
            return JsonCodec.parse(response.body());
        }

        /** Checks that the server rejects request n with code. */
        void denied(ObjectNode n, String code) throws Exception {
            Frame response = conn.request(JSON, JsonCodec.encode(n));
            check(response.type() == ERROR && text(response.body()).equals(code),
                    n + " expected " + code + " got " + (response.type() == ERROR ? text(response.body()) : "type " + response.type()));
        }

        /** The first event of {@code type} that matches; others before it are dropped. */
        JsonNode event(String type, Predicate<JsonNode> match, String what) throws Exception {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (System.nanoTime() < end) {
                var e = events.poll(100, TimeUnit.MILLISECONDS);
                if (e != null && type.equals(e.path("type").asText()) && match.test(e)) { checks++; return e; }
            }
            throw new AssertionError(name + ": missing " + type + " — " + what);
        }

        /** Checks that no event of type satisfies match within millis and uses what to label a failure. */
        void none(String type, Predicate<JsonNode> match, long millis, String what) throws Exception {
            long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
            while (System.nanoTime() < end) {
                var e = events.poll(50, TimeUnit.MILLISECONDS);
                if (e != null && type.equals(e.path("type").asText()) && match.test(e))
                    throw new AssertionError(name + ": unexpected " + e + " — " + what);
            }
            checks++;
        }

        /** Looks up user in the presence list visible to this client. */
        JsonNode presenceOf(String user) throws Exception {
            for (var item : op(JsonCodec.object("PRESENCE_LIST")).path("items")) if (item.path("username").asText().equals(user)) return item;
            return null;
        }

        /** Requests a manual presence change to state. */
        JsonNode set(String state) throws Exception { return op(JsonCodec.object("PRESENCE_SET").put("state", state)).path("presence"); }
        /** Submits state as an automatic presence transition. */
        JsonNode auto(String state) throws Exception { return op(JsonCodec.object("PRESENCE_SET").put("state", state).put("auto", true)).path("presence"); }

        /** Sends text to chat with a fresh client message identifier. */
        long send(long chat, String text) throws Exception {
            return op(JsonCodec.object("MESSAGE_SEND").put("chatId", chat).put("clientMessageId", UUID.randomUUID().toString())
                    .put("content", text)).path("message").path("messageId").asLong();
        }

        /** Finds chatId in the client's chat list. */
        JsonNode chat(long chatId) throws Exception {
            for (var item : op(JsonCodec.object("CHAT_LIST")).path("items")) if (item.path("id").asLong() == chatId) return item;
            throw new AssertionError(name + ": chat " + chatId + " not listed");
        }

        /** Fetches the account's stored settings. */
        JsonNode settings() throws Exception { return op(JsonCodec.object("SETTINGS_GET")).path("settings"); }

        /** Saves settings and returns the server's normalized preferences. */
        JsonNode save(AccountSettings settings) throws Exception { return op(request(settings)).path("settings"); }

        /** Closes the test connection. */
        public void close() { conn.close(); }
    }

    /** Encodes settings as a request to update account preferences. */
    static ObjectNode request(AccountSettings settings) {
        var n = (ObjectNode) JsonCodec.tree(settings);
        return n.put("type", "SETTINGS_SET");
    }

    /** Builds test preferences from the away delay, preview flag, quiet hours, font size and changed notification
     * rules. */
    static AccountSettings settings(int away, boolean preview, String from, String to, int font, AccountSettings.Setting... changed) {
        var all = new AccountSettings(away, preview, from, to, font, AccountSettings.defaults().notifications());
        for (var setting : changed) all = all.with(setting);
        return all;
    }

    /** Creates a rule for type with enabled, sound and visual flags. */
    static AccountSettings.Setting setting(String type, boolean enabled, boolean sound, boolean visual) {
        return new AccountSettings.Setting(type, enabled, sound, visual);
    }

    /** Checks whether event e reports the expected user and presence state. */
    static boolean is(JsonNode e, String user, String state) {
        var p = e.path("presence");
        return p.path("username").asText().equals(user) && p.path("state").asText().equals(state);
    }

    /** Builds a notification filter for the supplied type and actor. */
    static Predicate<JsonNode> note(String type, String actor) {
        return e -> e.path("notification").path("type").asText().equals(type) && e.path("notification").path("actor").asText().equals(actor);
    }

    /** Runs presence and notification scenarios when the test database is configured. */
    public static void main(String[] args) throws Exception {
        var config = DbConfig.fromEnvironment(DbConfig.TESTS);
        if (config.isEmpty()) { System.out.println("SKIP presence checks: PMS_TEST_DB_* absent"); return; }
        DbConfig db = config.get();
        Class.forName("org.postgresql.Driver");
        if (!"YES".equals(System.getenv("PMS_TEST_DB_RESET")) || db.url().equals(System.getenv("PMS_DB_URL")))
            throw new IllegalStateException("Disposable database required");
        try (var c = DriverManager.getConnection(db.url(), db.user(), db.password()); var s = c.createStatement();
             var rs = s.executeQuery("SELECT current_database()")) {
            rs.next();
            if (!"pms_chat_test".equals(rs.getString(1))) throw new IllegalStateException("Wrong test database");
        }
        Path folder = Files.createTempDirectory("pms-presence-");
        try {
            run(db, folder);
            System.out.println("PASS Step 10 presence, notifications and settings (" + checks + " assertions)");
        } finally {
            Files.deleteIfExists(folder);
        }
    }

    /** Tests account visibility, status and alerts using db and the supplied storage folder. */
    private static void run(DbConfig db, Path folder) throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String a = "p10a_" + suffix, b = "p10b_" + suffix, c = "p10c_" + suffix, d = "p10d_" + suffix, e = "p10e_" + suffix;
        try (var server = new ChatServer(0, 0, PostgresChatStore.open(db), true, folder);
             var alice = new Client(server.port(), a).login(true);
             var bob = new Client(server.port(), b).login(true);
             var carol = new Client(server.port(), c).login(true)) {

            ConsoleIO.line("\np01. HELLO_OK heartbeat, own presence, nobody related yet");
            check(alice.hello.path("heartbeatTimeoutMs").asLong() == Room.HEARTBEAT_TIMEOUT_MS, "HELLO_OK heartbeatTimeoutMs " + alice.hello);
            alice.event("PRESENCE", ev -> is(ev, a, Presence.ONLINE), "own ONLINE after HELLO");
            var list = alice.op(JsonCodec.object("PRESENCE_LIST"));
            check(list.path("self").path("state").asText().equals(Presence.ONLINE) && list.path("items").isEmpty(), "p01 list " + list);
            System.out.println("PASS p01");

            ConsoleIO.line("\np02. Contact request and answer: stored CONTACT_REQUEST notifications; contacts see each other");
            alice.op(JsonCodec.object("CONTACT_REQUEST").put("username", b));
            var request = bob.event("NOTIFICATION", note(Notification.CONTACT_REQUEST, a), "request from alice");
            check(request.path("notification").path("id").asLong() > 0 && request.path("sound").asBoolean() && request.path("visual").asBoolean()
                    && request.path("notification").path("text").asText().contains("sent you a contact request"), "p02 request " + request);
            bob.op(JsonCodec.object("CONTACT_ACCEPT").put("username", a));
            // the presence comes first (the change itself), then the notification about it
            alice.event("PRESENCE", ev -> is(ev, b, Presence.ONLINE), "bob becomes visible when the request is accepted");
            alice.event("NOTIFICATION", note(Notification.CONTACT_REQUEST, b).and(ev -> ev.path("notification").path("text").asText().contains("accepted")), "accepted");
            var seen = alice.presenceOf(b);
            check(seen != null && seen.path("state").asText().equals(Presence.ONLINE), "p02 alice sees bob " + seen);
            check(alice.presenceOf(c) == null, "p02 carol is not related to alice");
            carol.set(Presence.BUSY);
            alice.none("PRESENCE", ev -> ev.path("presence").path("username").asText().equals(c), 400, "carol's change is not sent to alice");
            carol.set(Presence.ONLINE);
            System.out.println("PASS p02");

            ConsoleIO.line("\np03. States and status message: BUSY, a status that expires (sweep), validation");
            check(bob.set(Presence.BUSY).path("state").asText().equals(Presence.BUSY), "p03 bob BUSY");
            alice.event("PRESENCE", ev -> is(ev, b, Presence.BUSY), "bob BUSY");
            bob.op(JsonCodec.object("STATUS_SET").put("text", "  In a meeting ").put("expiresInMinutes", 1));
            var status = alice.event("PRESENCE", ev -> ev.path("presence").path("statusText").asText().equals("In a meeting"), "status text, stripped");
            check(status.path("presence").hasNonNull("statusExpiresAt"), "p03 expiry is sent");
            update(db, "UPDATE user_status_messages SET created_at=now()-interval '2 minutes',expires_at=now()-interval '1 second' WHERE cleared_at IS NULL AND user_id=(SELECT id FROM users WHERE username=?)", b);
            server.presence().sweepNow().get(5, TimeUnit.SECONDS);
            alice.event("PRESENCE", ev -> is(ev, b, Presence.BUSY) && !ev.path("presence").has("statusText"), "expired status is gone");
            bob.denied(JsonCodec.object("STATUS_SET").put("text", "x".repeat(Presence.MAX_STATUS + 1)), "BAD_PAYLOAD");
            bob.denied(JsonCodec.object("STATUS_SET").put("text", "bell\u0007"), "BAD_PAYLOAD");
            bob.denied(JsonCodec.object("STATUS_SET").put("text", "ok").put("expiresInMinutes", 0), "BAD_PAYLOAD");
            bob.denied(JsonCodec.object("PRESENCE_SET").put("state", Presence.OFFLINE), "BAD_PAYLOAD");
            bob.denied(JsonCodec.object("PRESENCE_SET").put("state", Presence.BUSY).put("auto", true), "BAD_PAYLOAD");
            bob.denied(JsonCodec.object("PRESENCE_SET").put("state", Presence.AWAY).put("auto", false), "BAD_PAYLOAD");
            System.out.println("PASS p03");

            ConsoleIO.line("\np04. Automatic Away never overrides a chosen state");
            check(bob.auto(Presence.AWAY).path("state").asText().equals(Presence.BUSY), "p04 BUSY stays BUSY");
            bob.set(Presence.ONLINE);
            check(bob.auto(Presence.AWAY).path("state").asText().equals(Presence.AWAY), "p04 ONLINE -> automatic AWAY");
            alice.event("PRESENCE", ev -> is(ev, b, Presence.AWAY), "automatic AWAY is visible");
            check(bob.auto(Presence.ONLINE).path("state").asText().equals(Presence.ONLINE), "p04 activity -> ONLINE");
            bob.set(Presence.AWAY);
            check(bob.auto(Presence.ONLINE).path("state").asText().equals(Presence.AWAY), "p04 a chosen AWAY is kept");
            bob.set(Presence.ONLINE);
            System.out.println("PASS p04");

            ConsoleIO.line("\np05. INVISIBLE looks OFFLINE; coming back sends CONTACT_ONLINE (sound off, pop-up on by default)");
            check(bob.set(Presence.INVISIBLE).path("state").asText().equals(Presence.INVISIBLE), "p05 bob's own copy says INVISIBLE");
            alice.event("PRESENCE", ev -> is(ev, b, Presence.OFFLINE), "invisible bob looks offline");
            check(alice.presenceOf(b).path("state").asText().equals(Presence.OFFLINE), "p05 list: OFFLINE");
            alice.none("NOTIFICATION", note(Notification.CONTACT_OFFLINE, b), 300, "CONTACT_OFFLINE is off by default");
            bob.set(Presence.ONLINE);
            var online = alice.event("NOTIFICATION", note(Notification.CONTACT_ONLINE, b), "bob is back");
            check(!online.path("notification").has("id") && !online.path("sound").asBoolean() && online.path("visual").asBoolean(), "p05 CONTACT_ONLINE " + online);
            System.out.println("PASS p05");

            ConsoleIO.line("\np06. Profile visibility decides who sees the presence: NOBODY hides it at once, CONTACTS shows it again");
            alice.events.clear();
            profile(bob, "NOBODY");
            alice.event("PRESENCE", ev -> is(ev, b, Presence.OFFLINE) && !ev.path("presence").has("lastSeenAt"), "hidden: OFFLINE without last seen");
            check(alice.presenceOf(b) == null, "p06 hidden users are not listed");
            bob.set(Presence.BUSY);
            alice.none("PRESENCE", ev -> ev.path("presence").path("username").asText().equals(b), 400, "no presence while hidden");
            profile(bob, "CONTACTS");
            alice.event("PRESENCE", ev -> is(ev, b, Presence.BUSY), "visible again with the current state");
            bob.set(Presence.ONLINE);
            System.out.println("PASS p06");

            ConsoleIO.line("\np07. Three accounts, three independent settings; validation");
            var defaults = alice.settings();
            check(defaults.path("awayAfterMinutes").asInt() == 10 && defaults.path("showPreview").asBoolean() && defaults.path("quietFrom").isNull()
                    && defaults.path("fontSize").asInt() == 13 && defaults.path("notifications").size() == Notification.TYPES.size(), "p07 defaults " + defaults);
            var aliceSettings = settings(5, false, "22:00", "07:00", 16, setting(Notification.MESSAGE, true, false, true));
            var bobSettings = settings(0, true, null, null, 12, setting(Notification.MESSAGE, true, true, false));
            var carolSettings = settings(30, true, "13:00", "14:00", 20, setting(Notification.CONTACT_ONLINE, false, false, false));
            check(JsonCodec.read(alice.save(aliceSettings), AccountSettings.class).equals(aliceSettings), "p07 alice saved");
            check(JsonCodec.read(bob.save(bobSettings), AccountSettings.class).equals(bobSettings), "p07 bob saved");
            check(JsonCodec.read(carol.save(carolSettings), AccountSettings.class).equals(carolSettings), "p07 carol saved");
            check(JsonCodec.read(alice.settings(), AccountSettings.class).equals(aliceSettings)
                    && JsonCodec.read(bob.settings(), AccountSettings.class).equals(bobSettings)
                    && JsonCodec.read(carol.settings(), AccountSettings.class).equals(carolSettings), "p07 each account reads its own settings");
            alice.denied(request(settings(5, false, null, null, 30)), "BAD_PAYLOAD");
            alice.denied(request(settings(5, false, "22:00", null, 13)), "BAD_PAYLOAD");
            alice.denied(request(settings(5, false, "22:00", "22:00", 13)), "BAD_PAYLOAD");
            alice.denied(request(settings(5, false, "7:00", "08:00", 13)), "BAD_PAYLOAD");
            alice.denied(request(settings(241, false, null, null, 13)), "BAD_PAYLOAD");
            var unknown = request(aliceSettings);
            ((ObjectNode) unknown.get("notifications").get(0)).put("type", "SPAM");
            alice.denied(unknown, "BAD_PAYLOAD");
            var twice = request(aliceSettings);
            ((ArrayNode) twice.get("notifications")).set(1, twice.get("notifications").get(0).deepCopy());
            alice.denied(twice, "BAD_PAYLOAD");
            var flag = request(aliceSettings);
            ((ObjectNode) flag.get("notifications").get(0)).put("sound", "yes");
            alice.denied(flag, "BAD_PAYLOAD");
            var missing = request(aliceSettings);
            missing.remove("fontSize");
            alice.denied(missing, "BAD_PAYLOAD");
            check(JsonCodec.read(alice.settings(), AccountSettings.class).equals(aliceSettings), "p07 a refused change changes nothing");
            System.out.println("PASS p07");

            ConsoleIO.line("\np08. Each account's settings shape its own notifications (sound, pop-up, message text)");
            long chat = alice.op(JsonCodec.object("PRIVATE_OPEN").put("username", b)).path("chatId").asLong();
            var unread = new ArrayList<Long>();
            unread.add(bob.send(chat, "Hello alice, here is a long secret"));
            var toAlice = alice.event("NOTIFICATION", note(Notification.MESSAGE, b), "message for alice");
            check(!toAlice.path("sound").asBoolean() && toAlice.path("visual").asBoolean() && !toAlice.path("notification").has("text")
                    && !toAlice.path("notification").has("id") && toAlice.path("notification").path("chatId").asLong() == chat, "p08 alice: pop-up, no sound, no text " + toAlice);
            alice.send(chat, "hi bob");
            var toBob = bob.event("NOTIFICATION", note(Notification.MESSAGE, a), "message for bob");
            check(toBob.path("sound").asBoolean() && !toBob.path("visual").asBoolean() && toBob.path("notification").path("text").asText().equals("hi bob"), "p08 bob: sound, no pop-up, text " + toBob);
            System.out.println("PASS p08");

            ConsoleIO.line("\np09. A type that is off gives nothing (the message itself still arrives)");
            alice.save(settings(5, false, "22:00", "07:00", 16, setting(Notification.MESSAGE, false, false, false)));
            long quiet = bob.send(chat, "nobody rings for this");
            unread.add(quiet);
            alice.event("MESSAGE", ev -> ev.path("message").path("messageId").asLong() == quiet, "the message arrives");
            alice.none("NOTIFICATION", note(Notification.MESSAGE, b), 400, "MESSAGE notifications are off");
            alice.save(settings(5, false, null, null, 13));   // back to the defaults for messages
            System.out.println("PASS p09");

            ConsoleIO.line("\np10. Muting is per account: silence in the chat, mentions still come through");
            var muted = alice.op(JsonCodec.object("CHAT_MUTE").put("chatId", chat).put("forever", true));
            check(muted.path("mutedUntil").asText().equals("forever") && alice.chat(chat).path("muted_until").asText().equals("forever"), "p10 muted forever " + muted);
            check(bob.chat(chat).path("muted_until").isNull(), "p10 bob's copy of the chat is not muted");
            unread.add(bob.send(chat, "plain message in a muted chat"));
            alice.none("NOTIFICATION", note(Notification.MESSAGE, b), 400, "muted: no MESSAGE notification");
            unread.add(bob.send(chat, "@" + a + " please look"));
            var mention = alice.event("NOTIFICATION", note(Notification.MENTION, b), "mention through mute");
            check(mention.path("notification").path("id").asLong() > 0 && mention.path("sound").asBoolean() && mention.path("visual").asBoolean(), "p10 mention " + mention);
            var timed = alice.op(JsonCodec.object("CHAT_MUTE").put("chatId", chat).put("minutes", 60));
            check(java.time.Instant.parse(timed.path("mutedUntil").asText()).isAfter(java.time.Instant.now().plusSeconds(3500)), "p10 muted for an hour " + timed);
            var custom = alice.op(JsonCodec.object("CHAT_MUTE").put("chatId", chat).put("minutes", 37));
            check(java.time.Instant.parse(custom.path("mutedUntil").asText()).isAfter(java.time.Instant.now().plusSeconds(2100)), "p10 custom 37-minute mute");
            alice.denied(JsonCodec.object("CHAT_MUTE").put("chatId", chat).put("minutes", 366*24*60+1), "BAD_PAYLOAD");
            check(alice.op(JsonCodec.object("CHAT_UNMUTE").put("chatId", chat)).path("mutedUntil").isNull() && alice.chat(chat).path("muted_until").isNull(), "p10 unmuted");
            long group = carol.op(JsonCodec.object("GROUP_CREATE").put("title", "Carol only")).path("chatId").asLong();
            alice.denied(JsonCodec.object("CHAT_MUTE").put("chatId", group).put("forever", true), "FORBIDDEN");
            alice.denied(JsonCodec.object("CHAT_MUTE").put("chatId", chat).put("minutes", 0), "BAD_PAYLOAD");
            alice.denied(JsonCodec.object("CHAT_MUTE").put("chatId", chat).put("minutes", 5).put("forever", true), "BAD_PAYLOAD");
            System.out.println("PASS p10");

            ConsoleIO.line("\np11. DO_NOT_DISTURB: silent, but mentions are still kept in the list");
            alice.set(Presence.DO_NOT_DISTURB);
            unread.add(bob.send(chat, "@" + a + " during do not disturb"));
            var silent = alice.event("NOTIFICATION", note(Notification.MENTION, b), "stored mention");
            check(silent.path("notification").path("id").asLong() > 0 && !silent.path("sound").asBoolean() && !silent.path("visual").asBoolean(), "p11 silent mention " + silent);
            unread.add(bob.send(chat, "plain during do not disturb"));
            alice.none("NOTIFICATION", note(Notification.MESSAGE, b), 400, "nothing for a plain message");
            alice.set(Presence.ONLINE);
            System.out.println("PASS p11");

            ConsoleIO.line("\np12. Unread counter in CHAT_LIST follows the read receipts");
            int before = alice.chat(chat).path("unread").asInt();
            check(before == unread.size(), "p12 unread " + before + " expected " + unread.size());
            alice.op(JsonCodec.object("MESSAGE_ACK").put("messageId", unread.getFirst()).put("read", true));
            check(alice.chat(chat).path("unread").asInt() == unread.size() - 1, "p12 one read");
            check(bob.chat(chat).path("unread").asInt() == 1, "p12 bob's own counter: alice's one message");
            System.out.println("PASS p12");

            ConsoleIO.line("\np13. Stored notifications: list, mark read, only the owner's; a type that is off is not stored");
            var stored = alice.op(JsonCodec.object("NOTIFICATIONS"));
            var types = new ArrayList<String>();
            for (var item : stored.path("items")) types.add(item.path("type").asText());
            var pageOne = alice.op(JsonCodec.object("NOTIFICATIONS").put("limit", 1));
            check(pageOne.path("hasMore").asBoolean(), "p13 notifications have another page");
            long boundary = pageOne.path("items").get(0).path("id").asLong();
            var pageTwo = alice.op(JsonCodec.object("NOTIFICATIONS").put("beforeId", boundary).put("limit", 1));
            check(pageTwo.path("items").size() == 1 && pageTwo.path("items").get(0).path("id").asLong() < boundary, "p13 next page without duplicate");
            check(stored.path("unread").asInt() == 3 && types.equals(List.of(Notification.MENTION, Notification.MENTION, Notification.CONTACT_REQUEST)), "p13 list " + stored);
            check(stored.path("items").get(0).path("chatId").asLong() == chat && stored.path("items").get(0).path("messageId").asLong() > 0, "p13 mention points at the message");
            long first = stored.path("items").get(0).path("id").asLong();
            check(alice.op(JsonCodec.object("NOTIFICATIONS_READ").set("ids", JsonCodec.tree(List.of(first)))).path("unread").asInt() == 2, "p13 one read");
            long bobsOwn = bob.op(JsonCodec.object("NOTIFICATIONS")).path("items").get(0).path("id").asLong();
            alice.op(JsonCodec.object("NOTIFICATIONS_READ").set("ids", JsonCodec.tree(List.of(bobsOwn))));
            check(bob.op(JsonCodec.object("NOTIFICATIONS")).path("unread").asInt() == 1, "p13 alice cannot mark bob's notification");
            check(alice.op(JsonCodec.object("NOTIFICATIONS_READ")).path("unread").asInt() == 0, "p13 all read");
            alice.denied(JsonCodec.object("NOTIFICATIONS").put("limit", 101), "BAD_PAYLOAD");
            alice.save(settings(5, false, null, null, 13, setting(Notification.MENTION, false, false, false)));
            bob.send(chat, "@" + a + " not stored");
            alice.none("NOTIFICATION", note(Notification.MENTION, b), 400, "MENTION is off");
            check(alice.op(JsonCodec.object("NOTIFICATIONS")).path("items").size() == 3, "p13 nothing stored for a type that is off");
            alice.save(settings(5, false, null, null, 13));
            System.out.println("PASS p13");

            ConsoleIO.line("\np14. Group changes notify the members (GROUP_CHANGE, stored)");
            long team = alice.op(JsonCodec.object("GROUP_CREATE").put("title", "Team")).path("chatId").asLong();
            alice.op(JsonCodec.object("GROUP_ADD").put("chatId", team).put("username", b));
            var change = bob.event("NOTIFICATION", note(Notification.GROUP_CHANGE, a), "added to the group");
            check(change.path("notification").path("chatId").asLong() == team && change.path("notification").path("id").asLong() > 0, "p14 " + change);
            System.out.println("PASS p14");

            ConsoleIO.line("\np15. Disconnect: contacts see OFFLINE with the last-seen time; the chosen state returns at the next sign-in");
            bob.set(Presence.BUSY);
            bob.close();
            var gone = alice.event("PRESENCE", ev -> is(ev, b, Presence.OFFLINE), "bob left");
            check(gone.path("presence").hasNonNull("lastSeenAt"), "p15 last seen " + gone);
            try (var again = new Client(server.port(), b).login(false)) {
                again.event("PRESENCE", ev -> is(ev, b, Presence.BUSY), "BUSY again after signing in");
                alice.event("PRESENCE", ev -> is(ev, b, Presence.BUSY), "alice sees BUSY again");
                again.set(Presence.ONLINE);
            }
            System.out.println("PASS p15");

            ConsoleIO.line("\np16. Heartbeat: a silent protocol-2 session is closed, ChatService keeps its own alive with PING");
            try (var dave = new Client(server.port(), d).login(true)) {
                alice.op(JsonCodec.object("CONTACT_REQUEST").put("username", d));
                dave.op(JsonCodec.object("CONTACT_ACCEPT").put("username", a));   // dave's last frame
                alice.event("PRESENCE", ev -> is(ev, d, Presence.ONLINE), "dave is visible");
                server.heartbeatTimeout(700);
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!dave.conn.ended().isDone() && System.nanoTime() < end) {
                    if (alice.conn.request(PING, EMPTY).type() != OK) throw new AssertionError("alice PING");   // alice stays alive (not counted: the loop length varies)
                    Thread.sleep(150);
                }
                check(dave.conn.ended().isDone(), "p16 the silent session was closed");
                alice.event("PRESENCE", ev -> is(ev, d, Presence.OFFLINE), "dave timed out");
                String stats = server.console("/stats");
                check(stats.matches(".*heartbeatTimeouts=[1-9].*"), "p16 stats " + stats);
            }
            var probe = new LinkedBlockingQueue<Presence>();
            SSLContextHolder tls = new SSLContextHolder();
            try (var service = new ChatService("localhost", server.port(), e, tls::get, () -> { throw new IllegalStateException("password login"); },
                    Runnable::run, new ChatService.Listener() {
                        /** Adds each observed presence update to the test probe. */
                        @Override public void presenceChanged(Presence presence) { probe.add(presence); }
                    }, true)) {
                service.connect(PASSWORD.getBytes(java.nio.charset.StandardCharsets.UTF_8), true).get(10, TimeUnit.SECONDS);
                check(service.heartbeatMillis() <= 700 / 3, "p16 ping interval from HELLO_OK " + service.heartbeatMillis());
                var own = probe.poll(4, TimeUnit.SECONDS);
                check(own != null && own.username().equals(e) && own.state().equals(Presence.ONLINE), "p16 ChatService delivers PRESENCE " + own);
                for (int pings = 0; pings < 25; pings++) {   // 2.5 s, more than three timeouts, alice pings too
                    alice.conn.request(PING, EMPTY);
                    Thread.sleep(100);
                }
                check(service.state() == ChatService.State.ONLINE, "p16 ChatService is still online " + service.state());
            }
            server.heartbeatTimeout(Room.HEARTBEAT_TIMEOUT_MS);
            ConsoleIO.line("silent session closed after ~0.7-1.7 s; ChatService pings every " + 700 / 3 + " ms and stays online");
            System.out.println("PASS p16");

            ConsoleIO.line("\np17. Edge cases: an emoji at the preview cut, a deleted mention, mentions turned off, an invisible status");
            String f = "p10f_" + suffix, g = "p10g_" + suffix;
            try (var fay = new Client(server.port(), f).login(true); var gus = new Client(server.port(), g).login(true)) {
                fay.op(JsonCodec.object("CONTACT_REQUEST").put("username", g));
                gus.op(JsonCodec.object("CONTACT_ACCEPT").put("username", f));
                long pair = fay.op(JsonCodec.object("PRIVATE_OPEN").put("username", g)).path("chatId").asLong();
                // An emoji (two UTF-16 units) right at the cut: half of it is not text, and jsonb refuses it.
                String prefix = "@" + f + " ";
                long cut = gus.send(pair, prefix + "x".repeat(Notification.PREVIEW - 2 - prefix.length()) + "😀" + "tail".repeat(10));
                check(cut > 0, "p17 the message with the emoji is accepted");
                var edge = fay.event("NOTIFICATION", note(Notification.MENTION, g), "mention with the emoji");
                String preview = edge.path("notification").path("text").asText();
                check(preview.endsWith("…") && !Character.isHighSurrogate(preview.charAt(preview.length() - 2)), "p17 cut before the emoji: " + preview.length());
                // Deleted for everyone: the stored mention and its text go too.
                long listedBefore = fay.op(JsonCodec.object("NOTIFICATIONS")).path("unread").asLong();
                gus.op(JsonCodec.object("MESSAGE_DELETE").put("messageId", cut));
                var after = fay.op(JsonCodec.object("NOTIFICATIONS"));
                boolean listed = false;
                for (var item : after.path("items")) listed |= item.path("id").asLong() == edge.path("notification").path("id").asLong();
                check(!listed && after.path("unread").asLong() == listedBefore - 1, "p17 the deleted mention is gone " + after);
                // Mentions turned off: a mention is an ordinary message for this user, nothing is stored.
                var kept = JsonCodec.read(fay.settings(), AccountSettings.class);
                fay.save(kept.with(setting(Notification.MENTION, false, false, false)));
                gus.send(pair, "@" + f + " with mentions off");
                fay.event("NOTIFICATION", note(Notification.MESSAGE, g), "a MESSAGE alert instead of a MENTION");
                check(fay.op(JsonCodec.object("NOTIFICATIONS")).path("unread").asLong() == listedBefore - 1, "p17 nothing stored with mentions off");
                fay.save(kept);
                // A status message must show something: no-break and zero-width spaces alone are refused.
                fay.denied(JsonCodec.object("STATUS_SET").put("text", " ​"), "BAD_PAYLOAD");
            }
            System.out.println("PASS p17");

            ConsoleIO.line("\np18. Notifications beyond the first 100 rows (disposable database only)");
            // Unique test account, only after the preceding checks. No traffic or main DB changes.
            String paging="p10page_"+suffix;
            try(var pager=new Client(server.port(),paging).login(true)) {
                try(var connection=DriverManager.getConnection(db.url(),db.user(),db.password());
                    var insert=connection.prepareStatement("""
                        INSERT INTO notifications(user_id,type,payload)
                        SELECT u.id,'GROUP_CHANGE',jsonb_build_object('text','Paging fixture '||g.n)
                        FROM users u CROSS JOIN generate_series(1,105) AS g(n) WHERE u.username=?
                        """)) {
                    insert.setString(1,paging); check(insert.executeUpdate()==105,"p18 fixture rows");
                }
                var firstPage=pager.op(JsonCodec.object("NOTIFICATIONS").put("limit",100));
                check(firstPage.path("items").size()==100 && firstPage.path("hasMore").asBoolean(),"p18 first page and hasMore");
                long cursor=firstPage.path("items").get(99).path("id").asLong();
                var secondPage=pager.op(JsonCodec.object("NOTIFICATIONS").put("limit",100).put("beforeId",cursor));
                check(secondPage.path("items").size()==5 && !secondPage.path("hasMore").asBoolean(),"p18 final page");
                var ids=new HashSet<Long>(); long previous=Long.MAX_VALUE;
                for(var page:List.of(firstPage,secondPage)) for(var item:page.path("items")) {
                    long id=item.path("id").asLong(); check(id<previous && ids.add(id),"p18 strict ordering without duplicates"); previous=id;
                }
                check(ids.size()==105 && secondPage.path("unread").asInt()==105,"p18 all rows and unread total");
            }
            System.out.println("PASS p18");
        }
    }

    /** Builds the TLS context once (the client trust store in .local/tls). */
    private static final class SSLContextHolder {
        private javax.net.ssl.SSLContext context;
        /** Lazily creates and reuses the demo client TLS context. */
        synchronized javax.net.ssl.SSLContext get() throws Exception {
            if (context == null) context = new DemoKeys().clientContext(true);
            return context;
        }
    }

    /** Updates profile visibility through the supplied client. */
    private static void profile(Client client, String visibility) throws Exception {
        client.op(JsonCodec.object("PROFILE_UPDATE").put("firstName", "").put("lastName", "").put("email", "")
                .put("birthDate", "").put("about", "").put("visibility", visibility));
    }

    /** Executes sql against db with the supplied user as a bound parameter. */
    private static void update(DbConfig db, String sql, String user) throws Exception {
        try (var c = DriverManager.getConnection(db.url(), db.user(), db.password()); var q = c.prepareStatement(sql)) {
            q.setString(1, user);
            q.executeUpdate();
        }
    }
}
