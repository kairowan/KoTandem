-- name: createMember :exec
-- params: subject:String
INSERT INTO users(id, username) VALUES (:subject, 'Member');
