-- name: purgeReplay :exec
-- params: now:Long
DELETE FROM idempotency_keys WHERE expires_at <= :now;
