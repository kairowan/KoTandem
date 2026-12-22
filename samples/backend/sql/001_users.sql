-- Run explicitly in an isolated demo database. Never overwrite a user's existing profile.
BEGIN;
CREATE SCHEMA IF NOT EXISTS kotandem;
CREATE TABLE IF NOT EXISTS kotandem.users (
    id text PRIMARY KEY CHECK (char_length(id) BETWEEN 1 AND 64),
    username text NOT NULL CHECK (char_length(username) BETWEEN 1 AND 40),
    avatar text
);
INSERT INTO kotandem.users (id, username) VALUES ('10001', 'Ada')
ON CONFLICT (id) DO NOTHING;
COMMIT;
