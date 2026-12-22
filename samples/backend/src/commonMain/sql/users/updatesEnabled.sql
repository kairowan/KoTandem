-- name: updatesEnabled :one
-- columns: enabled:Boolean
SELECT EXISTS (
    SELECT 1 FROM pg_catalog.pg_trigger
    WHERE tgrelid = 'kotandem.users'::regclass AND tgname = 'user_update'
      AND tgenabled IN ('O', 'A') AND to_regclass('kotandem.user_updates') IS NOT NULL
) AS enabled;
