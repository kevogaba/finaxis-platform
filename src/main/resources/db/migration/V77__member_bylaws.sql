-- Issue #534 (E2.4, epic #530): versioned by-laws.
-- Design authority: docs/database/member-erd.md ("By-laws (#534)") and ADR 0062 (D5, D6, P5, P11,
-- P13, P14). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS, in two parts.
--   1. bylaw_policy_version (a tenant's by-law version: proposed whole by one person, approved or
--      rejected by another or withdrawn by its proposer, and superseded by the next; V53's and
--      V63's shape, no transition log) and bylaw_parameter (its values, never rewritten).
--   2. The permission section (from the marker to the end): bylaw.view, bylaw.propose and
--      bylaw.approve (ids 004 to 006 of the 43000000-... block), their view requirements and their
--      grants to the administrator roles (V23's rule).
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT on both
-- tables, and a column-level UPDATE on the version's decision and supersession columns only. No
-- DELETE anywhere.
--
-- RE-RUNS. Part 1 is not re-runnable (its pre-condition refuses a second run). Part 2 is idempotent
-- (ON CONFLICT DO NOTHING) and its test re-runs it alone (BylawPermissionMigrationTests). Pre- and
-- post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent).

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    existing text[];
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V77: the application role % does not exist; V42 creates it', app_role;
    END IF;
    SELECT pg_catalog.array_agg(t ORDER BY t) INTO existing
    FROM unnest(ARRAY['bylaw_policy_version', 'bylaw_parameter']) AS t
    WHERE pg_catalog.to_regclass('public.' || t) IS NOT NULL;
    IF existing IS NOT NULL THEN
        RAISE EXCEPTION 'V77: tables % already exist', array_to_string(existing, ', ');
    END IF;
    IF NOT EXISTS (
        SELECT 1
        FROM pg_catalog.pg_opclass oc
        JOIN pg_catalog.pg_namespace ns ON ns.oid = oc.opcnamespace
        JOIN pg_catalog.pg_am am ON am.oid = oc.opcmethod
        WHERE ns.nspname = 'extensions' AND am.amname = 'gist' AND oc.opcname = 'gist_uuid_ops'
    ) THEN
        RAISE EXCEPTION 'V77: the gist operator class gist_uuid_ops is missing from schema '
            'extensions (btree_gist, V6). The operator step: CREATE EXTENSION btree_gist SCHEMA '
            'extensions; or ALTER EXTENSION btree_gist SET SCHEMA extensions;';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.permission
        WHERE id = '43000000-0000-0000-0000-000000000003' AND permission_code = 'member.approve'
    ) THEN
        RAISE EXCEPTION 'V77: expected V76 (#532) to have taken 43000000-...-003';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id IN ('43000000-0000-0000-0000-000000000004',
                     '43000000-0000-0000-0000-000000000005',
                     '43000000-0000-0000-0000-000000000006')
           OR permission_code IN ('bylaw.view', 'bylaw.propose', 'bylaw.approve')
    ) THEN
        RAISE EXCEPTION 'V77: 43000000-...-004 to -006 or a bylaw code is already taken';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V77: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
END $$;

CREATE TABLE public.bylaw_policy_version (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    version_number INTEGER NOT NULL,
    status TEXT NOT NULL,
    effective_from DATE NOT NULL,
    effective_to DATE,
    proposed_by UUID NOT NULL,
    proposed_at TIMESTAMPTZ NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_bylaw_policy_version_guid UNIQUE (guid),
    CONSTRAINT uq_bylaw_policy_version_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_bylaw_policy_version_number UNIQUE (organisation_id, version_number),
    CONSTRAINT fk_bylaw_policy_version_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT chk_bylaw_policy_version_number CHECK (version_number > 0),
    CONSTRAINT chk_bylaw_policy_version_window
        CHECK (effective_to IS NULL OR effective_to >= effective_from),
    CONSTRAINT chk_bylaw_policy_version_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN', 'SUPERSEDED')),
    CONSTRAINT chk_bylaw_policy_version_superseded_closed
        CHECK (status <> 'SUPERSEDED' OR effective_to IS NOT NULL),
    CONSTRAINT chk_bylaw_policy_version_decision
        CHECK ((status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL)
            OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    CONSTRAINT chk_bylaw_policy_version_second_actor
        CHECK (status NOT IN ('APPROVED', 'REJECTED', 'SUPERSEDED') OR decided_by <> proposed_by),
    CONSTRAINT chk_bylaw_policy_version_withdrawn
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    CONSTRAINT chk_bylaw_policy_version_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_bylaw_policy_version_row_version CHECK (row_version >= 0),
    CONSTRAINT ex_bylaw_policy_version_no_overlap EXCLUDE USING gist (
        organisation_id extensions.gist_uuid_ops WITH =,
        daterange(effective_from, effective_to, '[]') WITH &&
    ) WHERE (status IN ('APPROVED', 'SUPERSEDED'))
);

CREATE UNIQUE INDEX uq_bylaw_policy_version_pending
    ON public.bylaw_policy_version (organisation_id)
    WHERE status = 'PENDING';

CREATE TABLE public.bylaw_parameter (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    policy_version_id UUID NOT NULL,
    parameter_key TEXT NOT NULL,
    value JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    CONSTRAINT uq_bylaw_parameter_guid UNIQUE (guid),
    CONSTRAINT uq_bylaw_parameter_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_bylaw_parameter_key UNIQUE (organisation_id, policy_version_id, parameter_key),
    CONSTRAINT fk_bylaw_parameter_version
        FOREIGN KEY (organisation_id, policy_version_id)
        REFERENCES public.bylaw_policy_version (organisation_id, id),
    CONSTRAINT chk_bylaw_parameter_key CHECK (parameter_key ~ '^[a-z][a-z0-9_]{1,63}$')
);

COMMENT ON TABLE public.bylaw_policy_version IS
    'A tenant''s by-law version (ADR 0062 D6, P13): proposed whole, approved or rejected by a '
    'second person or withdrawn by its proposer, superseded by the next; never deleted.';
COMMENT ON TABLE public.bylaw_parameter IS
    'The values of a by-law version, typed by the closed catalogue in code; never rewritten.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.bylaw_policy_version FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.bylaw_policy_version TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (status, effective_to, decided_by, decided_at, decision_reason, '
        || 'updated_at, updated_by, row_version) ON TABLE public.bylaw_policy_version TO %I',
        app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.bylaw_parameter FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.bylaw_parameter TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    checked text;
    privilege text;
    updatable text[];
    expected text[];
BEGIN
    FOREACH checked IN ARRAY ARRAY['bylaw_policy_version', 'bylaw_parameter'] LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked, 'INSERT')
        THEN
            RAISE EXCEPTION 'V77 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, checked;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || checked, privilege) THEN
                RAISE EXCEPTION 'V77 post-condition failed: % holds table-level % on %',
                    app_role, privilege, checked;
            END IF;
        END LOOP;
    END LOOP;
    SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name) INTO updatable
    FROM information_schema.columns c
    WHERE c.table_schema = 'public' AND c.table_name = 'bylaw_policy_version'
      AND pg_catalog.has_column_privilege(app_role, 'public.bylaw_policy_version',
          c.column_name, 'UPDATE');
    SELECT pg_catalog.array_agg(col ORDER BY col) INTO expected
    FROM unnest(ARRAY['decided_at', 'decided_by', 'decision_reason', 'effective_to', 'row_version',
        'status', 'updated_at', 'updated_by']) AS col;
    IF updatable IS DISTINCT FROM expected THEN
        RAISE EXCEPTION 'V77 post-condition failed: % may update % on bylaw_policy_version',
            app_role, updatable;
    END IF;
    IF EXISTS (
        SELECT 1 FROM information_schema.columns c
        WHERE c.table_schema = 'public' AND c.table_name = 'bylaw_parameter'
          AND pg_catalog.has_column_privilege(app_role, 'public.bylaw_parameter',
              c.column_name, 'UPDATE')
    ) THEN
        RAISE EXCEPTION 'V77 post-condition failed: % may update a bylaw_parameter column',
            app_role;
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permissions (ADR 0062 "Permissions", block 43000000-..., module member)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('43000000-0000-0000-0000-000000000004', 'bylaw.view', 'View by-laws', 'member',
     'Read the by-law versions of the tenant with their status and approvers (ADR 0062 D6).',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('43000000-0000-0000-0000-000000000005', 'bylaw.propose', 'Propose by-laws', 'member',
     'Propose a by-law version, and withdraw one of your own proposals (ADR 0062 P13).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('43000000-0000-0000-0000-000000000006', 'bylaw.approve', 'Approve by-laws', 'member',
     'Approve or reject a by-law version another person proposed (ADR 0062 P13).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'bylaw.view'
WHERE mutation.permission_code IN ('bylaw.propose', 'bylaw.approve')
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23): all three codes.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code IN ('bylaw.view', 'bylaw.propose', 'bylaw.approve')
ON CONFLICT DO NOTHING;

-- Every seeded tenant administrator and the bootstrap local-admin hold the three codes (V23's
-- rule). No other seeded bundle receives one.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT r.organisation_id, r.id, p.id, NOW(), NOW(), NOW()
FROM role r
CROSS JOIN permission p
WHERE r.system_role
  AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
  AND (
      r.role_code = 'TENANT_ADMIN'
      OR (r.role_code = 'local-admin'
          AND r.organisation_id = '22222222-2222-2222-2222-222222222222')
  )
  AND p.permission_code IN ('bylaw.view', 'bylaw.propose', 'bylaw.approve')
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    seeded BIGINT;
    paired BIGINT;
    held BIGINT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded FROM public.permission
    WHERE module_code = 'member' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND ((id = '43000000-0000-0000-0000-000000000004' AND permission_code = 'bylaw.view'
            AND kind = 'VIEW' AND risk_level = 'LOW')
        OR (id = '43000000-0000-0000-0000-000000000005' AND permission_code = 'bylaw.propose'
            AND kind = 'MUTATION' AND risk_level = 'HIGH')
        OR (id = '43000000-0000-0000-0000-000000000006' AND permission_code = 'bylaw.approve'
            AND kind = 'MUTATION' AND risk_level = 'HIGH'));
    IF seeded <> 3 THEN
        RAISE EXCEPTION 'V77 post-condition failed: the three by-law permissions are not seeded '
            'as planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE v.permission_code = 'bylaw.view'
      AND m.permission_code IN ('bylaw.propose', 'bylaw.approve');
    IF paired <> 2 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code LIKE 'bylaw.%') <> 2 THEN
        RAISE EXCEPTION 'V77 post-condition failed: expected exactly two view requirements for '
            'the by-law mutations, found %', paired;
    END IF;

    SELECT COUNT(*) INTO held FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN ('bylaw.view', 'bylaw.propose', 'bylaw.approve')
      AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    IF held <> 3 THEN
        RAISE EXCEPTION 'V77 post-condition failed: PLATFORM_SUPER_ADMIN holds % of 3 by-law '
            'codes', held;
    END IF;

    SELECT COUNT(*) INTO missing
    FROM public.role r
    WHERE r.system_role
      AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
      AND (r.role_code = 'TENANT_ADMIN'
           OR (r.role_code = 'local-admin'
               AND r.organisation_id = '22222222-2222-2222-2222-222222222222'))
      AND (SELECT COUNT(*) FROM public.role_permission rp
           JOIN public.permission p ON p.id = rp.permission_id
           WHERE rp.role_id = r.id
             AND p.permission_code IN ('bylaw.view', 'bylaw.propose', 'bylaw.approve')) <> 3;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V77 post-condition failed: % tenant administrator role(s) lack a by-law '
            'code', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN ('bylaw.view', 'bylaw.propose', 'bylaw.approve')
      AND r.id <> '50000000-0000-0000-0000-000000000001'
      AND r.system_role
      AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222')));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V77 post-condition failed: % grant(s) of a by-law code sit outside the '
            'administrator roles', widened;
    END IF;
END $$;
