-- Issue #359 (H3): the application connects as a non-owner role, and that role cannot update,
-- delete or truncate the ledger.
--
-- WHY. Until this file no migration held a GRANT, a REVOKE or a CREATE ROLE, and the application
-- connected as the role that created the schema. PostgreSQL never applies a REVOKE to a table's
-- owner, so nothing in the database stopped the application, or anyone holding its credentials,
-- from updating, deleting or truncating committed journal rows or rewriting an entry number.
--
-- WHAT.
--   1. The group role ${app-role} (NOLOGIN; the name is the Flyway placeholder app-role,
--      spring.flyway.placeholders.app-role, default finaxis_app) is created when absent. The
--      application's pool logs in as a LOGIN role the operator makes a member of it
--      (docs/operations/coolify-deployment.md); Flyway keeps migrating as the owner.
--   2. USAGE on schema public, and NO CREATE there for it or for PUBLIC: an object the
--      application could create in public would sit on the owner's search_path ("$user", public),
--      where a planted overload (public.lower(varchar), an operator) beats pg_catalog's coercible
--      match and runs with the OWNER's rights when Flyway or an operator calls it, and a table it
--      pre-created under a later migration's CREATE TABLE IF NOT EXISTS would be its own, beyond
--      any REVOKE (the CVE-2018-1058 class). The starter-managed tables (JobRunr, the Namastack
--      outbox, Spring Modulith's event_publication), which their starters create at application
--      start through the application's pool, go to the schema platform_runtime instead: owned by
--      the migrating role, the application role holds USAGE and CREATE on it (and so owns the
--      tables it creates there), PUBLIC holds nothing, and no owner search_path names it. The
--      application's pool puts it first on its own search_path
--      (spring.datasource.hikari.data-source-properties[currentSchema]), so the starters'
--      unqualified DDL and queries land there while jOOQ's schema-qualified SQL stays in public.
--   3. SELECT, INSERT, UPDATE, DELETE on every table the migrating role owns in public, and the
--      same by ALTER DEFAULT PRIVILEGES on every table it creates later, so a new table is usable
--      without a GRANT of its own. No TRUNCATE, REFERENCES or TRIGGER on any table. USAGE and
--      SELECT on its sequences (there are none today) likewise.
--   4. Narrowed tables:
--        journal_entry, journal_line                    SELECT, INSERT. The ledger: no
--                                                       production path updates or deletes it.
--        posting_request                                SELECT, INSERT, and UPDATE on exactly
--                                                       the six columns JooqJournalStore.markPosted
--                                                       writes (status, posted_at,
--                                                       posting_rule_version_id, updated_at,
--                                                       updated_by, row_version): the identity
--                                                       (source_reference, request_fingerprint,
--                                                       ...) cannot be rewritten.
--        control_account_reconciliation_run             SELECT, INSERT, and UPDATE on the seven
--                                                       columns resolving a break writes (status,
--                                                       resolution_reason, resolved_by,
--                                                       resolved_at, updated_at, updated_by,
--                                                       row_version): the evidence cannot.
--        gl_account_transition_log,                     SELECT, INSERT. The accounting FSM logs
--        fiscal_period_transition_log,                  are append-only.
--        posting_rule_version_transition_log,
--        manual_journal_transition_log
--        gl_account                                     SELECT, INSERT, UPDATE. The chart has
--                                                       no delete path (INACTIVE is deactivation);
--                                                       UPDATE stays for its lifecycle and the
--                                                       engine's row locks.
--        audit_event                                    SELECT, INSERT, DELETE. Nothing updates
--                                                       it; the retention job
--                                                       (JooqAuditRetentionStore.deleteBatch, V36,
--                                                       ADR 0042) is its only deleter and runs in
--                                                       the application, so DELETE stays here.
--        flyway_schema_history                          SELECT. The permission cache's namespace
--                                                       reads the applied version; only Flyway,
--                                                       as the owner, writes it.
--
-- WHY THE REVOKE IS SCOPED. A locking read (SELECT ... FOR UPDATE / FOR NO KEY UPDATE / FOR SHARE
-- / FOR KEY SHARE) needs UPDATE on at least one column of the table it locks, and the posting
-- engine row-locks gl_account, the fiscal period, organisation, business_date, reference_sequence,
-- posting_request, branch rows and others. UPDATE therefore stays on every table but those above,
-- and posting_request and the reconciliation run keep a column-level UPDATE that satisfies their
-- FOR UPDATE reads. A foreign-key check needs no privilege on the parent table.
--
-- SUPERSEDES. V13's header says its append guard is complete only once issue #54 revokes UPDATE
-- and DELETE on the journal tables, because line_count is mutable. From this file the
-- application role cannot UPDATE journal_entry, so line_count is immutable to it, and the guard is
-- complete against the application; the owner still bypasses every REVOKE, which is why the
-- application must never connect as the owner (DatabaseApplicationRoleCheck refuses to start
-- when it does). V13 is frozen and forward-only; this header, ADR
-- 0024 and docs/database/accounting-erd.md are the authority now, as V16 superseded a V7 comment.
--
-- NO TRIGGER (ADR 0024 does not apply). Idempotent: CREATE ROLE only when absent, and GRANT and
-- REVOKE converge. Preconditions and post-conditions are asserted in-file.

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF app_role !~ '^[a-z_][a-z0-9_]{0,62}$' THEN
        RAISE EXCEPTION 'V42: the app-role placeholder "%" is not a lower-case SQL identifier',
            app_role;
    END IF;
    IF app_role = current_user THEN
        RAISE EXCEPTION 'V42: the application role % is the migrating role; Flyway must run as '
            'the schema owner and the application as a different role', app_role;
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_tables
        WHERE schemaname = 'public' AND tablename = 'journal_line' AND tableowner = current_user
    ) THEN
        RAISE EXCEPTION 'V42: % does not own journal_line; run Flyway as the schema owner '
            '(spring.flyway.user)', current_user;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = app_role) THEN
        BEGIN
            EXECUTE format('CREATE ROLE %I NOLOGIN', app_role);
        EXCEPTION WHEN insufficient_privilege THEN
            RAISE EXCEPTION 'V42: role % does not exist and % may not create it. Operator step: '
                'as a role with CREATEROLE run CREATE ROLE % NOLOGIN, then restart the '
                'application so Flyway runs V42 again', app_role, current_user, app_role;
        END;
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_roles
        WHERE rolname = app_role AND (rolsuper OR rolbypassrls OR rolcreaterole OR rolcreatedb)
    ) THEN
        RAISE EXCEPTION 'V42: % must be an ordinary role (no SUPERUSER, BYPASSRLS, CREATEROLE '
            'or CREATEDB)', app_role;
    END IF;
    IF pg_has_role(app_role, current_user, 'MEMBER') THEN
        RAISE EXCEPTION 'V42: % is a member of the owner %, so no REVOKE would bind it; revoke '
            'that membership first', app_role, current_user;
    END IF;
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    owned record;
BEGIN
    IF current_user = 'platform_runtime' THEN
        RAISE EXCEPTION 'V42: the migrating role may not be named platform_runtime: its "$user" '
            'search_path entry would then name the application''s schema';
    END IF;
    REVOKE CREATE ON SCHEMA public FROM PUBLIC;
    EXECUTE format('REVOKE CREATE ON SCHEMA public FROM %I', app_role);
    EXECUTE format('GRANT USAGE ON SCHEMA public TO %I', app_role);
    CREATE SCHEMA IF NOT EXISTS platform_runtime;
    REVOKE ALL ON SCHEMA platform_runtime FROM PUBLIC;
    EXECUTE format('GRANT USAGE, CREATE ON SCHEMA platform_runtime TO %I', app_role);

    FOR owned IN
        SELECT c.relname, c.relkind
        FROM pg_class c
        JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public'
          AND c.relkind IN ('r', 'p', 'S')
          AND pg_get_userbyid(c.relowner) = current_user
    LOOP
        IF owned.relkind = 'S' THEN
            EXECUTE format('GRANT USAGE, SELECT ON SEQUENCE public.%I TO %I', owned.relname,
                app_role);
        ELSE
            EXECUTE format('REVOKE ALL ON TABLE public.%I FROM %I', owned.relname, app_role);
            EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.%I TO %I',
                owned.relname, app_role);
        END IF;
    END LOOP;

    EXECUTE format('ALTER DEFAULT PRIVILEGES IN SCHEMA public '
        'GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO %I', app_role);
    EXECUTE format('ALTER DEFAULT PRIVILEGES IN SCHEMA public '
        'GRANT USAGE, SELECT ON SEQUENCES TO %I', app_role);

    -- The ledger. A table-level REVOKE also revokes the column-level grants of the same kind, so
    -- each column grant is written after its table's REVOKE.
    EXECUTE format('REVOKE UPDATE, DELETE ON TABLE journal_entry, journal_line FROM %I',
        app_role);
    EXECUTE format('REVOKE UPDATE, DELETE ON TABLE posting_request FROM %I', app_role);
    EXECUTE format('GRANT UPDATE (status, posted_at, posting_rule_version_id, updated_at, '
        'updated_by, row_version) ON TABLE posting_request TO %I', app_role);
    EXECUTE format('REVOKE UPDATE, DELETE ON TABLE control_account_reconciliation_run FROM %I',
        app_role);
    EXECUTE format('GRANT UPDATE (status, resolution_reason, resolved_by, resolved_at, '
        'updated_at, updated_by, row_version) ON TABLE control_account_reconciliation_run TO %I',
        app_role);
    EXECUTE format('REVOKE UPDATE, DELETE ON TABLE gl_account_transition_log, '
        'fiscal_period_transition_log, posting_rule_version_transition_log, '
        'manual_journal_transition_log FROM %I', app_role);
    EXECUTE format('REVOKE DELETE ON TABLE gl_account FROM %I', app_role);
    EXECUTE format('REVOKE UPDATE ON TABLE audit_event FROM %I', app_role);
    EXECUTE format('REVOKE INSERT, UPDATE, DELETE ON TABLE flyway_schema_history FROM %I',
        app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    tbl text;
    col text;
BEGIN
    IF NOT has_schema_privilege(app_role, 'public', 'USAGE') THEN
        RAISE EXCEPTION 'V42: % lacks USAGE on schema public; % must own the schema '
            '(or hold USAGE WITH GRANT OPTION)', app_role, current_user;
    END IF;
    IF has_schema_privilege(app_role, 'public', 'CREATE')
        OR has_schema_privilege('public', 'public', 'CREATE') THEN
        RAISE EXCEPTION 'V42: % (or PUBLIC) may still CREATE in schema public, the owner''s '
            'search_path; % must own the schema to revoke it', app_role, current_user;
    END IF;
    IF NOT has_schema_privilege(app_role, 'platform_runtime', 'USAGE')
        OR NOT has_schema_privilege(app_role, 'platform_runtime', 'CREATE')
        OR has_schema_privilege('public', 'platform_runtime', 'USAGE') THEN
        RAISE EXCEPTION 'V42: platform_runtime must be USAGE and CREATE for % and nothing for '
            'PUBLIC', app_role;
    END IF;
    FOREACH tbl IN ARRAY ARRAY['journal_entry', 'journal_line'] LOOP
        IF has_table_privilege(app_role, tbl, 'UPDATE')
            OR has_any_column_privilege(app_role, tbl, 'UPDATE')
            OR has_table_privilege(app_role, tbl, 'DELETE')
            OR has_table_privilege(app_role, tbl, 'TRUNCATE')
            OR NOT has_table_privilege(app_role, tbl, 'SELECT')
            OR NOT has_table_privilege(app_role, tbl, 'INSERT') THEN
            RAISE EXCEPTION 'V42: % must hold exactly SELECT and INSERT on %', app_role, tbl;
        END IF;
    END LOOP;
    FOREACH col IN ARRAY ARRAY['source_reference', 'request_fingerprint', 'organisation_id',
        'source_module', 'source_entity_id', 'event_code', 'posting_date'] LOOP
        IF has_column_privilege(app_role, 'posting_request', col, 'UPDATE') THEN
            RAISE EXCEPTION 'V42: % may still update posting_request.%', app_role, col;
        END IF;
    END LOOP;
    FOREACH col IN ARRAY ARRAY['status', 'posted_at', 'posting_rule_version_id', 'updated_at',
        'updated_by', 'row_version'] LOOP
        IF NOT has_column_privilege(app_role, 'posting_request', col, 'UPDATE') THEN
            RAISE EXCEPTION 'V42: % cannot update posting_request.%, which markPosted writes',
                app_role, col;
        END IF;
    END LOOP;
    IF has_column_privilege(app_role, 'control_account_reconciliation_run', 'difference',
            'UPDATE')
        OR NOT has_column_privilege(app_role, 'control_account_reconciliation_run', 'status',
            'UPDATE') THEN
        RAISE EXCEPTION 'V42: control_account_reconciliation_run column grants are wrong';
    END IF;
    IF has_table_privilege(app_role, 'gl_account', 'DELETE')
        OR NOT has_table_privilege(app_role, 'gl_account', 'UPDATE') THEN
        RAISE EXCEPTION 'V42: % must UPDATE (lifecycle, row locks) but not DELETE gl_account',
            app_role;
    END IF;
    IF has_table_privilege(app_role, 'audit_event', 'UPDATE')
        OR NOT has_table_privilege(app_role, 'audit_event', 'DELETE') THEN
        RAISE EXCEPTION 'V42: % must DELETE (retention) but not UPDATE audit_event', app_role;
    END IF;
    IF EXISTS (
        SELECT 1
        FROM pg_class c
        JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p')
          AND pg_get_userbyid(c.relowner) = current_user
          AND NOT has_table_privilege(app_role, c.oid, 'SELECT')
    ) THEN
        RAISE EXCEPTION 'V42: % cannot read every table % owns in public', app_role, current_user;
    END IF;
END $$;
