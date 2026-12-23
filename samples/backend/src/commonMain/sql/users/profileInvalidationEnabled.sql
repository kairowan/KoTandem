-- name: profileInvalidationEnabled :one
-- columns: enabled:Boolean
SELECT (
    (SELECT count(*) FROM information_schema.columns
     WHERE table_schema = 'kotandem' AND table_name = 'outbox_messages'
       AND column_name IN ('id', 'topic', 'payload', 'attempts', 'available_at', 'leased_until',
                           'dead_lettered_at', 'lease_id', 'version')) = 9
    AND EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint
        WHERE conrelid = to_regclass('kotandem.inbox_messages') AND contype = 'p'
          AND pg_get_constraintdef(oid) = 'PRIMARY KEY (consumer, message_id)'
    )
) AS enabled;
