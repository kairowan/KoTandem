-- name: insertSession :exec
-- params: subject:String access:String refresh:String
INSERT INTO kotandem.sessions(user_id, access_hash, refresh_hash)
VALUES (:subject, :access, :refresh);
