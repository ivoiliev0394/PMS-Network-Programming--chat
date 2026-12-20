package labnet.demo;

import labnet.ChatServer;
import labnet.Frame;
import labnet.blocking.ChatConnection;
import labnet.db.DbConfig;
import labnet.db.ConversationRepository;
import labnet.store.PostgresChatStore;
import labnet.protocol.JsonCodec;
import labnet.security.PasswordHasher;
import labnet.tls.DemoKeys;
import labnet.tls.ResumeSecret;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import static labnet.Frame.*;

/** Disposable DB only: high-volume fixtures are SQL metadata, not real uploads or live public users. */
public final class Step11AcceptanceDemo {
    private static final String PASSWORD="step11-test-only-password";
    private static int checks;
    /** Counts the labeled assertion or fails when ok is false. */
    private static void check(boolean ok,String label){if(!ok)throw new AssertionError(label);checks++;}
    /** Opens a JDBC connection using the supplied test database settings. */
    private static Connection open(DbConfig db)throws SQLException{return DriverManager.getConnection(db.url(),db.user(),db.password());}
    /** Runs sql on c with positional args and reads the first numeric result. */
    private static long scalar(Connection c,String sql,Object... args)throws SQLException{
        try(var q=c.prepareStatement(sql)){for(int i=0;i<args.length;i++)q.setObject(i+1,args[i]);try(var rs=q.executeQuery()){if(!rs.next())throw new SQLException("Missing row");return rs.getLong(1);}}
    }
    /** Executes a test database change on c with the supplied sql and args. */
    private static int update(Connection c,String sql,Object... args)throws SQLException{
        try(var q=c.prepareStatement(sql)){for(int i=0;i<args.length;i++)q.setObject(i+1,args[i]);return q.executeUpdate();}
    }
    /** Checks frame f against the expected type and optional code. */
    private static void expect(Frame f,int type,String code)throws Exception{check(f.type()==type&&(code==null||code.equals(text(f.body()))),"Expected "+type+" "+code+"; got "+f.type()+(f.type()==ERROR?" "+text(f.body()):""));}
    /** Sends the credential type, user and secret through connection c and clears temporary data. */
    private static Frame credential(ChatConnection c,int type,String user,byte[] secret)throws Exception{
        byte[] body=new Named(user,secret).pack();try{return c.request(type,body);}finally{Arrays.fill(body,(byte)0);}
    }
    /** Sends request n on c and decodes the JSON data reply. */
    private static JsonNode op(ChatConnection c,ObjectNode n)throws Exception{Frame f=c.request(JSON,JsonCodec.encode(n));expect(f,DATA,null);return JsonCodec.parse(f.body());}
    /** Authenticates user with the selected auth method and secret on c, then logs in. */
    private static void login(ChatConnection c,String user,byte[] secret,int auth)throws Exception{
        expect(credential(c,auth,user,secret),OK,null);expect(c.request(LOGIN,bytes(user)),OK,null);
        check(op(c,JsonCodec.object("HELLO").put("protocol",2)).path("protocol").asInt()==2,"HELLO");
    }
    /** Creates a local connection to server with the supplied demo TLS keys. */
    private static ChatConnection client(ChatServer server,DemoKeys keys)throws Exception{return new ChatConnection("localhost",server.port(),keys.clientContext(true),e->{},e->{});}
    /** Starts an isolated loopback server in public mode using db, test keys and storage folder. */
    private static ChatServer publicTestServer(DbConfig db,DemoKeys keys,Path folder)throws Exception{
        // Classroom certificate only in this isolated loopback test, never in the deployment command.
        return new ChatServer(0,0,PostgresChatStore.open(db),true,folder,InetAddress.getLoopbackAddress(),keys.serverContext());
    }
    /** Follows pages of type on conn using cursor and checks unique entries by identity. */
    private static int listCount(ChatConnection conn,String type,String cursor,String identity)throws Exception{
        var seen=new HashSet<String>();JsonNode next=null;
        for(int i=0;i<30;i++){
            var request=JsonCodec.object(type);if(next!=null)request.set(cursor,next);var page=op(conn,request);var items=page.path("items");
            check(items.isArray()&&items.size()<=50,"bounded "+type+" page");
            for(var item:items)check(item.hasNonNull(identity)&&seen.add(item.path(identity).asText()),"unique "+type+" row");
            if(!page.path("hasMore").asBoolean())return seen.size();var advance=page.get("nextCursor");check(advance!=null&&!advance.equals(next)&&!items.isEmpty(),type+" cursor advances");next=advance;
        }
        throw new AssertionError("Too many pages: "+type);
    }
    /** Uses db and server to compare Alice's and Bob's receipts in chat by user ID against a normal message.
     * Joining later grants history access without retroactive receipts. */
    private static void historicalAcks(DbConfig db,ChatServer server,ChatConnection alice,ChatConnection bob,
                                       long chat,long aid,long bid,long normal)throws Exception {
        long old,afterJoin,other;
        try(var c=open(db)){
            old=scalar(c,"""
                INSERT INTO messages(chat_id,sender_id,kind,content,client_message_id,created_at)
                SELECT ?,?,'TEXT','before-join',?,joined_at-interval '1 minute'
                FROM chat_members WHERE chat_id=? AND user_id=? RETURNING id
                """,chat,aid,UUID.randomUUID(),chat,bid);
            afterJoin=scalar(c,"""
                INSERT INTO messages(chat_id,sender_id,kind,content,client_message_id,created_at)
                SELECT ?,?,'TEXT','after-join-no-receipt',?,joined_at+interval '1 second'
                FROM chat_members WHERE chat_id=? AND user_id=? RETURNING id
                """,chat,aid,UUID.randomUUID(),chat,bid);
            long privateGroup=scalar(c,"SELECT c.id FROM chats c JOIN chat_members cm ON cm.chat_id=c.id AND cm.user_id=? WHERE c.created_by=? AND c.id<>? AND NOT EXISTS (SELECT 1 FROM chat_members b WHERE b.chat_id=c.id AND b.user_id=?) ORDER BY c.id DESC LIMIT 1",aid,aid,chat,bid);
            other=scalar(c,"INSERT INTO messages(chat_id,sender_id,kind,content,client_message_id) VALUES (?,?,'TEXT','nonmember',?) RETURNING id",privateGroup,aid,UUID.randomUUID());
        }
        var history=op(bob,JsonCodec.object("CHAT_HISTORY").put("chatId",chat).put("limit",20));
        boolean found=false;for(var m:history.path("messages"))if(m.path("messageId").asLong()==old)found=m.hasNonNull("extras");
        check(found,"pre-join history visible with extras");
        for(boolean read:new boolean[]{false,true,true}){
            check("OK".equals(op(bob,JsonCodec.object("MESSAGE_ACK").put("messageId",old).put("read",read)).path("type").asText()),"pre-join acknowledgement is a no-op");
        }
        check(server.console("/stats").contains("FORBIDDEN:3"),"historical ACK adds no forbidden error");
        check("OK".equals(op(bob,JsonCodec.object("MESSAGE_ACK").put("messageId",normal).put("read",true)).path("type").asText()),"normal receipt still works");
        try(var c=open(db)){
            check(scalar(c,"SELECT count(*) FROM message_receipts WHERE message_id=?",old)==0,"no invented historical receipts");
            check(scalar(c,"SELECT count(*) FROM message_receipts WHERE message_id=? AND user_id=? AND delivered_at IS NOT NULL AND read_at IS NOT NULL",normal,bid)==1,"normal receipt persisted");
        }
        expect(alice.request(JSON,JsonCodec.encode(JsonCodec.object("MESSAGE_ACK").put("messageId",old).put("read",true))),ERROR,"FORBIDDEN");
        expect(bob.request(JSON,JsonCodec.encode(JsonCodec.object("MESSAGE_ACK").put("messageId",afterJoin).put("read",true))),ERROR,"FORBIDDEN");
        expect(bob.request(JSON,JsonCodec.encode(JsonCodec.object("MESSAGE_ACK").put("messageId",other).put("read",true))),ERROR,"FORBIDDEN");
        try(var c=open(db)){check(update(c,"INSERT INTO message_hidden(user_id,message_id) VALUES (?,?)",bid,old)==1,"hide historical fixture");}
        expect(bob.request(JSON,JsonCodec.encode(JsonCodec.object("MESSAGE_ACK").put("messageId",old).put("read",true))),ERROR,"FORBIDDEN");
        try(var c=open(db)){check(scalar(c,"SELECT count(*) FROM message_receipts WHERE message_id IN (?,?,?)",old,afterJoin,other)==0,"refused requests cannot invent receipts");}
        System.out.println("PASS historical ACK: visible pre-join no-op, actual receipt preserved, forbidden cases rejected");
    }
    /** Runs the database-backed acceptance scenarios when the test configuration is available. */
    public static void main(String[] args)throws Exception{
        var cfg=DbConfig.fromEnvironment(DbConfig.TESTS);
        if(cfg.isEmpty()){System.out.println("SKIP Step 11 acceptance: PMS_TEST_DB_* absent");return;}
        var db=cfg.get();Class.forName("org.postgresql.Driver");
        if(!"YES".equals(System.getenv("PMS_TEST_DB_RESET"))||db.url().equals(System.getenv("PMS_DB_URL")))throw new IllegalStateException("Disposable test DB required");
        try(var c=open(db);var s=c.createStatement();var rs=s.executeQuery("SELECT current_database()")){if(!rs.next()||!"pms_chat_test".equals(rs.getString(1)))throw new IllegalStateException("Wrong test DB");}
        String prefix="s11_"+UUID.randomUUID().toString().substring(0,8), a=prefix+"_a", b=prefix+"_b";
        String hash=PasswordHasher.hash(PASSWORD.toCharArray());
        long chat,aid,bid;
        // 211 members, 1105 undelivered messages. Bulk SQL avoids hundreds of expensive registrations.
        try(var store=PostgresChatStore.open(db)){check(store.registerAccount(a,hash)&&store.registerAccount(b,hash),"fixture accounts");}
        try(var c=open(db)){
            c.setAutoCommit(false);
            aid=scalar(c,"SELECT id FROM users WHERE username=?",a);bid=scalar(c,"SELECT id FROM users WHERE username=?",b);
            check(update(c,"INSERT INTO users(username,password_hash) SELECT ?||lpad(n::text,3,'0'),? FROM generate_series(1,209) n",prefix+"_m",hash)==209,"large membership fixture");
            chat=scalar(c,"INSERT INTO chats(type,title,created_by) VALUES ('GROUP',?,?) RETURNING id",prefix,aid);
            check(update(c,"INSERT INTO chat_members(chat_id,user_id,role) SELECT ?,id,CASE WHEN id=? THEN 'OWNER' ELSE 'MEMBER' END FROM users WHERE left(username,length(?))=?",chat,aid,prefix,prefix) ==211,"211 members");
            check(update(c,"""
                WITH inserted AS (INSERT INTO messages(chat_id,sender_id,kind,content)
                  SELECT ?,?,'TEXT', 'offline-'||n FROM generate_series(1,1105) n RETURNING id)
                INSERT INTO message_receipts(message_id,user_id) SELECT id,? FROM inserted
                """,chat,aid,bid)==1105,"offline fixture");
            check(update(c,"INSERT INTO contacts(owner_id,contact_id,status,requested_by) SELECT ?,id,'PENDING',? FROM users WHERE left(username,length(?))=? AND id<>?",aid,aid,prefix,prefix,aid)==210,"210 contact rows");
            check(update(c,"INSERT INTO contact_categories(owner_id,name) SELECT ?, 'category-'||n FROM generate_series(1,205) n",aid)==205,"205 categories");
            check(update(c,"""
                WITH groups AS (INSERT INTO chats(type,title,created_by) SELECT 'GROUP',?||'-chat-'||n,? FROM generate_series(1,205) n RETURNING id)
                INSERT INTO chat_members(chat_id,user_id,role) SELECT id,?,'OWNER' FROM groups
                """,prefix,aid,aid)==205,"205 additional conversations");
            c.commit();
        }
        var keys=new DemoKeys();keys.prepare();Path folder=Files.createTempDirectory("pms-step11-accept-");byte[] token=null,expired=null;
        var create=JsonCodec.object("GROUP_CREATE").put("title",prefix+"-idempotent").put("operationId",UUID.randomUUID().toString());
        long createdGroup=0;
        try{
            try(var server=publicTestServer(db,keys,folder);var alice=client(server,keys);var bob=client(server,keys)){
                check(server.udpPort()==-1,"public mode disables demo UDP");
                check(server.console("/io thread").contains("Deployment mode"),"public console diagnostic disabled");
                expect(alice.request(ECHO,bytes("unauthenticated")),ERROR,"AUTH_REQUIRED");
                expect(credential(alice,AUTH,a,bytes(PASSWORD)),ERROR,"PASSWORD_REQUIRED");
                login(alice,a,bytes(PASSWORD),PASSWORD_AUTH);login(bob,b,bytes(PASSWORD),PASSWORD_AUTH);
                expect(alice.request(ECHO,bytes("disabled")),ERROR,"FORBIDDEN");expect(alice.request(STATS,new byte[0]),ERROR,"FORBIDDEN");expect(alice.request(WORK,new byte[0]),ERROR,"FORBIDDEN");expect(alice.request(USERS,new byte[0]),ERROR,"USE_REAL_CHAT_PROTOCOL");
                var members=new HashSet<String>();String cursor="";int pages=0;
                do{var q=JsonCodec.object("GROUP_MEMBERS").put("chatId",chat);if(!cursor.isEmpty())q.put("afterName",cursor);var page=op(alice,q);pages++;check(page.path("items").size()<=50,"bounded member page");for(var member:page.path("items"))check(members.add(member.path("username").asText()),"no repeated member");if(!page.path("hasMore").asBoolean())break;String next=page.path("nextCursor").asText();check(next.compareTo(cursor)>0,"member cursor progresses");cursor=next;check(pages<20,"member page guard");}while(true);
                check(members.size()==211&&members.containsAll(List.of(a,b)),"all 211 members over TLS");
                check(listCount(alice,"CONTACTS","afterName","username")==210,"all 210 contacts over TLS");
                check(listCount(alice,"CATEGORIES","afterId","id")==205,"all 205 categories over TLS");
                check(listCount(alice,"CHAT_LIST","beforeId","id")>=206,"all 206 fixture conversations over TLS");
                long after=0;var seen=new HashSet<Long>();int pendingPages=0;
                do{var page=op(bob,JsonCodec.object("PENDING_HISTORY").put("afterMessageId",after));pendingPages++;var messages=page.path("messages");check(messages.size()<=50,"bounded pending page");for(var message:messages){long id=message.path("messageId").asLong();check(id>after&&seen.add(id),"strictly increasing unique offline id");after=id;check(message.path("chatId").asLong()==chat,"pending belongs to fixture chat");}if(!page.path("hasMore").asBoolean())break;check(!messages.isEmpty()&&pendingPages<100,"pending cursor progresses");}while(true);
                check(seen.size()==1105,"all 1105 pending messages over TLS");
                // A recording stop immediately after starting is allowed, but normal activity stays bounded.
                op(alice,JsonCodec.object("CHAT_ACTIVITY").put("chatId",chat).put("activity","RECORDING"));
                op(alice,JsonCodec.object("CHAT_ACTIVITY").put("chatId",chat).put("activity","STOP"));
                token=ResumeSecret.decode(op(alice,JsonCodec.object("RESUME_TOKEN")).path("token").asText());
                expired=ResumeSecret.decode(op(bob,JsonCodec.object("RESUME_TOKEN")).path("token").asText());
                try(var c=open(db)){check(update(c,"UPDATE session_resume_tokens SET expires_at=now()-interval '1 second' WHERE user_id=?",bid)==1,"expire fixture token");}
                check(server.console("/stats").contains("FORBIDDEN:3"),"error code breakdown");
                historicalAcks(db,server,alice,bob,chat,aid,bid,seen.iterator().next());
                createdGroup=op(alice,create).path("chatId").asLong();check(createdGroup>0,"E01 group created");
                check(op(alice,create).path("chatId").asLong()==createdGroup,"E01 same request, same group");
                expect(alice.request(JSON,JsonCodec.encode(create.deepCopy().put("title",prefix+"-conflict"))),ERROR,"CLIENT_ID_CONFLICT");
                try(var c=open(db)){check(scalar(c,"SELECT count(*) FROM chats WHERE created_by=? AND title=?",aid,create.path("title").asText())==1,"E01 no duplicate group row");}
                // Real public registration budget across separate connections, not merely a limiter unit test.
                String reg=prefix+"_reg";
                for(int i=0;i<4;i++){try(var c=client(server,keys)){expect(credential(c,REGISTER,reg,bytes(PASSWORD)),i==0?OK:ERROR,i==0?null:i<3?"NAME_IN_USE":"AUTH_LIMIT");}}
                for(int i=0;i<7;i++){try(var c=client(server,keys)){expect(credential(c,REGISTER,prefix+"_r"+i,bytes(PASSWORD)),OK,null);}}
                try(var c=client(server,keys)){expect(credential(c,REGISTER,prefix+"_over",bytes(PASSWORD)),ERROR,"AUTH_LIMIT");}
            }
            // New server instance: a valid token survives restart, an invalid/expired/revoked one does not.
            try(var server=publicTestServer(db,keys,folder)){
                try(var c=client(server,keys)){expect(credential(c,RESUME_AUTH,a,ResumeSecret.generate()),ERROR,"AUTH_FAILED");}
                try(var c=client(server,keys)){expect(credential(c,RESUME_AUTH,b,expired),ERROR,"AUTH_FAILED");}
                try(var c=client(server,keys)){
                    login(c,a,token,RESUME_AUTH);expect(c.request(JSON,JsonCodec.encode(JsonCodec.object("RESUME_TOKEN"))),ERROR,"FORBIDDEN");
                    check(op(c,create).path("chatId").asLong()==createdGroup,"E01 retry survives reconnect and server restart");
                    op(c,JsonCodec.object("GROUP_DELETE").put("chatId",createdGroup));
                    check(op(c,create).path("chatId").asLong()==createdGroup,"E01 replay cannot resurrect deleted group");
                    try(var dbConn=open(db)){check(scalar(dbConn,"SELECT count(*) FROM chats WHERE id=?",createdGroup)==0,"E01 deleted group remains deleted");}
                    long fresh=op(c,create.deepCopy().put("operationId",UUID.randomUUID().toString())).path("chatId").asLong();
                    check(fresh>0&&fresh!=createdGroup,"E01 explicit new operation with same title is allowed");
                    expect(c.request(QUIT,new byte[0]),OK,null);
                }
                try(var c=client(server,keys)){expect(credential(c,RESUME_AUTH,a,token),ERROR,"AUTH_FAILED");}
            }
            // Metadata only: 1 GiB exact boundary, reject one byte beyond; cancellation restores quota.
            try(var store=PostgresChatStore.open(db)){
                long size=25L*1024*1024;String sha="0".repeat(64);long first=0;
                for(int i=0;i<40;i++){long id=store.startUpload(a,"fixture.bin","application/octet-stream",size,sha,prefix+"_quota_"+i);if(i==0)first=id;}
                long edge=store.startUpload(a,"edge.bin","application/octet-stream",24L*1024*1024,sha,prefix+"_edge");check(edge>0,"exact 1 GiB accepted");
                try{store.startUpload(a,"over.bin","application/octet-stream",1,sha,prefix+"_overquota");throw new AssertionError("Quota exceeded");}catch(ConversationRepository.Rejected ex){check("FILE_QUOTA".equals(ex.code),"quota rejects one additional byte");}
                check(store.startUpload(b,"independent.bin","application/octet-stream",size,sha,prefix+"_independent")>0,"quota per user");
                check(store.uploadFailed(first),"cancellation releases reservation");check(store.startUpload(a,"replacement.bin","application/octet-stream",size,sha,prefix+"_replacement")>0,"quota restored");
            }
        }finally{
            if(token!=null)Arrays.fill(token,(byte)0);if(expired!=null)Arrays.fill(expired,(byte)0);
            // Remove only this test's fixture rows. Never DROP or TRUNCATE; no real file bytes were written.
            try(var c=open(db)){c.setAutoCommit(false);update(c,"DELETE FROM chats WHERE created_by=? AND left(title,length(?))=?",aid,prefix,prefix);update(c,"DELETE FROM users WHERE left(username,length(?))=?",prefix,prefix);c.commit();}
            try(var paths=Files.walk(folder)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}
        }
        System.out.println("PASS Step 11 acceptance: pagination, offline backlog, public mode, resume tokens, quotas ("+checks+" assertions)");
    }
}
