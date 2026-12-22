-- Apply after 001_users.sql. Each row update and its public event commit together.
BEGIN;
ALTER TABLE kotandem.users ADD COLUMN IF NOT EXISTS revision bigint NOT NULL DEFAULT 0;
CREATE TABLE IF NOT EXISTS kotandem.user_updates (
    user_id text NOT NULL REFERENCES kotandem.users(id) ON DELETE CASCADE,
    revision bigint NOT NULL,
    username text NOT NULL,
    avatar text,
    PRIMARY KEY (user_id, revision)
);

CREATE OR REPLACE FUNCTION kotandem.record_user_update() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    NEW.revision := OLD.revision + 1;
    INSERT INTO kotandem.user_updates(user_id, revision, username, avatar)
    VALUES (NEW.id, NEW.revision, NEW.username, NEW.avatar);
    DELETE FROM kotandem.user_updates
    WHERE user_id = NEW.id AND revision <= NEW.revision - 128;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE TRIGGER user_update
BEFORE UPDATE ON kotandem.users
FOR EACH ROW EXECUTE FUNCTION kotandem.record_user_update();
COMMIT;
