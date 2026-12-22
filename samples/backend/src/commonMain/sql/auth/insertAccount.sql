-- name: insertAccount :oneOrNull
-- params: subject:String login:String passwordHash:String
-- columns: user_id:String
INSERT INTO kotandem.accounts(user_id, login, password_hash)
VALUES (:subject, :login, :passwordHash)
ON CONFLICT (login) DO NOTHING
RETURNING user_id;
