-- Step 4, part 2: the other 16 tables of NEP §6. The server does not use them yet; the later steps
-- (presence, contacts, groups, receipts, files, notifications, calls) build on this schema.
-- Needs PostgreSQL 15 or newer (ON DELETE SET NULL with a column list).

CREATE DOMAIN notification_type AS VARCHAR(24) CHECK (VALUE IN (
    'CONTACT_ONLINE', 'CONTACT_OFFLINE', 'MESSAGE', 'VOICE_MESSAGE', 'FILE', 'MENTION',
    'CONTACT_REQUEST', 'CALL_INVITE', 'GROUP_CHANGE'));

-- Current state per user (NEP 4.1.3).
CREATE TABLE user_presence (
    user_id      BIGINT PRIMARY KEY REFERENCES users (id) ON DELETE CASCADE,
    state        VARCHAR(16) NOT NULL DEFAULT 'OFFLINE',
    manual       BOOLEAN     NOT NULL DEFAULT FALSE,   -- set by the user, not by the inactivity detector
    last_seen_at TIMESTAMPTZ,
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT user_presence_state CHECK (state IN ('ONLINE', 'AWAY', 'BUSY', 'DO_NOT_DISTURB', 'OFFLINE', 'INVISIBLE'))
);

-- Personal status messages (NEP 4.1.4); at most one current message per user.
CREATE TABLE user_status_messages (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id    BIGINT       NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    text       VARCHAR(140) NOT NULL,
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    expires_at TIMESTAMPTZ,
    cleared_at TIMESTAMPTZ,
    CONSTRAINT user_status_messages_text CHECK (length(btrim(text)) > 0),
    CONSTRAINT user_status_messages_expiry CHECK (expires_at IS NULL OR expires_at > created_at)
);
CREATE UNIQUE INDEX user_status_messages_current ON user_status_messages (user_id) WHERE cleared_at IS NULL;

-- Personal contact categories such as "Приятели" or "Служебни" (NEP 4.1.7).
CREATE TABLE contact_categories (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    owner_id   BIGINT      NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    name       VARCHAR(50) NOT NULL,
    sort_order INT         NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT contact_categories_name CHECK (length(btrim(name)) > 0),
    CONSTRAINT contact_categories_owner_name_key UNIQUE (owner_id, name),
    CONSTRAINT contact_categories_id_owner_key UNIQUE (id, owner_id)
);

-- Contacts and requests (NEP 4.1.6): one row per direction; a private chat needs ACCEPTED on both sides.
CREATE TABLE contacts (
    owner_id     BIGINT      NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    contact_id   BIGINT      NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    status       VARCHAR(10) NOT NULL,
    requested_by BIGINT      NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    category_id  BIGINT,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    responded_at TIMESTAMPTZ,
    PRIMARY KEY (owner_id, contact_id),
    CONSTRAINT contacts_status CHECK (status IN ('PENDING', 'ACCEPTED', 'DECLINED')),
    CONSTRAINT contacts_not_self CHECK (owner_id <> contact_id),
    CONSTRAINT contacts_requester CHECK (requested_by IN (owner_id, contact_id)),
    -- the category must belong to the same owner; deleting it only clears category_id
    CONSTRAINT contacts_category_fk FOREIGN KEY (category_id, owner_id)
        REFERENCES contact_categories (id, owner_id) ON DELETE SET NULL (category_id)
);
CREATE INDEX contacts_contact ON contacts (contact_id);
CREATE INDEX contacts_category ON contacts (category_id) WHERE category_id IS NOT NULL;

-- Blocked users (NEP 4.1.8).
CREATE TABLE contact_blocks (
    blocker_id BIGINT      NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    blocked_id BIGINT      NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (blocker_id, blocked_id),
    CONSTRAINT contact_blocks_not_self CHECK (blocker_id <> blocked_id)
);
CREATE INDEX contact_blocks_blocked ON contact_blocks (blocked_id);

-- @username mentions (NEP 4.1.12).
CREATE TABLE message_mentions (
    message_id BIGINT NOT NULL REFERENCES messages (id) ON DELETE CASCADE,
    user_id    BIGINT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    PRIMARY KEY (message_id, user_id)
);
CREATE INDEX message_mentions_user ON message_mentions (user_id);

-- Quotes (NEP 4.1.13): one or more quoted messages, kept as an excerpt if the original is deleted.
CREATE TABLE message_quotes (
    message_id        BIGINT   NOT NULL REFERENCES messages (id) ON DELETE CASCADE,
    position          SMALLINT NOT NULL,
    quoted_message_id BIGINT REFERENCES messages (id) ON DELETE SET NULL,
    quoted_excerpt    VARCHAR(500),
    PRIMARY KEY (message_id, position),
    CONSTRAINT message_quotes_position CHECK (position >= 0),
    CONSTRAINT message_quotes_not_self CHECK (quoted_message_id IS NULL OR quoted_message_id <> message_id)
);
CREATE INDEX message_quotes_quoted ON message_quotes (quoted_message_id);

-- Forwards (NEP 4.1.14): the forwarded copy is a new message in the target chat.
CREATE TABLE message_forwards (
    message_id          BIGINT PRIMARY KEY REFERENCES messages (id) ON DELETE CASCADE,
    original_message_id BIGINT REFERENCES messages (id) ON DELETE SET NULL,
    original_sender_id  BIGINT REFERENCES users (id) ON DELETE SET NULL,
    forwarded_by        BIGINT      NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    forwarded_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT message_forwards_not_self CHECK (original_message_id IS NULL OR original_message_id <> message_id)
);
CREATE INDEX message_forwards_original ON message_forwards (original_message_id);

-- Delivery and read per recipient (NEP 4.1.16, 4.1.17).
CREATE TABLE message_receipts (
    message_id   BIGINT NOT NULL REFERENCES messages (id) ON DELETE CASCADE,
    user_id      BIGINT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    delivered_at TIMESTAMPTZ,
    read_at      TIMESTAMPTZ,
    PRIMARY KEY (message_id, user_id),
    CONSTRAINT message_receipts_order CHECK (read_at IS NULL OR (delivered_at IS NOT NULL AND read_at >= delivered_at))
);
CREATE INDEX message_receipts_unread ON message_receipts (user_id) WHERE read_at IS NULL;

-- File metadata (NEP 4.1.18); the bytes are stored as files on the server.
CREATE TABLE attachments (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    message_id   BIGINT REFERENCES messages (id) ON DELETE CASCADE,   -- NULL while the upload runs
    uploader_id  BIGINT       NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    file_name    VARCHAR(255) NOT NULL,
    content_type VARCHAR(127) NOT NULL,
    size_bytes   BIGINT       NOT NULL,
    sha256       CHAR(64)     NOT NULL,
    storage_path VARCHAR(255) NOT NULL,
    status       VARCHAR(10)  NOT NULL DEFAULT 'UPLOADING',
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT attachments_file_name CHECK (length(file_name) > 0),
    CONSTRAINT attachments_size CHECK (size_bytes BETWEEN 0 AND 104857600),   -- at most 100 MiB
    CONSTRAINT attachments_sha256 CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    CONSTRAINT attachments_status CHECK (status IN ('UPLOADING', 'READY', 'FAILED', 'DELETED')),
    CONSTRAINT attachments_storage_path_key UNIQUE (storage_path)
);
CREATE INDEX attachments_message ON attachments (message_id);

-- Voice messages (NEP 4.1.15): the audio is an attachment, these are its voice-specific details.
CREATE TABLE voice_messages (
    message_id    BIGINT PRIMARY KEY REFERENCES messages (id) ON DELETE CASCADE,
    attachment_id BIGINT      NOT NULL REFERENCES attachments (id) ON DELETE CASCADE,
    duration_ms   INT         NOT NULL,
    codec         VARCHAR(32) NOT NULL,
    sample_rate   INT         NOT NULL,
    CONSTRAINT voice_messages_attachment_key UNIQUE (attachment_id),
    CONSTRAINT voice_messages_duration CHECK (duration_ms BETWEEN 1 AND 900000),   -- up to 15 minutes
    CONSTRAINT voice_messages_sample_rate CHECK (sample_rate BETWEEN 8000 AND 192000)
);

-- Per-member chat settings and muting (NEP 4.1.21); muted_until = 'infinity' mutes without a limit.
CREATE TABLE chat_settings (
    chat_id     BIGINT      NOT NULL,
    user_id     BIGINT      NOT NULL,
    muted_until TIMESTAMPTZ,
    archived    BOOLEAN     NOT NULL DEFAULT FALSE,
    pinned      BOOLEAN     NOT NULL DEFAULT FALSE,
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (chat_id, user_id),
    CONSTRAINT chat_settings_member_fk FOREIGN KEY (chat_id, user_id)
        REFERENCES chat_members (chat_id, user_id) ON DELETE CASCADE
);

-- Notifications (NEP 4.1.20).
CREATE TABLE notifications (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id    BIGINT            NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    type       notification_type NOT NULL,
    chat_id    BIGINT REFERENCES chats (id) ON DELETE CASCADE,
    message_id BIGINT REFERENCES messages (id) ON DELETE CASCADE,
    actor_id   BIGINT REFERENCES users (id) ON DELETE SET NULL,
    payload    JSONB,
    created_at TIMESTAMPTZ       NOT NULL DEFAULT now(),
    read_at    TIMESTAMPTZ
);
CREATE INDEX notifications_unread ON notifications (user_id, id DESC) WHERE read_at IS NULL;

-- Notification settings per account and type (NEP 4.1.20).
CREATE TABLE notification_settings (
    user_id BIGINT            NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    type    notification_type NOT NULL,
    enabled BOOLEAN           NOT NULL DEFAULT TRUE,
    sound   BOOLEAN           NOT NULL DEFAULT TRUE,
    visual  BOOLEAN           NOT NULL DEFAULT TRUE,
    PRIMARY KEY (user_id, type)
);

-- Individual and group audio/video calls (NEP: calls; media goes over UDP).
CREATE TABLE calls (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    chat_id      BIGINT      NOT NULL REFERENCES chats (id) ON DELETE CASCADE,
    initiator_id BIGINT      NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    media        VARCHAR(8)  NOT NULL,
    status       VARCHAR(10) NOT NULL DEFAULT 'RINGING',
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    started_at   TIMESTAMPTZ,
    ended_at     TIMESTAMPTZ,
    CONSTRAINT calls_media CHECK (media IN ('AUDIO', 'VIDEO')),
    CONSTRAINT calls_status CHECK (status IN ('RINGING', 'ACTIVE', 'ENDED', 'MISSED', 'DECLINED', 'FAILED')),
    CONSTRAINT calls_started CHECK (started_at IS NULL OR started_at >= created_at),
    CONSTRAINT calls_ended CHECK (ended_at IS NULL OR ended_at >= created_at)
);
CREATE INDEX calls_chat ON calls (chat_id, created_at DESC);

CREATE TABLE call_participants (
    call_id   UUID        NOT NULL REFERENCES calls (id) ON DELETE CASCADE,
    user_id   BIGINT      NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    role      VARCHAR(10) NOT NULL DEFAULT 'INVITEE',
    status    VARCHAR(10) NOT NULL DEFAULT 'INVITED',
    joined_at TIMESTAMPTZ,
    left_at   TIMESTAMPTZ,
    PRIMARY KEY (call_id, user_id),
    CONSTRAINT call_participants_role CHECK (role IN ('INITIATOR', 'INVITEE')),
    CONSTRAINT call_participants_status CHECK (status IN ('INVITED', 'JOINED', 'LEFT', 'DECLINED', 'MISSED')),
    CONSTRAINT call_participants_times CHECK (left_at IS NULL OR (joined_at IS NOT NULL AND left_at >= joined_at))
);
CREATE INDEX call_participants_user ON call_participants (user_id);
