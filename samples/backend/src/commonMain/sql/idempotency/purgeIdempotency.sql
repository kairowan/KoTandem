-- name: purgeIdempotency :exec
DELETE FROM kotandem.idempotency_keys
WHERE ctid IN (
    SELECT ctid FROM kotandem.idempotency_keys
    WHERE expires_at <= now()
    ORDER BY expires_at
    LIMIT 32
    FOR UPDATE SKIP LOCKED
);
