-- name: consumeRefresh :exec
-- params: id:Long access:String refresh:String expires:Long
UPDATE sessions SET access_hash = :access, refresh_hash = :refresh, access_until = :expires WHERE id = :id;
