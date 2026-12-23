-- name: readProfileChange :oneOrNull
-- params: id:String revision:Long
-- columns: username:String avatar:String?
SELECT username, avatar FROM user_updates WHERE user_id = :id AND revision = :revision;
