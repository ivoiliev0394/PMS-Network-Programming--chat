package labnet.tls;

import javax.net.ssl.*;
import java.nio.file.*;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Arrays;

/** Separate deployment TLS from the shared classroom keys. No trust-all mode. */
public final class DeploymentTls {
    /** Prevents construction of this deployment TLS utility. */
    private DeploymentTls() {}
    /** Loads the PKCS12 store at path using password and builds a server TLS context. */
    public static SSLContext server(Path path, char[] password) throws Exception {
        try {
            var store = KeyStore.getInstance("PKCS12");
            try (var in = Files.newInputStream(path)) { store.load(in, password); }
            boolean found = false;
            for (var aliases = store.aliases(); aliases.hasMoreElements();) {
                String alias = aliases.nextElement();
                if (!store.isKeyEntry(alias)) continue;
                var chain = store.getCertificateChain(alias);
                if (chain == null || chain.length == 0) continue;
                for (var cert : chain) if (cert instanceof X509Certificate x) x.checkValidity();
                found = true;
            }
            if (!found) throw new IllegalArgumentException("TLS store contains no server certificate/private key");
            var km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            km.init(store, password);
            var context = SSLContext.getInstance("TLS");
            context.init(km.getKeyManagers(), null, null);
            return context;
        } finally { Arrays.fill(password, '\0'); }
    }
    /** JVM trusted roots. ChatConnection additionally checks the server hostname. */
    public static SSLContext client() throws Exception { return SSLContext.getDefault(); }
}
