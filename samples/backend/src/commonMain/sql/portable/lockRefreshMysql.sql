-- name: lockRefreshMysql :oneOrNull
-- params: hash:String
-- columns: id:Long user_id:String refresh_until:Long
SELECT id, user_id, refresh_until FROM sessions WHERE refresh_hash = :hash FOR UPDATE;
