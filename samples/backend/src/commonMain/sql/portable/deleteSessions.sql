-- name: deleteSessions :exec
-- params: subject:String
DELETE FROM sessions WHERE user_id = :subject;
