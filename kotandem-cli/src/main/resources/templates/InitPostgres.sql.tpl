-- 001_init: initialize greetings schema and table for PostgreSQL.
BEGIN;
CREATE SCHEMA IF NOT EXISTS kotandem;
CREATE TABLE IF NOT EXISTS kotandem.greetings (
    id TEXT PRIMARY KEY,
    message TEXT NOT NULL
);
COMMIT;
