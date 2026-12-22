-- name: checkSessions :many
-- columns: id:Long user_id:String access_hash:String refresh_hash:String access_until:String refresh_until:String
SELECT id, user_id, access_hash, refresh_hash, access_until, refresh_until FROM kotandem.sessions LIMIT 0;
