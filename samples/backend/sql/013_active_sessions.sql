-- PostgreSQL 15+. Keep the caller's permissions and read the current role on every lookup.
BEGIN;
CREATE VIEW kotandem.active_sessions WITH (security_invoker = true) AS
SELECT s.access_hash, s.user_id, s.id::text AS id, a.role
FROM kotandem.sessions s
JOIN kotandem.accounts a ON a.user_id = s.user_id
WHERE s.access_until > now() AND s.refresh_until > now();
COMMIT;
