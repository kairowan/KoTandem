-- name: userSnapshot :oneOrNull
-- params: id:String
-- columns: revision:Long transaction_id:String username:String avatar:String?
SELECT revision, xmin::text AS transaction_id, username, avatar
FROM kotandem.users WHERE id = :id;
