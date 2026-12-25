-- name: renameAtVersion :oneOrNull
-- params: id:String username:String expectedVersion:Long
-- columns: id:String username:String avatar:String?
UPDATE kotandem.users
SET username = :username
WHERE id = :id AND revision = :expectedVersion
RETURNING id, username, avatar;
