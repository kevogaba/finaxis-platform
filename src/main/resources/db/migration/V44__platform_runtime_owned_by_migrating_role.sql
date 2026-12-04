-- Issue #391: schema platform_runtime is owned by the migrating role, stated in-file.
--
-- WHY. V42 creates platform_runtime (CREATE SCHEMA IF NOT EXISTS) for the tables the starters
-- (JobRunr, the Namastack outbox, Spring Modulith's event_publication) create through the
-- application's pool, and gives the application role USAGE and CREATE on it. The protection V42
-- describes holds only while the schema belongs to the owner: a schema's owner may grant on it,
-- drop it and every object in it, and rename it, so a platform_runtime the application role (or
-- anyone but the migrating role) owned would let that role take back what V42 withholds. Only a
-- test (ApplicationRolePrivilegesTests) pinned the ownership until now, and V42's IF NOT EXISTS
-- accepts a schema someone else created first.
--
-- WHAT. One assertion, nothing else: the schema exists and is owned by current_user, the role
-- Flyway migrates as (spring.flyway.user, FINAXIS_FLYWAY_USERNAME). Otherwise it raises with the
-- operator step and Flyway stops before any later migration.
--
-- No table, no data, no grant, no trigger (ADR 0024 does not apply). Idempotent: it only reads.
DO $$
DECLARE
    schema_owner text;
BEGIN
    SELECT pg_get_userbyid(nspowner) INTO schema_owner
    FROM pg_catalog.pg_namespace
    WHERE nspname = 'platform_runtime';
    IF schema_owner IS NULL THEN
        RAISE EXCEPTION 'V44: schema platform_runtime does not exist; V42 creates it. Operator '
            'step: as %, run CREATE SCHEMA platform_runtime and V42''s grants on it '
            '(docs/operations/coolify-deployment.md, "Database roles"), then restart',
            current_user;
    END IF;
    IF schema_owner <> current_user THEN
        RAISE EXCEPTION 'V44: schema platform_runtime is owned by %, not by the migrating role %. '
            'Operator step: as a superuser or as %, run ALTER SCHEMA platform_runtime OWNER TO '
            '%, then restart so Flyway runs V44 again', schema_owner, current_user, schema_owner,
            current_user;
    END IF;
END $$;
