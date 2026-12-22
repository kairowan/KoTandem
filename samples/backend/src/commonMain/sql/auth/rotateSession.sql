-- name: rotateSession :oneOrNull
-- params: previous:String access:String refresh:String
-- columns: id:Long user_id:String
UPDATE kotandem.sessions
SET access_hash = :access, refresh_hash = :refresh,
    access_until = least(now() + interval '15 minutes', refresh_until)
WHERE refresh_hash = :previous AND refresh_until > clock_timestamp()
RETURNING id, user_id;
