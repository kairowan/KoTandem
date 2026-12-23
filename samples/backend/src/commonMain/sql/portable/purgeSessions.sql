-- name: purgeSessions :exec
-- params: subject:String now:Long
DELETE FROM sessions WHERE user_id = :subject AND refresh_until <= :now;
