-- A password-authenticated device gets its own random bearer token digest.
ALTER TABLE session_resume_tokens DROP CONSTRAINT session_resume_tokens_pkey;
ALTER TABLE session_resume_tokens ADD PRIMARY KEY(user_id,token_hash);
CREATE INDEX session_resume_tokens_expiry ON session_resume_tokens(expires_at);
