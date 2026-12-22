-- name: removeSession :exec
-- params: subject:String sessionId:String
DELETE FROM kotandem.sessions WHERE user_id = :subject AND id = :sessionId;
