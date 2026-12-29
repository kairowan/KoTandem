-- name: replayLookupEnabled :one
-- columns: enabled:Boolean
SELECT EXISTS (
    SELECT 1 FROM pg_catalog.pg_proc p
    JOIN pg_catalog.pg_class t ON t.oid = pg_catalog.to_regclass('kotandem.idempotency_keys')
    WHERE p.oid = pg_catalog.to_regprocedure('kotandem.lock_replay(text,text,text,text,text)')
      AND p.proowner = t.relowner AND p.provolatile = 'v' AND NOT p.prosecdef
      AND pg_catalog.has_function_privilege(p.oid, 'EXECUTE')
) AS enabled;
