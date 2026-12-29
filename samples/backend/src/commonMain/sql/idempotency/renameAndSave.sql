-- name: renameAndSave :oneOrNull
-- params: username:String principal:String procedure:String idempotencyKey:String requestBody:String responseBody:String ttlMillis:Long tenant:String
-- columns: id:String username:String avatar:String? saved:Boolean
WITH updated AS (
    UPDATE kotandem.users SET username = :username WHERE id = :principal
    RETURNING id, username, avatar
), saved AS (
    INSERT INTO kotandem.idempotency_keys
        (procedure, principal, idempotency_key, request_body, response_body, expires_at, tenant)
    SELECT :procedure, id, :idempotencyKey, :requestBody, :responseBody,
           now() + (:ttlMillis * interval '1 millisecond'), :tenant
    FROM updated WHERE avatar IS NULL AND id = :principal AND username = :username
    ON CONFLICT (tenant, procedure, principal, idempotency_key) DO UPDATE
    SET request_body = EXCLUDED.request_body,
        response_body = EXCLUDED.response_body,
        expires_at = EXCLUDED.expires_at
    RETURNING 1
)
SELECT id, username, avatar, EXISTS (SELECT 1 FROM saved) AS saved FROM updated;
