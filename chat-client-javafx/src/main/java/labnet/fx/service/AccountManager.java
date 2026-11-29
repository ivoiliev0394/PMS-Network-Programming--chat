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
        if (real && !accounts.isEmpty()) throw new IllegalArgumentException("Log out and forget the current account first");
        if (accounts.size() >= 20) throw new IllegalArgumentException("Maximum 20 local accounts");
        var result = new AccountContext(name, listener -> new ChatService(host, port, name, this::tls,
                () -> { if (real) throw new IllegalStateException("Enter a password"); return keys.token(name); }, ui, listener, real));
        accounts.add(result); return result;
    }
    public void remove(AccountContext account) { if (accounts.remove(account)) account.close(); }
    private synchronized SSLContext tls() throws Exception {
        if (tls == null) tls = keys.clientContext(true);
        return tls;
    }
    public boolean real() { return real; }
    public ObservableList<AccountContext> accounts() { return accounts; }
    public String endpoint() { return host+":"+port; }
    @Override public void close() { accounts.forEach(AccountContext::close); }
}
