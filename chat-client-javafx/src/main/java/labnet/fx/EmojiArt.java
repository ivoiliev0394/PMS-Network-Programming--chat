package labnet.fx;

import javafx.geometry.Rectangle2D;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Rasterized supplemental Noto Color Emoji glyphs. No platform font or network dependency. */
final class EmojiArt {
    private static final Map<String,Integer> INDEX = load();
    private static final Set<Integer> DEFAULT = defaults();
    private static final Map<Integer,Image> PAGES = new HashMap<>();

    private static Map<String,Integer> load() {
        var index = new HashMap<String,Integer>();
        try (var in = EmojiArt.class.getResourceAsStream("emoji/index.txt")) {
            if (in == null) return Map.of();
            try(var reader=new BufferedReader(new InputStreamReader(in, StandardCharsets.US_ASCII))) {
                for (String line; (line=reader.readLine())!=null;) {
                    var fields=line.split("=",2);
                    var key=new StringBuilder();
                    for(var cp:fields[0].split("-")) key.appendCodePoint(Integer.parseInt(cp,16));
                    index.put(key.toString(),Integer.parseInt(fields[1]));
                }
            }
        } catch(IOException | IllegalArgumentException broken) {
            return Map.of();
        }
        return Map.copyOf(index);
    }
    private static Set<Integer> defaults() {
        var result=new HashSet<Integer>();
        try(var in=EmojiArt.class.getResourceAsStream("emoji/default.txt")) {
            if(in==null)return Set.of();
            try(var reader=new BufferedReader(new InputStreamReader(in,StandardCharsets.US_ASCII))) {
                for(String line;(line=reader.readLine())!=null;) if(!line.isBlank())result.add(Integer.parseInt(line,16));
            }
        } catch(IOException | IllegalArgumentException broken) {return Set.of();}
        return Set.copyOf(result);
    }

    private static Integer index(String cluster) {
        if (cluster.indexOf('\uFE0E')>=0) return null;  // explicit text presentation
        int cp=cluster.codePointAt(0);
        // Keep ordinary text-presentation punctuation as text unless explicitly styled as emoji.
        if (cluster.codePointCount(0,cluster.length())==1 && cp<0x1F000 && !DEFAULT.contains(cp)) return null;
        return INDEX.get(cluster.replace("\uFE0F",""));
    }
    static boolean supports(String cluster) { return !cluster.isEmpty() && index(cluster)!=null; }

    static ImageView icon(String cluster,double size) {
        Integer i=index(cluster);
        if(i==null)return null;
        Image image=PAGES.computeIfAbsent(i/256,page -> {
            var url=EmojiArt.class.getResource("emoji/page-"+page+".png");
            return url==null?null:new Image(url.toExternalForm());
        });
        if(image==null || image.isError())return null;
        var view=new ImageView(image);
        int slot=i%256;
        view.setViewport(new Rectangle2D((slot%16)*64,(slot/16)*64,64,64));
        view.setFitWidth(size); view.setFitHeight(size); view.setSmooth(true);
        view.setAccessibleText(cluster);
        return view;
    }
}
