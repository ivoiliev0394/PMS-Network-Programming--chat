package labnet.tls;

import java.security.*;
import java.util.HexFormat;

/** 256-bit random bearer credential; plaintext must travel only inside TLS. */
public final class ResumeSecret {
    private static final SecureRandom RANDOM = new SecureRandom();
    private ResumeSecret() {}
    public static byte[] generate() { byte[] value=new byte[32]; RANDOM.nextBytes(value); return value; }
    public static byte[] digest(byte[] value) {
        if(value.length!=32) throw new IllegalArgumentException("Invalid resume token size");
        try { return MessageDigest.getInstance("SHA-256").digest(value); }
        catch(NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    public static String encode(byte[] value) { return HexFormat.of().formatHex(value); }
    public static byte[] decode(String value) {
        if(value.length()!=64) throw new IllegalArgumentException("Invalid resume token");
        return HexFormat.of().parseHex(value);
    }
}
