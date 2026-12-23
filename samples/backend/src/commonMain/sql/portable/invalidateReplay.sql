-- name: invalidateReplay :exec
-- params: digest:String
DELETE FROM sessions WHERE id = (SELECT session_id FROM used_refresh WHERE digest = :digest);
