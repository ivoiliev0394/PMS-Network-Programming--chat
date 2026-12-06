-- Step 9: files and voice messages. The tables attachments and voice_messages come from V2.

-- A FILE or VOICE message points to its stored file. Forwarding creates a new message that points to the
-- same attachment, so one file on disk can belong to several messages and is never copied.
ALTER TABLE messages ADD COLUMN attachment_id BIGINT REFERENCES attachments (id);
ALTER TABLE messages ADD CONSTRAINT messages_attachment_kind
    CHECK ((attachment_id IS NOT NULL) = (kind IN ('FILE', 'VOICE')));
CREATE INDEX messages_attachment ON messages (attachment_id) WHERE attachment_id IS NOT NULL;

-- The server reads the voice details from the WAV header when the upload finishes, before the message
-- exists. So a voice row belongs to its attachment, and message_id (the first message) is set on sending,
-- like attachments.message_id.
ALTER TABLE voice_messages DROP CONSTRAINT voice_messages_pkey;
ALTER TABLE voice_messages DROP CONSTRAINT voice_messages_attachment_key;
ALTER TABLE voice_messages ALTER COLUMN message_id DROP NOT NULL;
ALTER TABLE voice_messages ADD PRIMARY KEY (attachment_id);
ALTER TABLE voice_messages ADD CONSTRAINT voice_messages_message_key UNIQUE (message_id);

-- Unfinished uploads are found at start-up and by the cleanup task.
CREATE INDEX attachments_status ON attachments (status) WHERE status IN ('UPLOADING', 'READY');
