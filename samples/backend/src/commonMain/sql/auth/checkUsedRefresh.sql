-- name: checkUsedRefresh :many
-- columns: digest:String session_id:Long
SELECT digest, session_id FROM kotandem.used_refresh LIMIT 0;
