BEGIN;
CREATE TABLE IF NOT EXISTS users (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    username VARCHAR(40) NOT NULL CHECK (char_length(username) BETWEEN 1 AND 40),
    avatar TEXT,
    revision BIGINT NOT NULL DEFAULT 0,
    generation VARCHAR(36) NOT NULL DEFAULT (UUID())
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
INSERT INTO users (id, username) VALUES ('10001', 'Ada') ON DUPLICATE KEY UPDATE id = id;

CREATE TABLE IF NOT EXISTS user_updates (
    user_id VARCHAR(64) NOT NULL,
    revision BIGINT NOT NULL,
    username VARCHAR(40) NOT NULL,
    avatar TEXT,
    PRIMARY KEY (user_id, revision),
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS accounts (
    user_id VARCHAR(64) NOT NULL PRIMARY KEY,
    login VARCHAR(32) NOT NULL UNIQUE,
    password_hash TEXT NOT NULL,
    role VARCHAR(8) NOT NULL DEFAULT 'user' CHECK (role IN ('user','admin')),
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE IF NOT EXISTS sessions (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id VARCHAR(64) NOT NULL,
    access_hash VARCHAR(64) NOT NULL UNIQUE CHECK (length(access_hash) = 64),
    refresh_hash VARCHAR(64) NOT NULL UNIQUE CHECK (length(refresh_hash) = 64),
    access_until BIGINT NOT NULL,
    refresh_until BIGINT NOT NULL,
    FOREIGN KEY (user_id) REFERENCES accounts(user_id) ON DELETE CASCADE,
    INDEX sessions_user_id (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE IF NOT EXISTS used_refresh (
    digest VARCHAR(64) NOT NULL PRIMARY KEY CHECK (length(digest) = 64),
    session_id BIGINT NOT NULL,
    FOREIGN KEY (session_id) REFERENCES sessions(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS idempotency_keys (
    scope_key VARCHAR(512) NOT NULL PRIMARY KEY,
    request_body MEDIUMTEXT NOT NULL,
    response_body MEDIUMTEXT NOT NULL,
    expires_at BIGINT NOT NULL,
    INDEX idempotency_expiry (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
COMMIT;
