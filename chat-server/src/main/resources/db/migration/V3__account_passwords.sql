-- Existing demo accounts retain NULL; they cannot authenticate in real mode until explicitly enrolled.
ALTER TABLE users ADD CONSTRAINT users_password_hash_format CHECK (
    password_hash IS NULL OR password_hash ~ '^pbkdf2-sha256\$[0-9]+\$[A-Za-z0-9+/=]+\$[A-Za-z0-9+/=]+$'
);
