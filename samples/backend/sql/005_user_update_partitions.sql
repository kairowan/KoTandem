-- Requires 004. Keep the channel compatible with listeners that ignore the payload.
BEGIN;
CREATE OR REPLACE FUNCTION kotandem.notify_user_update() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
DECLARE
    bytes bytea := convert_to(NEW.id, 'UTF8');
    bucket integer := 0;
BEGIN
    -- Match userPartition in the backend. Never send the user ID or profile.
    FOR i IN 0..(octet_length(bytes) - 1) LOOP
        bucket := (bucket * 31 + get_byte(bytes, i)) % 64;
    END LOOP;
    PERFORM pg_notify('kotandem_user_updates', 'v1:' || bucket);
    RETURN NULL;
END;
$$;
COMMIT;
