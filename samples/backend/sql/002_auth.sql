-- Apply after 001_users.sql. Application registration never grants administrative roles.
BEGIN;
CREATE TABLE IF NOT EXISTS kotandem.accounts (
    user_id text PRIMARY KEY REFERENCES kotandem.users(id) ON DELETE CASCADE DEFERRABLE INITIALLY DEFERRED,
    login text NOT NULL UNIQUE CHECK (login ~ '^[a-z][a-z0-9_]{2,31}$'),
    password_hash text NOT NULL,
    role text NOT NULL DEFAULT 'user' CHECK (role IN ('user', 'admin'))
);
CREATE TABLE IF NOT EXISTS kotandem.sessions (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id text NOT NULL REFERENCES kotandem.accounts(user_id) ON DELETE CASCADE,
    access_hash text NOT NULL UNIQUE CHECK (length(access_hash) = 64),
    refresh_hash text NOT NULL UNIQUE CHECK (length(refresh_hash) = 64),
    access_until timestamptz NOT NULL DEFAULT (now() + interval '15 minutes'),
    refresh_until timestamptz NOT NULL DEFAULT (now() + interval '168 hours')
);
CREATE INDEX IF NOT EXISTS sessions_user_id ON kotandem.sessions(user_id);
CREATE TABLE IF NOT EXISTS kotandem.used_refresh (
    digest text PRIMARY KEY CHECK (length(digest) = 64),
    session_id bigint NOT NULL REFERENCES kotandem.sessions(id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS used_refresh_session ON kotandem.used_refresh(session_id);
COMMIT;
