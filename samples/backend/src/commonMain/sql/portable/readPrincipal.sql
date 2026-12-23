-- name: readPrincipal :oneOrNull
-- params: access:String now:Long
-- columns: user_id:String id:String role:String
SELECT s.user_id, s.id, a.role
FROM sessions s JOIN accounts a ON a.user_id = s.user_id
WHERE s.access_hash = :access AND s.access_until > :now AND s.refresh_until > :now;
