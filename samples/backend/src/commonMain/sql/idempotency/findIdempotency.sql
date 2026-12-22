-- name: findIdempotency :oneOrNull
-- params: procedure:String principal:String idempotencyKey:String tenant:String
-- columns: request_body:String response_body:String expired:Boolean
SELECT request_body, response_body, expires_at <= now() AS expired
FROM kotandem.idempotency_keys
WHERE tenant = :tenant AND procedure = :procedure AND principal = :principal AND idempotency_key = :idempotencyKey;
