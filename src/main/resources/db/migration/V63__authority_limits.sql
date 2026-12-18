-- Issue #508 (E0.11, epic #501): authority limits per role and per user.
-- Design authority: docs/database/regulatory-erd.md ("Column definitions for the #508 table",
-- "Permissions: the 42000000-... block", "Database privileges, summary") and ADR 0060 (D10 opt-in,
-- W5 the check, Q11 the highest role limit applies, Q12 the self rule). If this file and the ERD
-- disagree, correct this file forward.
--
-- WHAT IT ADDS, in two parts.
--   1. The table part (from the top of this file to the start of the permission section):
--      authority_limit, the largest amount a role or a user may approve (JOURNAL_APPROVE) or
--      reverse (JOURNAL_REVERSE) in the tenant's functional currency (SASRA App. 6). A subject is
--      a ROLE or a USER; subject_key is COALESCE(role_id, user_id), so the exclusion constraint
--      can key on it. Proposed by one person, approved or rejected by another, or withdrawn by its
--      proposer (V53's maker-checker shape, no transition log). A change is a successor: a window
--      that overlaps no other approved window of the same subject, class and currency, enforced by
--      an exclusion constraint over btree_gist operator classes in schema extensions (V6).
--   2. The permission section (from the marker to the end): the three permissions
--      authority_limit.view, .propose and .approve (ids 011 to 013, ERD "Permissions: the
--      42000000-... block"), their view requirements, and their grants to the administrator roles
--      (ADR 0060 Q12).
--
-- GRANTS. Part 1 grants SELECT and INSERT, after a REVOKE ALL (V42's default privileges would give
-- full DML). A column-level UPDATE on the decision and supersession columns only (status,
-- effective_to, decided_by, decided_at, decision_reason, updated_at, updated_by, row_version). The
-- subject, class, currency, amount, start and proposer are never rewritten, and no row is deleted.
--
-- RE-RUNS. Part 1 is not re-runnable: its pre-condition refuses a second application, so it runs
-- once. Part 2 is idempotent (ON CONFLICT DO NOTHING) and its test re-runs that section alone
-- (AuthorityLimitPermissionMigrationTests). Pre- and post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent).

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    missing_opclasses text[];
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V63: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.authority_limit') IS NOT NULL THEN
        RAISE EXCEPTION 'V63: table authority_limit already exists';
    END IF;
    -- The exclusion constraint names these operator classes. btree_gist installs them in
    -- extensions (V6); a missing one would fail the CREATE TABLE below, so name it first.
    SELECT pg_catalog.array_agg(expected.opcname ORDER BY expected.opcname) INTO missing_opclasses
    FROM unnest(ARRAY['gist_uuid_ops', 'gist_text_ops', 'gist_bpchar_ops'])
        AS expected(opcname)
    WHERE NOT EXISTS (
        SELECT 1
        FROM pg_catalog.pg_opclass oc
        JOIN pg_catalog.pg_namespace ns ON ns.oid = oc.opcnamespace
        JOIN pg_catalog.pg_am am ON am.oid = oc.opcmethod
        WHERE ns.nspname = 'extensions'
          AND am.amname = 'gist'
          AND oc.opcname = expected.opcname
    );
    IF missing_opclasses IS NOT NULL THEN
        RAISE EXCEPTION 'V63: the gist operator classes % are missing from schema extensions '
            '(btree_gist, V6). The operator step: CREATE EXTENSION btree_gist SCHEMA extensions; '
            'or, if btree_gist is installed elsewhere, ALTER EXTENSION btree_gist SET SCHEMA '
            'extensions;', array_to_string(missing_opclasses, ', ');
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.permission
        WHERE id = '42000000-0000-0000-0000-000000000010'
          AND permission_code = 'business_calendar.approve'
    ) THEN
        RAISE EXCEPTION 'V63: expected V62 (#507) to have taken 42000000-...-010';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id IN ('42000000-0000-0000-0000-000000000011',
                     '42000000-0000-0000-0000-000000000012',
                     '42000000-0000-0000-0000-000000000013')
           OR permission_code IN ('authority_limit.view', 'authority_limit.propose',
                                  'authority_limit.approve')
    ) THEN
        RAISE EXCEPTION 'V63: 42000000-...-011 to -013 or an authority_limit code is already taken';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V63: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
END $$;

CREATE TABLE public.authority_limit (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    subject_type TEXT NOT NULL,
    role_id UUID,
    user_id UUID,
    subject_key UUID NOT NULL GENERATED ALWAYS AS (COALESCE(role_id, user_id)) STORED,
    operation_class TEXT NOT NULL,
    currency_code CHAR(3) NOT NULL,
    max_amount NUMERIC(23, 6) NOT NULL,
    effective_from DATE NOT NULL,
    effective_to DATE,
    status TEXT NOT NULL,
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
    CONSTRAINT uq_authority_limit_guid UNIQUE (guid),
    CONSTRAINT uq_authority_limit_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_authority_limit_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_authority_limit_role
        FOREIGN KEY (organisation_id, role_id) REFERENCES public.role (organisation_id, id),
    CONSTRAINT fk_authority_limit_user FOREIGN KEY (user_id) REFERENCES public.user_account (id),
    CONSTRAINT chk_authority_limit_subject CHECK (
        (subject_type = 'ROLE' AND role_id IS NOT NULL AND user_id IS NULL)
        OR (subject_type = 'USER' AND user_id IS NOT NULL AND role_id IS NULL)),
    CONSTRAINT chk_authority_limit_operation_class
        CHECK (operation_class ~ '^[A-Z][A-Z0-9_]{1,63}$'),
    CONSTRAINT chk_authority_limit_currency CHECK (currency_code ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_authority_limit_amount CHECK (max_amount >= 0),
    CONSTRAINT chk_authority_limit_window
        CHECK (effective_to IS NULL OR effective_to >= effective_from),
    CONSTRAINT chk_authority_limit_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN', 'SUPERSEDED')),
    CONSTRAINT chk_authority_limit_superseded_closed
        CHECK (status <> 'SUPERSEDED' OR effective_to IS NOT NULL),
    CONSTRAINT chk_authority_limit_decision
        CHECK ((status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL)
            OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    CONSTRAINT chk_authority_limit_second_actor
        CHECK (status NOT IN ('APPROVED', 'REJECTED', 'SUPERSEDED') OR decided_by <> proposed_by),
    CONSTRAINT chk_authority_limit_withdrawn_by_proposer
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    CONSTRAINT chk_authority_limit_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_authority_limit_version CHECK (row_version >= 0),
    CONSTRAINT ex_authority_limit_no_overlap EXCLUDE USING gist (
        organisation_id extensions.gist_uuid_ops WITH =,
        subject_key extensions.gist_uuid_ops WITH =,
        operation_class extensions.gist_text_ops WITH =,
        currency_code extensions.gist_bpchar_ops WITH =,
        daterange(effective_from, effective_to, '[]') WITH &&
    ) WHERE (status IN ('APPROVED', 'SUPERSEDED'))
);

CREATE UNIQUE INDEX uq_authority_limit_pending
    ON public.authority_limit (organisation_id, subject_key, operation_class, currency_code)
    WHERE status = 'PENDING';
CREATE INDEX idx_authority_limit_lookup
    ON public.authority_limit (organisation_id, operation_class, subject_key, effective_from DESC)
    WHERE status IN ('APPROVED', 'SUPERSEDED');

COMMENT ON TABLE public.authority_limit IS
    'The largest amount a role or a user may approve or reverse for one operation class, in the '
    'tenant''s functional currency (ADR 0060 D10, W5, Q11). Opt-in: with no approved limit in '
    'force for a class, behaviour is unchanged. A change is a successor, never an update of the '
    'amount; proposed, approved or rejected and withdrawn by maker-checker, never deleted.';
COMMENT ON COLUMN public.authority_limit.subject_key IS
    'COALESCE(role_id, user_id), generated: the one subject column the exclusion constraint keys '
    'on (ERD #508).';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.authority_limit FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.authority_limit TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (status, effective_to, decided_by, decided_at, decision_reason, '
        || 'updated_at, updated_by, row_version) ON TABLE public.authority_limit TO %I',
        app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    privilege text;
    updatable text[];
    expected text[];
BEGIN
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.authority_limit', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.authority_limit', 'INSERT')
    THEN
        RAISE EXCEPTION 'V63 post-condition failed: % must hold SELECT, INSERT on '
            'authority_limit', app_role;
    END IF;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER'] LOOP
        IF pg_catalog.has_table_privilege(app_role, 'public.authority_limit', privilege) THEN
            RAISE EXCEPTION 'V63 post-condition failed: % holds table-level % on authority_limit',
                app_role, privilege;
        END IF;
    END LOOP;
    SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name) INTO updatable
    FROM information_schema.columns c
    WHERE c.table_schema = 'public' AND c.table_name = 'authority_limit'
      AND pg_catalog.has_column_privilege(app_role, 'public.authority_limit',
          c.column_name, 'UPDATE');
    SELECT pg_catalog.array_agg(col ORDER BY col) INTO expected
    FROM unnest(ARRAY['decided_at', 'decided_by', 'decision_reason', 'effective_to', 'row_version',
        'status', 'updated_at', 'updated_by']) AS col;
    IF updatable IS DISTINCT FROM expected THEN
        RAISE EXCEPTION 'V63 post-condition failed: % may update % on authority_limit',
            app_role, updatable;
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permissions (ERD "Permissions: the 42000000-... block", ids 011 to 013; ADR 0060 Q11, Q12)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('42000000-0000-0000-0000-000000000011', 'authority_limit.view', 'View authority limits', 'iam',
     'Read the authority limits of the tenant by role and by user, with their status and their '
     || 'approvers (ADR 0060 D10, Q11).',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('42000000-0000-0000-0000-000000000012', 'authority_limit.propose', 'Propose authority limits',
     'iam',
     'Propose an authority limit for a role or a user, and withdraw one of your own proposals '
     || '(ADR 0060 W5, Q11). Held by the administrators only (Q12).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('42000000-0000-0000-0000-000000000013', 'authority_limit.approve', 'Approve authority limits',
     'iam',
     'Approve or reject an authority limit another person proposed. Granting a limit to oneself or '
     || 'to a role one holds also needs user.assign_self (ADR 0060 Q12).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'authority_limit.view'
WHERE mutation.permission_code IN ('authority_limit.propose', 'authority_limit.approve')
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23): all three codes.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code IN ('authority_limit.view', 'authority_limit.propose',
    'authority_limit.approve')
ON CONFLICT DO NOTHING;

-- Every seeded tenant administrator and the bootstrap local-admin hold the three codes (V23's
-- rule). No other seeded bundle receives one: ACCOUNTING_APPROVER is named here on purpose, since
-- it may approve journals but may not set the limits that govern them (ADR 0060 Q12).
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
  AND p.permission_code IN ('authority_limit.view', 'authority_limit.propose',
      'authority_limit.approve')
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
    WHERE (id = '42000000-0000-0000-0000-000000000011'
           AND permission_code = 'authority_limit.view' AND kind = 'VIEW'
           AND grant_scope = 'TENANT' AND risk_level = 'LOW' AND module_code = 'iam'
           AND status = 'ACTIVE')
       OR (id = '42000000-0000-0000-0000-000000000012'
           AND permission_code = 'authority_limit.propose' AND kind = 'MUTATION'
           AND grant_scope = 'TENANT' AND risk_level = 'HIGH' AND module_code = 'iam'
           AND status = 'ACTIVE')
       OR (id = '42000000-0000-0000-0000-000000000013'
           AND permission_code = 'authority_limit.approve' AND kind = 'MUTATION'
           AND grant_scope = 'TENANT' AND risk_level = 'HIGH' AND module_code = 'iam'
           AND status = 'ACTIVE');
    IF seeded <> 3 THEN
        RAISE EXCEPTION 'V63 post-condition failed: the three authority limit permissions are not '
            'seeded as planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE v.permission_code = 'authority_limit.view'
      AND m.permission_code IN ('authority_limit.propose', 'authority_limit.approve');
    IF paired <> 2 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code LIKE 'authority\_limit%') <> 2 THEN
        RAISE EXCEPTION 'V63 post-condition failed: expected exactly two view requirements for '
            'the authority limit mutations, found %', paired;
    END IF;

    SELECT COUNT(*) INTO held FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN ('authority_limit.view', 'authority_limit.propose',
        'authority_limit.approve')
      AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    IF held <> 3 THEN
        RAISE EXCEPTION 'V63 post-condition failed: PLATFORM_SUPER_ADMIN holds % of 3 authority '
            'limit codes', held;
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
             AND p.permission_code IN ('authority_limit.view', 'authority_limit.propose',
                 'authority_limit.approve')) <> 3;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V63 post-condition failed: % tenant administrator role(s) lack an '
            'authority limit code', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN ('authority_limit.view', 'authority_limit.propose',
        'authority_limit.approve')
      AND r.id <> '50000000-0000-0000-0000-000000000001'
      AND r.system_role
      AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222')));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V63 post-condition failed: % grant(s) of an authority limit code sit '
            'outside the administrator roles', widened;
    END IF;
END $$;
