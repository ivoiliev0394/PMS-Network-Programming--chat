-- Level III: edits, reactions and one pinned message per chat. No rewrites of existing message ids.
ALTER TABLE messages ADD COLUMN revision BIGINT NOT NULL DEFAULT 0 CHECK (revision >= 0);
ALTER TABLE messages ADD COLUMN pinned_at TIMESTAMPTZ;
CREATE UNIQUE INDEX messages_one_live_pin ON messages(chat_id) WHERE pinned_at IS NOT NULL AND deleted_at IS NULL;
CREATE TABLE message_reactions (
    message_id BIGINT NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
    user_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    emoji TEXT NOT NULL CHECK (emoji IN ('👍','❤️','😂','😮','😢','🎉')),
    PRIMARY KEY (message_id,user_id,emoji)
);
