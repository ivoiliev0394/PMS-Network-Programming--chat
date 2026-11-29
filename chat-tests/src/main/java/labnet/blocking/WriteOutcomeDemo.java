package labnet.blocking;

import java.io.*;
import java.util.Arrays;
import labnet.Frame;

/** Deterministically inject a write failure after the full frame has already reached the output. */
public final class WriteOutcomeDemo {
    public static void main(String[] args) throws Exception {
        byte[] frame = new Frame(Frame.ECHO, 1, Frame.bytes("Чат")).encode().array();
        var received = new ByteArrayOutputStream();
        var output = new OutputStream() {
            @Override public void write(int b) { received.write(b); }
            @Override public void write(byte[] b) throws IOException {
                received.write(b);
                throw new IOException("simulated failure after write");
            }
        };
        try {
            ChatConnection.writeFrame(output, frame);
            throw new AssertionError("write unexpectedly succeeded");
        } catch (ChatConnection.WriteOutcomeUnknown expected) {
            if (!Arrays.equals(received.toByteArray(), frame) || expected.getCause() == null)
                throw new AssertionError("ambiguous write not preserved");
        }
        var successful = new ByteArrayOutputStream();
        ChatConnection.writeFrame(successful, frame);
        if (!Arrays.equals(successful.toByteArray(), frame)) throw new AssertionError("normal write changed");
        System.out.println("PASS fix04 TCP write exception can follow a complete frame");
    }
}
