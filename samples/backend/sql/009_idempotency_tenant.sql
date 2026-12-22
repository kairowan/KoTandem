-- Include tenant in the idempotency scope. Empty tenant preserves the legacy no-tenant scope.
BEGIN;
ALTER TABLE kotandem.idempotency_keys ADD COLUMN IF NOT EXISTS tenant text NOT NULL DEFAULT '';
ALTER TABLE kotandem.idempotency_keys DROP CONSTRAINT IF EXISTS idempotency_keys_pkey;
ALTER TABLE kotandem.idempotency_keys ADD PRIMARY KEY (tenant, procedure, principal, idempotency_key);
COMMIT;
