-- Per-member history cutoff; never deletes another member's messages.
ALTER TABLE chat_settings ADD COLUMN cleared_through_id BIGINT NOT NULL DEFAULT 0 CHECK (cleared_through_id >= 0);
CREATE TABLE message_hidden (
    user_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    message_id BIGINT NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
    hidden_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, message_id)
);
