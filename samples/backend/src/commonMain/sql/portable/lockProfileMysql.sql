-- name: lockProfileMysql :one
-- params: id:String
-- columns: id:String
SELECT id FROM users WHERE id = :id FOR UPDATE;
