-- name: lockIdempotency :exec
-- params: scope:String
SELECT pg_advisory_xact_lock(hashtextextended(:scope, 0));
