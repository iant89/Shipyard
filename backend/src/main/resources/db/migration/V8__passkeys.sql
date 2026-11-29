-- WebAuthn credentials are public keys; the private keys remain with the user's authenticator.
CREATE TABLE passkey_credentials (
    id              TEXT PRIMARY KEY,
    user_id         TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    credential_id   TEXT NOT NULL UNIQUE,
    user_handle     TEXT NOT NULL,
    public_key_cose TEXT NOT NULL,
    signature_count INTEGER NOT NULL DEFAULT 0,
    name            TEXT NOT NULL,
    created_at      TEXT NOT NULL,
    last_used_at    TEXT
);
CREATE INDEX idx_passkey_credentials_user ON passkey_credentials(user_id);

-- Ceremony requests are short-lived and consumed before verification, even when verification fails.
CREATE TABLE passkey_challenges (
    id          TEXT PRIMARY KEY,
    ceremony    TEXT NOT NULL,
    username    TEXT,
    request_json TEXT NOT NULL,
    expires_at  INTEGER NOT NULL,
    created_at  TEXT NOT NULL
);
CREATE INDEX idx_passkey_challenges_expiry ON passkey_challenges(expires_at);
