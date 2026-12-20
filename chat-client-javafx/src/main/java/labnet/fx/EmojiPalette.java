package labnet.fx;

import javafx.animation.ScaleTransition;
import javafx.geometry.Rectangle2D;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.image.*;
import javafx.scene.layout.*;
import javafx.scene.text.*;
import javafx.stage.Popup;
import javafx.util.Duration;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Only Unicode is sent. The local artwork is independent of installed color fonts. */
final class EmojiPalette {
    static final List<String> SYMBOLS = List.of(
        "🙂","😂","😮","😢","😍","😉","😎","😄","😠","😐","😊","😛",
        "❤️","💚","💙","💜","🧡","💛","👍","🎉","⭐","🍃","✅","🎁");
    static final List<String> REACTIONS = List.of("👍","❤️","😂","😮","😢","🎉");
    private static final List<String> NAMES = List.of(
        "Smile","Joy","Surprised","Sad","Heart eyes","Wink","Cool","Laugh","Angry","Neutral","Blush","Playful",
        "Heart","Green heart","Blue heart","Purple heart","Orange heart","Yellow heart",
        "Like","Celebrate","Star","Leaf","Check","Gift");
    private static final Image ATLAS = new Image(Objects.requireNonNull(EmojiPalette.class.getResource("symbols.png")).toExternalForm());
    private static final Pattern CLUSTERS = Pattern.compile("\\X");
    private final Popup popup = new Popup();
    private final LinkedList<String> recent = new LinkedList<>();

    /** Selects the sprite for emoji and sizes the image view to the requested dimensions. */
    private static ImageView icon(String emoji, double size) {
        int i = SYMBOLS.indexOf(emoji);
        var view = new ImageView(ATLAS);
        view.setViewport(new Rectangle2D(i % 6 * 96, i / 6 * 96, 96, 96));
        view.setFitHeight(size);
        view.setFitWidth(size);
        view.setSmooth(true);
        view.setAccessibleText(NAMES.get(i));
        return view;
    }

    /** Connects the palette button to input while preserving the original text selection. */
    void attach(Button button, TextField input) {
        // Preserve the text range BEFORE a toolbar click transfers keyboard focus.
        var saved = new int[] {input.getAnchor(), input.getCaretPosition()};
        var savedText = new String[] {input.getText()};
        Runnable remember = () -> {
            saved[0]=input.getAnchor(); saved[1]=input.getCaretPosition();
            savedText[0]=input.getText();
        };
        input.caretPositionProperty().addListener((v,o,n) -> {if(input.isFocused()) remember.run();});
        input.anchorProperty().addListener((v,o,n) -> {if(input.isFocused()) remember.run();});
        input.textProperty().addListener((v,o,n)->{
            if(input.isFocused()) remember.run();
            else {savedText[0]=n; saved[0]=saved[1]=n.length();}
        });
        button.addEventFilter(javafx.scene.input.MouseEvent.MOUSE_PRESSED,e->{if(input.isFocused())remember.run();});
        button.setGraphic(icon("🙂",22));
        button.setAccessibleText("Insert emoji");
        button.setTooltip(new Tooltip("Insert emoji"));
        button.disableProperty().bind(input.disabledProperty());
        input.disabledProperty().addListener((v,old,disabled) -> { if (disabled) hide(); });
        popup.setAutoHide(true);
        popup.setHideOnEscape(true);
        popup.setConsumeAutoHidingEvents(false);
        button.setOnAction(event -> {
            if (popup.isShowing()) { hide(); return; }
            if (input.isFocused() || input.getSelection().getLength()>0) remember.run();
            String original = input.getText();
            int start = original.equals(savedText[0]) ? Math.min(saved[0], saved[1]) : original.length();
            int end = original.equals(savedText[0]) ? Math.max(saved[0], saved[1]) : original.length();
            var body = new VBox(7);
            body.getStyleClass().add("emoji-panel");
            FontScale.style(body);
            Consumer<String> add = emoji -> {
                hide();
                if (input.isDisabled() || !original.equals(input.getText())) return;
                input.requestFocus();
                input.replaceText(Math.clamp(start,0,original.length()), Math.clamp(end,0,original.length()), emoji);
                input.positionCaret(start+emoji.length());
                recent.remove(emoji);
                recent.addFirst(emoji);
                if (recent.size()>6) recent.removeLast();
                remember.run();
            };
            if (!recent.isEmpty()) section(body,"Recent",recent,add);
            section(body,"Faces",SYMBOLS.subList(0,12),add);
            section(body,"Hearts",SYMBOLS.subList(12,18),add);
            section(body,"Favorites",SYMBOLS.subList(18,24),add);
            popup.getContent().setAll(body);
            var anchor = button.localToScreen(button.getBoundsInLocal());
            if (anchor == null) return;
            popup.setAnchorLocation(javafx.stage.PopupWindow.AnchorLocation.CONTENT_BOTTOM_LEFT);
            popup.show(button,anchor.getMinX(),anchor.getMinY()-8);
            body.lookup(".emoji-key").requestFocus();
        });
    }
    /** Hides the emoji popup. */
    void hide() { popup.hide(); }
    /** Closes the popup and clears recently used symbols. */
    void reset() { hide(); recent.clear(); }
    /** Adds a titled section of items to root and routes selections to pick. */
    private static void section(VBox root,String name,List<String> items,Consumer<String> pick) {
        var title = new Label(name);
        title.getStyleClass().add("emoji-label");
        var grid = new GridPane();
        for (int i=0;i<items.size();i++) grid.add(key(items.get(i),pick),i%6,i/6);
        root.getChildren().addAll(title,grid);
    }
    /** Creates a button that passes symbol to pick when clicked. */
    static Button key(String symbol,Consumer<String> pick) {
        var b = new Button("",icon(symbol,25));
        b.getStyleClass().add("emoji-key");
        var name = NAMES.get(SYMBOLS.indexOf(symbol));
        b.setAccessibleText(name);
        b.setTooltip(new Tooltip(name));
        b.setOnAction(e -> pick.accept(symbol));
        return b;
    }
    /** Rebuilds row from reaction counts and applies animation when requested. */
    static void reactions(FlowPane row,Map<String,Long> counts,boolean animate) {
        row.getChildren().clear();
        for (String symbol : REACTIONS) {
            long count = counts.getOrDefault(symbol,0L);
            if (count<=0) continue;
            var chip = new Label(Long.toString(count),icon(symbol,20));
            chip.getStyleClass().add("reaction");
            chip.setAlignment(Pos.CENTER);
            chip.setAccessibleText(NAMES.get(SYMBOLS.indexOf(symbol))+" "+count);
            row.getChildren().add(chip);
            if (animate) {
                var pulse = new ScaleTransition(Duration.millis(155),chip);
                pulse.setFromX(.78); pulse.setFromY(.78);
                pulse.setToX(1); pulse.setToY(1); pulse.play();
            }
        }
        row.setVisible(!row.getChildren().isEmpty());
        row.setManaged(row.isVisible());
    }

    /** Maps a grapheme cluster to a palette symbol unless text presentation was requested. */
    private static String paletteSymbol(String cluster) {
        if (cluster.indexOf('\uFE0E')>=0) return null;
        String normalized=cluster.replace("\uFE0F","");
        for (String symbol:SYMBOLS) if(symbol.replace("\uFE0F","").equals(normalized))return symbol;
        return null;
    }

    // Treat a grapheme as one unit. Never split skin tones, variation selectors, flags or ZWJ sequences.
    /** Renders body in plain or rich form depending on the available emoji artwork. */
    static void render(Label plain,TextFlow rich,String body) {
        rich.getChildren().clear();
        plain.setText(body);
        var match=CLUSTERS.matcher(body);
        int start=0, rendered=0;
        double size=body.codePointCount(0,body.length())<=3?28:18;
        while(match.find() && rendered<256) {
            String cluster=match.group(), symbol=paletteSymbol(cluster);
            ImageView image=symbol!=null?icon(symbol,size):EmojiArt.supports(cluster)?EmojiArt.icon(cluster,size):null;
            if(image==null) continue;
            if(match.start()>start)rich.getChildren().add(text(body.substring(start,match.start())));
            rich.getChildren().add(image);
            start=match.end(); rendered++;
        }
        boolean use=rendered>0;
        plain.setManaged(!use);plain.setVisible(!use);
        rich.setManaged(use);rich.setVisible(use);
        if(use) {
            rich.setAccessibleText(body);
            if(start<body.length())rich.getChildren().add(text(body.substring(start)));
        }
    }
    /** Creates a styled text node for a non-emoji segment. */
    private static Text text(String value) {
        var t = new Text(value);
        t.getStyleClass().add("leaf-text");
        return t;
    }
}
