package labnet.demo;
import labnet.ChatServer;
import labnet.Frame;
import labnet.blocking.ChatConnection;
import labnet.db.DbConfig;
import labnet.protocol.JsonCodec;
import labnet.security.PasswordHasher;
import labnet.store.PostgresChatStore;
import labnet.tls.DemoKeys;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import static labnet.Frame.*;

/** Actual TLS and disposable PostgreSQL; validates independent devices, durable operations, journal and upload/call start receipts. */
public final class NEPCompletionDbDemo {
    private static int checks;
    /** Counts the labeled check or fails if value is false. */
    private static void check(boolean value,String label){if(!value)throw new AssertionError(label);checks++;}
    private static final String PASSWORD="nep-completion-test-password";
    private static final class Client implements AutoCloseable{
        final ChatConnection connection;final BlockingQueue<JsonNode> events=new LinkedBlockingQueue<>();
        /** Connects user to the test server over TLS using the supplied keys. */
        Client(ChatServer server,DemoKeys keys,String user)throws Exception{
            connection=new ChatConnection("localhost",server.port(),keys.clientContext(true),e->{},body->{try{events.offer(JsonCodec.parse(bytes(body)));}catch(Exception ex){throw new RuntimeException(ex);}});
            expect(connection.request(PASSWORD_AUTH,new Named(user,bytes(PASSWORD)).pack()),OK,null);expect(connection.request(LOGIN,bytes(user)),OK,null);op(JsonCodec.object("HELLO").put("protocol",2));
        }
        /** Sends request n and decodes the expected JSON data frame. */
        JsonNode op(ObjectNode n)throws Exception{Frame f=connection.request(JSON,JsonCodec.encode(n));expect(f,DATA,null);return JsonCodec.parse(f.body());}
        /** Asserts that request n is rejected with code. */
        void denied(ObjectNode n,String code)throws Exception{expect(connection.request(JSON,JsonCodec.encode(n)),ERROR,code);}
        /** Waits for an event of the requested type within the test deadline. */
        JsonNode event(String type)throws Exception{long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);while(System.nanoTime()<until){var e=events.poll(100,TimeUnit.MILLISECONDS);if(e!=null&&type.equals(e.path("type").asText()))return e;}throw new AssertionError("Missing event "+type);}
        /** Sends a graceful quit request and verifies the acknowledgement. */
        void quit()throws Exception{expect(connection.request(QUIT,EMPTY),OK,null);}
        /** Closes the test connection. */
        public void close(){connection.close();}
    }
    /** Checks frame f against the expected type and optional error code. */
    private static void expect(Frame f,int type,String code)throws Exception{check(f.type()==type&&(code==null||code.equals(text(f.body()))),"frame type "+f.type()+" expected "+type+" "+code+(f.type()==ERROR?" got "+text(f.body()):""));}
    /** Tests multi-device sessions, operation retries, event sync and call consent against the test database. */
    public static void main(String[] args)throws Exception{
        var config=DbConfig.fromEnvironment(DbConfig.TESTS);if(config.isEmpty()){System.out.println("SKIP NEP completion DB: test configuration absent");return;}
        var db=config.get();if(!"YES".equals(System.getenv("PMS_TEST_DB_RESET"))||db.url().equals(System.getenv("PMS_DB_URL")))throw new IllegalStateException("Disposable test DB required");
        Class.forName("org.postgresql.Driver");try(var c=DriverManager.getConnection(db.url(),db.user(),db.password());var s=c.createStatement();var rs=s.executeQuery("SELECT current_database()")){if(!rs.next()||!"pms_chat_test".equals(rs.getString(1)))throw new IllegalStateException("Wrong test DB");}
        var keys=new DemoKeys();keys.prepare();String prefix="ncp_"+UUID.randomUUID().toString().substring(0,8),a=prefix+"a",b=prefix+"b";
        Path folder=Files.createTempDirectory("nep-completion-db-");
        try(var store=PostgresChatStore.open(db)){String hash=PasswordHasher.hash(PASSWORD.toCharArray());check(store.registerAccount(a,hash)&&store.registerAccount(b,hash),"fixture users");}
        try(var server=new ChatServer(0,0,PostgresChatStore.open(db),true,folder)){
            server.enableMultipleDevices();server.enableCalls(0);
            try(var a1=new Client(server,keys,a);var a2=new Client(server,keys,a);var b1=new Client(server,keys,b)){
                var key1=a1.op(JsonCodec.object("RESUME_TOKEN")).path("token").asText();var key2=a2.op(JsonCodec.object("RESUME_TOKEN")).path("token").asText();check(!key1.equals(key2),"independent device tokens");
                var group=JsonCodec.object("GROUP_CREATE").put("title","NEP completion").put("operationId",UUID.randomUUID().toString());long chat=a1.op(group).path("chatId").asLong();check(chat>0&&a1.op(group).path("chatId").asLong()==chat,"durable group creation");a1.denied(group.deepCopy().put("title","conflict"),"CLIENT_ID_CONFLICT");
                a1.op(JsonCodec.object("GROUP_ADD").put("chatId",chat).put("username",b).put("operationId",UUID.randomUUID().toString()));
                var category=JsonCodec.object("CATEGORY_CREATE").put("name","NEP audit").put("operationId",UUID.randomUUID().toString());long cid=a1.op(category).path("categoryId").asLong();check(cid>0&&a1.op(category).path("categoryId").asLong()==cid,"generic durable category receipt");a1.denied(category.deepCopy().put("name","conflicting"),"CLIENT_ID_CONFLICT");
                var status=JsonCodec.object("STATUS_SET").put("text","NEP status").put("operationId",UUID.randomUUID().toString());a1.op(status);a1.op(status);
                var page=a2.op(JsonCodec.object("SYNC_EVENTS").put("afterEventId",0));check(page.path("items").size()>0&&page.path("nextEventId").asLong()>0,"account journal");
                var upload=JsonCodec.object("FILE_UPLOAD_START").put("fileName","fixture.bin").put("contentType","application/octet-stream").put("size",1).put("sha256","00".repeat(32)).put("resumable",true).put("operationId",UUID.randomUUID().toString());long uploadId=a1.op(upload).path("uploadId").asLong();check(uploadId>0&&a1.op(upload).path("uploadId").asLong()==uploadId,"durable upload start");a1.denied(upload.deepCopy().put("size",2),"CLIENT_ID_CONFLICT");a1.op(JsonCodec.object("FILE_UPLOAD_CANCEL").put("uploadId",uploadId));
                var call=JsonCodec.object("CALL_START").put("chatId",chat).put("media","AUDIO").put("operationId",UUID.randomUUID().toString());var started=a1.op(call);String callId=started.path("callId").asText();check(a1.op(call).path("callId").asText().equals(callId),"same call after lost reply");
                a2.denied(JsonCodec.object("CALL_END").put("callId",callId),"CALL_OTHER_DEVICE");b1.op(JsonCodec.object("CALL_JOIN").put("callId",callId));
                a1.op(JsonCodec.object("CALL_RECORD_REQUEST").put("callId",callId));String consent=a1.event("CALL_RECORD_REQUEST").path("consentId").asText();a1.op(JsonCodec.object("CALL_RECORD_CONSENT").put("callId",callId).put("consentId",consent).put("allow",true));b1.op(JsonCodec.object("CALL_RECORD_CONSENT").put("callId",callId).put("consentId",consent).put("allow",false));check(!a1.event("CALL_RECORD_STATE").path("active").asBoolean(),"one refusal prevents recording");
                a2.quit();check(a1.op(JsonCodec.object("PRESENCE_LIST")).path("self").path("state").asText().equals("ONLINE"),"one device logout preserves presence");
                a1.op(JsonCodec.object("CALL_END").put("callId",callId));a1.op(JsonCodec.object("CALL_END").put("callId",callId));a1.denied(call,"CALL_ENDED");
                try(var c=DriverManager.getConnection(db.url(),db.user(),db.password());var q=c.prepareStatement("SELECT count(*) FROM session_resume_tokens r JOIN users u ON u.id=r.user_id WHERE u.username=?")){q.setString(1,a);try(var rs=q.executeQuery()){rs.next();check(rs.getLong(1)==1,"logout revokes only its own token");}}
                a1.quit();b1.quit();
            }
        }finally{try(var files=Files.walk(folder)){for(Path p:files.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}}
        System.out.println("PASS NEP completion PostgreSQL/TLS: "+checks+" assertions");
    }
}
