package labnet.fx.service;

import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import labnet.Frame;
import labnet.client.ChatService;
import labnet.fx.model.AccountContext;
import labnet.tls.DemoKeys;
import javax.net.ssl.SSLContext;
import java.util.List;
import java.util.concurrent.Executor;

/** One independent service/connection and UI state per account; no passwords on disk. */
public final class AccountManager implements AutoCloseable {
    private final String host;
    private final int port;
    private final DemoKeys keys = new DemoKeys();
    private final ObservableList<AccountContext> accounts = FXCollections.observableArrayList();
    private final Executor ui;
    private final boolean real;
    private SSLContext tls;
    private java.util.function.BiConsumer<AccountContext,com.fasterxml.jackson.databind.JsonNode> callHandler=(a,event)->{};
    private AccountContext.Notifier notifier = (account, notification, sound, popup) -> {};

    public AccountManager(String host, int port, List<String> names, Executor ui) {
        this(host,port,names,ui,false);
    }
    public AccountManager(String host, int port, List<String> names, Executor ui, boolean real) {
        this.host=host; this.port=port; this.ui=ui; this.real=real;
        names.forEach(this::add);
    }
    public AccountContext add(String name) {
        if (!Frame.validName(name) || "server".equals(name)) throw new IllegalArgumentException("Invalid username");
        for (var account:accounts) if (account.name().equals(name)) return account;
        if (accounts.size() >= 20) throw new IllegalArgumentException("Maximum 20 local accounts");
        var result = new AccountContext(name, listener -> {
            var service=new ChatService(host, port, name, this::tls,
                () -> { if (real) throw new IllegalStateException("Enter a password"); return keys.token(name); }, ui, listener, real);
            if(real)service.enableReconnect();
            return service;
        });
        result.setNotifier(notifier);
        result.setCallHandler(event->callHandler.accept(result,event));
        accounts.add(result); return result;
    }
    /** Step 10: where every account (present and future) sends its notifications. */
    public void setNotifier(AccountContext.Notifier value) {
        notifier = java.util.Objects.requireNonNull(value);
        accounts.forEach(account -> account.setNotifier(value));
    }
    public void remove(AccountContext account) { if (accounts.remove(account)) account.close(); }
    private synchronized SSLContext tls() throws Exception {
        if (tls == null) tls = (host.equalsIgnoreCase("localhost") || host.equals("127.0.0.1") || host.equals("::1"))
                ? keys.clientContext(true) : labnet.tls.DeploymentTls.client();
        return tls;
    }
    public void setCallHandler(java.util.function.BiConsumer<AccountContext,com.fasterxml.jackson.databind.JsonNode> handler){callHandler=java.util.Objects.requireNonNull(handler);accounts.forEach(a->a.setCallHandler(event->callHandler.accept(a,event)));}
    public String host(){return host;}
    public boolean real() { return real; }
    public ObservableList<AccountContext> accounts() { return accounts; }
    public String endpoint() { return host+":"+port; }
    @Override public void close() { accounts.forEach(AccountContext::close); }
}
