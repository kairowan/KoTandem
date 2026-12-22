-- @name@: replace this safe placeholder with the reviewed schema change.
-- KoTandem migrations keep BEGIN; ... COMMIT; and only use the supported DDL and DML statements.

BEGIN;

CREATE SCHEMA IF NOT EXISTS @schema@;

COMMIT;
