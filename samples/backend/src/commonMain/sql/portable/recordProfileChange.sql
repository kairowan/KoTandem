-- name: recordProfileChange :exec
-- params: id:String
INSERT INTO user_updates(user_id, revision, username, avatar)
SELECT id, revision, username, avatar FROM users WHERE id = :id;
