-- Durable receipt of one logical group creation. The group may be deleted later;
-- retain its original ID, not its name/content, so replay cannot recreate it.
CREATE TABLE group_create_requests (
    user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    operation_id uuid NOT NULL,
    request_hash varchar(64) NOT NULL CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    chat_id bigint NOT NULL CHECK (chat_id > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, operation_id)
);
