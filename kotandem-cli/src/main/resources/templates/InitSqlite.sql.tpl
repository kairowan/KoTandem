-- 001_init: initialize greetings table for SQLite.
BEGIN;
CREATE TABLE IF NOT EXISTS greetings (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    message VARCHAR(160) NOT NULL
);
COMMIT;
