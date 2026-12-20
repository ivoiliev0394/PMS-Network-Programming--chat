package labnet.demo;
import labnet.*;
import labnet.client.ChatService;
import labnet.db.DbConfig;
import labnet.store.PostgresChatStore;
import labnet.tls.DemoKeys;
import java.sql.DriverManager;
import java.util.*;
import java.util.concurrent.*;

/** Uses the same async ChatService as JavaFX; no GUI toolkit is required. */
public final class MultiAccountDemo {
    /** Exercises multiple account sessions against the configured test database when available. */
    public static void main(String[] args) throws Exception {
        var optional=DbConfig.fromEnvironment(DbConfig.TESTS);
        if(optional.isEmpty()){System.out.println("SKIP three-account check: no test DB");return;}
        var config=optional.get();
        Class.forName("org.postgresql.Driver");
        if(!"YES".equals(System.getenv("PMS_TEST_DB_RESET"))||config.url().equals(System.getenv("PMS_DB_URL")))throw new IllegalStateException("Disposable test DB required");
        try(var c=DriverManager.getConnection(config.url(),config.user(),config.password());var s=c.createStatement();var rs=s.executeQuery("SELECT current_database()")) {
            rs.next();if(!"pms_chat_test".equals(rs.getString(1)))throw new IllegalStateException("Wrong test DB");
        }
        var ui=Executors.newSingleThreadExecutor();
        String suffix=UUID.randomUUID().toString().substring(0,8);
        try(var server=new ChatServer(0,0,PostgresChatStore.open(config),true)) {
            var tls=new DemoKeys().clientContext(true);
            List<ChatService> accounts=new ArrayList<>();
            try {
                for(int i=0;i<3;i++) {
                    var service=new ChatService("localhost",server.port(),"multi"+i+"_"+suffix,()->tls,
                        ()->{throw new AssertionError("Password must be supplied explicitly");},ui,new ChatService.Listener(){},true);
                    accounts.add(service); service.connect(Frame.bytes("multi-test-password-123"),true).get(15,TimeUnit.SECONDS);
                }
                if(accounts.stream().anyMatch(a->a.state()!=ChatService.State.ONLINE))throw new AssertionError("Three simultaneous sessions expected");
                accounts.get(1).disconnect().get(10,TimeUnit.SECONDS);
                if(accounts.get(0).state()!=ChatService.State.ONLINE||accounts.get(2).state()!=ChatService.State.ONLINE)throw new AssertionError("Logout affected other sessions");
                if(accounts.get(0).name().equals(accounts.get(2).name()))throw new AssertionError("Account identity not isolated");
                System.out.println("PASS three async accounts and isolated logout");
            } finally {accounts.forEach(ChatService::close);}
        } finally {ui.shutdownNow();}
    }
}
