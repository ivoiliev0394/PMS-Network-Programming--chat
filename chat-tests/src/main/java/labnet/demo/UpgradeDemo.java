package labnet.demo;

import labnet.*;
import labnet.blocking.ChatConnection;
import labnet.db.DbConfig;
import labnet.protocol.JsonCodec;
import labnet.store.PostgresChatStore;
import labnet.tls.DemoKeys;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.DriverManager;
import java.util.*;
import java.util.concurrent.*;
import static labnet.Frame.*;

/** End-to-end TLS + PostgreSQL regression suite. No clean, DROP, or TRUNCATE. */
public final class UpgradeDemo {
    private static final String PASSWORD="test-password-2026-long";
    private static int checks;
    /** Counts a successful regression check or fails with reason when ok is false. */
    private static void check(boolean ok,String reason) { if(!ok)throw new AssertionError(reason); checks++; }
    private static final class Client implements AutoCloseable {
        final ChatConnection conn; final String name;
        final BlockingQueue<JsonNode> events=new LinkedBlockingQueue<>();
        /** Connects the named test account to the local TLS port. */
        Client(int port,String name) throws Exception {
            this.name=name;
            conn=new ChatConnection("localhost",port,new DemoKeys().clientContext(true),e->{},e->{
                try{events.add(JsonCodec.parse(bytes(e)));}catch(Exception bad){throw new IllegalStateException(bad);}
            });
        }
        /** Sends the requested frame type and body and waits for its reply. */
        Frame request(int type,byte[] body)throws Exception {return conn.request(type,body);}
        /** Packs the test username with the secret value and sends it under the supplied credential type. */
        Frame secret(int type,String value)throws Exception{return request(type,new Named(name,bytes(value)).pack());}
        /** Optionally registers the client before authenticating and negotiating protocol version two. */
        void login(boolean create)throws Exception {
            if(create)check(secret(REGISTER,PASSWORD).type()==OK,"register "+name);
            check(secret(PASSWORD_AUTH,PASSWORD).type()==OK,"auth "+name);
            check(request(LOGIN,bytes(name)).type()==OK,"login "+name);
            check(op(JsonCodec.object("HELLO").put("protocol",2)).path("protocol").asInt()==2,"HELLO");
        }
        /** Submits JSON request n and reads the successful response. */
        JsonNode op(ObjectNode n)throws Exception {
            Frame response=request(JSON,JsonCodec.encode(n));
            if(response.type()!=DATA)throw new AssertionError(n.path("type").asText()+": "+text(response.body()));
            return JsonCodec.parse(response.body());
        }
        /** Checks that the server refuses request n with the expected code. */
        void denied(ObjectNode n,String code)throws Exception {
            var response=request(JSON,JsonCodec.encode(n)); check(response.type()==ERROR&&text(response.body()).equals(code),n.path("type").asText()+" expected "+code);
        }
        /** Builds a request for operation op targeting user. */
        ObjectNode user(String op,String user){return JsonCodec.object(op).put("username",user);}
        /** Waits for an incoming message matching id. */
        JsonNode message(long id)throws Exception {
            long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
            while(System.nanoTime()<end){var e=events.poll(200,TimeUnit.MILLISECONDS);if(e!=null&&e.path("message").path("messageId").asLong()==id)return e;}
            throw new AssertionError("Missing event "+id+" for "+name);
        }
        /** Waits for an event of type whose specified field matches id. */
        void awaitEvent(String type,String field,long id)throws Exception {
            long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
            while(System.nanoTime()<end){var event=events.poll(200,TimeUnit.MILLISECONDS);if(event!=null&&type.equals(event.path("type").asText())&&event.path(field).asLong()==id)return;}
            throw new AssertionError("Missing "+type+" event for "+name);
        }
        /** Closes the test client's connection. */
        public void close(){conn.close();}
    }
    /** Runs database-backed upgrade checks when test configuration is present. */
    public static void main(String[] args)throws Exception {
        var config=DbConfig.fromEnvironment(DbConfig.TESTS);
        if(config.isEmpty()){System.out.println("SKIP upgrade TLS/DB checks: PMS_TEST_DB_* absent");return;}
        DbConfig db=config.get();
        Class.forName("org.postgresql.Driver");
        if(!"YES".equals(System.getenv("PMS_TEST_DB_RESET"))||db.url().equals(System.getenv("PMS_DB_URL")))throw new IllegalStateException("Disposable database required");
        try(var c=DriverManager.getConnection(db.url(),db.user(),db.password());var s=c.createStatement();var rs=s.executeQuery("SELECT current_database()")) {
            rs.next(); if(!"pms_chat_test".equals(rs.getString(1)))throw new IllegalStateException("Wrong test database");
        }
        String suffix=UUID.randomUUID().toString().substring(0,8), a="s58a_"+suffix,b="s58b_"+suffix,d="s58c_"+suffix;
        long original;
        try(var server=new ChatServer(0,0,PostgresChatStore.open(db),true);
            var alice=new Client(server.port(),a);var bob=new Client(server.port(),b);var carol=new Client(server.port(),d)) {
            check(alice.secret(AUTH,PASSWORD).type()==ERROR,"legacy AUTH denied");
            alice.login(true);bob.login(true);carol.login(true);
            try(var invalid=new Client(server.port(),a)) {
                check(invalid.secret(REGISTER,PASSWORD).type()==ERROR,"duplicate registration");
                check(invalid.secret(PASSWORD_AUTH,"not-the-password-123").type()==ERROR,"wrong password");
            }
            alice.denied(alice.user("PRIVATE_OPEN",b),"CONTACT_REQUIRED");
            alice.op(alice.user("CONTACT_REQUEST",b));
            alice.denied(alice.user("CONTACT_ACCEPT",b),"FORBIDDEN");
            bob.op(bob.user("CONTACT_ACCEPT",a));
            long chat=alice.op(alice.user("PRIVATE_OPEN",b)).path("chatId").asLong(); check(chat>0,"private chat");
            alice.op(JsonCodec.object("CATEGORY_CREATE").put("name","Friends"));
            long cat=alice.op(JsonCodec.object("CATEGORIES")).path("items").get(0).path("id").asLong();
            alice.op(alice.user("CATEGORY_MOVE",b).put("categoryId",cat));
            bob.denied(JsonCodec.object("CATEGORY_DELETE").put("categoryId",cat),"FORBIDDEN");
            var send=JsonCodec.object("MESSAGE_SEND").put("chatId",chat).put("clientMessageId",UUID.randomUUID().toString()).put("content","Здравей @"+b);
            original=alice.op(send).path("message").path("messageId").asLong();
            check(original>0,"accepted id");bob.message(original);
            check(alice.op(send).path("message").path("messageId").asLong()==original,"idempotent retry");
            alice.denied(send.deepCopy().put("content","changed"),"CLIENT_ID_CONFLICT");
            carol.denied(JsonCodec.object("MESSAGE_DETAILS").put("messageId",original),"FORBIDDEN");
            bob.op(JsonCodec.object("MESSAGE_ACK").put("messageId",original).put("read",true));
            var details=alice.op(JsonCodec.object("MESSAGE_DETAILS").put("messageId",original));
            check(!details.path("receipts").get(0).path("read_at").isNull(),"read timestamp");
            check(details.path("mentions").get(0).path("username").asText().equals(b),"mention stored");
            long group=alice.op(JsonCodec.object("GROUP_CREATE").put("title","Test group")).path("chatId").asLong();
            alice.op(alice.user("GROUP_ADD",b).put("chatId",group)); alice.op(alice.user("GROUP_ADD",d).put("chatId",group));
            bob.denied(bob.user("GROUP_REMOVE",d).put("chatId",group),"FORBIDDEN");
            alice.denied(JsonCodec.object("GROUP_LEAVE").put("chatId",group),"LAST_OWNER");
            alice.op(alice.user("GROUP_ROLE",b).put("chatId",group).put("role","OWNER"));
            check(alice.op(JsonCodec.object("GROUP_MEMBERS").put("chatId",group)).path("items").findValuesAsText("role").stream().filter("OWNER"::equals).count()==2,"two owners");
            bob.op(bob.user("GROUP_ROLE",d).put("chatId",group).put("role","MEMBER"));
            alice.op(alice.user("GROUP_ROLE",b).put("chatId",group).put("role","ADMIN"));
            bob.op(bob.user("GROUP_REMOVE",d).put("chatId",group));
            carol.denied(JsonCodec.object("GROUP_MEMBERS").put("chatId",group),"FORBIDDEN");
            var forward=JsonCodec.object("MESSAGE_SEND").put("chatId",group).put("clientMessageId",UUID.randomUUID().toString()).put("forwardId",original);
            long forwarded=alice.op(forward).path("message").path("messageId").asLong();
            check(alice.op(JsonCodec.object("MESSAGE_DETAILS").put("messageId",forwarded)).path("forwarded").asBoolean(),"forward metadata");
            var quote=JsonCodec.object("MESSAGE_SEND").put("chatId",chat).put("clientMessageId",UUID.randomUUID().toString()).put("content","quote");
            quote.set("quotes",JsonCodec.tree(List.of(original)));
            long quoted=bob.op(quote).path("message").path("messageId").asLong();
            check(bob.op(JsonCodec.object("MESSAGE_DETAILS").put("messageId",quoted)).path("quotes").size()==1,"quote metadata");
            bob.op(bob.user("BLOCK",a));alice.denied(send.deepCopy().put("clientMessageId",UUID.randomUUID().toString()),"CONTACT_REQUIRED");
            check(alice.request(SEND,new Named(b,bytes("bypass")).pack()).type()==ERROR,"legacy SEND cannot bypass block");
        }
        try(var server=new ChatServer(0,0,PostgresChatStore.open(db),true);var alice=new Client(server.port(),a)) {
            alice.login(false);
            var history=alice.op(JsonCodec.object("HISTORY").put("limit",100));
            check(java.util.stream.StreamSupport.stream(history.path("messages").spliterator(),false).anyMatch(m->m.path("messageId").asLong()==original),"history survives restart");
        }
        offlineMessaging(db,suffix);
        publicMessaging(db,suffix);
        profileAndDeletion(db,suffix);
        photos(db,suffix);
        loginBudget(db,suffix);
        twentyClients(db,suffix);
        System.out.println("PASS upgrade TLS/PostgreSQL ("+checks+" assertions)");
    }

    /** Checks offline delivery against db using suffix to isolate test accounts. */
    private static void offlineMessaging(DbConfig db,String suffix) throws Exception {
        String a="offa_"+suffix,b="offb_"+suffix;
        long id;
        try(var server=new ChatServer(0,0,PostgresChatStore.open(db),true);
            var alice=new Client(server.port(),a);var bob=new Client(server.port(),b)) {
            alice.login(true); bob.login(true);
            alice.op(alice.user("CONTACT_REQUEST",b)); bob.op(bob.user("CONTACT_ACCEPT",a));
            var chat=alice.op(JsonCodec.object("CHAT_LIST")).path("items");
            var found=java.util.stream.StreamSupport.stream(chat.spliterator(),false).filter(n->b.equals(n.path("title").asText())).findFirst().orElseThrow();
            long cid=found.path("id").asLong(); check(found.path("can_send").asBoolean(),"accepted contact chat available");
            check(bob.request(QUIT,EMPTY).type()==OK,"recipient logout");
            var stats=alice.request(STATS,EMPTY);
            check(stats.type()==DATA && java.util.Arrays.asList(text(stats.body()).split(";")).contains("loggedIn=1"),"recipient offline");
            id=alice.op(JsonCodec.object("MESSAGE_SEND").put("chatId",cid).put("clientMessageId",UUID.randomUUID().toString()).put("content","Offline test")).path("message").path("messageId").asLong();
            check(id>0,"offline message accepted and stored");
        }
        try(var server=new ChatServer(0,0,PostgresChatStore.open(db),true);var alice=new Client(server.port(),a);var bob=new Client(server.port(),b)) {
            alice.login(false);bob.login(false);
            var history=bob.op(JsonCodec.object("HISTORY").put("limit",100));
            var msg=java.util.stream.StreamSupport.stream(history.path("messages").spliterator(),false).filter(m->m.path("messageId").asLong()==id).findFirst().orElseThrow();
            check("Offline test".equals(msg.path("content").asText()),"offline message recovered after restart");
            long reply=bob.op(JsonCodec.object("MESSAGE_SEND").put("chatId",msg.path("chatId").asLong()).put("clientMessageId",UUID.randomUUID().toString()).put("content","Reply after login")).path("message").path("messageId").asLong();
            check(reply>0,"reply after login accepted");alice.message(reply);check(true,"sender received reply");
        }
        System.out.println("PASS offline delivery, restart and reply");
    }
    /** Tests private messaging permissions for public profiles in db using names isolated by suffix. */
    private static void publicMessaging(DbConfig db,String suffix) throws Exception {
        String a="puba_"+suffix,b="pubb_"+suffix,d="pubc_"+suffix;
        try(var server=new ChatServer(0,0,PostgresChatStore.open(db),true);
            var alice=new Client(server.port(),a);var bob=new Client(server.port(),b);var carol=new Client(server.port(),d)) {
            alice.login(true);bob.login(true);carol.login(true);
            alice.denied(alice.user("PRIVATE_OPEN",b),"CONTACT_REQUIRED");
            bob.op(JsonCodec.object("PROFILE_UPDATE").put("visibility","EVERYONE"));
            check(alice.op(alice.user("PROFILE_GET",b)).path("items").path(0).path("profile_visibility").asText().equals("EVERYONE"),"public profile visible");
            check(!alice.op(JsonCodec.object("SEARCH_USERS").put("prefix",b)).path("items").path(0).path("can_open").asBoolean(),"public search still requires contact");
            alice.denied(alice.user("PRIVATE_OPEN",b),"CONTACT_REQUIRED");
            alice.op(alice.user("CONTACT_REQUEST",b)); bob.op(bob.user("CONTACT_ACCEPT",a));
            long chat=alice.op(alice.user("PRIVATE_OPEN",b)).path("chatId").asLong();
            check(chatSendable(alice,chat)&&chatSendable(bob,chat),"mutual contacts can chat");
            var send=JsonCodec.object("MESSAGE_SEND").put("chatId",chat).put("clientMessageId",UUID.randomUUID().toString()).put("content","Contact message");
            check(alice.op(send).path("message").path("messageId").asLong()>0,"accepted message");
            bob.op(bob.user("CONTACT_REMOVE",a));
            alice.denied(send.deepCopy().put("clientMessageId",UUID.randomUUID().toString()),"CONTACT_REQUIRED");
            bob.denied(send.deepCopy().put("clientMessageId",UUID.randomUUID().toString()),"CONTACT_REQUIRED");
            alice.denied(alice.user("PRIVATE_OPEN",b),"CONTACT_REQUIRED");
            bob.op(bob.user("BLOCK",a));
            alice.denied(alice.user("PRIVATE_OPEN",b),"CONTACT_REQUIRED");
            bob.op(bob.user("UNBLOCK",a));
            bob.op(JsonCodec.object("PROFILE_UPDATE").put("visibility","NOBODY"));
            carol.denied(carol.user("PROFILE_GET",b),"FORBIDDEN");
            carol.denied(carol.user("PRIVATE_OPEN",b),"CONTACT_REQUIRED");
        }
        System.out.println("PASS public profile visibility separated from mutual-contact messaging");
    }
    /** Checks profile and deletion behavior in db for accounts identified by suffix. */
    private static void profileAndDeletion(DbConfig db,String suffix) throws Exception {
        String a="prfa_"+suffix,b="prfb_"+suffix;long savedChat=0, hiddenId=0, clearedId=0, reopenedId=0;
        try(var server=new ChatServer(0,0,PostgresChatStore.open(db),true);var alice=new Client(server.port(),a);var bob=new Client(server.port(),b)){
            alice.login(true);bob.login(true);
            var profile=JsonCodec.object("PROFILE_UPDATE").put("firstName","Visible").put("lastName","Person").put("email",b+"@example.test").put("birthDate","2000-01-02").put("about","Private bio marker").put("visibility","EVERYONE");
            var saved=bob.op(profile).path("items").path(0);check(saved.path("first_name").asText().equals("Visible")&&saved.path("profile_visibility").asText().equals("EVERYONE"),"saved values returned");
            var summary=alice.op(alice.user("PROFILE_SUMMARY",b));check(summary.path("can_view").asBoolean()&&summary.path("profile").path("about").asText().equals("Private bio marker"),"public profile fields");
            bob.op(profile.deepCopy().put("visibility","CONTACTS"));summary=alice.op(alice.user("PROFILE_SUMMARY",b));check(!summary.path("can_view").asBoolean()&&!summary.has("profile")&&!summary.path("can_open").asBoolean(),"private profile no field leak");
            alice.denied(alice.user("PROFILE_GET",b),"CONTACT_REQUIRED");
            alice.op(alice.user("CONTACT_REQUEST",b));bob.op(bob.user("CONTACT_ACCEPT",a));
            check(alice.op(alice.user("PROFILE_SUMMARY",b)).path("can_view").asBoolean(),"accepted contact can view");
            bob.op(profile.deepCopy().put("visibility","NOBODY"));summary=alice.op(alice.user("PROFILE_SUMMARY",b));check(!summary.has("profile")&&summary.path("can_open").asBoolean(),"only me hides details but not contact chat");
            bob.op(JsonCodec.object("PROFILE_UPDATE").put("visibility","NOBODY"));check(bob.op(JsonCodec.object("PROFILE_GET")).path("items").path(0).path("about").isNull(),"cleared profile");
            long cat=alice.op(JsonCodec.object("CATEGORY_CREATE").put("name","Temporary")).path("categoryId").asLong();check(cat>0,"category create returns id");alice.op(alice.user("CATEGORY_MOVE",b).put("categoryId",cat));alice.op(JsonCodec.object("CATEGORY_DELETE").put("categoryId",cat));check(alice.op(JsonCodec.object("CONTACTS")).path("items").path(0).path("category_id").isNull(),"category delete keeps contact");
            long chat=alice.op(alice.user("PRIVATE_OPEN",b)).path("chatId").asLong();var msg=JsonCodec.object("MESSAGE_SEND").put("chatId",chat).put("clientMessageId",UUID.randomUUID().toString()).put("content","Delete this message");long id=alice.op(msg).path("message").path("messageId").asLong();bob.message(id);
            var del=JsonCodec.object("MESSAGE_DELETE").put("messageId",id);bob.denied(del,"FORBIDDEN");alice.op(del);bob.awaitEvent("MESSAGE_DELETED","messageId",id);check(true,"live global deletion event");alice.denied(msg,"MESSAGE_DELETED");
            check(java.util.stream.StreamSupport.stream(bob.op(JsonCodec.object("CHAT_HISTORY").put("chatId",chat)).path("messages").spliterator(),false).noneMatch(m->m.path("messageId").asLong()==id),"deleted message absent from history");
            long hidden=alice.op(msg.deepCopy().put("clientMessageId",UUID.randomUUID().toString()).put("content","Hide only for Bob")).path("message").path("messageId").asLong();bob.message(hidden);
            bob.op(JsonCodec.object("MESSAGE_HIDE").put("messageId",hidden));bob.awaitEvent("MESSAGE_DELETED","messageId",hidden);check(!historyContains(bob,chat,hidden)&&historyContains(alice,chat,hidden),"delete for me isolated");
            bob.denied(JsonCodec.object("MESSAGE_DETAILS").put("messageId",hidden),"FORBIDDEN");
            long beforeClear=alice.op(msg.deepCopy().put("clientMessageId",UUID.randomUUID().toString()).put("content","Clear chat for Bob")).path("message").path("messageId").asLong();bob.message(beforeClear);
            bob.op(JsonCodec.object("CHAT_CLEAR").put("chatId",chat));bob.awaitEvent("CHAT_CLEARED","chatId",chat);check(!chatListed(bob,chat)&&chatListed(alice,chat),"clear hides chat only for one member");check(!historyContains(bob,chat,beforeClear)&&historyContains(alice,chat,beforeClear),"clear isolated history");
            long reopened=alice.op(msg.deepCopy().put("clientMessageId",UUID.randomUUID().toString()).put("content","New message after clear")).path("message").path("messageId").asLong();bob.message(reopened);check(chatListed(bob,chat)&&historyContains(bob,chat,reopened)&&!historyContains(bob,chat,beforeClear),"new message reopens without old history");
            check(!loginHistoryContains(bob,beforeClear)&&loginHistoryContains(bob,reopened),"login history respects personal clear");
            savedChat=chat;hiddenId=hidden;clearedId=beforeClear;reopenedId=reopened;
            long group=alice.op(JsonCodec.object("GROUP_CREATE").put("title","Delete test group")).path("chatId").asLong();alice.op(alice.user("GROUP_ADD",b).put("chatId",group));var dg=JsonCodec.object("GROUP_DELETE").put("chatId",group);bob.denied(dg,"FORBIDDEN");alice.op(dg);bob.denied(JsonCodec.object("CHAT_HISTORY").put("chatId",group),"FORBIDDEN");
            alice.op(alice.user("CONTACT_REMOVE",b));check(alice.op(JsonCodec.object("CONTACTS")).path("items").isEmpty(),"contact removed");
            alice.op(alice.user("CONTACT_REQUEST",b));alice.op(alice.user("CONTACT_REMOVE",b));check(bob.op(JsonCodec.object("CONTACTS")).path("items").isEmpty(),"outgoing request cancelled");
        }
        try(var server=new ChatServer(0,0,PostgresChatStore.open(db),true);var bob=new Client(server.port(),b)){
            bob.login(false);var n=bob.op(JsonCodec.object("PROFILE_GET")).path("items").path(0);check(n.path("profile_visibility").asText().equals("NOBODY")&&n.path("first_name").isNull(),"privacy and clearing survive restart");
            check(!historyContains(bob,savedChat,hiddenId)&&!historyContains(bob,savedChat,clearedId)&&historyContains(bob,savedChat,reopenedId),"personal deletion survives restart");
        }
        System.out.println("PASS profile persistence, privacy, category/contact/group/message deletion");
    }
    /** Tests profile and conversation photos in db with distinct usernames based on suffix. */
    private static void photos(DbConfig db,String suffix)throws Exception {
        String a="photoa_"+suffix,b="photob_"+suffix;
        var png=new java.awt.image.BufferedImage(16,16,java.awt.image.BufferedImage.TYPE_INT_RGB);
        var out=new java.io.ByteArrayOutputStream(); javax.imageio.ImageIO.write(png,"png",out);
        String photo=Base64.getEncoder().encodeToString(out.toByteArray());
        long chat;
        String scope;
        try(var server=new ChatServer(0,0,PostgresChatStore.open(db),true);var alice=new Client(server.port(),a);var bob=new Client(server.port(),b)) {
            alice.login(true);bob.login(true);
            scope=alice.op(JsonCodec.object("OUTBOX_SCOPE")).path("scope").asText();
            check(!scope.equals(bob.op(JsonCodec.object("OUTBOX_SCOPE")).path("scope").asText()),"different database accounts have separate scopes");
            UUID.fromString(scope);
            alice.op(JsonCodec.object("PROFILE_PHOTO_SET").put("photo",photo));
            bob.denied(bob.user("PROFILE_PHOTO_GET",a),"FORBIDDEN");
            alice.op(JsonCodec.object("PROFILE_UPDATE").put("visibility","EVERYONE"));
            check(bob.op(bob.user("PROFILE_PHOTO_GET",a)).path("photo").asText().equals(photo),"public photo readable");
            alice.denied(JsonCodec.object("PROFILE_PHOTO_SET").put("photo","bad"),"BAD_PAYLOAD");
            chat=alice.op(JsonCodec.object("GROUP_CREATE").put("title","Photo group")).path("chatId").asLong();
            alice.op(JsonCodec.object("GROUP_PHOTO_SET").put("chatId",chat).put("photo",photo));
            bob.denied(JsonCodec.object("GROUP_PHOTO_GET").put("chatId",chat),"FORBIDDEN");
            alice.op(alice.user("GROUP_ADD",b).put("chatId",chat));
            bob.denied(JsonCodec.object("GROUP_PHOTO_SET").put("chatId",chat).putNull("photo"),"FORBIDDEN");
            check(bob.op(JsonCodec.object("GROUP_PHOTO_GET").put("chatId",chat)).path("photo").asText().equals(photo),"member sees group photo");
            // The sidebar listens to a small invalidation, and retrieves the photo using GET.
            bob.events.clear(); alice.events.clear();
            png.setRGB(0,0,0x00ff00); out.reset(); javax.imageio.ImageIO.write(png,"png",out);
            String replacement=Base64.getEncoder().encodeToString(out.toByteArray());
            check(!replacement.equals(photo),"different group photo");
            alice.op(JsonCodec.object("GROUP_PHOTO_SET").put("chatId",chat).put("photo",replacement));
            alice.awaitEvent("GROUP_PHOTO_CHANGED","chatId",chat);
            bob.awaitEvent("GROUP_PHOTO_CHANGED","chatId",chat);
            check(bob.op(JsonCodec.object("GROUP_PHOTO_GET").put("chatId",chat)).path("photo").asText().equals(replacement),"member reloads replacement");
            alice.op(JsonCodec.object("GROUP_PHOTO_SET").put("chatId",chat).putNull("photo"));
            bob.awaitEvent("GROUP_PHOTO_CHANGED","chatId",chat);
            check(bob.op(JsonCodec.object("GROUP_PHOTO_GET").put("chatId",chat)).path("photo").isNull(),"member reloads removal");
            alice.op(JsonCodec.object("GROUP_PHOTO_SET").put("chatId",chat).put("photo",photo));
            bob.awaitEvent("GROUP_PHOTO_CHANGED","chatId",chat);
            alice.op(alice.user("GROUP_REMOVE",b).put("chatId",chat));
            bob.denied(JsonCodec.object("GROUP_PHOTO_GET").put("chatId",chat),"FORBIDDEN");
            check(!chatListed(bob,chat),"removed member no longer lists photo group");
        }
        try(var server=new ChatServer(0,0,PostgresChatStore.open(db),true);var alice=new Client(server.port(),a)) {
            alice.login(false);
            check(alice.op(JsonCodec.object("OUTBOX_SCOPE")).path("scope").asText().equals(scope),"outbox scope persisted after restart");
            check(alice.op(JsonCodec.object("PROFILE_PHOTO_GET")).path("photo").asText().equals(photo),"profile photo persisted");
            check(alice.op(JsonCodec.object("GROUP_PHOTO_GET").put("chatId",chat)).path("photo").asText().equals(photo),"group photo persisted");
            check(alice.op(JsonCodec.object("PROFILE_PHOTO_SET").putNull("photo")).path("photo").isNull(),"profile photo removed");
            check(alice.op(JsonCodec.object("GROUP_PHOTO_SET").put("chatId",chat).putNull("photo")).path("photo").isNull(),"group photo removed");
        }
        System.out.println("PASS profile/group photo permissions, persistence and removal");
    }

    /** Exercises login rate limits against db using a dedicated account named with suffix. */
    private static void loginBudget(DbConfig db,String suffix)throws Exception {
        String a="limiter_"+suffix;
        try(var server=new ChatServer(0,0,PostgresChatStore.open(db),true)) {
            try(var client=new Client(server.port(),a)){check(client.secret(REGISTER,PASSWORD).type()==OK,"rate test account created");}
            for(int i=0;i<8;i++)try(var client=new Client(server.port(),a)){
                Frame response=client.secret(PASSWORD_AUTH,"wrong-password-123");
                check(response.type()==ERROR&&text(response.body()).equals("AUTH_FAILED"),"bad password attempt "+i);
            }
            try(var client=new Client(server.port(),a)){
                Frame response=client.secret(PASSWORD_AUTH,PASSWORD);
                check(response.type()==ERROR&&text(response.body()).equals("AUTH_LIMIT"),"reconnect cannot bypass server-wide budget");
            }
        }
        System.out.println("PASS password attempt budget across TLS connections");
    }

    /** Twenty concurrent real-account TLS sessions, with stored JSON messages in an isolated test group. */
    private static void twentyClients(DbConfig db,String suffix)throws Exception {
        final int count=20; String prefix="Load-"+suffix+"-";
        var clients=new ArrayList<Client>();
        try(var server=new ChatServer(0,0,PostgresChatStore.open(db),true)) {
            try {
                for(int i=0;i<count;i++) {
                    var client=new Client(server.port(),"load"+i+"_"+suffix);clients.add(client);client.login(true);
                    // Raw test clients have no ChatService heartbeat; keep earlier connections active.
                    for(var peer:clients)if(peer.request(PING,EMPTY).type()!=OK)throw new AssertionError("load PING");
                }
                Client owner=clients.getFirst();
                long chat=owner.op(JsonCodec.object("GROUP_CREATE").put("title","Real load "+suffix)).path("chatId").asLong();
                for(int i=1;i<count;i++)owner.op(owner.user("GROUP_ADD",clients.get(i).name).put("chatId",chat));
                var expected=new HashSet<Long>();long start=System.nanoTime();
                for(int i=0;i<count;i++) {
                    long id=clients.get(i).op(JsonCodec.object("MESSAGE_SEND").put("chatId",chat).put("clientMessageId",UUID.randomUUID().toString()).put("content",prefix+i)).path("message").path("messageId").asLong();
                    check(id>0&&expected.add(id),"one distinct stored message for each connected sender");
                }
                int received=0;
                for(var client:clients) {
                    check(client.request(PING,EMPTY).type()==OK,"client still connected");
                    var seen=new HashSet<Long>();JsonNode event;
                    while((event=client.events.poll())!=null) {
                        var msg=event.path("message");
                        if(msg.path("chatId").asLong()==chat&&msg.path("content").asText().startsWith(prefix)) {
                            long id=msg.path("messageId").asLong();check(expected.contains(id)&&seen.add(id),"expected message, no duplicate");
                        }
                    }
                    check(seen.equals(expected),"every connected client received every publication");received+=seen.size();
                }
                check(received==count*count,"400 events");
                System.out.printf(java.util.Locale.ROOT,"PASS real TLS/PostgreSQL load: %d clients, %d messages, %d events, %.2f s%n",count,count,received,(System.nanoTime()-start)/1e9);
            } finally {for(var client:clients)client.close();}
        }
    }

    /** Checks whether the login history returned to client c contains message id. */
    private static boolean loginHistoryContains(Client c,long id)throws Exception {return java.util.stream.StreamSupport.stream(c.op(JsonCodec.object("HISTORY").put("limit",100)).path("messages").spliterator(),false).anyMatch(n->n.path("messageId").asLong()==id);}
    /** Checks whether client c can find message id in the history of chat. */
    private static boolean historyContains(Client c,long chat,long id)throws Exception {return java.util.stream.StreamSupport.stream(c.op(JsonCodec.object("CHAT_HISTORY").put("chatId",chat)).path("messages").spliterator(),false).anyMatch(n->n.path("messageId").asLong()==id);}
    /** Checks whether chat appears in client c's conversation list. */
    private static boolean chatListed(Client c,long chat)throws Exception {return java.util.stream.StreamSupport.stream(c.op(JsonCodec.object("CHAT_LIST")).path("items").spliterator(),false).anyMatch(n->n.path("id").asLong()==chat);}
    /** Reads the client's permission to send from the list entry for chat. */
    private static boolean chatSendable(Client client,long chat)throws Exception {
        for(var item:client.op(JsonCodec.object("CHAT_LIST")).path("items"))
            if(item.path("id").asLong()==chat)return item.path("can_send").asBoolean();
        throw new AssertionError("Missing chat "+chat);
    }
}
