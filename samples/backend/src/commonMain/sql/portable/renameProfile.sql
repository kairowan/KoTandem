-- name: renameProfile :exec
-- params: id:String username:String
UPDATE users SET username = :username, revision = revision + 1 WHERE id = :id;
