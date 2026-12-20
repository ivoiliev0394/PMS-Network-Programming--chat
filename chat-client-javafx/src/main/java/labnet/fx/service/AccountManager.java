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

    /** Prepares demo accounts for names at host and port using the UI executor. */
    public AccountManager(String host, int port, List<String> names, Executor ui) {
        this(host,port,names,ui,false);
    }
    /** Registers the initial names at host and port. The real flag selects account mode and ui dispatches
     * callbacks. */
    public AccountManager(String host, int port, List<String> names, Executor ui, boolean real) {
        this.host=host; this.port=port; this.ui=ui; this.real=real;
        names.forEach(this::add);
    }
    /** Reuses the account for name or creates one after checking the username and local account limit. */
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
    /** Closes account if it was registered with this manager. */
    public void remove(AccountContext account) { if (accounts.remove(account)) account.close(); }
    /** Lazily creates a shared TLS context, using demo keys for loopback hosts. */
    private synchronized SSLContext tls() throws Exception {
        if (tls == null) tls = (host.equalsIgnoreCase("localhost") || host.equals("127.0.0.1") || host.equals("::1"))
                ? keys.clientContext(true) : labnet.tls.DeploymentTls.client();
        return tls;
    }
    /** Routes call events from existing and future accounts to handler. */
    public void setCallHandler(java.util.function.BiConsumer<AccountContext,com.fasterxml.jackson.databind.JsonNode> handler){callHandler=java.util.Objects.requireNonNull(handler);accounts.forEach(a->a.setCallHandler(event->callHandler.accept(a,event)));}
    /** Returns the chat server hostname. */
    public String host(){return host;}
    /** Checks whether the manager uses registered accounts. */
    public boolean real() { return real; }
    /** Exposes the observable list of local accounts. */
    public ObservableList<AccountContext> accounts() { return accounts; }
    /** Formats the server host and port for display. */
    public String endpoint() { return host+":"+port; }
    /** Closes every managed account and its connection. */
    @Override public void close() { accounts.forEach(AccountContext::close); }
}
