-- Step 4, part 1: the six core tables of NEP §6 (Users, UserProfiles, Sessions, Chats, ChatMembers, Messages).
-- Usernames follow the LabNet protocol: [A-Za-z0-9_-]{1,24}; "server" is reserved for console messages.

CREATE TABLE users (
    id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    username      VARCHAR(24)  NOT NULL,
    password_hash VARCHAR(255),                       -- NULL until Step 5 (registration and passwords)
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    disabled_at   TIMESTAMPTZ,
    CONSTRAINT users_username_key UNIQUE (username),
    CONSTRAINT users_username_format CHECK (username ~ '^[A-Za-z0-9_-]{1,24}$' AND username <> 'server')
);

CREATE TABLE user_profiles (
    user_id            BIGINT PRIMARY KEY REFERENCES users (id) ON DELETE CASCADE,
    first_name         VARCHAR(64),
    last_name          VARCHAR(64),
    email              VARCHAR(254),
    birth_date         DATE,
    about              VARCHAR(500),
    avatar_path        VARCHAR(255),                  -- the picture is a file on the server (Step 9)
    profile_visibility VARCHAR(10) NOT NULL DEFAULT 'CONTACTS',
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT user_profiles_visibility CHECK (profile_visibility IN ('EVERYONE', 'CONTACTS', 'NOBODY')),
    CONSTRAINT user_profiles_email_format CHECK (email IS NULL OR email LIKE '_%@_%')
);
CREATE UNIQUE INDEX user_profiles_email_key ON user_profiles (lower(email)) WHERE email IS NOT NULL;

-- One row per authenticated connection; ended_at stays NULL while the connection is open.
CREATE TABLE sessions (
    id             UUID PRIMARY KEY,
    user_id        BIGINT      NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    remote_address VARCHAR(64),
    transport      VARCHAR(8)  NOT NULL,
    started_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    ended_at       TIMESTAMPTZ,
    end_reason     VARCHAR(32),
    CONSTRAINT sessions_transport CHECK (transport IN ('NIO', 'THREAD', 'POOL')),
    CONSTRAINT sessions_end_after_start CHECK (ended_at IS NULL OR ended_at >= started_at),
    CONSTRAINT sessions_end_reason CHECK ((ended_at IS NULL) = (end_reason IS NULL))
);
CREATE INDEX sessions_user_open ON sessions (user_id) WHERE ended_at IS NULL;

-- A private chat stores its two users ordered (private_low <= private_high), so each pair has one chat.
CREATE TABLE chats (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    type         VARCHAR(8)  NOT NULL,
    title        VARCHAR(100),
    description  VARCHAR(500),
    photo_path   VARCHAR(255),
    system_key   VARCHAR(32),                         -- 'general' marks the group of the protocol-1 BROADCAST
    private_low  BIGINT REFERENCES users (id) ON DELETE CASCADE,
    private_high BIGINT REFERENCES users (id) ON DELETE CASCADE,
    created_by   BIGINT REFERENCES users (id) ON DELETE SET NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chats_type CHECK (type IN ('PRIVATE', 'GROUP')),
    CONSTRAINT chats_system_key UNIQUE (system_key),
    CONSTRAINT chats_private_pair_key UNIQUE (private_low, private_high),
    CONSTRAINT chats_shape CHECK (
        (type = 'PRIVATE' AND private_low IS NOT NULL AND private_high IS NOT NULL
             AND private_low <= private_high AND title IS NULL AND system_key IS NULL)
        OR (type = 'GROUP' AND private_low IS NULL AND private_high IS NULL AND title IS NOT NULL))
);

CREATE TABLE chat_members (
    chat_id   BIGINT      NOT NULL REFERENCES chats (id) ON DELETE CASCADE,
    user_id   BIGINT      NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    role      VARCHAR(8)  NOT NULL DEFAULT 'MEMBER',
    joined_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (chat_id, user_id),
    CONSTRAINT chat_members_role CHECK (role IN ('OWNER', 'ADMIN', 'MEMBER'))
);
CREATE INDEX chat_members_user ON chat_members (user_id);

-- The server assigns id and created_at. client_message_id prepares idempotent resend (Step 8):
-- the same sender cannot store the same client id twice.
CREATE TABLE messages (
    id                BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    chat_id           BIGINT      NOT NULL REFERENCES chats (id) ON DELETE CASCADE,
    sender_id         BIGINT REFERENCES users (id),
    kind              VARCHAR(8)  NOT NULL DEFAULT 'TEXT',
    content           TEXT        NOT NULL,
    client_message_id UUID,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    edited_at         TIMESTAMPTZ,
    deleted_at        TIMESTAMPTZ,
    CONSTRAINT messages_kind CHECK (kind IN ('TEXT', 'FILE', 'VOICE', 'SYSTEM')),
    CONSTRAINT messages_system_sender CHECK ((sender_id IS NULL) = (kind = 'SYSTEM')),
    CONSTRAINT messages_content_size CHECK (octet_length(content) BETWEEN 1 AND 4096),
    CONSTRAINT messages_client_id_key UNIQUE (sender_id, client_message_id)
);
CREATE INDEX messages_chat_page ON messages (chat_id, id DESC);

INSERT INTO chats (type, title, description, system_key)
VALUES ('GROUP', 'Обща група', 'Общият чат на сървъра: BROADCAST и съобщенията от конзолата', 'general');
