-- name: resolveSession :oneOrNull
-- params: accessHash:String
-- columns: user_id:String id:String role:String
SELECT s.user_id, s.id::text AS id, a.role
FROM kotandem.sessions s
JOIN kotandem.accounts a ON a.user_id = s.user_id
WHERE s.access_hash = :accessHash AND s.access_until > now() AND s.refresh_until > now();
