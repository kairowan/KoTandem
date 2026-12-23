-- name: readProfile :oneOrNull
-- params: id:String
-- columns: revision:Long generation:String username:String avatar:String?
SELECT revision, generation, username, avatar FROM users WHERE id = :id;
