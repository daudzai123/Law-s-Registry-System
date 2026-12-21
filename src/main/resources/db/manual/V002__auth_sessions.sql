BEGIN;

CREATE SCHEMA IF NOT EXISTS lawmis_auth;

CREATE TABLE IF NOT EXISTS lawmis_auth.session (
    id uuid PRIMARY KEY,
    -- Session data is intentionally excluded from business backups.
    user_id bigint NOT NULL,
    expires_at timestamptz NOT NULL,
    revoked_at timestamptz
);
CREATE INDEX IF NOT EXISTS lawmis_auth_session_user_idx ON lawmis_auth.session(user_id);
CREATE INDEX IF NOT EXISTS lawmis_auth_session_expiry_idx ON lawmis_auth.session(expires_at);

CREATE TABLE IF NOT EXISTS lawmis_auth.refresh (
    token_hash varchar(64) PRIMARY KEY,
    session_id uuid NOT NULL REFERENCES lawmis_auth.session(id) ON DELETE CASCADE,
    used_at timestamptz
);
CREATE INDEX IF NOT EXISTS lawmis_auth_refresh_session_idx ON lawmis_auth.refresh(session_id);
CREATE UNIQUE INDEX IF NOT EXISTS lawmis_auth_refresh_current_idx
    ON lawmis_auth.refresh(session_id) WHERE used_at IS NULL;

CREATE TABLE IF NOT EXISTS lawmis_auth.reset (
    token_hash varchar(64) PRIMARY KEY,
    session_id uuid NOT NULL REFERENCES lawmis_auth.session(id) ON DELETE CASCADE,
    user_id bigint NOT NULL,
    expires_at timestamptz NOT NULL
);
CREATE INDEX IF NOT EXISTS lawmis_auth_reset_user_idx ON lawmis_auth.reset(user_id);
CREATE INDEX IF NOT EXISTS lawmis_auth_reset_session_idx ON lawmis_auth.reset(session_id);
CREATE INDEX IF NOT EXISTS lawmis_auth_reset_expiry_idx ON lawmis_auth.reset(expires_at);

COMMIT;
