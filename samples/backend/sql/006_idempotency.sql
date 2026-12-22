-- Apply after 005_user_update_partitions.sql. Successful write responses are retained for 24 hours.
BEGIN;
CREATE TABLE IF NOT EXISTS kotandem.idempotency_keys (
    procedure text NOT NULL CHECK (char_length(procedure) BETWEEN 1 AND 128),
    principal text NOT NULL,
    idempotency_key text NOT NULL CHECK (char_length(idempotency_key) BETWEEN 1 AND 128),
    request_body text NOT NULL,
    response_body text NOT NULL,
    expires_at timestamptz NOT NULL,
    PRIMARY KEY (procedure, principal, idempotency_key)
);
CREATE INDEX IF NOT EXISTS idempotency_keys_expiry ON kotandem.idempotency_keys(expires_at);
COMMIT;
