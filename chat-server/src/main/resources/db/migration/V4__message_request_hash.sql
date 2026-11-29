-- Fingerprint of the original logical request. Legacy messages have no client UUID or fingerprint.
ALTER TABLE messages ADD COLUMN request_hash CHAR(64);
ALTER TABLE messages ADD CONSTRAINT messages_request_hash_format CHECK (
    request_hash IS NULL OR (client_message_id IS NOT NULL AND request_hash ~ '^[0-9a-f]{64}$')
);
