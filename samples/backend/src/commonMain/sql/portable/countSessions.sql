-- name: countSessions :one
-- params: subject:String
-- columns: total:Int
SELECT count(*) AS total FROM sessions WHERE user_id = :subject;
