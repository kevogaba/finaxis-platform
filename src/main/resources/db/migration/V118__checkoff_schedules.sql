-- Issue #575 (E4.9, epic #566): check-off cycles and the lines of their schedules.
-- Design authority: docs/database/payments-erd.md ("Check-off (#575, #581)") and ADR 0067 (M15).
-- If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS, in two parts.
--   1. checkoff_cycle (one employer's deductions of one month) and checkoff_schedule_line (what is
--      expected of each member in it, and who was left out and why).
--   2. The permission section (from the marker to the end): two codes (ids 022 and 023 of the
--      45000000-... block), their view requirement and their grants to the administrator roles
--      (V23's rule).
--
-- FOR LATER. REMITTED, RECONCILED and CLOSED, and closed_at, are written by #581.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT on both,
-- and a column-level UPDATE of a cycle's progress. A line is never rewritten: a schedule that is
-- built again writes the lines of its next run. No DELETE.
--
-- RE-RUNS. Part 1 is not re-runnable (the pre-condition refuses a second run). Part 2 is
-- idempotent (ON CONFLICT DO NOTHING) and its test re-runs it alone
-- (CheckoffPermissionMigrationTests). Pre- and post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent). It adds tables only, so it is safe on tenants
-- in use.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    existing text[];
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V118: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.receipt') IS NULL THEN
        RAISE EXCEPTION 'V118 expects receipt (V117)';
    END IF;
    SELECT pg_catalog.array_agg(t ORDER BY t) INTO existing
    FROM unnest(ARRAY['checkoff_cycle', 'checkoff_schedule_line']) AS t
    WHERE pg_catalog.to_regclass('public.' || t) IS NOT NULL;
    IF existing IS NOT NULL THEN
        RAISE EXCEPTION 'V118: tables % already exist', array_to_string(existing, ', ');
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id IN ('45000000-0000-0000-0000-000000000022',
                     '45000000-0000-0000-0000-000000000023')
           OR permission_code IN ('checkoff.view', 'checkoff.prepare')
    ) THEN
        RAISE EXCEPTION 'V118: 45000000-...-022, -023 or one of its codes is already taken';
    END IF;
END $$;

CREATE TABLE public.checkoff_cycle (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    employer_id UUID NOT NULL,
    period DATE NOT NULL,
    currency_code CHAR(3) NOT NULL,
    status TEXT NOT NULL,
    schedule_run INTEGER NOT NULL DEFAULT 0,
    schedule_profile_id UUID,
    schedule_as_of DATE,
    schedule_requested_by UUID,
    schedule_failure_code TEXT,
    schedule_object_id UUID,
    schedule_digest BYTEA,
    line_count INTEGER,
    excluded_count INTEGER,
    expected_amount NUMERIC(23, 6),
    scheduled_at TIMESTAMPTZ,
    closed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_checkoff_cycle_guid UNIQUE (guid),
    CONSTRAINT uq_checkoff_cycle_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_checkoff_cycle_period UNIQUE (organisation_id, employer_id, period),
    CONSTRAINT uq_checkoff_cycle_schedule_object UNIQUE (organisation_id, schedule_object_id),
    CONSTRAINT fk_checkoff_cycle_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_checkoff_cycle_employer
        FOREIGN KEY (organisation_id, employer_id)
        REFERENCES public.employer (organisation_id, id),
    CONSTRAINT fk_checkoff_cycle_profile
        FOREIGN KEY (organisation_id, schedule_profile_id)
        REFERENCES public.file_profile (organisation_id, id),
    CONSTRAINT fk_checkoff_cycle_schedule_object
        FOREIGN KEY (organisation_id, schedule_object_id)
        REFERENCES public.stored_object (organisation_id, id),
    CONSTRAINT chk_checkoff_cycle_period CHECK (EXTRACT(DAY FROM period) = 1),
    CONSTRAINT chk_checkoff_cycle_currency CHECK (currency_code ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_checkoff_cycle_status CHECK (status IN
        ('OPEN', 'BUILDING', 'SCHEDULED', 'REMITTED', 'RECONCILED', 'CLOSED')),
    -- What was asked for: by whom, in which layout and as of which business date.
    CONSTRAINT chk_checkoff_cycle_request CHECK (
        num_nonnulls(schedule_profile_id, schedule_as_of, schedule_requested_by)
            = CASE WHEN schedule_run > 0 THEN 3 ELSE 0 END
        AND schedule_run >= 0
        AND (schedule_run > 0 OR status IN ('OPEN', 'CLOSED'))),
    CONSTRAINT chk_checkoff_cycle_failure CHECK (
        schedule_failure_code IS NULL
        OR (schedule_failure_code IN ('NOTHING_EXPECTED', 'NOT_ENCODABLE', 'TOO_MANY_MEMBERS')
            AND status IN ('OPEN', 'CLOSED'))),
    -- The schedule is there whole from SCHEDULED on, and not at all before.
    CONSTRAINT chk_checkoff_cycle_schedule CHECK (
        CASE
            WHEN status IN ('OPEN', 'BUILDING') THEN
                num_nonnulls(schedule_object_id, schedule_digest, line_count, excluded_count,
                    expected_amount, scheduled_at) = 0
            WHEN status = 'CLOSED' THEN
                num_nonnulls(schedule_object_id, schedule_digest, line_count, excluded_count,
                    expected_amount, scheduled_at) IN (0, 6)
            ELSE num_nonnulls(schedule_object_id, schedule_digest, line_count, excluded_count,
                    expected_amount, scheduled_at) = 6
        END),
    CONSTRAINT chk_checkoff_cycle_counts CHECK (
        line_count > 0 AND excluded_count >= 0 AND expected_amount > 0
        AND octet_length(schedule_digest) = 32),
    CONSTRAINT chk_checkoff_cycle_closed CHECK ((closed_at IS NOT NULL) = (status = 'CLOSED')),
    CONSTRAINT chk_checkoff_cycle_row_version CHECK (row_version >= 0)
);

CREATE INDEX idx_checkoff_cycle_recent
    ON public.checkoff_cycle (organisation_id, period DESC, id DESC);

CREATE TABLE public.checkoff_schedule_line (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    checkoff_cycle_id UUID NOT NULL,
    schedule_run INTEGER NOT NULL,
    member_id UUID NOT NULL,
    obligation_type TEXT,
    obligation_reference TEXT,
    expected_amount NUMERIC(23, 6) NOT NULL,
    overdue_amount NUMERIC(23, 6) NOT NULL,
    excluded_reason TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    CONSTRAINT uq_checkoff_schedule_line_guid UNIQUE (guid),
    CONSTRAINT uq_checkoff_schedule_line_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_checkoff_schedule_line_obligation UNIQUE NULLS NOT DISTINCT
        (organisation_id, checkoff_cycle_id, schedule_run, member_id, obligation_type,
            obligation_reference),
    CONSTRAINT fk_checkoff_schedule_line_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_checkoff_schedule_line_cycle
        FOREIGN KEY (organisation_id, checkoff_cycle_id)
        REFERENCES public.checkoff_cycle (organisation_id, id),
    CONSTRAINT fk_checkoff_schedule_line_member
        FOREIGN KEY (organisation_id, member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT chk_checkoff_schedule_line_run CHECK (schedule_run > 0),
    CONSTRAINT chk_checkoff_schedule_line_type
        CHECK (obligation_type IN ('FEE', 'LOAN', 'SHARES', 'DEPOSIT')),
    CONSTRAINT chk_checkoff_schedule_line_reference
        CHECK (char_length(obligation_reference) BETWEEN 1 AND 200),
    CONSTRAINT chk_checkoff_schedule_line_excluded
        CHECK (excluded_reason IN ('LEFT_EMPLOYER', 'NOT_ACTIVE', 'NO_PAYROLL_NUMBER')),
    CONSTRAINT chk_checkoff_schedule_line_content CHECK (
        CASE
            WHEN excluded_reason IS NULL THEN
                num_nonnulls(obligation_type, obligation_reference) = 2
                AND expected_amount > 0
                AND overdue_amount BETWEEN 0 AND expected_amount
            ELSE
                num_nonnulls(obligation_type, obligation_reference) = 0
                AND expected_amount = 0 AND overdue_amount = 0
        END)
);

COMMENT ON TABLE public.checkoff_cycle IS
    'What one employer is asked to deduct from its staff in one month, and pays (ADR 0067 M15).';
COMMENT ON COLUMN public.checkoff_cycle.schedule_run IS
    'How often the schedule was asked for; only the lines of this run count.';
COMMENT ON COLUMN public.checkoff_cycle.schedule_digest IS
    'SHA-256 of the lines: the same obligations give the same one.';
COMMENT ON TABLE public.checkoff_schedule_line IS
    'What a member should pay to one obligation, or why they are not on the list (M15).';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.checkoff_cycle FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.checkoff_cycle TO %I', app_role);
    EXECUTE format('GRANT UPDATE (status, schedule_run, schedule_profile_id, schedule_as_of, '
        || 'schedule_requested_by, schedule_failure_code, schedule_object_id, schedule_digest, '
        || 'line_count, excluded_count, expected_amount, scheduled_at, closed_at, updated_at, '
        || 'updated_by, row_version) ON TABLE public.checkoff_cycle TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.checkoff_schedule_line FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.checkoff_schedule_line TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    checked record;
    privilege text;
    updatable text[];
BEGIN
    FOR checked IN
        SELECT 'checkoff_cycle' AS name,
            ARRAY['closed_at', 'excluded_count', 'expected_amount', 'line_count', 'row_version',
            'schedule_as_of', 'schedule_digest', 'schedule_failure_code', 'schedule_object_id',
            'schedule_profile_id', 'schedule_requested_by', 'schedule_run', 'scheduled_at',
            'status', 'updated_at', 'updated_by']::text[] AS columns
        UNION ALL
        SELECT 'checkoff_schedule_line', NULL::text[]
    LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, 'INSERT')
        THEN
            RAISE EXCEPTION 'V118 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, checked.name;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, privilege) THEN
                RAISE EXCEPTION 'V118 post-condition failed: % holds table-level % on %',
                    app_role, privilege, checked.name;
            END IF;
        END LOOP;
        SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name::text COLLATE "C")
        INTO updatable
        FROM information_schema.columns c
        WHERE c.table_schema = 'public' AND c.table_name = checked.name
          AND pg_catalog.has_column_privilege(app_role, 'public.' || checked.name,
              c.column_name, 'UPDATE');
        IF updatable IS DISTINCT FROM checked.columns THEN
            RAISE EXCEPTION 'V118 post-condition failed: % may update % on %',
                app_role, updatable, checked.name;
        END IF;
    END LOOP;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permissions (ADR 0067, block 45000000-..., module payments)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('45000000-0000-0000-0000-000000000022', 'checkoff.view',
     'View check-off', 'payments',
     'Read what employers are asked to deduct from their staff each month, by member and '
     'obligation (ADR 0067 M15).',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('45000000-0000-0000-0000-000000000023', 'checkoff.prepare',
     'Prepare check-off', 'payments',
     'Open the month of an employer, build its deduction schedule and download the file, which '
     'names the members and their payroll numbers (ADR 0067 M15).',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'checkoff.view'
WHERE mutation.permission_code = 'checkoff.prepare'
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue, and every seeded tenant administrator and the
-- bootstrap local-admin hold both codes (V23's rule). No other seeded bundle receives one.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT r.organisation_id, r.id, p.id, NOW(), NOW(), NOW()
FROM role r
CROSS JOIN permission p
WHERE r.system_role
  AND (
      r.id = '50000000-0000-0000-0000-000000000001'
      OR (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
          AND (r.role_code = 'TENANT_ADMIN'
               OR (r.role_code = 'local-admin'
                   AND r.organisation_id = '22222222-2222-2222-2222-222222222222')))
  )
  AND p.permission_code IN ('checkoff.view', 'checkoff.prepare')
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    codes CONSTANT text[] := ARRAY['checkoff.view', 'checkoff.prepare'];
    seeded BIGINT;
    paired BIGINT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded FROM public.permission
    WHERE module_code = 'payments' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND ((id = '45000000-0000-0000-0000-000000000022'
            AND permission_code = 'checkoff.view'
            AND kind = 'VIEW' AND risk_level = 'LOW')
        OR (id = '45000000-0000-0000-0000-000000000023'
            AND permission_code = 'checkoff.prepare'
            AND kind = 'MUTATION' AND risk_level = 'MEDIUM'));
    IF seeded <> 2 THEN
        RAISE EXCEPTION 'V118 post-condition failed: both permissions are not seeded as '
            'planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE v.permission_code = 'checkoff.view' AND m.permission_code = ANY (codes);
    IF paired <> 1 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code = ANY (codes)) <> 1 THEN
        RAISE EXCEPTION 'V118 post-condition failed: expected exactly one view requirement, '
            'found %', paired;
    END IF;

    SELECT COUNT(*) INTO missing
    FROM public.role r
    WHERE r.system_role
      AND (r.id = '50000000-0000-0000-0000-000000000001'
           OR (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222'))))
      AND (SELECT COUNT(*) FROM public.role_permission rp
           JOIN public.permission p ON p.id = rp.permission_id
           WHERE rp.role_id = r.id AND p.permission_code = ANY (codes)) <> 2;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V118 post-condition failed: % administrator role(s) lack a code', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code = ANY (codes)
      AND r.system_role
      AND r.id <> '50000000-0000-0000-0000-000000000001'
      AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222')));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V118 post-condition failed: % grant(s) sit outside the administrator '
            'roles', widened;
    END IF;
END $$;
