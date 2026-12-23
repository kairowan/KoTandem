-- name: saveReplay :exec
-- params: scope:String request:String response:String expires:Long
INSERT INTO idempotency_keys(scope_key, request_body, response_body, expires_at)
VALUES (:scope, :request, :response, :expires);
