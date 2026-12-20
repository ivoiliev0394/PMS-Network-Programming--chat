package labnet.media.live;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.UUID;

/** Authenticated header and payload. A key is used for ONE direction and ONE endpoint only. */
public record MediaPacket(UUID call, UUID endpoint, long counter, UUID source, long frame, long timestamp,
                          byte kind, int part, int parts, byte[] payload) {
    public static final byte HELLO=0, AUDIO=1, VIDEO=2;
    public static final int HEADER=16+16+8+16+8+8+1+2+2, TAG=16, MAX_PACKET=1200, MAX_PAYLOAD=MAX_PACKET-HEADER-TAG;
    public static final int MAX_PARTS=128;
    public static final long KEY_EPOCH_PACKETS=65_536L;
    private static final byte[] KEY_DOMAIN="PMS/UDP/epoch-key/v2".getBytes(StandardCharsets.US_ASCII);
    public record Route(UUID call,UUID endpoint) {}
    /** Validates call, endpoint, source, counter, frame, timing and fragment metadata against the packet kind and
     * payload. */
    public MediaPacket {
        if(call==null||endpoint==null||source==null||counter<=0||frame<0||timestamp<0||kind<HELLO||kind>VIDEO||part<0||parts<1||parts>MAX_PARTS||part>=parts||payload==null||payload.length>MAX_PAYLOAD)
            throw new IllegalArgumentException("Invalid media packet");
        if(kind==HELLO && ((payload.length!=0&&payload.length!=1&&payload.length!=16)||part!=0||parts!=1))throw new IllegalArgumentException("Invalid hello");
        if(kind==AUDIO && ((payload.length!=640&&payload.length!=320)||part!=0||parts!=1))throw new IllegalArgumentException("Invalid audio");
        if(kind==VIDEO && payload.length==0)throw new IllegalArgumentException("Empty video");
    }
    /** Writes both halves of UUID id into buffer b. */
    private static void uuid(ByteBuffer b,UUID id){b.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());}
    /** Reads a UUID from the next two longs in buffer b. */
    private static UUID uuid(ByteBuffer b){return new UUID(b.getLong(),b.getLong());}
    /** Counter-driven key rotation; no extra header, no synchronization message, and no counter reset.
     * A per-direction seed is issued over TLS. Compromise of the seed still compromises its epochs;
     * this is bounded-use traffic-key derivation, not forward secrecy. */
    public static long keyEpoch(long counter) {
        if(counter<=0)throw new IllegalArgumentException("Bad counter");
        return (counter-1)/KEY_EPOCH_PACKETS;
    }
    /** Derives the traffic key for the seed, call, endpoint and packet counter's epoch. */
    static byte[] trafficKey(byte[] seed,UUID call,UUID endpoint,long counter)throws GeneralSecurityException {
        if(seed==null||seed.length!=32||counter<=0)throw new GeneralSecurityException("Bad seed/counter");
        Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(seed,"HmacSHA256"));
        var context=ByteBuffer.allocate(KEY_DOMAIN.length+40).put(KEY_DOMAIN);
        uuid(context,call);uuid(context,endpoint);context.putLong(keyEpoch(counter));
        return mac.doFinal(context.array());
    }
    /** Initializes the requested cipher mode using the seed, call, endpoint and packet counter. */
    private static Cipher cipher(int mode,byte[] seed,UUID call,UUID endpoint,long counter)throws GeneralSecurityException {
        byte[] key=trafficKey(seed,call,endpoint,counter);
        try {
            var c=Cipher.getInstance("AES/GCM/NoPadding");
            c.init(mode,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,ByteBuffer.allocate(12).putInt(0).putLong(counter).array()));return c;
        } finally {Arrays.fill(key,(byte)0);}
    }
    /** Encodes the header and protects the payload with the supplied key. */
    public byte[] encode(byte[] key)throws GeneralSecurityException {
        var h=ByteBuffer.allocate(HEADER);uuid(h,call);uuid(h,endpoint);h.putLong(counter);uuid(h,source);h.putLong(frame).putLong(timestamp).put(kind).putShort((short)part).putShort((short)parts);
        var c=cipher(Cipher.ENCRYPT_MODE,key,call,endpoint,counter);c.updateAAD(h.array());byte[] enc=c.doFinal(payload);
        return ByteBuffer.allocate(HEADER+enc.length).put(h.array()).put(enc).array();
    }
    /** Reads routing fields from the first length bytes after checking datagram bounds. */
    public static Route route(byte[] bytes,int length) {
        if(length<HEADER+TAG||length>MAX_PACKET||length>bytes.length)throw new IllegalArgumentException("Bad media length");
        var b=ByteBuffer.wrap(bytes,0,length);return new Route(uuid(b),uuid(b));
    }
    /** Checks and decodes length bytes with key before returning the media packet. */
    public static MediaPacket decode(byte[] bytes,int length,byte[] key)throws GeneralSecurityException {
        Route route=route(bytes,length);var b=ByteBuffer.wrap(bytes,0,length);b.position(32);long count=b.getLong();UUID source=uuid(b);long frame=b.getLong(),ts=b.getLong();byte kind=b.get();int part=Short.toUnsignedInt(b.getShort()),parts=Short.toUnsignedInt(b.getShort());
        var c=cipher(Cipher.DECRYPT_MODE,key,route.call,route.endpoint,count);c.updateAAD(bytes,0,HEADER);
        return new MediaPacket(route.call,route.endpoint,count,source,frame,ts,kind,part,parts,c.doFinal(bytes,HEADER,length-HEADER));
    }
    /** A 64-packet replay window, updated ONLY after successful authentication. */
    public static final class Replay {
        private long high,seen;
        /** Accepts a positive counter n once within the replay window and advances the window for newer packets. */
        public synchronized boolean accept(long n){
            if(n<=0)return false;
            if(n>high){long shift=n-high;seen=shift>=64?1:(seen<<shift)|1;high=n;return true;}
            long diff=high-n;if(diff>=64)return false;long bit=1L<<diff;if((seen&bit)!=0)return false;seen|=bit;return true;
        }
    }
}
