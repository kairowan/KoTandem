-- name: purgeAndLockIdempotency :exec
-- params: scope:String
WITH purged AS (
    DELETE FROM kotandem.idempotency_keys
    WHERE ctid IN (
        SELECT ctid FROM kotandem.idempotency_keys
        WHERE expires_at <= now()
        ORDER BY expires_at
        LIMIT 32
        FOR UPDATE SKIP LOCKED
    )
    RETURNING 1
)
-- 无分组聚合在清理结束后只返回一行，即使没有过期记录也要加锁。
SELECT pg_advisory_xact_lock(hashtextextended(:scope, 0)), count(*) FROM purged;
