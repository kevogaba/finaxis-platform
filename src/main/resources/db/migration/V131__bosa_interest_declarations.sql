-- Issue #593 (E5.8, epic #585): the yearly interest on BOSA deposits and the interim rate of a
-- member who leaves before it is declared.
-- Design authority: docs/database/deposits-erd.md ("BOSA interest (#593)") and ADR 0068 (N6, N13).
-- If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS.
--   1. surplus_appropriation_line admits the kind DEPOSIT_INTEREST, at most one line for each
--      appropriation: what the general meeting set aside for interest on members' deposits.
--   2. rebate_declaration: the rate one BOSA product earns for one fiscal year, or, for an INTERIM
--      one, what a leaving member earns since the last year that was declared. rebate_allocation:
--      what each account earns under a YEAR one, and when that was posted, taxed and paid.
--      rebate_payment_return: the payments of it that came back, from when until when.
--   3. The permission section (from the marker to the end): bosa_interest.prepare and
--      bosa_interest.approve (ids 014 and 015 of the 46000000-... block), their view requirements
--      and their grants to the administrator roles (V23's rule).
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT, and a
-- column-level UPDATE of what a run or an act sets. Nobody rewrites a rate, its product or its
-- year, or what an account earns; a return is never updated. No DELETE.
--
-- RE-RUNS. Parts 1 and 2 are not re-runnable (the pre-condition refuses a second run). Part 3 is
-- idempotent (ON CONFLICT DO NOTHING) and its test re-runs it alone
-- (BosaInterestPermissionMigrationTests). Pre- and post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout; the rebuilt CHECK
-- scans surplus_appropriation_line, which has a few rows for each tenant and year. No existing row
-- changes.

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = '${app-role}') THEN
        RAISE EXCEPTION 'V131: the application role ${app-role} does not exist; V42 creates it';
    END IF;
    IF pg_catalog.to_regclass('public.rebate_declaration') IS NOT NULL
        OR pg_catalog.to_regclass('public.rebate_allocation') IS NOT NULL
        OR pg_catalog.to_regclass('public.rebate_payment_return') IS NOT NULL THEN
        RAISE EXCEPTION 'V131: table rebate_declaration, rebate_allocation or '
            'rebate_payment_return already exists';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint
        WHERE conrelid = 'public.surplus_appropriation_line'::regclass
          AND conname = 'chk_surplus_appropriation_line_kind'
          AND pg_catalog.pg_get_constraintdef(oid) LIKE '%DIVIDEND%'
          AND pg_catalog.pg_get_constraintdef(oid) NOT LIKE '%DEPOSIT_INTEREST%'
    ) THEN
        RAISE EXCEPTION 'V131 expects chk_surplus_appropriation_line_kind to admit DIVIDEND (V106) '
            'and not yet DEPOSIT_INTEREST';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id IN ('46000000-0000-0000-0000-000000000014', '46000000-0000-0000-0000-000000000015')
           OR permission_code LIKE 'bosa_interest.%'
    ) THEN
        RAISE EXCEPTION 'V131: 46000000-...-014, -015 or a bosa_interest code is already taken';
    END IF;
    IF (SELECT COUNT(*) FROM public.permission
        WHERE permission_code = 'bosa_deposit.view' AND kind = 'VIEW' AND status = 'ACTIVE') <> 1
    THEN
        RAISE EXCEPTION 'V131: expected the active view bosa_deposit.view (V127)';
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 1. The appropriation's line
-- ---------------------------------------------------------------------------------------------

ALTER TABLE public.surplus_appropriation_line
    DROP CONSTRAINT chk_surplus_appropriation_line_kind;
ALTER TABLE public.surplus_appropriation_line
    ADD CONSTRAINT chk_surplus_appropriation_line_kind CHECK (
        kind IN ('STATUTORY_RESERVE', 'RESERVE_TRANSFER', 'DIVIDEND', 'DEPOSIT_INTEREST'));

CREATE UNIQUE INDEX uq_surplus_appropriation_line_deposit_interest
    ON public.surplus_appropriation_line (appropriation_id) WHERE kind = 'DEPOSIT_INTEREST';

-- ---------------------------------------------------------------------------------------------
-- 2. The declarations and what they allocate
-- ---------------------------------------------------------------------------------------------

CREATE TABLE public.rebate_declaration (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    kind TEXT NOT NULL,
    deposit_product_id UUID NOT NULL,
    deposit_family TEXT NOT NULL,
    fiscal_year_id UUID,
    year_start_date DATE,
    year_end_date DATE,
    effective_from DATE,
    rate_percent NUMERIC(7, 4) NOT NULL,
    basis TEXT,
    interest_source TEXT NOT NULL,
    appropriation_id UUID,
    status TEXT NOT NULL,
    total_gross NUMERIC(23, 6),
    meeting_document_id UUID,
    withholding_tax_percent NUMERIC(7, 4),
    pack_version_id UUID,
    declared_by UUID NOT NULL,
    declared_at TIMESTAMPTZ NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    self_approved BOOLEAN NOT NULL DEFAULT FALSE,
    reversed_by UUID,
    reversed_at TIMESTAMPTZ,
    reversed_on DATE,
    reversal_reason TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_rebate_declaration_guid UNIQUE (guid),
    CONSTRAINT uq_rebate_declaration_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_rebate_declaration_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_rebate_declaration_product
        FOREIGN KEY (organisation_id, deposit_product_id, deposit_family)
        REFERENCES public.deposit_product (organisation_id, id, deposit_family),
    CONSTRAINT fk_rebate_declaration_fiscal_year
        FOREIGN KEY (organisation_id, fiscal_year_id)
        REFERENCES public.accounting_fiscal_year (organisation_id, id),
    CONSTRAINT fk_rebate_declaration_appropriation
        FOREIGN KEY (organisation_id, appropriation_id)
        REFERENCES public.surplus_appropriation (organisation_id, id),
    CONSTRAINT fk_rebate_declaration_meeting_document
        FOREIGN KEY (organisation_id, meeting_document_id)
        REFERENCES public.stored_object (organisation_id, id),
    CONSTRAINT chk_rebate_declaration_family CHECK (deposit_family = 'BOSA'),
    CONSTRAINT chk_rebate_declaration_status
        CHECK (status IN ('DRAFT', 'PENDING', 'APPROVED', 'POSTED', 'PAYING', 'PAID', 'REJECTED',
            'WITHDRAWN', 'REVERSED')),
    -- A year's rate is shared out over the accounts; an interim one is only ever looked up.
    CONSTRAINT chk_rebate_declaration_kind
        CHECK (CASE kind
            WHEN 'YEAR' THEN num_nulls(fiscal_year_id, year_start_date, year_end_date, basis) = 0
                AND effective_from IS NULL AND year_end_date >= year_start_date
            WHEN 'INTERIM' THEN num_nonnulls(fiscal_year_id, year_start_date, year_end_date, basis,
                    appropriation_id, total_gross, meeting_document_id) = 0
                AND effective_from IS NOT NULL AND interest_source = 'EXPENSE'
                AND status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN')
            ELSE FALSE
        END),
    CONSTRAINT chk_rebate_declaration_rate CHECK (rate_percent BETWEEN 0 AND 100),
    CONSTRAINT chk_rebate_declaration_basis
        CHECK (basis IN ('YEAR_END_BALANCE', 'WEIGHTED_AVERAGE')),
    CONSTRAINT chk_rebate_declaration_source
        CHECK (interest_source IN ('EXPENSE', 'SURPLUS')
            AND (interest_source = 'SURPLUS') = (appropriation_id IS NOT NULL)),
    CONSTRAINT chk_rebate_declaration_total
        CHECK (total_gross >= 0 AND (kind = 'INTERIM' OR status IN ('DRAFT', 'WITHDRAWN')
            OR total_gross IS NOT NULL)),
    CONSTRAINT chk_rebate_declaration_payment
        CHECK ((withholding_tax_percent IS NULL) = (pack_version_id IS NULL)
            AND withholding_tax_percent BETWEEN 0 AND 100
            AND (status IN ('PAYING', 'PAID')) = (withholding_tax_percent IS NOT NULL)
            AND (status NOT IN ('PAYING', 'PAID') OR meeting_document_id IS NOT NULL)),
    CONSTRAINT chk_rebate_declaration_decision
        CHECK ((decided_by IS NULL) = (decided_at IS NULL)
            AND (status IN ('DRAFT', 'PENDING')) = (decided_by IS NULL)),
    CONSTRAINT chk_rebate_declaration_second_actor
        CHECK (status <> 'REJECTED' OR decided_by <> declared_by),
    -- A tenant may let the person who declared it approve (ADR 0066); the row then has to say so.
    CONSTRAINT chk_rebate_declaration_self_approved
        CHECK (self_approved = (decided_by IS NOT NULL AND decided_by = declared_by
            AND status <> 'WITHDRAWN')),
    CONSTRAINT chk_rebate_declaration_withdrawn
        CHECK (status <> 'WITHDRAWN' OR decided_by = declared_by),
    CONSTRAINT chk_rebate_declaration_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_rebate_declaration_reversal
        CHECK ((status = 'REVERSED') = (reversed_by IS NOT NULL)
            AND num_nulls(reversed_by, reversed_at, reversed_on, reversal_reason) IN (0, 4)
            AND (reversal_reason IS NULL OR (char_length(reversal_reason) BETWEEN 1 AND 500
                AND reversal_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_rebate_declaration_row_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_rebate_declaration_live_year
    ON public.rebate_declaration (organisation_id, deposit_product_id, fiscal_year_id)
    WHERE kind = 'YEAR' AND status NOT IN ('REJECTED', 'WITHDRAWN', 'REVERSED');
CREATE UNIQUE INDEX uq_rebate_declaration_pending_interim
    ON public.rebate_declaration (organisation_id, deposit_product_id)
    WHERE kind = 'INTERIM' AND status = 'PENDING';
CREATE INDEX idx_rebate_declaration_interim_in_force
    ON public.rebate_declaration (organisation_id, deposit_product_id, effective_from DESC)
    WHERE kind = 'INTERIM' AND status = 'APPROVED';
CREATE INDEX idx_rebate_declaration_appropriation
    ON public.rebate_declaration (organisation_id, appropriation_id)
    WHERE appropriation_id IS NOT NULL;
CREATE INDEX idx_rebate_declaration_declared
    ON public.rebate_declaration (organisation_id, declared_at DESC, id DESC);

CREATE TABLE public.rebate_allocation (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    rebate_declaration_id UUID NOT NULL,
    deposit_account_id UUID NOT NULL,
    basis_amount NUMERIC(23, 6) NOT NULL,
    gross NUMERIC(23, 6) NOT NULL,
    posting_journal_id UUID,
    posted_on DATE,
    withholding_tax NUMERIC(23, 6),
    net NUMERIC(23, 6),
    tax_journal_id UUID,
    taxed_on DATE,
    payment_attempt INTEGER NOT NULL DEFAULT 0,
    payment_journal_id UUID,
    paid_on DATE,
    paid_route TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_rebate_allocation_guid UNIQUE (guid),
    CONSTRAINT uq_rebate_allocation_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_rebate_allocation_account
        UNIQUE (organisation_id, rebate_declaration_id, deposit_account_id),
    CONSTRAINT fk_rebate_allocation_declaration
        FOREIGN KEY (organisation_id, rebate_declaration_id)
        REFERENCES public.rebate_declaration (organisation_id, id),
    CONSTRAINT fk_rebate_allocation_account
        FOREIGN KEY (organisation_id, deposit_account_id)
        REFERENCES public.deposit_account (organisation_id, id),
    CONSTRAINT fk_rebate_allocation_posting_journal
        FOREIGN KEY (organisation_id, posting_journal_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT fk_rebate_allocation_tax_journal
        FOREIGN KEY (organisation_id, tax_journal_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT fk_rebate_allocation_payment_journal
        FOREIGN KEY (organisation_id, payment_journal_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT chk_rebate_allocation_amounts CHECK (basis_amount >= 0 AND gross >= 0),
    CONSTRAINT chk_rebate_allocation_posted
        CHECK ((posting_journal_id IS NULL) = (posted_on IS NULL)
            AND (posting_journal_id IS NULL OR gross > 0)),
    -- The tax is withheld once, with the first payment; a payment that came back is made again.
    CONSTRAINT chk_rebate_allocation_split
        CHECK ((withholding_tax IS NULL) = (net IS NULL)
            AND (net IS NULL OR (posting_journal_id IS NOT NULL AND withholding_tax >= 0
                AND net >= 0 AND withholding_tax + net = gross))),
    CONSTRAINT chk_rebate_allocation_taxed
        CHECK ((tax_journal_id IS NULL) = (taxed_on IS NULL)
            AND (tax_journal_id IS NOT NULL) = (COALESCE(withholding_tax, 0) > 0)),
    CONSTRAINT chk_rebate_allocation_paid
        CHECK (num_nulls(payment_journal_id, paid_on, paid_route) IN (0, 3)
            AND (paid_on IS NULL OR (COALESCE(net, 0) > 0 AND payment_attempt > 0))
            AND paid_route IN ('DEPOSITS', 'SAVINGS', 'CASH')),
    CONSTRAINT chk_rebate_allocation_attempt CHECK (payment_attempt >= 0),
    CONSTRAINT chk_rebate_allocation_row_version CHECK (row_version >= 0)
);

-- What a run still has to post, and what is still owed to the members.
CREATE INDEX idx_rebate_allocation_unposted
    ON public.rebate_allocation (organisation_id, rebate_declaration_id, id)
    WHERE posting_journal_id IS NULL AND gross > 0;
CREATE INDEX idx_rebate_allocation_owed
    ON public.rebate_allocation (organisation_id, rebate_declaration_id, id)
    WHERE posting_journal_id IS NOT NULL AND paid_on IS NULL;
CREATE INDEX idx_rebate_allocation_deposit_account
    ON public.rebate_allocation (organisation_id, deposit_account_id);

-- The proof of a past day needs to know that a share was paid then (#592's InterestProof).
CREATE TABLE public.rebate_payment_return (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    rebate_allocation_id UUID NOT NULL,
    payment_journal_id UUID NOT NULL,
    paid_on DATE NOT NULL,
    reversal_journal_id UUID NOT NULL,
    returned_on DATE NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_rebate_payment_return_guid UNIQUE (guid),
    CONSTRAINT uq_rebate_payment_return_payment UNIQUE (organisation_id, payment_journal_id),
    CONSTRAINT fk_rebate_payment_return_allocation
        FOREIGN KEY (organisation_id, rebate_allocation_id)
        REFERENCES public.rebate_allocation (organisation_id, id),
    CONSTRAINT fk_rebate_payment_return_payment_journal
        FOREIGN KEY (organisation_id, payment_journal_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT fk_rebate_payment_return_reversal_journal
        FOREIGN KEY (organisation_id, reversal_journal_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT chk_rebate_payment_return_dates CHECK (returned_on >= paid_on),
    CONSTRAINT chk_rebate_payment_return_row_version CHECK (row_version >= 0)
);

CREATE INDEX idx_rebate_payment_return_allocation
    ON public.rebate_payment_return (organisation_id, rebate_allocation_id);

COMMENT ON TABLE public.rebate_payment_return IS
    'A payment of a share that did not reach the member: the net was not owed from paid_on until '
    'the day before returned_on.';
COMMENT ON TABLE public.rebate_declaration IS
    'The rate a non-withdrawable deposit product earns (ADR 0068 N6): for a fiscal year (YEAR), or '
    'for the days since the last declared year of a member who leaves (INTERIM).';
COMMENT ON COLUMN public.rebate_declaration.interest_source IS
    'Whether the interest is an EXPENSE of the year or taken out of the SURPLUS the general '
    'meeting appropriated; what the by-laws in force on the last day of the year said.';
COMMENT ON COLUMN public.rebate_declaration.status IS
    'DRAFT while a job works out what each account earns, PENDING until a second person decides, '
    'APPROVED until it is posted, POSTED until its payment is asked for, PAYING while anything is '
    'owed to a member, then PAID. An INTERIM one starts PENDING and ends APPROVED.';
COMMENT ON COLUMN public.rebate_declaration.reversed_on IS
    'The business date its journals were reversed on.';
COMMENT ON TABLE public.rebate_allocation IS
    'What one account earns under a YEAR declaration. What the member is still owed is the gross '
    'from posted_on, less the tax from taxed_on, less the net from paid_on.';
COMMENT ON COLUMN public.rebate_allocation.basis_amount IS
    'The balance the rate was applied to: at the year''s last day, or the mean of its month ends.';
COMMENT ON COLUMN public.rebate_allocation.payment_attempt IS
    'How often the net was sent; a payout that did not reach the member is sent again.';

-- One list drives the grants and their proof: the columns the application may update.
CREATE TEMPORARY TABLE v131_updatable ON COMMIT DROP AS
SELECT name, columns FROM (
    SELECT 'rebate_declaration' AS name,
        ARRAY['decided_at', 'decided_by', 'decision_reason', 'meeting_document_id',
        'pack_version_id', 'reversal_reason', 'reversed_at', 'reversed_by', 'reversed_on',
        'row_version', 'self_approved', 'status', 'total_gross', 'updated_at', 'updated_by',
        'withholding_tax_percent'] AS columns
    UNION ALL
    SELECT 'rebate_allocation',
        ARRAY['net', 'paid_on', 'paid_route', 'payment_attempt', 'payment_journal_id', 'posted_on',
        'posting_journal_id', 'row_version', 'tax_journal_id', 'taxed_on', 'updated_at',
        'updated_by', 'withholding_tax']
    UNION ALL
    SELECT 'rebate_payment_return', ARRAY[]::text[]
) AS updatable;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    granted record;
    privilege text;
    updatable text[];
BEGIN
    FOR granted IN SELECT * FROM v131_updatable LOOP
        EXECUTE format('REVOKE ALL ON TABLE public.%I FROM %I', granted.name, app_role);
        EXECUTE format('GRANT SELECT, INSERT ON TABLE public.%I TO %I', granted.name, app_role);
        IF cardinality(granted.columns) > 0 THEN
            EXECUTE format('GRANT UPDATE (%s) ON TABLE public.%I TO %I',
                array_to_string(granted.columns, ', '), granted.name, app_role);
        END IF;

        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, 'INSERT')
        THEN
            RAISE EXCEPTION 'V131 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, granted.name;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, privilege) THEN
                RAISE EXCEPTION 'V131 post-condition failed: % holds table-level % on %',
                    app_role, privilege, granted.name;
            END IF;
        END LOOP;
        SELECT COALESCE(pg_catalog.array_agg(
            c.column_name::text ORDER BY c.column_name::text COLLATE "C"), ARRAY[]::text[])
        INTO updatable
        FROM information_schema.columns c
        WHERE c.table_schema = 'public' AND c.table_name = granted.name
          AND pg_catalog.has_column_privilege(app_role, 'public.' || granted.name,
              c.column_name, 'UPDATE');
        IF updatable IS DISTINCT FROM granted.columns THEN
            RAISE EXCEPTION 'V131 post-condition failed: % may update % on %',
                app_role, updatable, granted.name;
        END IF;
    END LOOP;
END $$;
-- ---------------------------------------------------------------------------------------------
-- 3. The permissions (ADR 0068, block 46000000-..., module deposits)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('46000000-0000-0000-0000-000000000014', 'bosa_interest.prepare', 'Declare BOSA interest',
     'deposits', 'Declare the interest on non-withdrawable deposits, withdraw one''s own '
     'declaration and attach the minute of the general meeting (ADR 0068 N6).', 'MEDIUM', 'ACTIVE',
     'MUTATION', 'TENANT', NOW(), NOW()),
    ('46000000-0000-0000-0000-000000000015', 'bosa_interest.approve', 'Approve BOSA interest',
     'deposits', 'Approve or reject the interest on non-withdrawable deposits, have it paid, and '
     'reverse it before anyone is paid (ADR 0068 N6, N13).', 'HIGH', 'ACTIVE', 'MUTATION',
     'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'bosa_deposit.view'
WHERE mutation.permission_code LIKE 'bosa_interest.%'
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23): the new codes.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code LIKE 'bosa_interest.%'
ON CONFLICT DO NOTHING;

-- Every seeded tenant administrator and the bootstrap local-admin hold it (V23's rule). No
-- other seeded bundle does.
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
  AND p.permission_code LIKE 'bosa_interest.%'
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
    WHERE module_code = 'deposits' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND kind = 'MUTATION'
      AND (id::text, permission_code, risk_level) IN (
          ('46000000-0000-0000-0000-000000000014', 'bosa_interest.prepare', 'MEDIUM'),
          ('46000000-0000-0000-0000-000000000015', 'bosa_interest.approve', 'HIGH'));
    IF seeded <> 2 THEN
        RAISE EXCEPTION 'V131 post-condition failed: the bosa_interest codes are not seeded as '
            'planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE v.permission_code = 'bosa_deposit.view'
      AND m.permission_code LIKE 'bosa_interest.%';
    IF paired <> 2 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code LIKE 'bosa_interest.%') <> 2 THEN
        RAISE EXCEPTION 'V131 post-condition failed: expected exactly one view requirement for '
            'each BOSA interest mutation, found %', paired;
    END IF;

    SELECT COUNT(*) INTO held FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code LIKE 'bosa_interest.%'
      AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    IF held <> 2 THEN
        RAISE EXCEPTION 'V131 post-condition failed: PLATFORM_SUPER_ADMIN holds % of 2 '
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
             AND p.permission_code LIKE 'bosa_interest.%') <> 2;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V131 post-condition failed: % tenant administrator role(s) lack '
            'the bosa_interest codes', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code LIKE 'bosa_interest.%'
      AND r.id <> '50000000-0000-0000-0000-000000000001'
      AND r.system_role
      AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222')));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V131 post-condition failed: % grant(s) of the bosa_interest codes sit '
            'outside the administrator roles', widened;
    END IF;
END $$;
