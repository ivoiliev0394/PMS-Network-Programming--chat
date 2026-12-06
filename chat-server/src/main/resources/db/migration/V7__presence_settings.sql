-- Step 10: presence, status messages, notifications and settings (NEP 4.1.3, 4.1.4, 4.1.20, 4.1.21).
-- user_presence.state is what others see (OFFLINE without a live session); preferred_state is the state the
-- user chose last, restored at the next sign-in. "manual" stays as in V2: false while the state was set by the
-- inactivity detector (automatic AWAY).
ALTER TABLE user_presence ADD COLUMN preferred_state VARCHAR(16) NOT NULL DEFAULT 'ONLINE';
ALTER TABLE user_presence ADD CONSTRAINT user_presence_preferred
    CHECK (preferred_state IN ('ONLINE', 'AWAY', 'BUSY', 'DO_NOT_DISTURB', 'INVISIBLE'));

-- Account settings; the alerts per notification type stay in notification_settings (V2).
CREATE TABLE user_settings (
    user_id            BIGINT PRIMARY KEY REFERENCES users (id) ON DELETE CASCADE,
    away_after_minutes SMALLINT    NOT NULL DEFAULT 10,     -- automatic AWAY; 0 = never
    show_preview       BOOLEAN     NOT NULL DEFAULT TRUE,   -- message text in pop-up notifications
    quiet_from         TIME,                                -- daily quiet hours in the client's local time;
    quiet_to           TIME,                                -- both NULL = no quiet hours
    font_size          SMALLINT    NOT NULL DEFAULT 13,     -- pixels, main window
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT user_settings_away CHECK (away_after_minutes BETWEEN 0 AND 240),
    CONSTRAINT user_settings_font CHECK (font_size BETWEEN 11 AND 20),
    CONSTRAINT user_settings_quiet CHECK ((quiet_from IS NULL) = (quiet_to IS NULL)
        AND (quiet_from IS NULL OR quiet_from <> quiet_to))
);

-- The notification list: one user's newest notifications, read or not (notifications_unread covers unread only).
CREATE INDEX notifications_user ON notifications (user_id, id DESC);
-- Expiring status messages, found by the server's sweep.
CREATE INDEX user_status_messages_expiry ON user_status_messages (expires_at)
    WHERE cleared_at IS NULL AND expires_at IS NOT NULL;
