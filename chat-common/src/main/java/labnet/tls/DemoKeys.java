package labnet.tls;

import labnet.Frame;
import javax.net.ssl.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;

public final class DemoKeys {
    public static final List<String> NAMES = List.of("ana", "boris", "iva");
    /**
     * Benchmark users bench1..BENCH_CLIENTS. NEP 8.1 asks for at least 20 clients. In one benchmark round every
     * client's message puts one event into each connection's send queue, which holds 64 frames (Session), so 32
     * keeps a 2x margin.
     */
    public static final int BENCH_CLIENTS = 32;
    private final Path directory = Path.of(".local", "tls");

    /** Generates a random 24-byte demo secret and encodes it in hexadecimal. */
    private static String secret() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    // keytool receives the password through its environment, never through its argument list.
    /** Runs keytool in cwd with the supplied arguments and passes the password through the environment. */
    private static void keytool(Path cwd, String password, String... arguments) throws Exception {
        String executable = File.separatorChar == '\\' ? "keytool.exe" : "keytool";
        var command = new ArrayList<String>();
        command.add(Path.of(System.getProperty("java.home"), "bin", executable).toString());
        command.addAll(List.of(arguments));
        command.addAll(List.of("-storepass:env", "LABNET_STORE_PASSWORD", "-storetype", "PKCS12"));
        var process = new ProcessBuilder(command).directory(cwd.toFile()).inheritIO();
        process.environment().put("LABNET_STORE_PASSWORD", password);
        if (process.start().waitFor() != 0) throw new IOException("keytool failed");
    }

    /** Validates existing demo credentials or prepares the local key and token files. */
    public synchronized void prepare() throws Exception {
        if (Files.isDirectory(directory)) { tokens(); serverContext(); clientContext(true); return; }
        Files.createDirectories(directory.getParent());
        Path staging = Files.createTempDirectory(directory.getParent(), "keys-");
        try {
            String password = secret();
            keytool(staging, password, "-genkeypair", "-alias", "chat", "-keyalg", "RSA", "-keysize", "2048",
                    "-validity", "365", "-keystore", "server.p12", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1");
            keytool(staging, password, "-exportcert", "-alias", "chat", "-keystore", "server.p12", "-file", "server.cer");
            keytool(staging, password, "-importcert", "-noprompt", "-alias", "chat", "-file", "server.cer", "-keystore", "trust.p12");
            Files.writeString(staging.resolve("store.pass"), password);
            for (String name : NAMES) Files.writeString(staging.resolve(name + ".token"), secret());
            Files.move(staging, directory);
        } finally {
            if (Files.exists(staging)) {
                try (var files = Files.list(staging)) {
                    for (Path file : files.toList()) Files.delete(file);
                }
                Files.delete(staging);
            }
        }
    }

    /** Reads the demo token for a validated account name. */
    public byte[] token(String name) throws IOException {
        checkName(name);
        Path token = directory.resolve(name + ".token");
        if (!Files.isRegularFile(token)) throw new IOException("No demo credential for " + name);
        return Files.readAllBytes(token);
    }
    /** Checks name against the permitted demo username format and reserved names. */
    private static boolean validName(String name) {
        return name.matches("[a-z][a-z0-9_-]{0,23}") && !name.equals("server");
    }
    /** Rejects an invalid demo account name with an I/O error. */
    private void checkName(String name) throws IOException {
        if (!validName(name)) throw new IOException("Invalid demo name");
    }
    /** Creates a token file for name without overwriting an existing credential. */
    public byte[] provision(String name) throws IOException {
        checkName(name);
        try { Files.writeString(directory.resolve(name + ".token"), secret(), StandardOpenOption.CREATE_NEW); }
        catch (FileAlreadyExistsException existing) { /* Keep the same local identity after restart. */ }
        return token(name);
    }
    /** Loads the demo token files into a map indexed by account name. */
    public Map<String, byte[]> tokens() throws IOException {
        var result = new HashMap<String, byte[]>();
        try (var files = Files.newDirectoryStream(directory, "*.token")) {
            for (Path file : files) {
                String filename = file.getFileName().toString();
                String name = filename.substring(0, filename.length() - ".token".length());
                result.put(name, token(name));
            }
        }
        return result;
    }
    /** Lists ana, boris and iva plus sorted provisioned usernames, excluding benchmark clients. Only the three
     * defaults are available without local TLS files. */
    public List<String> accounts() throws IOException {
        var added = new TreeSet<String>();
        if (Files.isDirectory(directory)) {
            try (var files = Files.newDirectoryStream(directory, "*.token")) {
                for (Path file : files) {
                    String filename = file.getFileName().toString();
                    String name = filename.substring(0, filename.length() - ".token".length());
                    if (validName(name) && !NAMES.contains(name) && !name.matches("bench\\d+")) added.add(name);
                }
            }
        }
        var result = new ArrayList<>(NAMES);
        result.addAll(added);
        return List.copyOf(result);
    }
    /** Opens the PKCS12 file with the supplied password. */
    private KeyStore store(String file, char[] password) throws Exception {
        var store = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(directory.resolve(file))) { store.load(in, password); }
        return store;
    }
    /** Creates the server TLS context from the prepared demo key material. */
    public SSLContext serverContext() throws Exception {
        char[] password = Files.readString(directory.resolve("store.pass")).toCharArray();
        var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(store("server.p12", password), password);
        var context = SSLContext.getInstance("TLSv1.3");
        context.init(managers.getKeyManagers(), null, null);
        return context;
    }
    /** Builds a client TLS context using the trusted flag to select the demo trust configuration. */
    public SSLContext clientContext(boolean trusted) throws Exception {
        var managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        if (trusted) managers.init(store("trust.p12", Files.readString(directory.resolve("store.pass")).toCharArray()));
        else {
            var empty = KeyStore.getInstance("PKCS12");
            empty.load(null, null);
            managers.init(empty);
        }
        var context = SSLContext.getInstance("TLSv1.3");
        context.init(null, managers.getTrustManagers(), null);
        return context;
    }
}
