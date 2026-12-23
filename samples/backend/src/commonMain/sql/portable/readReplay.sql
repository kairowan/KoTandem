-- name: readReplay :oneOrNull
-- params: scope:String now:Long
-- columns: request_body:String response_body:String
SELECT request_body, response_body FROM idempotency_keys WHERE scope_key = :scope AND expires_at > :now;
