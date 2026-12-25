-- Keep the existing trigger and its per-user, 128-revision replay window.
BEGIN;
CREATE OR REPLACE FUNCTION kotandem.record_user_update() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    NEW.revision := OLD.revision + 1;
    -- The parent update serializes writers. Only one revision leaves a valid window per update.
    -- Once per window, also sweep older rows left by out-of-band imports.
    -- Keep the original access checks for restricted roles and row-level policies.
    IF OLD.revision >= 128 AND NEW.revision % 128 <> 0
       AND has_table_privilege('kotandem.user_updates', 'UPDATE')
       AND has_table_privilege('kotandem.user_updates', 'INSERT')
       AND has_table_privilege('kotandem.user_updates', 'DELETE')
       AND NOT row_security_active('kotandem.user_updates') THEN
        UPDATE kotandem.user_updates
        SET revision = NEW.revision, username = NEW.username, avatar = NEW.avatar
        WHERE user_id = NEW.id AND revision = NEW.revision - 128;
        IF FOUND THEN
            RETURN NEW;
        END IF;
    END IF;

    -- Initial population, gaps in imported history, or a role with only the original privileges.
    INSERT INTO kotandem.user_updates(user_id, revision, username, avatar)
    VALUES (NEW.id, NEW.revision, NEW.username, NEW.avatar);
    DELETE FROM kotandem.user_updates
    WHERE user_id = NEW.id AND revision <= NEW.revision - 128;
    RETURN NEW;
END;
$$;
COMMIT;
