-- Step 11: only a SHA-256 digest of a random 256-bit bearer token is stored.
CREATE TABLE session_resume_tokens (
    user_id BIGINT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    token_hash BYTEA NOT NULL CHECK (octet_length(token_hash)=32),
    expires_at TIMESTAMPTZ NOT NULL
);
