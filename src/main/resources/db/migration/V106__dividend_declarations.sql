-- Issue #559 (E3.8, epic #551): dividend declarations and what each share account earns.
-- Design authority: docs/database/shares-erd.md ("Dividends (#559, #562, #564)") and ADR 0064 (S6,
-- S9, S21). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS, in three parts.
--   1. surplus_appropriation_line admits the kind DIVIDEND, at most one line for each
--      appropriation: the money the general meeting set aside for the members.
--   2. dividend_declaration (one for each appropriation at a time), dividend_product_rate (the rate
--      the meeting resolved for each product) and dividend_allocation (what one run of the
--      computation gives each account). A later run adds rows and leaves the earlier ones.
--   3. The permission section (from the marker to the end): dividend.view and dividend.prepare
--      (ids 011 and 012 of the 44000000-... block), the view requirement of the second and their
--      grants to the administrator roles (V23's rule). dividend.approve comes with the act it
--      guards (#562).
--
-- The columns that a decision, tax, dues and a payout fill (#562, #564) are here from the start, so
-- those issues need no change to a table that already holds dividends.
--
-- EXISTING TENANTS. It widens a CHECK, adds tables, permissions and administrator grants, and
-- changes no row a tenant already has. A surplus appropriation already posted keeps its lines.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML). The declaration's tenant,
-- appropriation and creation columns and an allocation's basis and gross are never rewritten. A
-- rate is deleted only while its declaration is a draft (service rule). Nothing else is deleted.
--
-- RE-RUNS. Parts 1 and 2 are not re-runnable (the pre-conditions refuse a second run). Part 3 is
-- idempotent (ON CONFLICT DO NOTHING) and its test re-runs it alone
-- (DividendPermissionMigrationTests). Pre- and post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent).

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = '${app-role}') THEN
        RAISE EXCEPTION 'V106: the application role does not exist; V42 creates it';
    END IF;
    IF pg_catalog.to_regclass('public.dividend_declaration') IS NOT NULL
        OR pg_catalog.to_regclass('public.dividend_product_rate') IS NOT NULL
        OR pg_catalog.to_regclass('public.dividend_allocation') IS NOT NULL
    THEN
        RAISE EXCEPTION 'V106: a dividend table already exists';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id IN ('44000000-0000-0000-0000-000000000011',
                     '44000000-0000-0000-0000-000000000012')
           OR permission_code IN ('dividend.view', 'dividend.prepare')
    ) THEN
        RAISE EXCEPTION 'V106: 44000000-...-011, -012 or a dividend code is already taken';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V106: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 1. The appropriation's dividend line
-- ---------------------------------------------------------------------------------------------

ALTER TABLE public.surplus_appropriation_line
    DROP CONSTRAINT chk_surplus_appropriation_line_kind;
ALTER TABLE public.surplus_appropriation_line
    ADD CONSTRAINT chk_surplus_appropriation_line_kind CHECK (
        kind IN ('STATUTORY_RESERVE', 'RESERVE_TRANSFER', 'DIVIDEND'));

CREATE UNIQUE INDEX uq_surplus_appropriation_line_dividend
    ON public.surplus_appropriation_line (appropriation_id) WHERE kind = 'DIVIDEND';

-- ---------------------------------------------------------------------------------------------
-- 2. The dividend tables
-- ---------------------------------------------------------------------------------------------

CREATE TABLE public.dividend_declaration (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    appropriation_id UUID NOT NULL,
    total_declared NUMERIC(23, 6),
    basis TEXT NOT NULL,
    eligibility TEXT NOT NULL,
    requested_run INTEGER NOT NULL DEFAULT 0,
    computation_run INTEGER NOT NULL DEFAULT 0,
    withholding_tax_percent NUMERIC(7, 4),
    pack_version_id UUID,
    bylaw_version_id UUID NOT NULL,
    regulator_approval_reference TEXT,
    capital_evidence_document_id UUID,
    status TEXT NOT NULL,
    submitted_by UUID,
    submitted_at TIMESTAMPTZ,
    approved_by UUID,
    approved_at TIMESTAMPTZ,
    self_approved BOOLEAN NOT NULL DEFAULT FALSE,
    reversed_by UUID,
    reversed_at TIMESTAMPTZ,
    reversal_reason TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_dividend_declaration_guid UNIQUE (guid),
    CONSTRAINT uq_dividend_declaration_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_dividend_declaration_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_dividend_declaration_appropriation
        FOREIGN KEY (organisation_id, appropriation_id)
        REFERENCES public.surplus_appropriation (organisation_id, id),
    CONSTRAINT chk_dividend_declaration_basis
        CHECK (basis IN ('YEAR_END_BALANCE', 'WEIGHTED_AVERAGE')),
    CONSTRAINT chk_dividend_declaration_eligibility
        CHECK (eligibility IN ('HOLDER_AT_YEAR_END', 'HELD_DURING_YEAR')),
    -- The run that counts is one that was asked for, and gives the total.
    CONSTRAINT chk_dividend_declaration_runs
        CHECK (computation_run >= 0 AND requested_run >= computation_run),
    CONSTRAINT chk_dividend_declaration_total
        CHECK ((computation_run = 0) = (total_declared IS NULL) AND total_declared >= 0),
    CONSTRAINT chk_dividend_declaration_tax
        CHECK (withholding_tax_percent BETWEEN 0 AND 100),
    CONSTRAINT chk_dividend_declaration_regulator_approval
        CHECK (char_length(regulator_approval_reference) BETWEEN 1 AND 200
            AND regulator_approval_reference ~ '[^[:space:]]'),
    CONSTRAINT chk_dividend_declaration_status
        CHECK (status IN ('DRAFT', 'PENDING_APPROVAL', 'APPROVED', 'POSTED', 'CANCELLED',
            'REVERSED')),
    CONSTRAINT chk_dividend_declaration_submission
        CHECK ((submitted_by IS NULL) = (submitted_at IS NULL)
            AND (status IN ('DRAFT', 'CANCELLED') OR submitted_by IS NOT NULL)),
    CONSTRAINT chk_dividend_declaration_approval
        CHECK ((approved_by IS NULL) = (approved_at IS NULL)
            AND (approved_by IS NOT NULL) = (status IN ('APPROVED', 'POSTED', 'REVERSED'))),
    -- A tenant may let the maker approve (ADR 0064 S19); the row then has to say so.
    CONSTRAINT chk_dividend_declaration_self_approved
        CHECK (self_approved = (approved_by IS NOT NULL
            AND (approved_by = created_by OR approved_by = submitted_by))),
    CONSTRAINT chk_dividend_declaration_reversal
        CHECK ((status = 'REVERSED') = (reversed_by IS NOT NULL)
            AND (reversed_by IS NULL) = (reversed_at IS NULL)
            AND (reversed_by IS NULL) = (reversal_reason IS NULL)
            AND (reversal_reason IS NULL OR (char_length(reversal_reason) BETWEEN 1 AND 500
                AND reversal_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_dividend_declaration_row_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_dividend_declaration_live
    ON public.dividend_declaration (organisation_id, appropriation_id)
    WHERE status NOT IN ('CANCELLED', 'REVERSED');
CREATE INDEX idx_dividend_declaration_created
    ON public.dividend_declaration (organisation_id, created_at DESC, id DESC);

COMMENT ON TABLE public.dividend_declaration IS
    'A dividend paid out of one surplus appropriation (ADR 0064 S6, S21). The appropriation holds '
    'the year end, the meeting and the most the dividend may come to.';
COMMENT ON COLUMN public.dividend_declaration.total_declared IS
    'The sum of the gross amounts of computation_run. It may pass what was appropriated while the '
    'declaration is a draft, so the maker sees by how much; it is then refused at submission.';
COMMENT ON COLUMN public.dividend_declaration.requested_run IS
    'The last run asked for. A computation counts only while it is still the one asked for.';

CREATE TABLE public.dividend_product_rate (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    dividend_declaration_id UUID NOT NULL,
    share_product_id UUID NOT NULL,
    rate_percent NUMERIC(7, 4) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_dividend_product_rate_guid UNIQUE (guid),
    CONSTRAINT uq_dividend_product_rate_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_dividend_product_rate_product
        UNIQUE (organisation_id, dividend_declaration_id, share_product_id),
    CONSTRAINT fk_dividend_product_rate_declaration
        FOREIGN KEY (organisation_id, dividend_declaration_id)
        REFERENCES public.dividend_declaration (organisation_id, id),
    CONSTRAINT fk_dividend_product_rate_product
        FOREIGN KEY (organisation_id, share_product_id)
        REFERENCES public.share_product (organisation_id, id),
    CONSTRAINT chk_dividend_product_rate_percent CHECK (rate_percent >= 0),
    CONSTRAINT chk_dividend_product_rate_row_version CHECK (row_version >= 0)
);

CREATE TABLE public.dividend_allocation (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    dividend_declaration_id UUID NOT NULL,
    share_account_id UUID NOT NULL,
    computation_run INTEGER NOT NULL,
    basis_amount NUMERIC(23, 6) NOT NULL,
    gross NUMERIC(23, 6) NOT NULL,
    withholding_tax NUMERIC(23, 6),
    dues_deducted NUMERIC(23, 6),
    arrears_to_shares NUMERIC(23, 6),
    net NUMERIC(23, 6),
    payout_route TEXT,
    status TEXT NOT NULL,
    journal_entry_id UUID,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_dividend_allocation_guid UNIQUE (guid),
    CONSTRAINT uq_dividend_allocation_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_dividend_allocation_account_run UNIQUE
        (organisation_id, dividend_declaration_id, computation_run, share_account_id),
    CONSTRAINT fk_dividend_allocation_declaration
        FOREIGN KEY (organisation_id, dividend_declaration_id)
        REFERENCES public.dividend_declaration (organisation_id, id),
    CONSTRAINT fk_dividend_allocation_account
        FOREIGN KEY (organisation_id, share_account_id)
        REFERENCES public.share_account (organisation_id, id),
    CONSTRAINT fk_dividend_allocation_journal
        FOREIGN KEY (organisation_id, journal_entry_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT chk_dividend_allocation_run CHECK (computation_run > 0),
    CONSTRAINT chk_dividend_allocation_amounts CHECK (basis_amount >= 0 AND gross >= 0),
    -- Tax, dues, arrears and net are known together (#562) and take nothing the gross lacks.
    CONSTRAINT chk_dividend_allocation_split
        CHECK (num_nulls(withholding_tax, dues_deducted, arrears_to_shares, net) = 4
            OR (num_nulls(withholding_tax, dues_deducted, arrears_to_shares, net) = 0
                AND withholding_tax >= 0 AND dues_deducted >= 0 AND arrears_to_shares >= 0
                AND net >= 0
                AND withholding_tax + dues_deducted + arrears_to_shares + net = gross)),
    CONSTRAINT chk_dividend_allocation_route
        CHECK (payout_route IN ('SAVINGS', 'CASH', 'REINVEST', 'PAYABLE')
            AND status IN ('ROUTED', 'REVERSED') OR payout_route IS NULL),
    CONSTRAINT chk_dividend_allocation_status
        CHECK (status IN ('COMPUTED', 'POSTED', 'ROUTED', 'REVERSED')),
    CONSTRAINT chk_dividend_allocation_posted
        CHECK (status = 'COMPUTED' OR (journal_entry_id IS NOT NULL AND net IS NOT NULL)),
    CONSTRAINT chk_dividend_allocation_row_version CHECK (row_version >= 0)
);

CREATE INDEX idx_dividend_allocation_share_account
    ON public.dividend_allocation (organisation_id, share_account_id);

COMMENT ON TABLE public.dividend_allocation IS
    'What one share account earns under one run of a declaration (ADR 0064 S9, S21). Only the '
    'rows of the declaration''s computation_run count.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    planned CONSTANT jsonb := '{
        "dividend_declaration": ["approved_at", "approved_by", "basis", "bylaw_version_id",
            "capital_evidence_document_id", "computation_run", "eligibility", "pack_version_id",
            "regulator_approval_reference", "requested_run", "reversal_reason", "reversed_at",
            "reversed_by", "row_version", "self_approved", "status", "submitted_at",
            "submitted_by", "total_declared", "updated_at", "updated_by",
            "withholding_tax_percent"],
        "dividend_product_rate": ["rate_percent", "row_version", "updated_at", "updated_by"],
        "dividend_allocation": ["arrears_to_shares", "dues_deducted", "journal_entry_id", "net",
            "payout_route", "row_version", "status", "updated_at", "updated_by",
            "withholding_tax"]
    }';
    target text;
    columns text[];
    privilege text;
    updatable text[];
BEGIN
    FOR target IN SELECT jsonb_object_keys(planned) LOOP
        SELECT array_agg(value ORDER BY value COLLATE "C") INTO columns
        FROM jsonb_array_elements_text(planned -> target);
        EXECUTE format('REVOKE ALL ON TABLE public.%I FROM %I', target, app_role);
        EXECUTE format('GRANT SELECT, INSERT ON TABLE public.%I TO %I', target, app_role);
        EXECUTE format('GRANT UPDATE (%s) ON TABLE public.%I TO %I',
            array_to_string(columns, ', '), target, app_role);
        IF target = 'dividend_product_rate' THEN
            EXECUTE format('GRANT DELETE ON TABLE public.%I TO %I', target, app_role);
        END IF;

        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || target, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, 'public.' || target, 'INSERT')
        THEN
            RAISE EXCEPTION 'V106 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, target;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || target, privilege)
                <> (target = 'dividend_product_rate' AND privilege = 'DELETE')
            THEN
                RAISE EXCEPTION 'V106 post-condition failed: the % of % on % is not as planned',
                    privilege, app_role, target;
            END IF;
        END LOOP;
        SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name::text COLLATE "C")
        INTO updatable
        FROM information_schema.columns c
        WHERE c.table_schema = 'public' AND c.table_name = target
          AND pg_catalog.has_column_privilege(app_role, 'public.' || target,
              c.column_name, 'UPDATE');
        IF updatable IS DISTINCT FROM columns THEN
            RAISE EXCEPTION 'V106 post-condition failed: % may update % of %',
                app_role, updatable, target;
        END IF;
    END LOOP;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permissions (ADR 0064, block 44000000-..., module shares)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('44000000-0000-0000-0000-000000000011', 'dividend.view', 'View dividends',
     'shares', 'Read dividend declarations and what each share account earns (ADR 0064 S6).',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('44000000-0000-0000-0000-000000000012', 'dividend.prepare', 'Prepare dividends',
     'shares', 'Declare a dividend, set its rates, compute what each account earns, and cancel a '
     'draft (ADR 0064 S6).', 'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'dividend.view'
WHERE mutation.permission_code IN ('dividend.prepare')
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23): both codes.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code IN ('dividend.view', 'dividend.prepare')
ON CONFLICT DO NOTHING;

-- Every seeded tenant administrator and the bootstrap local-admin hold both codes (V23's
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
  AND p.permission_code IN ('dividend.view', 'dividend.prepare')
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
      AND ((id = '44000000-0000-0000-0000-000000000011' AND permission_code = 'dividend.view'
            AND kind = 'VIEW' AND risk_level = 'LOW')
        OR (id = '44000000-0000-0000-0000-000000000012'
            AND permission_code = 'dividend.prepare'
            AND kind = 'MUTATION' AND risk_level = 'MEDIUM'));
    IF seeded <> 2 THEN
        RAISE EXCEPTION 'V106 post-condition failed: the two dividend permissions '
            'are not seeded as planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE v.permission_code = 'dividend.view'
      AND m.permission_code IN ('dividend.prepare');
    IF paired <> 1 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code = 'dividend.prepare') <> 1 THEN
        RAISE EXCEPTION 'V106 post-condition failed: expected exactly one view requirement for '
            'the dividend mutation, found %', paired;
    END IF;

    SELECT COUNT(*) INTO held FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN
        ('dividend.view', 'dividend.prepare')
      AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    IF held <> 2 THEN
        RAISE EXCEPTION 'V106 post-condition failed: PLATFORM_SUPER_ADMIN holds % of 2 '
            'dividend codes', held;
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
                 ('dividend.view', 'dividend.prepare')) <> 2;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V106 post-condition failed: % tenant administrator role(s) lack a '
            'dividend code', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN
        ('dividend.view', 'dividend.prepare')
      AND r.id <> '50000000-0000-0000-0000-000000000001'
      AND r.system_role
      AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222')));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V106 post-condition failed: % grant(s) of a dividend code sit outside '
            'the administrator roles', widened;
    END IF;
END $$;
