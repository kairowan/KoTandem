-- name: createAccount :exec
-- params: subject:String login:String hash:String
INSERT INTO accounts(user_id, login, password_hash) VALUES (:subject, :login, :hash);
