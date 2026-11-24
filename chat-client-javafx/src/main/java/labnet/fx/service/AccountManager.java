package labnet.fx.service;

import labnet.client.ChatService;
import labnet.fx.model.AccountContext;
import labnet.tls.DemoKeys;

import javax.net.ssl.SSLContext;
import java.util.List;
import java.util.concurrent.Executor;

/**
 * One AccountContext, and so one TLS connection, per demo account in a single window.
 * The trust material is the public trust store written by ChatServer in .local/tls (Lab 6);
 * it is loaded on first use on an outbox thread, never on the JavaFX thread.
 */
public final class AccountManager implements AutoCloseable {
    private final String host;
    private final int port;
    private final DemoKeys keys = new DemoKeys();
    private final List<AccountContext> accounts;
    private SSLContext tls;   // guarded by this

    public AccountManager(String host, int port, List<String> names, Executor ui) {
        this.host = host;
        this.port = port;
        accounts = names.stream()
                .map(name -> new AccountContext(name, listener ->
                        new ChatService(host, port, name, this::tls, () -> keys.token(name), ui, listener)))
                .toList();
    }

    private synchronized SSLContext tls() throws Exception {
        if (tls == null) tls = keys.clientContext(true);
        return tls;
    }

    public List<AccountContext> accounts() { return accounts; }
    public String endpoint() { return host + ":" + port; }

    @Override
    public void close() { accounts.forEach(AccountContext::close); }
}
