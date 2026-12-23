-- name: deleteSession :exec
-- params: subject:String id:String
DELETE FROM sessions WHERE user_id = :subject AND id = :id;
