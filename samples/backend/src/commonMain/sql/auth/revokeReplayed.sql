-- name: revokeReplayed :exec
-- params: digest:String
DELETE FROM kotandem.sessions
WHERE id = (SELECT session_id FROM kotandem.used_refresh WHERE digest = :digest);
