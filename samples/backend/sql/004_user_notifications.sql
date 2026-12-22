-- Requires 003_user_updates.sql. Durable versions remain the source of truth.
BEGIN;
CREATE OR REPLACE FUNCTION kotandem.notify_user_update() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    PERFORM pg_notify('kotandem_user_updates', '');
    RETURN NULL;
END;
$$;

CREATE OR REPLACE TRIGGER user_update_notify
AFTER UPDATE ON kotandem.users
FOR EACH ROW WHEN (OLD.revision IS DISTINCT FROM NEW.revision)
EXECUTE FUNCTION kotandem.notify_user_update();
COMMIT;
