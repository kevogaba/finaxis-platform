-- Issue #540 (E2.10, epic #530): employers and employments.
-- Design authority: docs/database/member-erd.md ("Parties and employment") and ADR 0062 (P8, P11,
-- P15). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS, in two parts.
--   1. employer (a tenant's employer register: registered, changed, deactivated or reactivated by
--      one person, approved or rejected by another or withdrawn by its proposer) and
--      member_employment (a member's employment periods; the payroll number is an envelope with a
--      blind index).
--   2. The permission section (from the marker to the end): employer.view, employer.manage and
--      employer.approve (ids 010 to 012 of the 43000000-... block), their view requirements and
--      their grants to the administrator roles (V23's rule).
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT, and a
-- column-level UPDATE on only what the application rewrites (an employer's state, an employment's
-- end and its re-keyed envelope). No DELETE: a removed employment is ended, and a rejected employer
-- is kept.
--
-- RE-RUNS. Part 1 is not re-runnable (its pre-condition refuses a second run). Part 2 is idempotent
-- (ON CONFLICT DO NOTHING) and its test re-runs it alone (EmployerPermissionMigrationTests). Pre-
-- and post-conditions are asserted in-file.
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
        RAISE EXCEPTION 'V84: the application role % does not exist; V42 creates it', app_role;
    END IF;
    SELECT pg_catalog.array_agg(t ORDER BY t) INTO existing
    FROM unnest(ARRAY['employer', 'member_employment']) AS t
    WHERE pg_catalog.to_regclass('public.' || t) IS NOT NULL;
    IF existing IS NOT NULL THEN
        RAISE EXCEPTION 'V84: tables % already exist', array_to_string(existing, ', ');
    END IF;
    IF NOT EXISTS (
        SELECT 1
        FROM pg_catalog.pg_opclass oc
        JOIN pg_catalog.pg_namespace ns ON ns.oid = oc.opcnamespace
        JOIN pg_catalog.pg_am am ON am.oid = oc.opcmethod
        WHERE ns.nspname = 'extensions' AND am.amname = 'gist' AND oc.opcname = 'gist_uuid_ops'
    ) OR NOT EXISTS (
        SELECT 1
        FROM pg_catalog.pg_opclass oc
        JOIN pg_catalog.pg_namespace ns ON ns.oid = oc.opcnamespace
        JOIN pg_catalog.pg_am am ON am.oid = oc.opcmethod
        WHERE ns.nspname = 'extensions' AND am.amname = 'gist' AND oc.opcname = 'gist_bytea_ops'
    ) THEN
        RAISE EXCEPTION 'V84: gist_uuid_ops or gist_bytea_ops is missing from schema '
            'extensions (btree_gist, V6). The operator step: CREATE EXTENSION btree_gist SCHEMA '
            'extensions; or ALTER EXTENSION btree_gist SET SCHEMA extensions;';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id IN ('43000000-0000-0000-0000-000000000010',
                     '43000000-0000-0000-0000-000000000011',
                     '43000000-0000-0000-0000-000000000012')
           OR permission_code IN ('employer.view', 'employer.manage', 'employer.approve')
    ) THEN
        RAISE EXCEPTION 'V84: 43000000-...-010 to -012 or an employer code is already taken';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V84: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
END $$;

CREATE TABLE public.employer (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    code TEXT NOT NULL,
    name TEXT NOT NULL,
    check_off_code TEXT,
    status TEXT NOT NULL,
    proposed_name TEXT,
    proposed_check_off_code TEXT,
    proposed_status TEXT,
    proposed_by UUID NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    proposal_withdrawn BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_employer_guid UNIQUE (guid),
    CONSTRAINT uq_employer_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_employer_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT chk_employer_code CHECK (char_length(code) BETWEEN 1 AND 40),
    CONSTRAINT chk_employer_name CHECK (char_length(name) BETWEEN 1 AND 200
        AND (proposed_name IS NULL OR char_length(proposed_name) BETWEEN 1 AND 200)),
    CONSTRAINT chk_employer_check_off_code CHECK (
        (check_off_code IS NULL OR char_length(check_off_code) BETWEEN 1 AND 40)
        AND (proposed_check_off_code IS NULL
            OR char_length(proposed_check_off_code) BETWEEN 1 AND 40)),
    CONSTRAINT chk_employer_status
        CHECK (status IN ('PENDING_APPROVAL', 'ACTIVE', 'REJECTED', 'INACTIVE', 'WITHDRAWN')),
    CONSTRAINT chk_employer_proposed_code
        CHECK (proposed_check_off_code IS NULL OR proposed_name IS NOT NULL),
    CONSTRAINT chk_employer_proposed_status CHECK (proposed_status IS NULL OR (
        status IN ('ACTIVE', 'INACTIVE') AND proposed_status IN ('ACTIVE', 'INACTIVE')
        AND proposed_status <> status)),
    CONSTRAINT chk_employer_one_proposal
        CHECK (proposed_name IS NULL OR proposed_status IS NULL),
    CONSTRAINT chk_employer_decision CHECK ((decided_by IS NULL) = (decided_at IS NULL)),
    -- Undecided exactly while the registration or a change waits for its second person.
    CONSTRAINT chk_employer_pending CHECK ((decided_by IS NULL) = (status = 'PENDING_APPROVAL'
        OR proposed_name IS NOT NULL OR proposed_status IS NOT NULL)),
    -- The proposer ends a proposal only by withdrawing it, and nobody else withdraws one.
    CONSTRAINT chk_employer_second_actor
        CHECK (decided_by IS NULL OR (decided_by = proposed_by) = proposal_withdrawn),
    CONSTRAINT chk_employer_withdrawn CHECK (
        (status <> 'WITHDRAWN' OR proposal_withdrawn)
        AND (NOT proposal_withdrawn OR (decided_by IS NOT NULL AND decision_reason IS NULL
            AND status <> 'REJECTED'))),
    CONSTRAINT chk_employer_rejected_reason CHECK (
        (status <> 'REJECTED' OR decision_reason IS NOT NULL)
        AND (decision_reason IS NULL OR (decided_by IS NOT NULL
            AND char_length(decision_reason) BETWEEN 1 AND 500
            AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_employer_row_version CHECK (row_version >= 0)
);

-- A rejected or withdrawn registration frees its code.
CREATE UNIQUE INDEX uq_employer_code
    ON public.employer (organisation_id, code)
    WHERE status NOT IN ('REJECTED', 'WITHDRAWN');
CREATE INDEX idx_employer_check_off
    ON public.employer (organisation_id, check_off_code);

CREATE TABLE public.member_employment (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    member_id UUID NOT NULL,
    employer_id UUID NOT NULL,
    payroll_number_enc TEXT,
    payroll_blind_index BYTEA,
    from_date DATE NOT NULL,
    to_date DATE,
    ended_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_member_employment_guid UNIQUE (guid),
    CONSTRAINT uq_member_employment_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_member_employment_member
        FOREIGN KEY (organisation_id, member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT fk_member_employment_employer
        FOREIGN KEY (organisation_id, employer_id)
        REFERENCES public.employer (organisation_id, id),
    CONSTRAINT chk_member_employment_period CHECK (to_date IS NULL OR to_date >= from_date),
    CONSTRAINT chk_member_employment_payroll CHECK (
        (payroll_number_enc IS NULL) = (payroll_blind_index IS NULL)
        AND (payroll_blind_index IS NULL OR octet_length(payroll_blind_index) = 32)),
    CONSTRAINT chk_member_employment_row_version CHECK (row_version >= 0),
    CONSTRAINT ex_member_employment_no_overlap EXCLUDE USING gist (
        organisation_id extensions.gist_uuid_ops WITH =,
        member_id extensions.gist_uuid_ops WITH =,
        employer_id extensions.gist_uuid_ops WITH =,
        daterange(from_date, to_date, '[]') WITH &&
    ) WHERE (ended_at IS NULL),
    -- A payroll number is one employment's on each day, per employer; an erased one holds none.
    CONSTRAINT ex_member_employment_payroll EXCLUDE USING gist (
        organisation_id extensions.gist_uuid_ops WITH =,
        employer_id extensions.gist_uuid_ops WITH =,
        payroll_blind_index extensions.gist_bytea_ops WITH =,
        daterange(from_date, to_date, '[]') WITH &&
    ) WHERE (ended_at IS NULL)
);

CREATE INDEX idx_member_employment_employer
    ON public.member_employment (organisation_id, employer_id, member_id);
CREATE INDEX idx_member_employment_member
    ON public.member_employment (organisation_id, member_id);

COMMENT ON TABLE public.employer IS
    'A tenant''s employers (ADR 0062 P15): every registration and change needs a second person.';
COMMENT ON TABLE public.member_employment IS
    'A member''s employment periods; a removed one is ended, never deleted.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    checked text;
    privilege text;
BEGIN
    FOREACH checked IN ARRAY ARRAY['employer', 'member_employment'] LOOP
        EXECUTE format('REVOKE ALL ON TABLE public.%I FROM %I', checked, app_role);
        EXECUTE format('GRANT SELECT, INSERT ON TABLE public.%I TO %I', checked, app_role);
    END LOOP;
    EXECUTE format(
        'GRANT UPDATE (name, check_off_code, status, proposed_name, proposed_check_off_code, '
            'proposed_status, proposed_by, decided_by, decided_at, decision_reason, '
            'proposal_withdrawn, '
            'updated_at, updated_by, row_version) ON TABLE public.employer TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (payroll_number_enc, ended_at, updated_at, updated_by, row_version) '
            'ON TABLE public.member_employment TO %I', app_role);
    FOREACH checked IN ARRAY ARRAY['employer', 'member_employment'] LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked, 'INSERT')
            OR NOT pg_catalog.has_column_privilege(
                app_role, 'public.' || checked, 'row_version', 'UPDATE')
        THEN
            RAISE EXCEPTION 'V84 post-condition failed: % lacks a privilege on %',
                app_role, checked;
        END IF;
        FOREACH privilege IN ARRAY
            ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || checked, privilege) THEN
                RAISE EXCEPTION 'V84 post-condition failed: % holds % on %',
                    app_role, privilege, checked;
            END IF;
        END LOOP;
    END LOOP;
    IF pg_catalog.has_column_privilege(app_role, 'public.employer', 'code', 'UPDATE')
        OR pg_catalog.has_column_privilege(
            app_role, 'public.member_employment', 'payroll_blind_index', 'UPDATE')
    THEN
        RAISE EXCEPTION 'V84 post-condition failed: % may rewrite an identity column', app_role;
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permissions (ADR 0062 "Permissions", block 43000000-..., module member)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('43000000-0000-0000-0000-000000000010', 'employer.view', 'View employers', 'member',
     'Read the employer register and its pending changes (ADR 0062 P15).',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('43000000-0000-0000-0000-000000000011', 'employer.manage', 'Manage employers', 'member',
     'Register an employer and propose a change, deactivation or reactivation (ADR 0062 P15).',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('43000000-0000-0000-0000-000000000012', 'employer.approve', 'Approve employers', 'member',
     'Approve or reject an employer or a change another person proposed (ADR 0062 P15).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'employer.view'
WHERE mutation.permission_code IN ('employer.manage', 'employer.approve')
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23): all three codes.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code IN ('employer.view', 'employer.manage', 'employer.approve')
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
  AND p.permission_code IN ('employer.view', 'employer.manage', 'employer.approve')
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
      AND ((id = '43000000-0000-0000-0000-000000000010' AND permission_code = 'employer.view'
            AND kind = 'VIEW' AND risk_level = 'LOW')
        OR (id = '43000000-0000-0000-0000-000000000011' AND permission_code = 'employer.manage'
            AND kind = 'MUTATION' AND risk_level = 'MEDIUM')
        OR (id = '43000000-0000-0000-0000-000000000012' AND permission_code = 'employer.approve'
            AND kind = 'MUTATION' AND risk_level = 'HIGH'));
    IF seeded <> 3 THEN
        RAISE EXCEPTION 'V84 post-condition failed: the three employer permissions are not seeded '
            'as planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE v.permission_code = 'employer.view'
      AND m.permission_code IN ('employer.manage', 'employer.approve');
    IF paired <> 2 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code LIKE 'employer.%') <> 2 THEN
        RAISE EXCEPTION 'V84 post-condition failed: expected exactly two view requirements for '
            'the employer mutations, found %', paired;
    END IF;

    SELECT COUNT(*) INTO held FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN ('employer.view', 'employer.manage', 'employer.approve')
      AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    IF held <> 3 THEN
        RAISE EXCEPTION 'V84 post-condition failed: PLATFORM_SUPER_ADMIN holds % of 3 employer '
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
             AND p.permission_code IN
                 ('employer.view', 'employer.manage', 'employer.approve')) <> 3;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V84 post-condition failed: % tenant administrator role(s) lack an '
            'employer code', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN ('employer.view', 'employer.manage', 'employer.approve')
      AND r.id <> '50000000-0000-0000-0000-000000000001'
      AND r.system_role
      AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222')));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V84 post-condition failed: % grant(s) of an employer code sit outside the '
            'administrator roles', widened;
    END IF;
END $$;
