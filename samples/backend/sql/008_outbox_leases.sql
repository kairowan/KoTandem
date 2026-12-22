-- Fence outbox leases: each claim or renewal mints a new lease_id and advances version.
BEGIN;
ALTER TABLE kotandem.outbox_messages
    ADD COLUMN IF NOT EXISTS lease_id text CHECK (lease_id IS NULL OR char_length(lease_id) BETWEEN 1 AND 64),
    ADD COLUMN IF NOT EXISTS version bigint NOT NULL DEFAULT 0 CHECK (version >= 0);
DROP INDEX IF EXISTS kotandem.outbox_messages_due;
CREATE INDEX IF NOT EXISTS outbox_messages_due
    ON kotandem.outbox_messages (available_at, id)
    WHERE dead_lettered_at IS NULL;
COMMIT;
