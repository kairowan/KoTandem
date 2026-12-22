-- name: insertMember :exec
-- params: subject:String
INSERT INTO kotandem.users(id, username) VALUES (:subject, 'Member');
