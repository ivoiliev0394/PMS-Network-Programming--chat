package labnet.security;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.*;
import java.util.*;

/** Salted PBKDF2-HMAC-SHA256. Encoded parameters permit later work-factor upgrades. */
public final class PasswordHasher {
    private static final int ITERATIONS = 600_000;
    private static final SecureRandom RANDOM = new SecureRandom();
    /** Prevents construction of this password hashing utility. */
    private PasswordHasher() {}
    /** Checks that the supplied password contains between 12 and 128 characters. */
    public static boolean valid(char[] password) {
        return password != null && password.length >= 12 && password.length <= 128;
    }
    /** Validates password and produces an encoded salted password hash. */
    public static String hash(char[] password) {
        if (!valid(password)) throw new IllegalArgumentException("PASSWORD_POLICY");
        byte[] salt = new byte[16]; RANDOM.nextBytes(salt);
        return "pbkdf2-sha256$" + ITERATIONS + "$" + Base64.getEncoder().encodeToString(salt)
            + "$" + Base64.getEncoder().encodeToString(derive(password, salt, ITERATIONS));
    }
    /** Checks password against the encoded stored hash and rejects malformed input. */
    public static boolean verify(char[] password, String encoded) {
        if (!valid(password)) return false;
        try {
            String[] parts = encoded == null ? new String[0] : encoded.split("\\$", -1);
            boolean known = parts.length == 4 && parts[0].equals("pbkdf2-sha256");
            int iterations = known ? Integer.parseInt(parts[1]) : ITERATIONS;
            if (iterations < ITERATIONS || iterations > 2_000_000) return false;
            byte[] salt = known ? Base64.getDecoder().decode(parts[2]) : new byte[16];
            byte[] expected = known ? Base64.getDecoder().decode(parts[3]) : new byte[32];
            if (salt.length != 16 || expected.length != 32) return false;
            byte[] actual = derive(password, salt, iterations);
            try { return MessageDigest.isEqual(actual, expected) && known; }
            finally { Arrays.fill(actual, (byte)0); }
        } catch (IllegalArgumentException invalid) { return false; }
    }
    /** Derives password bytes from the supplied salt and iteration count. */
    private static byte[] derive(char[] password, byte[] salt, int iterations) {
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, 256);
        try { return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(); }
        catch (GeneralSecurityException failure) { throw new IllegalStateException("Password hashing unavailable", failure); }
        finally { spec.clearPassword(); }
    }
}
