-- name: rememberRefresh :exec
-- params: digest:String id:Long
INSERT INTO used_refresh(digest, session_id) VALUES (:digest, :id);
