-- name: saveIdempotency :exec
-- params: procedure:String principal:String idempotencyKey:String requestBody:String responseBody:String ttlMillis:Long tenant:String
INSERT INTO kotandem.idempotency_keys
    (procedure, principal, idempotency_key, request_body, response_body, expires_at, tenant)
VALUES
    (:procedure, :principal, :idempotencyKey, :requestBody, :responseBody,
     now() + (:ttlMillis * interval '1 millisecond'), :tenant)
ON CONFLICT (tenant, procedure, principal, idempotency_key) DO UPDATE
SET request_body = EXCLUDED.request_body,
    response_body = EXCLUDED.response_body,
    expires_at = EXCLUDED.expires_at;
