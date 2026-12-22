-- name: removeExpired :exec
-- params: subject:String
DELETE FROM kotandem.sessions WHERE user_id = :subject AND refresh_until <= now();
