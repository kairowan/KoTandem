-- 001_init: initialize greetings table for MySQL.
BEGIN;
CREATE TABLE IF NOT EXISTS greetings (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    message VARCHAR(160) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
COMMIT;
