package labnet.protocol;

import java.util.List;

/**
 * One page of history, oldest message first. {@code hasMore} means older messages exist: ask again with
 * {@code beforeMessageId} = the id of the first message of this page.
 */
public record HistoryPage(List<ChatMessage> messages, boolean hasMore) {
    public HistoryPage {
        messages = List.copyOf(messages);
    }
}
