-- Issue #587 (E5.2, epic #585): deposit and savings products and their versioned terms.
-- Design authority: docs/database/deposits-erd.md ("Products (#587)") and ADR 0068 (D1 to D4, N1,
-- N2). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS, in three parts.
--   1. deposit_product (what never changes about a product: code, name, family, type and currency;
--      no status, since a product is usable while a version is in force) and
--      deposit_product_version (its terms: proposed whole by one person, approved or rejected by
--      another or withdrawn by the proposer, and superseded by the next; V101's shape). A version
--      copies the family and the type under a key to its product, so the CHECKs can say what each
--      may state; what they cannot say is FamilyPolicy's.
--   2. The control class MEMBER_DEPOSITS (BOSA) beside SAVINGS_DEPOSITS (FOSA) on gl_account, and
--      version 2 of the four SACCO-GENERIC charts, which has both control accounts. Version 1 is
--      retired, and a request that still waits follows to version 2. NO TENANT'S CHART CHANGES: a
--      tenant in use adds the account itself (docs/operations/bosa-control-account.md). The codes
--      200902 and 2.1.1.1.02 are ours, provisional as V75's inferred codes are, and the Kiswahili
--      names are unreviewed drafts.
--   3. The permission section (from the marker to the end): six codes of the 46000000-... block,
--      their view requirements and their grants to the administrator roles (V23's rule).
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT on both
-- tables. On the product, a column-level UPDATE on the bookkeeping columns, which its row lock
-- needs, so nothing can move it to the other family; on the version, on the decision and
-- supersession columns only, so approved terms are never rewritten. No DELETE anywhere.
--
-- RE-RUNS. Parts 1 and 2 are not re-runnable (the pre-condition refuses a second run). Part 3 is
-- idempotent (ON CONFLICT DO NOTHING) and its test re-runs it alone
-- (DepositProductPermissionMigrationTests). Pre- and post-conditions are asserted in-file.
--
-- gl_account's CHECK is dropped and added in one transaction: a small configuration table, scanned
-- once. No trigger (ADR 0024 does not apply). A 5 s lock timeout. CREATE TABLE without IF NOT
-- EXISTS on purpose (V43's precedent).

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    existing text[];
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V126: the application role % does not exist; V42 creates it', app_role;
    END IF;
    SELECT pg_catalog.array_agg(t ORDER BY t) INTO existing
    FROM unnest(ARRAY['deposit_product', 'deposit_product_version']) AS t
    WHERE pg_catalog.to_regclass('public.' || t) IS NOT NULL;
    IF existing IS NOT NULL THEN
        RAISE EXCEPTION 'V126: tables % already exist', array_to_string(existing, ', ');
    END IF;
    IF NOT EXISTS (
        SELECT 1
        FROM pg_catalog.pg_opclass oc
        JOIN pg_catalog.pg_namespace ns ON ns.oid = oc.opcnamespace
        JOIN pg_catalog.pg_am am ON am.oid = oc.opcmethod
        WHERE ns.nspname = 'extensions' AND am.amname = 'gist' AND oc.opcname = 'gist_uuid_ops'
    ) THEN
        RAISE EXCEPTION 'V126: the gist operator class gist_uuid_ops is missing from schema '
            'extensions (btree_gist, V6). The operator step: CREATE EXTENSION btree_gist SCHEMA '
            'extensions; or ALTER EXTENSION btree_gist SET SCHEMA extensions;';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id::TEXT LIKE '46000000-%' OR module_code = 'deposits'
           OR permission_code LIKE 'bosa\_product.%' OR permission_code LIKE 'savings\_product.%'
    ) THEN
        RAISE EXCEPTION 'V126: the 46000000-... block or a deposit product code is already taken';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V126: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint
        WHERE conrelid = 'public.gl_account'::regclass AND conname = 'chk_gl_account_control_kind'
    ) THEN
        RAISE EXCEPTION 'V126: expected V9''s chk_gl_account_control_kind to exist';
    END IF;
END $$;

CREATE TABLE public.deposit_product (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    code TEXT NOT NULL,
    name TEXT NOT NULL,
    deposit_family TEXT NOT NULL,
    product_type TEXT NOT NULL,
    currency_code CHAR(3) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_deposit_product_guid UNIQUE (guid),
    CONSTRAINT uq_deposit_product_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_deposit_product_code UNIQUE (organisation_id, code),
    -- What an account's and a version's keys name, so their copied family is the product's.
    CONSTRAINT uq_deposit_product_family UNIQUE (organisation_id, id, deposit_family),
    CONSTRAINT uq_deposit_product_type
        UNIQUE (organisation_id, id, deposit_family, product_type),
    CONSTRAINT fk_deposit_product_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT chk_deposit_product_code CHECK (code ~ '^[A-Z][A-Z0-9_]{0,19}$'),
    CONSTRAINT chk_deposit_product_name
        CHECK (char_length(name) BETWEEN 1 AND 200 AND name ~ '[^[:space:]]'),
    CONSTRAINT chk_deposit_product_family CHECK (deposit_family IN ('BOSA', 'FOSA')),
    CONSTRAINT chk_deposit_product_type
        CHECK ((deposit_family = 'BOSA' AND product_type = 'MEMBER_DEPOSIT')
            OR (deposit_family = 'FOSA' AND product_type IN
                ('ORDINARY', 'TARGET', 'CHILDREN', 'HOLIDAY', 'FIXED', 'CALL'))),
    CONSTRAINT chk_deposit_product_currency CHECK (currency_code ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_deposit_product_row_version CHECK (row_version >= 0)
);

CREATE TABLE public.deposit_product_version (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    deposit_product_id UUID NOT NULL,
    deposit_family TEXT NOT NULL,
    product_type TEXT NOT NULL,
    version_number INTEGER NOT NULL,
    status TEXT NOT NULL,
    rate_tiers JSONB,
    tier_method TEXT,
    day_count TEXT NOT NULL,
    interest_payment TEXT NOT NULL,
    minimum_interest_balance NUMERIC(23, 6) NOT NULL,
    minimum_balance NUMERIC(23, 6) NOT NULL,
    withdrawal_limit_count INTEGER,
    withdrawals_from SMALLINT,
    withdrawals_to SMALLINT,
    charges JSONB,
    dormancy_months INTEGER,
    term_months_min INTEGER,
    term_months_max INTEGER,
    call_notice_days INTEGER,
    early_interest_percent NUMERIC(5, 2),
    mapping_set_id UUID NOT NULL,
    effective_from DATE NOT NULL,
    effective_to DATE,
    proposed_by UUID NOT NULL,
    proposed_at TIMESTAMPTZ NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    self_approved BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_deposit_product_version_guid UNIQUE (guid),
    CONSTRAINT uq_deposit_product_version_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_deposit_product_version_number
        UNIQUE (organisation_id, deposit_product_id, version_number),
    CONSTRAINT fk_deposit_product_version_product
        FOREIGN KEY (organisation_id, deposit_product_id, deposit_family, product_type)
        REFERENCES public.deposit_product (organisation_id, id, deposit_family, product_type),
    CONSTRAINT fk_deposit_product_version_mapping_set
        FOREIGN KEY (organisation_id, mapping_set_id)
        REFERENCES public.gl_account_mapping_set (organisation_id, id),
    CONSTRAINT chk_deposit_product_version_number CHECK (version_number > 0),
    CONSTRAINT chk_deposit_product_version_day_count
        CHECK (day_count IN ('ACTUAL_365', 'ACTUAL_360', 'ACTUAL_ACTUAL')),
    CONSTRAINT chk_deposit_product_version_interest_payment
        CHECK (interest_payment IN ('NONE', 'MONTHLY', 'QUARTERLY', 'YEARLY', 'AT_MATURITY')
            AND (deposit_family <> 'BOSA' OR interest_payment = 'YEARLY')
            AND (interest_payment = 'AT_MATURITY') = (product_type IN ('FIXED', 'CALL'))),
    CONSTRAINT chk_deposit_product_version_tier_method
        CHECK (tier_method IN ('WHOLE', 'SLICE')),
    -- A table exactly for a product that pays interest at a rate of its own; BOSA's is declared.
    CONSTRAINT chk_deposit_product_version_rate_tiers
        CHECK ((rate_tiers IS NULL) = (tier_method IS NULL)
            AND (rate_tiers IS NULL) = (deposit_family = 'BOSA' OR interest_payment = 'NONE')
            AND (rate_tiers IS NULL OR (jsonb_typeof(rate_tiers) = 'array'
                AND jsonb_array_length(rate_tiers) BETWEEN 1 AND 20))),
    CONSTRAINT chk_deposit_product_version_minimum_interest_balance
        CHECK (minimum_interest_balance >= 0),
    CONSTRAINT chk_deposit_product_version_minimum_balance
        CHECK (minimum_balance >= 0 AND (minimum_balance = 0
            OR product_type NOT IN ('MEMBER_DEPOSIT', 'FIXED', 'CALL'))),
    CONSTRAINT chk_deposit_product_version_access
        CHECK (product_type NOT IN ('MEMBER_DEPOSIT', 'FIXED', 'CALL')
            OR (withdrawal_limit_count IS NULL AND charges IS NULL)),
    CONSTRAINT chk_deposit_product_version_withdrawal_limit CHECK (withdrawal_limit_count > 0),
    CONSTRAINT chk_deposit_product_version_withdrawal_months
        CHECK ((withdrawals_from IS NULL) = (withdrawals_to IS NULL)
            AND (withdrawals_from IS NULL OR (product_type = 'HOLIDAY'
                AND withdrawals_from BETWEEN 1 AND 12 AND withdrawals_to BETWEEN 1 AND 12))),
    CONSTRAINT chk_deposit_product_version_charges
        CHECK (charges IS NULL OR (jsonb_typeof(charges) = 'object' AND charges <> '{}'::JSONB)),
    CONSTRAINT chk_deposit_product_version_dormancy
        CHECK ((dormancy_months IS NULL) = (product_type IN ('MEMBER_DEPOSIT', 'FIXED', 'CALL'))
            AND (dormancy_months IS NULL OR dormancy_months BETWEEN 1 AND 120)),
    CONSTRAINT chk_deposit_product_version_term
        CHECK ((term_months_min IS NOT NULL) = (product_type = 'FIXED')
            AND (term_months_max IS NOT NULL) = (product_type = 'FIXED')
            AND (term_months_min IS NULL OR (term_months_min >= 1
                AND term_months_max BETWEEN term_months_min AND 120))),
    CONSTRAINT chk_deposit_product_version_call_notice
        CHECK ((call_notice_days IS NOT NULL) = (product_type = 'CALL')
            AND (call_notice_days IS NULL OR call_notice_days BETWEEN 1 AND 365)),
    CONSTRAINT chk_deposit_product_version_early_interest
        CHECK ((early_interest_percent IS NOT NULL) = (product_type IN ('FIXED', 'CALL'))
            AND (early_interest_percent IS NULL OR early_interest_percent BETWEEN 0 AND 100)),
    CONSTRAINT chk_deposit_product_version_window
        CHECK (effective_to IS NULL OR effective_to >= effective_from),
    CONSTRAINT chk_deposit_product_version_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN', 'SUPERSEDED')),
    CONSTRAINT chk_deposit_product_version_superseded_closed
        CHECK (status <> 'SUPERSEDED' OR effective_to IS NOT NULL),
    CONSTRAINT chk_deposit_product_version_decision
        CHECK ((status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL)
            OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    CONSTRAINT chk_deposit_product_version_second_actor
        CHECK (status <> 'REJECTED' OR decided_by <> proposed_by),
    -- A tenant may let a proposer approve (ADR 0066); the row then has to say so.
    CONSTRAINT chk_deposit_product_version_self_approved
        CHECK (self_approved =
            (status IN ('APPROVED', 'SUPERSEDED') AND decided_by = proposed_by)),
    CONSTRAINT chk_deposit_product_version_withdrawn
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    CONSTRAINT chk_deposit_product_version_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_deposit_product_version_row_version CHECK (row_version >= 0),
    CONSTRAINT ex_deposit_product_version_no_overlap EXCLUDE USING gist (
        deposit_product_id extensions.gist_uuid_ops WITH =,
        daterange(effective_from, effective_to, '[]') WITH &&
    ) WHERE (status IN ('APPROVED', 'SUPERSEDED'))
);

CREATE UNIQUE INDEX uq_deposit_product_version_pending
    ON public.deposit_product_version (organisation_id, deposit_product_id)
    WHERE status = 'PENDING';

COMMENT ON TABLE public.deposit_product IS
    'A deposit or savings product of a tenant (ADR 0068 D3): what never changes about it, its '
    'family included. It has no status; it can be used while one of its versions is in force.';
COMMENT ON TABLE public.deposit_product_version IS
    'A deposit product''s terms from a date (ADR 0068 D3): proposed whole, approved or rejected by '
    'a second person or withdrawn by its proposer, superseded by the next; never rewritten or '
    'deleted.';
COMMENT ON COLUMN public.deposit_product_version.rate_tiers IS
    'The yearly rates by balance, [{from, rate}] with decimals as text, the first from 0.';
COMMENT ON COLUMN public.deposit_product_version.charges IS
    'What an account is charged, {withdrawal, monthly, below_minimum} with decimals as text.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.deposit_product FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.deposit_product TO %I', app_role);
    EXECUTE format('GRANT UPDATE (updated_at, updated_by, row_version) '
        || 'ON TABLE public.deposit_product TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.deposit_product_version FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.deposit_product_version TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (status, effective_to, decided_by, decided_at, decision_reason, '
        || 'self_approved, updated_at, updated_by, row_version) '
        || 'ON TABLE public.deposit_product_version TO %I',
        app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    checked record;
    privilege text;
    updatable text[];
BEGIN
    FOR checked IN
        SELECT 'deposit_product' AS name,
            ARRAY['row_version', 'updated_at', 'updated_by'] AS columns
        UNION ALL
        SELECT 'deposit_product_version', ARRAY['decided_at', 'decided_by', 'decision_reason',
            'effective_to', 'row_version', 'self_approved', 'status', 'updated_at', 'updated_by']
    LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, 'INSERT')
        THEN
            RAISE EXCEPTION 'V126 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, checked.name;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, privilege) THEN
                RAISE EXCEPTION 'V126 post-condition failed: % holds table-level % on %',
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
            RAISE EXCEPTION 'V126 post-condition failed: % may update % on %',
                app_role, updatable, checked.name;
        END IF;
    END LOOP;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The second control account (ADR 0068 N2)
-- ---------------------------------------------------------------------------------------------

ALTER TABLE public.gl_account DROP CONSTRAINT chk_gl_account_control_kind;
ALTER TABLE public.gl_account ADD CONSTRAINT chk_gl_account_control_kind CHECK (
    control_subledger_kind IS NULL OR control_subledger_kind IN (
        'SAVINGS_DEPOSITS', 'MEMBER_DEPOSITS', 'SHARE_CAPITAL', 'LOAN_PRINCIPAL',
        'ACCRUED_INTEREST_RECEIVABLE', 'ACCRUED_INTEREST_PAYABLE', 'TELLER_CASH', 'SUSPENSE'
    )
);

-- Version 2 of each starting chart: version 1's accounts, the savings control account named for
-- what it holds, and beside it one for the deposits members cannot withdraw.
-- uq_chart_template_active allows one ACTIVE version, so version 1 is retired first.
CREATE TEMPORARY TABLE v126_template ON COMMIT DROP AS
SELECT t.id AS old_id, uuidv7() AS new_id, p.market_code = 'TZ' AS tanzanian
FROM public.chart_template t
JOIN public.regulatory_pack p ON p.id = t.pack_id
WHERE t.code = 'SACCO-GENERIC' AND t.version_number = 1 AND t.status = 'ACTIVE';

UPDATE public.chart_template t
SET status = 'RETIRED', updated_at = pg_catalog.now(), row_version = t.row_version + 1
FROM v126_template v
WHERE t.id = v.old_id;

INSERT INTO public.chart_template (
    id, pack_id, code, version_number, name, status, effective_from, created_at, updated_at
)
SELECT v.new_id, t.pack_id, t.code, 2, t.name, 'ACTIVE', t.effective_from,
    pg_catalog.now(), pg_catalog.now()
FROM v126_template v
JOIN public.chart_template t ON t.id = v.old_id;

INSERT INTO public.chart_template_account (
    chart_template_id, account_code, parent_code, account_class, account_usage,
    is_contra_account, manual_posting_allowed, is_monetary, control_subledger_kind, designation,
    balance_watch, names, classifications, sort_order, created_at, updated_at
)
SELECT v.new_id, a.account_code, a.parent_code, a.account_class, a.account_usage,
    a.is_contra_account, a.manual_posting_allowed, a.is_monetary, a.control_subledger_kind,
    a.designation, a.balance_watch,
    CASE
        WHEN a.control_subledger_kind IS DISTINCT FROM 'SAVINGS_DEPOSITS' THEN a.names
        WHEN v.tanzanian THEN pg_catalog.jsonb_build_object(
            'en', 'Withdrawable savings (control)',
            'sw', 'Akiba zinazotolewa (udhibiti)')
        ELSE pg_catalog.jsonb_build_object('en', 'Withdrawable savings')
    END,
    a.classifications, a.sort_order, pg_catalog.now(), pg_catalog.now()
FROM v126_template v
JOIN public.chart_template_account a ON a.chart_template_id = v.old_id
ORDER BY a.sort_order;

INSERT INTO public.chart_template_account (
    chart_template_id, account_code, parent_code, account_class, account_usage,
    is_contra_account, manual_posting_allowed, is_monetary, control_subledger_kind, designation,
    balance_watch, names, classifications, sort_order, created_at, updated_at
)
SELECT a.chart_template_id, CASE WHEN v.tanzanian THEN '200902' ELSE '2.1.1.1.02' END,
    a.parent_code, a.account_class, a.account_usage, a.is_contra_account,
    a.manual_posting_allowed, a.is_monetary, 'MEMBER_DEPOSITS', NULL, NULL,
    CASE WHEN v.tanzanian THEN pg_catalog.jsonb_build_object(
            'en', 'Non-withdrawable member deposits (control)',
            'sw', 'Amana za wanachama zisizotolewa (udhibiti)')
        ELSE pg_catalog.jsonb_build_object('en', 'Non-withdrawable member deposits')
    END,
    a.classifications, a.sort_order + 5, pg_catalog.now(), pg_catalog.now()
FROM v126_template v
JOIN public.chart_template_account a
  ON a.chart_template_id = v.new_id AND a.control_subledger_kind = 'SAVINGS_DEPOSITS';

-- A tenant whose request still waits asked for this chart, so it follows to version 2: left on a
-- retired version it could only be refused. An approved adoption keeps the version it used.
UPDATE public.chart_template_adoption d
SET chart_template_id = v.new_id, updated_at = pg_catalog.now(), row_version = d.row_version + 1
FROM v126_template v
WHERE d.chart_template_id = v.old_id AND d.status = 'PENDING_APPROVAL';

DO $$
DECLARE
    wrong BIGINT;
BEGIN
    SELECT COUNT(*) INTO wrong
    FROM v126_template v
    WHERE (SELECT COUNT(*) FROM public.chart_template_account a
           WHERE a.chart_template_id = v.new_id)
        <> (SELECT COUNT(*) + 1 FROM public.chart_template_account a
            WHERE a.chart_template_id = v.old_id)
       OR (SELECT COUNT(DISTINCT a.control_subledger_kind)
           FROM public.chart_template_account a
           WHERE a.chart_template_id = v.new_id
             AND a.control_subledger_kind IN ('SAVINGS_DEPOSITS', 'MEMBER_DEPOSITS')) <> 2;
    IF wrong > 0 OR (SELECT COUNT(*) FROM v126_template) <> 4 THEN
        RAISE EXCEPTION 'V126 post-condition failed: % of % starting charts lack the second '
            'control account (4 charts expected)', wrong, (SELECT COUNT(*) FROM v126_template);
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permissions (ADR 0068, block 46000000-..., module deposits)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('46000000-0000-0000-0000-000000000001', 'bosa_product.view',
     'View BOSA deposit products', 'deposits',
     'Read the non-withdrawable deposit products of the tenant and every version of '
     'their terms (ADR 0068 D4).',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('46000000-0000-0000-0000-000000000002', 'bosa_product.propose',
     'Propose BOSA deposit products', 'deposits',
     'Create a non-withdrawable deposit product, propose its terms and withdraw your '
     'own proposal (ADR 0068 D4).',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('46000000-0000-0000-0000-000000000003', 'bosa_product.approve',
     'Approve BOSA deposit products', 'deposits',
     'Approve or reject the terms of a non-withdrawable deposit product another person '
     'proposed (ADR 0068 D4).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('46000000-0000-0000-0000-000000000004', 'savings_product.view',
     'View savings products', 'deposits',
     'Read the savings and term deposit products of the tenant and every version of '
     'their terms (ADR 0068 D4).',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('46000000-0000-0000-0000-000000000005', 'savings_product.propose',
     'Propose savings products', 'deposits',
     'Create a savings or term deposit product, propose its terms and withdraw your '
     'own proposal (ADR 0068 D4).',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('46000000-0000-0000-0000-000000000006', 'savings_product.approve',
     'Approve savings products', 'deposits',
     'Approve or reject the terms of a savings or term deposit product another person '
     'proposed (ADR 0068 D4).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view
  ON required_view.permission_code = split_part(mutation.permission_code, '.', 1) || '.view'
WHERE mutation.permission_code IN ('bosa_product.propose', 'bosa_product.approve',
    'savings_product.propose', 'savings_product.approve')
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue, and every seeded tenant administrator and the
-- bootstrap local-admin hold every tenant code (V23's rule). No other seeded bundle receives one.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT r.organisation_id, r.id, p.id, NOW(), NOW(), NOW()
FROM role r
CROSS JOIN permission p
WHERE r.system_role
  AND (r.id = '50000000-0000-0000-0000-000000000001'
       OR (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
           AND (r.role_code = 'TENANT_ADMIN'
                OR (r.role_code = 'local-admin'
                    AND r.organisation_id = '22222222-2222-2222-2222-222222222222'))))
  AND p.permission_code IN ('bosa_product.view', 'bosa_product.propose', 'bosa_product.approve',
      'savings_product.view', 'savings_product.propose', 'savings_product.approve')
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    seeded BIGINT;
    paired BIGINT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded
    FROM public.permission p
    JOIN (VALUES
        ('46000000-0000-0000-0000-000000000001'::UUID, 'bosa_product.view',
         'VIEW', 'LOW'),
        ('46000000-0000-0000-0000-000000000002'::UUID, 'bosa_product.propose',
         'MUTATION', 'MEDIUM'),
        ('46000000-0000-0000-0000-000000000003'::UUID, 'bosa_product.approve',
         'MUTATION', 'HIGH'),
        ('46000000-0000-0000-0000-000000000004'::UUID, 'savings_product.view',
         'VIEW', 'LOW'),
        ('46000000-0000-0000-0000-000000000005'::UUID, 'savings_product.propose',
         'MUTATION', 'MEDIUM'),
        ('46000000-0000-0000-0000-000000000006'::UUID, 'savings_product.approve',
         'MUTATION', 'HIGH')
    ) AS planned (id, code, kind, risk)
      ON planned.id = p.id AND planned.code = p.permission_code AND planned.kind = p.kind
     AND planned.risk = p.risk_level
    WHERE p.module_code = 'deposits' AND p.grant_scope = 'TENANT' AND p.status = 'ACTIVE';
    IF seeded <> 6 THEN
        RAISE EXCEPTION 'V126 post-condition failed: the six deposit product permissions are not '
            'seeded as planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) FILTER (WHERE v.permission_code
               = split_part(m.permission_code, '.', 1) || '.view') INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE m.permission_code LIKE 'bosa\_product.%' OR m.permission_code LIKE 'savings\_product.%';
    IF paired <> 4 THEN
        RAISE EXCEPTION 'V126 post-condition failed: expected four view requirements for the '
            'deposit product mutations, found %', paired;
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
           WHERE rp.role_id = r.id
             AND split_part(p.permission_code, '.', 1) IN ('bosa_product', 'savings_product'))
          <> 6;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V126 post-condition failed: % administrator role(s) lack a deposit '
            'product code', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE split_part(p.permission_code, '.', 1) IN ('bosa_product', 'savings_product')
      AND r.system_role
      AND NOT (r.id = '50000000-0000-0000-0000-000000000001'
           OR (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
           AND (r.role_code = 'TENANT_ADMIN'
                OR (r.role_code = 'local-admin'
                    AND r.organisation_id = '22222222-2222-2222-2222-222222222222'))));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V126 post-condition failed: % grant(s) of a deposit product code sit '
            'outside the administrator roles', widened;
    END IF;
END $$;
