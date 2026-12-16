-- Issue #445, ADR 0055 (decisions 2-5 and 10): the schema for the period-end revaluation of
-- foreign monetary balances.
--
-- Design authority: docs/adr/0055-period-end-fx-revaluation.md and docs/database/accounting-erd.md
-- ("Period-end revaluation (V54, #445)"). If this file and those disagree, correct this file
-- forward rather than diverging. (The ADR's "V53" is this file: V53 is the exchange-rate
-- migration, #444.)
--
-- ---------------------------------------------------------------------------------------------
-- What it adds
-- ---------------------------------------------------------------------------------------------
--
--   1. gl_account.is_monetary (decision 2): BOOLEAN NOT NULL, no default (the chart service fills
--      it), true only on an ASSET or LIABILITY (chk_gl_account_monetary_class), backfilled true
--      for every ASSET and LIABILITY account and false for the rest. The backfill is a DEFAULT TO
--      REVIEW, not a verdict: a foreign fixed asset is an ASSET too.
--      docs/operations/fx-revaluation-monetary-flag-review.md and
--      docs/operations/sql/fx-revaluation-monetary-flag-review.sql list the accounts to read
--      before the first run.
--   2. The FX_REVALUATION designation (decision 4): chk_gl_account_designation widened, and
--      chk_gl_account_designation_fx_revaluation, its shape: an INCOME or EXPENSE account that is
--      postable, not a control account and NOT manual_posting_allowed. uq_gl_account_designation
--      (V48) already holds one live account per designation per tenant. That it is in the
--      functional currency is the application's check (no CHECK reads the organisation).
--   3. A zero foreign amount (decision 3): chk_journal_line_amount becomes
--      amount > 0 OR (amount = 0 AND currency_code <> functional_currency_code). The database
--      admits a zero only on a foreign line; the ENGINE admits it only on a REVALUATION journal
--      and the REVERSAL of one. chk_journal_line_functional_amount still requires a positive
--      functional amount, so a line is never empty in both currencies.
--      Its consumer gl_account_daily_balance needs the same relaxation, which the ADR's
--      consumer list did not name: chk_gl_account_daily_balance_account_currency_movement
--      (V51) required a positive own-currency debit or credit, so a day on which only a
--      revaluation line moved a foreign account could not be projected. It now admits a zero
--      own-currency movement on a foreign account only (the functional movement CHECK still
--      requires the row to have moved, and V51's identity CHECK still ties a functional
--      account's own-currency figures to its functional ones).
--   4. The REVALUATION entry type (decision 4): chk_journal_entry_type widened. The source-module
--      CHECKs (V7) are a character-class pattern, not a closed set, so nothing widens there: a
--      revaluation journal's source module is 'accounting'.
--   5. fx_revaluation_run and fx_revaluation_line (decision 5): the evidence of a run (the
--      balances, the closing rate and the rate row it came from, the target, the adjustment and
--      the journal each posted to), append-only to the application role. Amounts live here, on an
--      aggregate, and never in audit_event (#366).
--   6. fx_revaluation.view and fx_revaluation.run (ids 41000000-...-034 and -035), the run
--      requiring the view, gl_account.view and journal.view.
--
-- ---------------------------------------------------------------------------------------------
-- What it does NOT do
-- ---------------------------------------------------------------------------------------------
--
-- No run service, no readiness check and no route: those are the next pull request. No trigger
-- (ADR 0024 does not apply). No data beyond the is_monetary backfill and the permission seed.
--
-- ---------------------------------------------------------------------------------------------
-- How it runs
-- ---------------------------------------------------------------------------------------------
--
-- One transaction, applied once, not idempotent: CREATE TABLE and ADD COLUMN carry no IF NOT
-- EXISTS (V43 and V47's precedent), so a hand-run that left the shape wrong fails the
-- pre-condition. SET LOCAL lock_timeout bounds every lock wait to five seconds (a lock not
-- granted in time rolls this file back and the operator retries the deploy).
--
-- The three relaxed CHECKs (journal_line, journal_entry and gl_account_daily_balance) are each
-- added NOT VALID and then VALIDATEd, so the validating scan holds SHARE UPDATE EXCLUSIVE, which
-- does not block a posting. Every existing row satisfies a relaxation of the old CHECK, so the
-- scan cannot fail on data. The honest limit: Flyway runs this file in one transaction, and the
-- ALTER that drops the old CHECK and adds the new one takes ACCESS EXCLUSIVE, which the
-- transaction holds until it commits, VALIDATE's scan included. NOT VALID therefore shortens the
-- statement's own lock, not the transaction's, so this migration is meant for the small ledger
-- of the greenfield like V40, V48 and V50: split it by a non-transactional migration (V25-V28's
-- convention) before it meets a large ledger.
--
-- GRANTS (V42's rule for a new table). Both evidence tables are SELECT and INSERT only after a
-- REVOKE ALL (V43's pattern); NarrowedTablePrivileges and ApplicationRolePrivilegesTests carry
-- the same.
--
-- PERMISSIONS. fx_revaluation.view (VIEW, LOW) and fx_revaluation.run (MUTATION, MEDIUM), TENANT
-- scope, module accounting. V23's rule: every seeded tenant administrator holds both and
-- PLATFORM_SUPER_ADMIN holds the catalogue. The seeded ACCOUNTING_APPROVER, the role that closes
-- a period, gets both; NO other seeded role does, and neither is a break-glass code (a run is not
-- an exception to a control: it is a determined computation, ADR 0055 decision 5).

SET LOCAL lock_timeout = '5s';

-- ---------------------------------------------------------------------------------------------
-- Pre-conditions: the expected starting shape
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V54: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.fx_revaluation_run') IS NOT NULL
        OR pg_catalog.to_regclass('public.fx_revaluation_line') IS NOT NULL THEN
        RAISE EXCEPTION 'V54: fx_revaluation_run or fx_revaluation_line already exists; it was '
            'not created by this migration';
    END IF;
    IF EXISTS (SELECT 1 FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'gl_account'
                  AND column_name = 'is_monetary') THEN
        RAISE EXCEPTION 'V54: gl_account already has an is_monetary column; this migration '
            'creates it';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
                    WHERE conrelid = 'public.journal_line'::regclass
                      AND conname = 'chk_journal_line_amount')
       OR NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
                       WHERE conrelid = 'public.journal_entry'::regclass
                         AND conname = 'chk_journal_entry_type')
       OR NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
                       WHERE conrelid = 'public.gl_account'::regclass
                         AND conname = 'chk_gl_account_designation')
       OR NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
                       WHERE conrelid = 'public.gl_account_daily_balance'::regclass
                         AND conname = 'chk_gl_account_daily_balance_account_currency_movement')
    THEN
        RAISE EXCEPTION 'V54 expects V7''s chk_journal_line_amount and chk_journal_entry_type, '
            'V48''s chk_gl_account_designation and V51''s own-currency movement CHECK to exist';
    END IF;
    IF pg_catalog.to_regclass('public.exchange_rate') IS NULL THEN
        RAISE EXCEPTION 'V54 expects exchange_rate (V53): a revaluation line names the rate row it '
            'used';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V54: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
    IF EXISTS (
        SELECT 1 FROM permission
        WHERE id BETWEEN '41000000-0000-0000-0000-000000000034'
                     AND '41000000-0000-0000-0000-000000000035'
          AND permission_code NOT IN ('fx_revaluation.view', 'fx_revaluation.run')
    ) THEN
        RAISE EXCEPTION 'V54: an accounting identifier 41000000-...-034 or -035 is taken by '
            'another code';
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 1. gl_account.is_monetary: a default to review
-- ---------------------------------------------------------------------------------------------

ALTER TABLE gl_account ADD COLUMN is_monetary BOOLEAN;

-- Writes only is_monetary: not updated_at, updated_by or row_version, because no person changed
-- the account. Every ASSET and LIABILITY is a candidate; the operator review separates the
-- foreign fixed assets from the receivables before the first run.
UPDATE gl_account
SET is_monetary = account_class IN ('ASSET', 'LIABILITY');

ALTER TABLE gl_account
    ALTER COLUMN is_monetary SET NOT NULL,
    ADD CONSTRAINT chk_gl_account_monetary_class
        CHECK (NOT is_monetary OR account_class IN ('ASSET', 'LIABILITY'));

-- ---------------------------------------------------------------------------------------------
-- 2. The FX_REVALUATION designation and its shape
-- ---------------------------------------------------------------------------------------------

ALTER TABLE gl_account
    DROP CONSTRAINT chk_gl_account_designation,
    ADD CONSTRAINT chk_gl_account_designation
        CHECK (designation IN ('FX_ROUNDING', 'FX_REVALUATION')),
    ADD CONSTRAINT chk_gl_account_designation_fx_revaluation
        CHECK (
            designation IS DISTINCT FROM 'FX_REVALUATION'
            OR (
                account_class IN ('INCOME', 'EXPENSE')
                AND account_usage = 'POSTABLE'
                AND NOT is_control_account
                AND NOT manual_posting_allowed
            )
        );

-- ---------------------------------------------------------------------------------------------
-- 3. A zero foreign amount, and the entry type that carries it
-- ---------------------------------------------------------------------------------------------

ALTER TABLE journal_line DROP CONSTRAINT chk_journal_line_amount;
ALTER TABLE journal_line
    ADD CONSTRAINT chk_journal_line_amount
        CHECK (amount > 0 OR (amount = 0 AND currency_code <> functional_currency_code))
        NOT VALID;
ALTER TABLE journal_line VALIDATE CONSTRAINT chk_journal_line_amount;

ALTER TABLE journal_entry DROP CONSTRAINT chk_journal_entry_type;
ALTER TABLE journal_entry
    ADD CONSTRAINT chk_journal_entry_type
        CHECK (entry_type IN ('STANDARD', 'MANUAL', 'REVERSAL', 'REVALUATION'))
        NOT VALID;
ALTER TABLE journal_entry VALIDATE CONSTRAINT chk_journal_entry_type;

-- The projection of a zero-amount line: functional figures move and own-currency ones do not.
ALTER TABLE gl_account_daily_balance
    DROP CONSTRAINT chk_gl_account_daily_balance_account_currency_movement;
ALTER TABLE gl_account_daily_balance
    ADD CONSTRAINT chk_gl_account_daily_balance_account_currency_movement
        CHECK (debit_account_currency > 0 OR credit_account_currency > 0
               OR account_currency_code <> currency_code)
        NOT VALID;
ALTER TABLE gl_account_daily_balance
    VALIDATE CONSTRAINT chk_gl_account_daily_balance_account_currency_movement;

-- ---------------------------------------------------------------------------------------------
-- 4. The evidence of a run
-- ---------------------------------------------------------------------------------------------

CREATE TABLE fx_revaluation_run (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL REFERENCES organisation (id),
    fiscal_period_id UUID NOT NULL,
    run_number INTEGER NOT NULL,
    revaluation_date DATE NOT NULL,
    functional_currency_code CHAR(3) NOT NULL,
    lines_considered INTEGER NOT NULL,
    lines_adjusted INTEGER NOT NULL,
    journals_posted INTEGER NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID NOT NULL,
    CONSTRAINT uq_fx_revaluation_run_guid UNIQUE (guid),
    CONSTRAINT uq_fx_revaluation_run_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_fx_revaluation_run_number
        UNIQUE (organisation_id, fiscal_period_id, run_number),
    CONSTRAINT fk_fx_revaluation_run_period
        FOREIGN KEY (organisation_id, fiscal_period_id)
        REFERENCES accounting_fiscal_period (organisation_id, id),
    CONSTRAINT chk_fx_revaluation_run_number CHECK (run_number > 0),
    CONSTRAINT chk_fx_revaluation_run_currency
        CHECK (functional_currency_code ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_fx_revaluation_run_counts
        CHECK (lines_considered >= 0
            AND lines_adjusted BETWEEN 0 AND lines_considered
            AND journals_posted BETWEEN 0 AND lines_adjusted),
    -- A journal is posted exactly when some line needed an adjustment.
    CONSTRAINT chk_fx_revaluation_run_journals
        CHECK ((lines_adjusted = 0) = (journals_posted = 0))
);

CREATE INDEX idx_fx_revaluation_run_organisation_created
    ON fx_revaluation_run (organisation_id, created_at DESC, id DESC);

CREATE TABLE fx_revaluation_line (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL REFERENCES organisation (id),
    run_id UUID NOT NULL,
    gl_account_id UUID NOT NULL,
    branch_id UUID,
    -- V40's device: a composite key skips a row with a NULL in it, so a branchless position
    -- would be exempt from uq_fx_revaluation_line_position.
    branch_key UUID NOT NULL GENERATED ALWAYS AS (
        COALESCE(branch_id, '00000000-0000-0000-0000-000000000000'::uuid)
    ) STORED,
    currency_code CHAR(3) NOT NULL,
    foreign_balance NUMERIC(23, 6) NOT NULL,
    functional_balance NUMERIC(23, 6) NOT NULL,
    closing_rate NUMERIC(20, 10) NOT NULL,
    exchange_rate_id UUID NOT NULL,
    target_functional NUMERIC(23, 6) NOT NULL,
    adjustment_functional NUMERIC(23, 6) NOT NULL,
    journal_entry_id UUID,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID NOT NULL,
    CONSTRAINT uq_fx_revaluation_line_guid UNIQUE (guid),
    CONSTRAINT uq_fx_revaluation_line_position
        UNIQUE (organisation_id, run_id, gl_account_id, branch_key),
    CONSTRAINT fk_fx_revaluation_line_run
        FOREIGN KEY (organisation_id, run_id)
        REFERENCES fx_revaluation_run (organisation_id, id),
    -- The line's currency is its account's, and an account's currency cannot be updated under it.
    CONSTRAINT fk_fx_revaluation_line_account_currency
        FOREIGN KEY (organisation_id, gl_account_id, currency_code)
        REFERENCES gl_account (organisation_id, id, currency_code),
    CONSTRAINT fk_fx_revaluation_line_branch
        FOREIGN KEY (organisation_id, branch_id) REFERENCES branch (organisation_id, id),
    CONSTRAINT fk_fx_revaluation_line_rate
        FOREIGN KEY (organisation_id, exchange_rate_id)
        REFERENCES exchange_rate (organisation_id, id),
    CONSTRAINT fk_fx_revaluation_line_journal
        FOREIGN KEY (organisation_id, journal_entry_id)
        REFERENCES journal_entry (organisation_id, id),
    CONSTRAINT chk_fx_revaluation_line_currency CHECK (currency_code ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_fx_revaluation_line_rate CHECK (closing_rate > 0),
    -- decision 1: adjustment = target - Φ, as stored.
    CONSTRAINT chk_fx_revaluation_line_adjustment
        CHECK (adjustment_functional = target_functional - functional_balance),
    -- A journal exists exactly when there was something to adjust.
    CONSTRAINT chk_fx_revaluation_line_journal_link
        CHECK ((adjustment_functional = 0) = (journal_entry_id IS NULL))
);

-- "Has this account ever been revalued": the lookup that fixes is_monetary after its first line.
CREATE INDEX idx_fx_revaluation_line_account
    ON fx_revaluation_line (organisation_id, gl_account_id);

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.fx_revaluation_run FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.fx_revaluation_run TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.fx_revaluation_line FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.fx_revaluation_line TO %I', app_role);
END $$;

-- ---------------------------------------------------------------------------------------------
-- 5. The permissions
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('41000000-0000-0000-0000-000000000034', 'fx_revaluation.view',
     'View foreign-currency revaluation', 'accounting',
     'View the period-end revaluation runs of foreign monetary balances.',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('41000000-0000-0000-0000-000000000035', 'fx_revaluation.run',
     'Run foreign-currency revaluation', 'accounting',
     'Run the period-end revaluation of foreign monetary balances at the approved closing rate, '
     || 'posting its journals to the period being revalued.',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT (permission_code) DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view
    ON required_view.permission_code IN ('fx_revaluation.view', 'gl_account.view', 'journal.view')
WHERE mutation.permission_code = 'fx_revaluation.run'
ON CONFLICT ON CONSTRAINT uq_permission_view_requirement DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code LIKE 'fx\_revaluation.%'
ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

-- Every seeded tenant administrator holds every ACTIVE tenant-scope code (V23).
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
  AND p.permission_code LIKE 'fx\_revaluation.%'
ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

-- The seeded checker closes a period, so it runs and reads the revaluation that period needs.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT r.organisation_id, r.id, p.id, NOW(), NOW(), NOW()
FROM role r
JOIN permission p ON p.permission_code LIKE 'fx\_revaluation.%'
WHERE r.system_role
  AND r.role_code = 'ACCOUNTING_APPROVER'
  AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- 6. Comments
-- ---------------------------------------------------------------------------------------------

COMMENT ON COLUMN gl_account.is_monetary IS
    'Whether the account is retranslated at the closing rate each period (ADR 0055 decision 2): '
    'true only on an ASSET or LIABILITY, and only a foreign account is ever revalued. V54 '
    'backfilled true for every ASSET and LIABILITY, a default to review (a foreign fixed asset is '
    'an ASSET too). No default: the chart service fills it. Corrected through the audited amend '
    'path until the account''s first fx_revaluation_line exists, fixed after.';
COMMENT ON CONSTRAINT chk_gl_account_monetary_class ON gl_account IS
    'Equity stays at its historical rate and income and expense accounts are functional-only, so '
    'only an ASSET or LIABILITY can be monetary (V54, ADR 0055 decision 2).';
COMMENT ON COLUMN gl_account.designation IS
    'A role in the tenant''s chart that one account holds: FX_ROUNDING (V48) on the account a '
    'caller posts a cross-currency rounding residue to, and FX_REVALUATION (V54) on the one '
    'account a period-end revaluation books its net gain or loss to. NULL on every other '
    'account. Set on a DRAFT, approved with the account, fixed once ACTIVE; the designated '
    'account cannot be deactivated. Shared with #370''s RETAINED_EARNINGS, which widens '
    'chk_gl_account_designation.';
COMMENT ON CONSTRAINT chk_gl_account_designation ON gl_account IS
    'A closed set of designations, widened by a forward migration when one is added (V48: '
    'FX_ROUNDING; V54: FX_REVALUATION).';
COMMENT ON CONSTRAINT chk_gl_account_designation_fx_revaluation ON gl_account IS
    'The revaluation account is a profit-and-loss account only a revaluation posts to: an INCOME '
    'or EXPENSE, POSTABLE, non-control account that does NOT allow manual posting. A posting '
    'rule is stopped from naming it by GlAccountPostingPolicy, not by this flag. That it is in '
    'the functional currency is the application''s check (V54, ADR 0055 decision 4).';
COMMENT ON CONSTRAINT chk_journal_line_amount ON journal_line IS
    'A line''s amount is positive, or zero on a line whose account is foreign: a revaluation '
    'changes the functional value of a foreign balance and leaves its own-currency amount alone '
    '(V54, ADR 0055 decision 3). The database admits the zero; the posting engine admits it '
    'only on a REVALUATION journal and the REVERSAL of one. chk_journal_line_functional_amount '
    'still requires a positive functional amount.';
COMMENT ON CONSTRAINT chk_journal_entry_type ON journal_entry IS
    'STANDARD, MANUAL, REVERSAL and, since V54, REVALUATION (a period-end revaluation of foreign '
    'monetary balances, ADR 0055). #370''s CLOSING extends the same set.';
COMMENT ON CONSTRAINT chk_gl_account_daily_balance_account_currency_movement
    ON gl_account_daily_balance IS
    'A row moved in its own currency, or belongs to a foreign account, whose own-currency '
    'figures do not move on a day only a revaluation line touched it (V54, ADR 0055 decision 3). '
    'The functional movement CHECK still requires the row to have moved.';
COMMENT ON TABLE fx_revaluation_run IS
    'One period-end revaluation of foreign monetary balances (ADR 0055): which period and date, '
    'who ran it and how many positions it considered, adjusted and posted journals for. '
    'Append-only to the application role. Counts only: the amounts are on fx_revaluation_line, '
    'never in audit_event (#366). Issue #445.';
COMMENT ON TABLE fx_revaluation_line IS
    'One account and branch position a revaluation run considered, including one with a zero '
    'adjustment: its signed own-currency and functional balances as of the revaluation date, the '
    'closing rate and the exchange_rate row it came from, the target (the balance at the closing '
    'rate), the adjustment (target less the functional balance) and the journal it posted to. '
    'Append-only to the application role. The first line of an account fixes its is_monetary '
    'flag. Issue #445.';
COMMENT ON COLUMN fx_revaluation_line.foreign_balance IS
    'F: the signed closing balance in the account''s own currency as of the revaluation date, '
    'debit positive (ADR 0053).';
COMMENT ON COLUMN fx_revaluation_line.functional_balance IS
    'The signed functional balance as of the revaluation date, as the journal carries it before '
    'this run, debit positive.';
COMMENT ON COLUMN fx_revaluation_line.adjustment_functional IS
    'target_functional less functional_balance: positive debits the account, negative credits '
    'it. Zero when the carrying rate is already the closing rate, and then there is no journal.';

-- ---------------------------------------------------------------------------------------------
-- Post-conditions
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    col text;
    seeded BIGINT;
    paired BIGINT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute
                    WHERE attrelid = 'public.gl_account'::regclass
                      AND attname = 'is_monetary' AND attnotnull AND NOT attisdropped
                      AND atthasdef = FALSE) THEN
        RAISE EXCEPTION 'V54 post-condition: gl_account.is_monetary must be NOT NULL with no '
            'default';
    END IF;
    IF EXISTS (SELECT 1 FROM gl_account
                WHERE is_monetary <> (account_class IN ('ASSET', 'LIABILITY'))) THEN
        RAISE EXCEPTION 'V54 post-condition: a gl_account row was not backfilled';
    END IF;
    IF (SELECT count(*) FROM pg_catalog.pg_constraint
         WHERE contype = 'c' AND convalidated
           AND conrelid IN ('public.gl_account'::regclass, 'public.journal_line'::regclass,
                            'public.journal_entry'::regclass,
                            'public.gl_account_daily_balance'::regclass)
           AND conname IN ('chk_gl_account_monetary_class', 'chk_gl_account_designation',
                           'chk_gl_account_designation_fx_revaluation',
                           'chk_journal_line_amount', 'chk_journal_entry_type',
                           'chk_gl_account_daily_balance_account_currency_movement')) <> 6 THEN
        RAISE EXCEPTION 'V54 post-condition: a V54 CHECK is missing or not validated';
    END IF;
    IF pg_catalog.pg_get_constraintdef(
           (SELECT oid FROM pg_catalog.pg_constraint
             WHERE conrelid = 'public.journal_line'::regclass
               AND conname = 'chk_journal_line_amount')) NOT LIKE '%currency_code%' THEN
        RAISE EXCEPTION 'V54 post-condition: chk_journal_line_amount was not relaxed';
    END IF;
    IF pg_catalog.pg_get_constraintdef(
           (SELECT oid FROM pg_catalog.pg_constraint
             WHERE conrelid = 'public.journal_entry'::regclass
               AND conname = 'chk_journal_entry_type')) NOT LIKE '%REVALUATION%' THEN
        RAISE EXCEPTION 'V54 post-condition: chk_journal_entry_type does not admit REVALUATION';
    END IF;

    IF NOT pg_catalog.has_table_privilege(app_role, 'public.fx_revaluation_run', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.fx_revaluation_run', 'INSERT')
        OR pg_catalog.has_table_privilege(app_role, 'public.fx_revaluation_run', 'UPDATE')
        OR pg_catalog.has_table_privilege(app_role, 'public.fx_revaluation_run', 'DELETE')
        OR pg_catalog.has_table_privilege(app_role, 'public.fx_revaluation_run', 'TRUNCATE')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.fx_revaluation_line', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.fx_revaluation_line', 'INSERT')
        OR pg_catalog.has_table_privilege(app_role, 'public.fx_revaluation_line', 'UPDATE')
        OR pg_catalog.has_table_privilege(app_role, 'public.fx_revaluation_line', 'DELETE')
        OR pg_catalog.has_table_privilege(app_role, 'public.fx_revaluation_line', 'TRUNCATE')
    THEN
        RAISE EXCEPTION 'V54 post-condition: % must hold SELECT and INSERT and nothing else on '
            'the two revaluation tables', app_role;
    END IF;
    FOREACH col IN ARRAY ARRAY['closing_rate', 'adjustment_functional', 'journal_entry_id'] LOOP
        IF pg_catalog.has_column_privilege(app_role, 'public.fx_revaluation_line', col,
                'UPDATE') THEN
            RAISE EXCEPTION 'V54 post-condition: % may update fx_revaluation_line.%',
                app_role, col;
        END IF;
    END LOOP;

    SELECT COUNT(*) INTO seeded
    FROM permission
    WHERE permission_code LIKE 'fx\_revaluation.%' AND module_code = 'accounting'
      AND status = 'ACTIVE' AND grant_scope = 'TENANT';
    IF seeded <> 2 THEN
        RAISE EXCEPTION 'Expected two fx_revaluation permissions but found %', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM permission_view_requirement r
    JOIN permission m ON m.id = r.permission_id
    JOIN permission v ON v.id = r.required_view_permission_id
    WHERE m.permission_code = 'fx_revaluation.run'
      AND v.permission_code IN ('fx_revaluation.view', 'gl_account.view', 'journal.view');
    IF paired <> 3 THEN
        RAISE EXCEPTION 'Expected fx_revaluation.run to require three views but found %', paired;
    END IF;

    SELECT COUNT(*) INTO missing
    FROM permission p
    WHERE p.permission_code LIKE 'fx\_revaluation.%'
      AND NOT EXISTS (
          SELECT 1 FROM role_permission rp
          WHERE rp.role_id = '50000000-0000-0000-0000-000000000001' AND rp.permission_id = p.id
      );
    IF missing > 0 THEN
        RAISE EXCEPTION 'PLATFORM_SUPER_ADMIN lacks % fx_revaluation permission(s)', missing;
    END IF;

    SELECT COUNT(*) INTO missing
    FROM role r
    CROSS JOIN permission p
    WHERE r.system_role
      AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
      AND (
          r.role_code IN ('TENANT_ADMIN', 'ACCOUNTING_APPROVER')
          OR (r.role_code = 'local-admin'
              AND r.organisation_id = '22222222-2222-2222-2222-222222222222')
      )
      AND p.permission_code LIKE 'fx\_revaluation.%'
      AND NOT EXISTS (
          SELECT 1 FROM role_permission rp WHERE rp.role_id = r.id AND rp.permission_id = p.id
      );
    IF missing > 0 THEN
        RAISE EXCEPTION '% seeded administrator or approver grant(s) of an fx_revaluation code '
            'are missing', missing;
    END IF;

    -- The point of the narrow grant: no other seeded role holds either code.
    SELECT COUNT(*) INTO widened
    FROM role_permission rp
    JOIN role r ON r.id = rp.role_id
    JOIN permission p ON p.id = rp.permission_id
    WHERE p.permission_code LIKE 'fx\_revaluation.%'
      AND r.system_role
      AND r.role_code NOT IN ('TENANT_ADMIN', 'local-admin', 'PLATFORM_SUPER_ADMIN',
                              'ACCOUNTING_APPROVER');
    IF widened > 0 THEN
        RAISE EXCEPTION '% other seeded role(s) hold an fx_revaluation code', widened;
    END IF;
END $$;
