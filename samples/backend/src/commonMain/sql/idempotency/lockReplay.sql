-- name: lockReplay :oneOrNull
-- params: scope:String procedure:String principal:String idempotencyKey:String tenant:String
-- columns: request_body:String response_body:String expired:Boolean
SELECT request_body, response_body, expired
FROM kotandem.lock_replay(:scope::text, :procedure::text, :principal::text, :idempotencyKey::text, :tenant::text);
