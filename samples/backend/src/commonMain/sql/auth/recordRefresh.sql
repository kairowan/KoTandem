-- name: recordRefresh :exec
-- params: digest:String sessionId:Long
INSERT INTO kotandem.used_refresh(digest, session_id) VALUES (:digest, :sessionId);
