-- name: lockProfileVersion :oneOrNull
-- params: id:String
-- columns: revision:Long transaction_id:String event_id:String
SELECT revision, xmin::text AS transaction_id, gen_random_uuid()::text AS event_id
FROM kotandem.users WHERE id = :id FOR UPDATE;
