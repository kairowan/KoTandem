-- name: findNextChange :oneOrNull
-- params: id:String after:Long?
-- columns: latest_revision:Long latest_username:String latest_avatar:String? event_revision:Long? event_username:String? event_avatar:String?
SELECT u.revision AS latest_revision, u.username AS latest_username, u.avatar AS latest_avatar,
       e.revision AS event_revision, e.username AS event_username, e.avatar AS event_avatar
FROM kotandem.users u
LEFT JOIN kotandem.user_updates e
    ON e.user_id = u.id
    AND e.revision = CASE WHEN :after::bigint < u.revision THEN :after::bigint + 1 END
WHERE u.id = :id;
