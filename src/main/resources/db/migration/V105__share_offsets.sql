-- Issue #558 (E3.7, epic #551): shares set off against a member's loan, at exit or on default.
-- Design authority: docs/database/shares-erd.md ("Offsets (#558)") and ADR 0064 (S5, D9, S10, S12,
-- S19). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS, in two parts.
--   1. share_offset: a lending module's request to pay a loan with a member's shares, and its
--      decision. The movements it makes are share_movement rows (V102), whose types already admit
--      them.
--   2. The permission section (from the marker to the end): share_offset.request and
--      share_offset.approve (ids 009 and 010 of the 44000000-... block), their view requirement
--      and their grants to the administrator roles (V23's rule).
--
-- EXISTING TENANTS. It adds a table, permissions and administrator grants, and changes no row a
-- tenant already has.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT, and a
-- column-level UPDATE of the decision and of the reason, which erasure overwrites (S18). The debt,
-- the amount, the notice and the officers are never rewritten. No DELETE.
--
-- RE-RUNS. Part 1 is not re-runnable (its pre-condition refuses a second run). Part 2 is idempotent
-- (ON CONFLICT DO NOTHING) and its test re-runs it alone (ShareOffsetPermissionMigrationTests).
-- Pre- and post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent).

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = '${app-role}') THEN
        RAISE EXCEPTION 'V105: the application role does not exist; V42 creates it';
    END IF;
    IF pg_catalog.to_regclass('public.share_offset') IS NOT NULL THEN
        RAISE EXCEPTION 'V105: table share_offset already exists';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id IN ('44000000-0000-0000-0000-000000000009',
                     '44000000-0000-0000-0000-000000000010')
           OR permission_code IN ('share_offset.request', 'share_offset.approve')
    ) THEN
        RAISE EXCEPTION 'V105: 44000000-...-009, -010 or a share_offset code is already taken';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V105: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
END $$;

CREATE TABLE public.share_offset (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    share_account_id UUID NOT NULL,
    offset_kind TEXT NOT NULL,
    loan_reference TEXT NOT NULL,
    amount NUMERIC(23, 6) NOT NULL,
    notice_given_on DATE NOT NULL,
    approving_officers JSONB NOT NULL,
    status TEXT NOT NULL,
    request_reason TEXT NOT NULL,
    requested_by UUID NOT NULL,
    requested_at TIMESTAMPTZ NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    self_approved BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_share_offset_guid UNIQUE (guid),
    CONSTRAINT uq_share_offset_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_share_offset_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_share_offset_account
        FOREIGN KEY (organisation_id, share_account_id)
        REFERENCES public.share_account (organisation_id, id),
    CONSTRAINT chk_share_offset_kind
        CHECK (offset_kind IN ('EXIT_NETTING', 'DEFAULT_SEIZURE')),
    CONSTRAINT chk_share_offset_loan_reference
        CHECK (char_length(loan_reference) BETWEEN 1 AND 100 AND loan_reference ~ '[^[:space:]]'),
    CONSTRAINT chk_share_offset_amount CHECK (amount > 0),
    -- The officers who decided (SASRA circular 2.d): at least one.
    CONSTRAINT chk_share_offset_approving_officers
        CHECK (CASE WHEN jsonb_typeof(approving_officers) = 'array'
            THEN jsonb_array_length(approving_officers) BETWEEN 1 AND 20 ELSE FALSE END),
    CONSTRAINT chk_share_offset_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN')),
    CONSTRAINT chk_share_offset_decision
        CHECK ((status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL)
            OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    CONSTRAINT chk_share_offset_second_actor
        CHECK (status <> 'REJECTED' OR decided_by <> requested_by),
    -- A tenant may let the person who asked approve (ADR 0064 S19); the row then has to say so.
    CONSTRAINT chk_share_offset_self_approved
        CHECK (self_approved = (status = 'APPROVED' AND decided_by = requested_by)),
    CONSTRAINT chk_share_offset_withdrawn
        CHECK (status <> 'WITHDRAWN' OR decided_by = requested_by),
    CONSTRAINT chk_share_offset_request_reason
        CHECK (char_length(request_reason) BETWEEN 1 AND 500 AND request_reason ~ '[^[:space:]]'),
    CONSTRAINT chk_share_offset_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_share_offset_row_version CHECK (row_version >= 0)
);

CREATE INDEX idx_share_offset_account
    ON public.share_offset (organisation_id, share_account_id, status);
CREATE INDEX idx_share_offset_requested
    ON public.share_offset (organisation_id, requested_at DESC, id DESC);

COMMENT ON TABLE public.share_offset IS
    'A request to pay a member''s loan with their shares (ADR 0064 S5). The approval makes one '
    'movement for each part of the loan it pays, whose source_reference names this row.';
COMMENT ON COLUMN public.share_offset.loan_reference IS
    'The lending module''s opaque id of the loan; never a person''s name.';
COMMENT ON COLUMN public.share_offset.approving_officers IS
    'The ids of the officers who decided on the set-off, as a JSON array of 1 to 20 strings.';
COMMENT ON COLUMN public.share_offset.request_reason IS
    'Typed text, so personal data: erasure of the member overwrites it (ADR 0064 S18).';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    planned CONSTANT text[] := ARRAY['decided_at', 'decided_by', 'decision_reason',
        'request_reason', 'row_version', 'self_approved', 'status', 'updated_at', 'updated_by'];
    privilege text;
    updatable text[];
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.share_offset FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.share_offset TO %I', app_role);
    EXECUTE format('GRANT UPDATE (%s) ON TABLE public.share_offset TO %I',
        array_to_string(planned, ', '), app_role);

    IF NOT pg_catalog.has_table_privilege(app_role, 'public.share_offset', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.share_offset', 'INSERT')
    THEN
        RAISE EXCEPTION 'V105 post-condition failed: % must hold SELECT, INSERT', app_role;
    END IF;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
    LOOP
        IF pg_catalog.has_table_privilege(app_role, 'public.share_offset', privilege) THEN
            RAISE EXCEPTION 'V105 post-condition failed: % holds table-level %',
                app_role, privilege;
        END IF;
    END LOOP;
    SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name::text COLLATE "C")
    INTO updatable
    FROM information_schema.columns c
    WHERE c.table_schema = 'public' AND c.table_name = 'share_offset'
      AND pg_catalog.has_column_privilege(app_role, 'public.share_offset',
          c.column_name, 'UPDATE');
    IF updatable IS DISTINCT FROM planned THEN
        RAISE EXCEPTION 'V105 post-condition failed: % may update %', app_role, updatable;
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permissions (ADR 0064, block 44000000-..., module shares)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('44000000-0000-0000-0000-000000000009', 'share_offset.request', 'Request share offsets',
     'shares', 'Ask to set a member''s shares off against their loan, and withdraw one''s own '
     'request (ADR 0064 S5).', 'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('44000000-0000-0000-0000-000000000010', 'share_offset.approve', 'Approve share offsets',
     'shares', 'Approve a share offset once the notice has run out, which pays the loan with the '
     'shares, or reject it (ADR 0064 S5).', 'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'share_account.view'
WHERE mutation.permission_code IN ('share_offset.request', 'share_offset.approve')
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23): both codes.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code IN ('share_offset.request', 'share_offset.approve')
ON CONFLICT DO NOTHING;

-- Every seeded tenant administrator and the bootstrap local-admin hold both codes (V23's rule).
-- No other seeded bundle receives one.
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
  AND p.permission_code IN ('share_offset.request', 'share_offset.approve')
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
    WHERE module_code = 'shares' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND kind = 'MUTATION'
      AND ((id = '44000000-0000-0000-0000-000000000009'
            AND permission_code = 'share_offset.request' AND risk_level = 'HIGH')
        OR (id = '44000000-0000-0000-0000-000000000010'
            AND permission_code = 'share_offset.approve' AND risk_level = 'HIGH'));
    IF seeded <> 2 THEN
        RAISE EXCEPTION 'V105 post-condition failed: the two share-offset permissions '
            'are not seeded as planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE v.permission_code = 'share_account.view'
      AND m.permission_code IN ('share_offset.request', 'share_offset.approve');
    IF paired <> 2 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code LIKE 'share_offset.%') <> 2 THEN
        RAISE EXCEPTION 'V105 post-condition failed: expected exactly two view requirements for '
            'the share-offset mutations, found %', paired;
    END IF;

    SELECT COUNT(*) INTO held FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN
        ('share_offset.request', 'share_offset.approve')
      AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    IF held <> 2 THEN
        RAISE EXCEPTION 'V105 post-condition failed: PLATFORM_SUPER_ADMIN holds % of 2 '
            'share-offset codes', held;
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
                 ('share_offset.request', 'share_offset.approve')) <> 2;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V105 post-condition failed: % tenant administrator role(s) lack a '
            'share-offset code', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN
        ('share_offset.request', 'share_offset.approve')
      AND r.id <> '50000000-0000-0000-0000-000000000001'
      AND r.system_role
      AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222')));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V105 post-condition failed: % grant(s) of a share-offset code sit '
            'outside the administrator roles', widened;
    END IF;
END $$;
