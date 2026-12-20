package labnet.media;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.*;
import java.util.Base64;

/** Small JPEG/PNG portraits carried in one bounded JSON frame, never a path supplied by a client. */
public final class ChatPhoto {
    public static final int MAX_BYTES=24*1024, MAX_SIDE=512;
    /** Prevents construction of this photo validator. */
    private ChatPhoto() {}
    /** Decodes encoded Base64, validates JPEG or PNG size and dimensions, and returns canonical Base64. */
    public static String validate(String encoded) throws IOException {
        if(encoded==null || encoded.length()>4*((MAX_BYTES+2)/3)) throw new IOException("Photo too large");
        byte[] data;
        try { data=Base64.getDecoder().decode(encoded); }
        catch(IllegalArgumentException ex) { throw new IOException("Invalid base64",ex); }
        if(data.length==0 || data.length>MAX_BYTES) throw new IOException("Photo too large or empty");
        try(var in=new MemoryCacheImageInputStream(new ByteArrayInputStream(data))) {
            var readers=ImageIO.getImageReaders(in);
            if(!readers.hasNext()) throw new IOException("Not an image");
            var reader=readers.next();
            try {
                String fmt=reader.getFormatName();
                if(!fmt.equalsIgnoreCase("PNG")&&!fmt.equalsIgnoreCase("JPEG")) throw new IOException("PNG or JPEG only");
                reader.setInput(in,true,true);
                int w=reader.getWidth(0), h=reader.getHeight(0);
                if(w<1||h<1||w>MAX_SIDE||h>MAX_SIDE) throw new IOException("Photo dimensions exceed 512 pixels");
                if(reader.read(0)==null) throw new IOException("Invalid photo");
            } finally { reader.dispose(); }
        }
        return Base64.getEncoder().encodeToString(data);
    }
}
