-- name: notificationsEnabled :one
-- columns: enabled:Boolean
SELECT EXISTS (
    SELECT 1 FROM pg_catalog.pg_trigger
    WHERE tgrelid = 'kotandem.users'::regclass AND tgname = 'user_update_notify'
      AND tgenabled IN ('O', 'A')
) AS enabled;
