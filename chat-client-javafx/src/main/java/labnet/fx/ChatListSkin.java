package labnet.fx;

import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.skin.ListViewSkin;
import labnet.fx.model.ChatLine;

/** Uses the public JavaFX skin API; no reflective access or fixed-height messages. */
final class ChatListSkin extends ListViewSkin<ChatLine> {
    /** Attaches the chat skin to the supplied message list. */
    ChatListSkin(ListView<ChatLine> list) { super(list); }

    /** Checks whether the viewport is at or near the bottom of the list. */
    boolean atEnd() {
        return getVirtualFlow().getPosition() >= .995 || getVirtualFlow().getLastVisibleCell() == null;
    }

    /** Moves the virtualized viewport to the last message. */
    void toEnd() {
        var flow = getVirtualFlow();
        flow.setPosition(1);
        flow.requestLayout();
        flow.layout();
    }

    // Package-visible for the layout regression tests.
    /** Returns the first visible message cell for viewport tracking. */
    ListCell<ChatLine> firstVisible() { return getVirtualFlow().getFirstVisibleCell(); }
    /** Returns the last visible message cell for viewport tracking. */
    ListCell<ChatLine> lastVisible() { return getVirtualFlow().getLastVisibleCell(); }
}
