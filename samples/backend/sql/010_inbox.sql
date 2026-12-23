-- Keep a durable receipt per consumer and message, without copying the payload.
BEGIN;
CREATE TABLE IF NOT EXISTS kotandem.inbox_messages (
    consumer text NOT NULL CHECK (char_length(consumer) BETWEEN 1 AND 128),
    message_id text NOT NULL CHECK (char_length(message_id) BETWEEN 1 AND 128),
    processed_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer, message_id)
);
CREATE INDEX IF NOT EXISTS outbox_messages_topic_due
    ON kotandem.outbox_messages (topic, available_at, id)
    WHERE dead_lettered_at IS NULL;
COMMIT;
