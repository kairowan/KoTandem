-- name: readProfileVersion :oneOrNull
-- params: id:String
-- columns: revision:Long generation:String
SELECT revision, generation FROM users WHERE id = :id;
