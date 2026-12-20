package labnet;

import java.io.*;
import java.nio.*;
import java.nio.charset.*;

public record Frame(int type, long id, byte[] body) {
    public static final int PING = 1, ECHO = 2, QUIT = 3, LOGIN = 0x10, BROADCAST = 0x12,
            SEND = 0x11, USERS = 0x13, STATS = 0x14, AUTH = 0x15, PASSWORD_AUTH = 0x16, REGISTER = 0x17, RESUME_AUTH = 0x18, WORK = 0x20,
            OK = 0x80, DATA = 0x81, EVENT = 0x82, ERROR = 0xff,
            JSON = 0x30, EVENT_JSON = 0x83,   // protocol v2 (Step 4): UTF-8 JSON bodies, see docs/PROTOCOL.md
            FILE_PART = 0x31, FILE_CHUNK = 0x32;   // Step 9: binary file parts (upload) and chunks (download)
    public static final int HEADER = 6, MAX_PAYLOAD = 65536;
    public static final byte[] EMPTY = {};

    /** Encodes text as UTF-8 bytes for the wire. */
    public static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    /** Decodes UTF-8 data and rejects malformed input. */
    public static String text(byte[] data) throws CharacterCodingException {
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString();
    }

    /** Serializes the frame header, request ID and payload after enforcing the size limit. */
    public ByteBuffer encode() {
        int length = Long.BYTES + body.length;
        if (length > MAX_PAYLOAD) throw new IllegalArgumentException("Frame too large");
        return ByteBuffer.allocate(HEADER + length).put((byte) 1).put((byte) type)
                .putInt(length).putLong(id).put(body).flip();
    }

    /** Validates the protocol version and declared frame length before reading the payload. */
    public static int length(int version, int length) throws IOException {
        if (version != 1 || length < Long.BYTES || length > MAX_PAYLOAD)
            throw new IOException("Invalid LabNet header");
        return length;
    }

    /** Reads the protocol version from in and decodes the remaining frame. */
    public static Frame read(DataInputStream in) throws IOException {
        return read(in.readUnsignedByte(), in);
    }
    /** Reads the type, length, ID and body from in using the previously read version. */
    public static Frame read(int version, DataInputStream in) throws IOException {
        int type = in.readUnsignedByte();
        int size = length(version, in.readInt());
        long id = in.readLong();
        byte[] body = new byte[size - Long.BYTES];
        in.readFully(body);
        return new Frame(type, id, body);
    }

    /** Checks whether type denotes a server event, which carries a zero request ID. */
    public static boolean isEvent(int type) { return type == EVENT || type == EVENT_JSON; }

    /** Checks that name uses one to 24 permitted ASCII letters, digits, underscores or hyphens. */
    public static boolean validName(String name) { return name.matches("[A-Za-z0-9_-]{1,24}"); }

    // Both EVENT and AUTH use one unsigned name-length byte followed by name and value.
    public record Named(String name, byte[] value) {
        /** Packs the validated name with its length and associated payload. */
        public byte[] pack() {
            if (!validName(name)) throw new IllegalArgumentException("Invalid name");
            byte[] prefix = bytes(name);
            return ByteBuffer.allocate(1 + prefix.length + value.length)
                    .put((byte) prefix.length).put(prefix).put(value).array();
        }

        /** Extracts the length-prefixed name and remaining payload from body. */
        public static Named unpack(byte[] body) throws IOException {
            if (body.length == 0) throw new IOException("Missing name");
            int size = Byte.toUnsignedInt(body[0]);
            if (size < 1 || size > 24 || size + 1 > body.length) throw new IOException("Invalid name length");
            String name = new String(body, 1, size, StandardCharsets.US_ASCII);
            if (!validName(name)) throw new IOException("Invalid name");
            return new Named(name, java.util.Arrays.copyOfRange(body, size + 1, body.length));
        }
    }
}
