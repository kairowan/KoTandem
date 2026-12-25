-- name: activeSessionsEnabled :one
-- columns: enabled:Boolean
SELECT EXISTS (
    SELECT 1
    FROM pg_catalog.pg_class v
    JOIN pg_catalog.pg_class s ON s.oid = 'kotandem.sessions'::regclass
    JOIN pg_catalog.pg_class a ON a.oid = 'kotandem.accounts'::regclass
    WHERE v.oid = pg_catalog.to_regclass('kotandem.active_sessions')
      AND v.relkind = 'v' AND 'security_invoker=true' = ANY(v.reloptions)
      AND v.relowner = s.relowner AND v.relowner = a.relowner
      AND s.relkind = 'r' AND a.relkind = 'r'
      AND NOT s.relrowsecurity AND NOT a.relrowsecurity
      AND pg_catalog.has_table_privilege(v.oid, 'SELECT')
) AS enabled;
