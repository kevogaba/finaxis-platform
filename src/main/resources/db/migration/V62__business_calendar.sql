-- Issue #507 (E0.9, epic #501): the business calendar, market public holidays and tenant closures.
-- Design authority: docs/database/regulatory-erd.md ("Column definitions for the #507 tables",
-- "Database privileges, summary", "Permissions: the 42000000-... block") and ADR 0060 (D1, D13,
-- Q4, Q7, Q8). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS (the tables and their grants, then the four permissions).
--   * market_public_holiday: one public holiday of a market (ISO 3166-1 alpha-2), platform-owned
--     global reference data. Single-step (Q7): a holiday is ACTIVE or CANCELLED, never deleted, and
--     carries the instrument or gazette notice that makes it a holiday (source_citation).
--   * business_calendar_closure: a tenant (branch_id NULL) or one branch closed on a date, proposed
--     by one person, approved or rejected by another person, or withdrawn by its proposer (V53's
--     maker-checker shape). An approved closure may be cancelled by a second person before its
--     date (Q8). Who proposed which
--     date for which scope, and why, is never rewritten.
--
-- GRANTS. Both tables: SELECT and INSERT, after a REVOKE ALL (V42's default privileges would give
-- full DML). market_public_holiday: a column-level UPDATE on status, name, updated_at, updated_by
-- and row_version. business_calendar_closure: a column-level UPDATE on the decision and
-- cancellation columns (status, decided_by, decided_at, decision_reason, cancelled_by,
-- cancelled_at, cancellation_reason), updated_at, updated_by and row_version. No DELETE, TRUNCATE,
-- REFERENCES or TRIGGER on either: a cancelled holiday and a decided closure stay as evidence.
--
-- The four calendar permissions (ids 007 to 010, ERD "Permissions: the 42000000-... block") are
-- seeded by a later section of this same file. The pre-condition below only checks that none of
-- them is taken yet, so the table part runs once, on its first application.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent). Not idempotent except its permission section,
-- which is ON CONFLICT DO NOTHING and re-runnable (its test re-runs that section alone). Pre- and
-- post-conditions are asserted in-file.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V62: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.market_public_holiday') IS NOT NULL THEN
        RAISE EXCEPTION 'V62: table market_public_holiday already exists';
    END IF;
    IF pg_catalog.to_regclass('public.business_calendar_closure') IS NOT NULL THEN
        RAISE EXCEPTION 'V62: table business_calendar_closure already exists';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.permission
        WHERE id = '42000000-0000-0000-0000-000000000006'
          AND permission_code = 'tenant_data_key.rotate'
    ) THEN
        RAISE EXCEPTION 'V62: expected V61 (#505) to have taken 42000000-...-006';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id IN ('42000000-0000-0000-0000-000000000007',
                     '42000000-0000-0000-0000-000000000008',
                     '42000000-0000-0000-0000-000000000009',
                     '42000000-0000-0000-0000-000000000010')
           OR permission_code IN ('market_holiday.manage', 'business_calendar.view',
                                  'business_calendar.propose', 'business_calendar.approve')
    ) THEN
        RAISE EXCEPTION 'V62: 42000000-...-007 to -010 or a calendar code is already taken';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V62: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
END $$;

CREATE TABLE public.market_public_holiday (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    market_code CHAR(2) NOT NULL,
    holiday_date DATE NOT NULL,
    name TEXT NOT NULL,
    source_citation TEXT NOT NULL,
    status TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_market_public_holiday_guid UNIQUE (guid),
    CONSTRAINT chk_market_public_holiday_market CHECK (market_code ~ '^[A-Z]{2}$'),
    CONSTRAINT chk_market_public_holiday_name
        CHECK (char_length(name) BETWEEN 1 AND 200 AND name ~ '[^[:space:]]'),
    CONSTRAINT chk_market_public_holiday_citation
        CHECK (char_length(source_citation) BETWEEN 1 AND 500
            AND source_citation ~ '[^[:space:]]'),
    CONSTRAINT chk_market_public_holiday_status CHECK (status IN ('ACTIVE', 'CANCELLED')),
    CONSTRAINT chk_market_public_holiday_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_market_public_holiday_date
    ON public.market_public_holiday (market_code, holiday_date) WHERE status = 'ACTIVE';

CREATE TABLE public.business_calendar_closure (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    branch_id UUID,
    branch_key UUID NOT NULL GENERATED ALWAYS AS
        (COALESCE(branch_id, '00000000-0000-0000-0000-000000000000'::uuid)) STORED,
    closure_date DATE NOT NULL,
    reason TEXT NOT NULL,
    status TEXT NOT NULL,
    proposed_by UUID NOT NULL,
    proposed_at TIMESTAMPTZ NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    cancelled_by UUID,
    cancelled_at TIMESTAMPTZ,
    cancellation_reason TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_business_calendar_closure_guid UNIQUE (guid),
    CONSTRAINT uq_business_calendar_closure_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_business_calendar_closure_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_business_calendar_closure_branch
        FOREIGN KEY (organisation_id, branch_id) REFERENCES public.branch (organisation_id, id),
    CONSTRAINT chk_business_calendar_closure_branch_not_nil
        CHECK (branch_id IS NULL OR branch_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    CONSTRAINT chk_business_calendar_closure_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN', 'CANCELLED')),
    CONSTRAINT chk_business_calendar_closure_decision
        CHECK ((status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL)
            OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    CONSTRAINT chk_business_calendar_closure_second_actor
        CHECK (status NOT IN ('APPROVED', 'REJECTED', 'CANCELLED') OR decided_by <> proposed_by),
    CONSTRAINT chk_business_calendar_closure_cancelled_by_other
        CHECK (status <> 'CANCELLED' OR cancelled_by <> proposed_by),
    CONSTRAINT chk_business_calendar_closure_withdrawn_by_proposer
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    CONSTRAINT chk_business_calendar_closure_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_business_calendar_closure_reason
        CHECK (char_length(reason) BETWEEN 1 AND 500 AND reason ~ '[^[:space:]]'),
    CONSTRAINT chk_business_calendar_closure_cancellation
        CHECK ((status = 'CANCELLED' AND cancelled_by IS NOT NULL AND cancelled_at IS NOT NULL
                AND cancellation_reason IS NOT NULL
                AND char_length(cancellation_reason) BETWEEN 1 AND 500
                AND cancellation_reason ~ '[^[:space:]]')
            OR (status <> 'CANCELLED' AND cancelled_by IS NULL AND cancelled_at IS NULL
                AND cancellation_reason IS NULL)),
    CONSTRAINT chk_business_calendar_closure_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_business_calendar_closure_approved
    ON public.business_calendar_closure (organisation_id, branch_key, closure_date)
    WHERE status = 'APPROVED';
CREATE UNIQUE INDEX uq_business_calendar_closure_pending
    ON public.business_calendar_closure (organisation_id, branch_key, closure_date)
    WHERE status = 'PENDING';

COMMENT ON TABLE public.market_public_holiday IS
    'A public holiday of one market (ADR 0060 D1, Q7): platform-owned global reference data, '
    'written only by platform routes. ACTIVE counts, CANCELLED is kept as evidence and never '
    'deleted. source_citation is the instrument or gazette notice that makes the day a holiday.';
COMMENT ON COLUMN public.market_public_holiday.market_code IS
    'ISO 3166-1 alpha-2 code of the market that observes the holiday (regulatory_pack rule).';
COMMENT ON TABLE public.business_calendar_closure IS
    'A tenant (branch_id NULL) or one branch closed on a date (ADR 0060 D13, Q8). Proposed by one '
    'person, approved or rejected by another person, or withdrawn by its proposer (V53 shape); an '
    'approved closure may be cancelled by a second person before its date. Never deleted; decided '
    'and cancelled rows are kept as evidence.';
COMMENT ON COLUMN public.business_calendar_closure.branch_key IS
    'COALESCE(branch_id, all-zero UUID), so the unique indexes treat the tenant-wide closure as '
    'one value (V40 device).';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.market_public_holiday FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.market_public_holiday TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (status, name, updated_at, updated_by, row_version) '
        || 'ON TABLE public.market_public_holiday TO %I', app_role);

    EXECUTE format('REVOKE ALL ON TABLE public.business_calendar_closure FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.business_calendar_closure TO %I',
        app_role);
    EXECUTE format(
        'GRANT UPDATE (status, decided_by, decided_at, decision_reason, cancelled_by, '
        || 'cancelled_at, cancellation_reason, updated_at, updated_by, row_version) '
        || 'ON TABLE public.business_calendar_closure TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    privilege text;
    updatable text[];
    expected text[];
BEGIN
    -- market_public_holiday
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.market_public_holiday', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.market_public_holiday', 'INSERT')
    THEN
        RAISE EXCEPTION 'V62 post-condition failed: % must hold SELECT, INSERT on '
            'market_public_holiday', app_role;
    END IF;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER'] LOOP
        IF pg_catalog.has_table_privilege(app_role, 'public.market_public_holiday', privilege) THEN
            RAISE EXCEPTION 'V62 post-condition failed: % holds table-level % on '
                'market_public_holiday', app_role, privilege;
        END IF;
    END LOOP;
    SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name) INTO updatable
    FROM information_schema.columns c
    WHERE c.table_schema = 'public' AND c.table_name = 'market_public_holiday'
      AND pg_catalog.has_column_privilege(app_role, 'public.market_public_holiday',
          c.column_name, 'UPDATE');
    SELECT pg_catalog.array_agg(col ORDER BY col) INTO expected
    FROM unnest(ARRAY['name', 'row_version', 'status', 'updated_at', 'updated_by']) AS col;
    IF updatable IS DISTINCT FROM expected THEN
        RAISE EXCEPTION 'V62 post-condition failed: % may update % on market_public_holiday',
            app_role, updatable;
    END IF;

    -- business_calendar_closure
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.business_calendar_closure', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.business_calendar_closure',
            'INSERT')
    THEN
        RAISE EXCEPTION 'V62 post-condition failed: % must hold SELECT, INSERT on '
            'business_calendar_closure', app_role;
    END IF;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER'] LOOP
        IF pg_catalog.has_table_privilege(app_role, 'public.business_calendar_closure', privilege)
        THEN
            RAISE EXCEPTION 'V62 post-condition failed: % holds table-level % on '
                'business_calendar_closure', app_role, privilege;
        END IF;
    END LOOP;
    SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name) INTO updatable
    FROM information_schema.columns c
    WHERE c.table_schema = 'public' AND c.table_name = 'business_calendar_closure'
      AND pg_catalog.has_column_privilege(app_role, 'public.business_calendar_closure',
          c.column_name, 'UPDATE');
    SELECT pg_catalog.array_agg(col ORDER BY col) INTO expected
    FROM unnest(ARRAY['cancellation_reason', 'cancelled_at', 'cancelled_by', 'decided_at',
        'decided_by', 'decision_reason', 'row_version', 'status', 'updated_at', 'updated_by'])
        AS col;
    IF updatable IS DISTINCT FROM expected THEN
        RAISE EXCEPTION 'V62 post-condition failed: % may update % on business_calendar_closure',
            app_role, updatable;
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permissions (ERD "Permissions: the 42000000-... block", ids 007 to 010; ADR 0060 Q7, Q8)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('42000000-0000-0000-0000-000000000007', 'market_holiday.manage', 'Manage market holidays',
     'lifecycle',
     'Create, rename and cancel a public holiday of a market, as platform reference data: a '
     || 'single-step write, not maker-checker (ADR 0060 Q7). Held by PLATFORM_SUPER_ADMIN only.',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'PLATFORM', NOW(), NOW()),
    ('42000000-0000-0000-0000-000000000008', 'business_calendar.view', 'View the business calendar',
     'lifecycle',
     'Read the market holidays that apply to the tenant and its branches'' business calendar, '
     || 'with their closures (ADR 0060 D13).',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('42000000-0000-0000-0000-000000000009', 'business_calendar.propose',
     'Propose business calendar closures', 'lifecycle',
     'Propose a tenant or branch closure of a future date, and withdraw one''s own proposal '
     || '(ADR 0060 Q8).',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('42000000-0000-0000-0000-000000000010', 'business_calendar.approve',
     'Approve business calendar closures', 'lifecycle',
     'Approve, reject or cancel a closure another person proposed, before its date (ADR 0060 '
     || 'Q8).',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'business_calendar.view'
WHERE mutation.permission_code IN ('market_holiday.manage', 'business_calendar.propose',
    'business_calendar.approve')
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23): all four codes.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code IN ('market_holiday.manage', 'business_calendar.view',
    'business_calendar.propose', 'business_calendar.approve')
ON CONFLICT DO NOTHING;

-- Every seeded tenant administrator and the bootstrap local-admin hold the three TENANT codes
-- (V23's rule). market_holiday.manage is PLATFORM scope: no tenant administrator receives it.
-- No other seeded bundle receives any calendar code (the ERD gives none to a non-admin bundle).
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
  AND p.permission_code IN ('business_calendar.view', 'business_calendar.propose',
      'business_calendar.approve')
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
    WHERE (id = '42000000-0000-0000-0000-000000000007'
           AND permission_code = 'market_holiday.manage' AND kind = 'MUTATION'
           AND grant_scope = 'PLATFORM' AND risk_level = 'MEDIUM' AND module_code = 'lifecycle'
           AND status = 'ACTIVE')
       OR (id = '42000000-0000-0000-0000-000000000008'
           AND permission_code = 'business_calendar.view' AND kind = 'VIEW'
           AND grant_scope = 'TENANT' AND risk_level = 'LOW' AND module_code = 'lifecycle'
           AND status = 'ACTIVE')
       OR (id = '42000000-0000-0000-0000-000000000009'
           AND permission_code = 'business_calendar.propose' AND kind = 'MUTATION'
           AND grant_scope = 'TENANT' AND risk_level = 'MEDIUM' AND module_code = 'lifecycle'
           AND status = 'ACTIVE')
       OR (id = '42000000-0000-0000-0000-000000000010'
           AND permission_code = 'business_calendar.approve' AND kind = 'MUTATION'
           AND grant_scope = 'TENANT' AND risk_level = 'MEDIUM' AND module_code = 'lifecycle'
           AND status = 'ACTIVE');
    IF seeded <> 4 THEN
        RAISE EXCEPTION 'V62 post-condition failed: the four calendar permissions are not seeded '
            'as planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE v.permission_code = 'business_calendar.view'
      AND m.permission_code IN ('market_holiday.manage', 'business_calendar.propose',
          'business_calendar.approve');
    IF paired <> 3 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code LIKE 'market\_holiday%'
                          OR m.permission_code LIKE 'business\_calendar%') <> 3 THEN
        RAISE EXCEPTION 'V62 post-condition failed: expected exactly three view requirements for '
            'the calendar mutations, found %', paired;
    END IF;

    SELECT COUNT(*) INTO held FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN ('market_holiday.manage', 'business_calendar.view',
        'business_calendar.propose', 'business_calendar.approve')
      AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    IF held <> 4 THEN
        RAISE EXCEPTION 'V62 post-condition failed: PLATFORM_SUPER_ADMIN holds % of 4 calendar '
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
             AND p.permission_code IN ('business_calendar.view', 'business_calendar.propose',
                 'business_calendar.approve')) <> 3;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V62 post-condition failed: % tenant administrator role(s) lack a '
            'TENANT calendar code', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN ('market_holiday.manage', 'business_calendar.view',
        'business_calendar.propose', 'business_calendar.approve')
      AND r.id <> '50000000-0000-0000-0000-000000000001'
      AND r.system_role
      AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222'))
               AND p.permission_code <> 'market_holiday.manage');
    IF widened > 0 THEN
        RAISE EXCEPTION 'V62 post-condition failed: % grant(s) of a calendar code sit outside '
            'the administrator roles', widened;
    END IF;
END $$;
