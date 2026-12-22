-- Transactional outbox for reliable at-least-once event delivery.
BEGIN;
CREATE TABLE IF NOT EXISTS kotandem.outbox_messages (
    id text PRIMARY KEY CHECK (char_length(id) BETWEEN 1 AND 128),
    topic text NOT NULL CHECK (char_length(topic) BETWEEN 1 AND 128),
    payload text NOT NULL,
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    available_at timestamptz NOT NULL DEFAULT now(),
    leased_until timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    dead_lettered_at timestamptz
);
CREATE INDEX IF NOT EXISTS outbox_messages_due
    ON kotandem.outbox_messages (available_at, id)
    WHERE dead_lettered_at IS NULL AND leased_until IS NULL;
COMMIT;
