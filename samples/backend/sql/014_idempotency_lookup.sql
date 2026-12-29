-- Keep the lock key compatible with older writers. Only callers using READ COMMITTED can use this path.
BEGIN;
CREATE FUNCTION kotandem.lock_replay(
    p_scope text, p_procedure text, p_principal text, p_key text, p_tenant text
) RETURNS TABLE (request_body text, response_body text, expired boolean)
LANGUAGE plpgsql VOLATILE SECURITY INVOKER SET search_path = pg_catalog AS $$
BEGIN
    DELETE FROM kotandem.idempotency_keys
    WHERE ctid IN (
        SELECT ctid FROM kotandem.idempotency_keys
        WHERE expires_at <= now()
        ORDER BY expires_at
        LIMIT 32
        FOR UPDATE SKIP LOCKED
    );
    PERFORM pg_advisory_xact_lock(hashtextextended(p_scope, 0));
    -- A separate command in a VOLATILE function sees the previous lock holder's commit.
    RETURN QUERY
        SELECT k.request_body, k.response_body, k.expires_at <= now()
        FROM kotandem.idempotency_keys k
        WHERE k.tenant = p_tenant AND k.procedure = p_procedure
          AND k.principal = p_principal AND k.idempotency_key = p_key;
END;
$$;
COMMIT;
