-- name: findAccount :oneOrNull
-- params: login:String
-- columns: user_id:String password_hash:String
SELECT user_id, password_hash FROM kotandem.accounts WHERE login = :login;
