-- name: createSession :exec
-- params: subject:String access:String refresh:String accessUntil:Long refreshUntil:Long
INSERT INTO sessions(user_id, access_hash, refresh_hash, access_until, refresh_until)
VALUES (:subject, :access, :refresh, :accessUntil, :refreshUntil);
