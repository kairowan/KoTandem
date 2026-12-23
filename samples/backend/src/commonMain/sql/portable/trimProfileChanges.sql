-- name: trimProfileChanges :exec
-- params: id:String cutoff:Long
DELETE FROM user_updates WHERE user_id = :id AND revision <= :cutoff;
