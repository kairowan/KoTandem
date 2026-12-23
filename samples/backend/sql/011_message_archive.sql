-- Retain original delivery metadata, including dead-letter payloads, under the same database permissions.
BEGIN;
CREATE TABLE IF NOT EXISTS kotandem.outbox_archive (
    id text PRIMARY KEY,
    topic text NOT NULL,
    payload text NOT NULL,
    attempts integer NOT NULL,
    version bigint NOT NULL,
    created_at timestamptz NOT NULL,
    dead_lettered_at timestamptz NOT NULL,
    archived_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS kotandem.inbox_archive (
    consumer text NOT NULL,
    message_id text NOT NULL,
    processed_at timestamptz NOT NULL,
    archived_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer, message_id)
);
CREATE INDEX IF NOT EXISTS inbox_processed ON kotandem.inbox_messages (consumer, processed_at);
CREATE INDEX IF NOT EXISTS outbox_dead ON kotandem.outbox_messages (topic, dead_lettered_at)
    WHERE dead_lettered_at IS NOT NULL;
COMMIT;
