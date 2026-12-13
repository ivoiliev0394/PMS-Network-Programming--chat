-- Bounded portrait data, independent of chat attachments. Existing migrations stay untouched.
ALTER TABLE user_profiles ADD COLUMN photo_data TEXT CHECK (char_length(photo_data) <= 32768);
ALTER TABLE chats ADD COLUMN photo_data TEXT CHECK (char_length(photo_data) <= 32768);

-- Scope durable local retries to the authenticated database account, not a mutable username/host.
ALTER TABLE users ADD COLUMN retry_scope UUID NOT NULL DEFAULT gen_random_uuid() UNIQUE;
