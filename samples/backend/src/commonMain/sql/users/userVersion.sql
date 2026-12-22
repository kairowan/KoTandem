-- name: userVersion :oneOrNull
-- params: id:String
-- columns: revision:Long transaction_id:String
SELECT revision, xmin::text AS transaction_id
FROM kotandem.users WHERE id = :id;
