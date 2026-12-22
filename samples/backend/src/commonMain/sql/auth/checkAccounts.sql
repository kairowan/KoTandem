-- name: checkAccounts :many
-- columns: user_id:String login:String password_hash:String role:String
SELECT user_id, login, password_hash, role FROM kotandem.accounts LIMIT 0;
