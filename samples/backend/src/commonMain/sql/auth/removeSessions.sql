-- name: removeSessions :one
-- params: subject:String
-- columns: removed_count:Int
WITH removed AS (
    DELETE FROM kotandem.sessions WHERE user_id = :subject RETURNING id
)
SELECT count(*) AS removed_count FROM removed;
