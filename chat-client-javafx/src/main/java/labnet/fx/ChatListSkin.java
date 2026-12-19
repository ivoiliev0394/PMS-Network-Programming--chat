package labnet.fx;

import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.skin.ListViewSkin;
import labnet.fx.model.ChatLine;

/** Uses the public JavaFX skin API; no reflective access or fixed-height messages. */
final class ChatListSkin extends ListViewSkin<ChatLine> {
    ChatListSkin(ListView<ChatLine> list) { super(list); }

    boolean atEnd() {
        return getVirtualFlow().getPosition() >= .995 || getVirtualFlow().getLastVisibleCell() == null;
    }

    void toEnd() {
        var flow = getVirtualFlow();
        flow.setPosition(1);
        flow.requestLayout();
        flow.layout();
    }

    // Package-visible for the layout regression tests.
    ListCell<ChatLine> firstVisible() { return getVirtualFlow().getFirstVisibleCell(); }
    ListCell<ChatLine> lastVisible() { return getVirtualFlow().getLastVisibleCell(); }
}
