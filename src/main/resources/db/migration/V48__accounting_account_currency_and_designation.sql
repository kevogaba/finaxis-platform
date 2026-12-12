-- Issue #122: a GL account holds one currency, and one journal may hold several.
--
-- Transcribed from docs/database/accounting-erd.md ("Per-account currency and declared rates (V48,
-- #122)") and docs/adr/0050-per-account-currency-and-declared-exchange-rates.md, decisions 1, 6, 7
-- and 8, which are the design authority. If this file and those documents disagree, this file is
-- wrong. Correct the migration to match them (forward-only, in a later version) rather than
-- quietly diverging.
--
-- ---------------------------------------------------------------------------------------------
-- What this closes
-- ---------------------------------------------------------------------------------------------
--
-- gl_account had no currency, so nothing said which currency an account's balance is in, and V40's
-- agreement key tied every journal_line to its header's transaction currency, so a transfer from a
-- USD account to a KES account could not be one journal. This migration:
--
--   1. gives gl_account a NOT NULL currency_code, backfilled from its organisation's
--      base_currency_code, with uq_gl_account_currency_key as the target of
--      fk_journal_line_account_currency, which REPLACES V7's fk_journal_line_account. The
--      foreign key does two jobs with no trigger: a line's currency is its account's, and an
--      UPDATE of a referenced account's currency fails with 23503 (the freeze, ADR 0050
--      decision 1);
--   2. adds gl_account.designation, a closed set holding FX_ROUNDING (decision 6), with its shape
--      CHECK and uq_gl_account_designation, one account per designation per tenant, freed by a
--      cancelled draft (the V11 and V45 precedents);
--   3. rebuilds V40's agreement key WITHOUT currency_code, keeping both names (decision 7): a line
--      still agrees with its header on period, posting date, branch and FUNCTIONAL currency;
--      chk_journal_line_same_currency_identity is unchanged;
--   4. adds manual_journal_line's conversion pair, exchange_rate and functional_amount, both or
--      neither, backfilled with 1 and amount on the lines in their organisation's functional
--      currency (decision 8).
--
-- ---------------------------------------------------------------------------------------------
-- What this does NOT close
-- ---------------------------------------------------------------------------------------------
--
-- No posting can be in a foreign currency yet: the engine still refuses a leg outside the
-- functional currency (accounting.currency_not_supported) and writes exchange_rate = 1. Declared
-- rates, the functional balance check, the FX-rounding line's bounds, the header and request
-- currency rule, the manual-journal service checks, reversal and the fingerprint are the third
-- pull request of ADR 0050. That a control account, an INCOME or EXPENSE account and the
-- FX_ROUNDING account are in the functional currency is the application's rule
-- (ChartOfAccountsService, through GlAccountCurrencyPolicy): no CHECK can read
-- organisation.base_currency_code. That a
-- journal_entry's currency_code is the currency every line shares, or the functional currency when
-- they are mixed, is the engine's verification read and the header-versus-lines proof: the
-- database cannot compare it across rows. manual_journal_line keeps its two-column account key on
-- purpose: a draft naming an account must not freeze the account's currency.
--
-- ---------------------------------------------------------------------------------------------
-- Design
-- ---------------------------------------------------------------------------------------------
--
-- No trigger, no new table, no grant. Columns, CHECKs, a unique key, two foreign keys and a
-- partial unique index, all declarative (docs/adr/0024-journal-line-append-guard-and-trigger-
-- policy.md does not apply). New columns inherit the table-level privileges V42 gave the
-- application role, which are unchanged (ApplicationRolePrivilegesTests).
--
-- currency_code has no column default, because a default cannot read another table: the backfill
-- reads the organisation, and ChartOfAccountsService.create fills an omitted currency with the
-- tenant's functional currency.
--
-- fk_journal_line_account (V7) is DROPPED and replaced, not kept beside the new key, for V40's
-- reason: the new key already names the same tenant and the same account, and two foreign keys
-- between the same two tables would make every line pay two lookups for one fact.
--
-- The rebuilt agreement key keeps V40's names, so a violation is reported under the name it has
-- always had. Both foreign keys are NOT DEFERRABLE, so they are checked per row, before the V13
-- append guard and the V46 commit-time balance trigger.
--
-- ---------------------------------------------------------------------------------------------
-- How it runs
-- ---------------------------------------------------------------------------------------------
--
-- Transactional, one file applied once. Adding the nullable column and the CHECKs takes ACCESS
-- EXCLUSIVE on gl_account, a small configuration table; the foreign keys take SHARE ROW EXCLUSIVE
-- on journal_line and journal_entry and validate every line, which is meant for the small ledger
-- of the greenfield (ADR 0050's consequence: safe before the first production tenant, costly
-- after). SET LOCAL lock_timeout bounds each lock wait to five seconds (the V29 precedent): a lock
-- not granted in time fails the ALTER with SQLSTATE 55P03, the transaction rolls back, this file
-- included, and the operator retries the deploy.
--
-- Not idempotent, deliberately (the V40 and V43 precedents). ADD COLUMN and ADD CONSTRAINT carry
-- no IF NOT EXISTS: a pre-existing column of either name fails the pre-condition, and the
-- post-condition block at the end is what fails loudly if a hand-run left the shape wrong.
--
-- The ledger is proven before it is constrained. Every line today is in the functional currency,
-- so none can disagree with its account's backfilled currency; a DO block first counts the lines
-- that would, and raises naming the count and the first one. It REFUSES rather than repairs, as
-- V40 does: which side of a disagreement is wrong is an accounting decision.
--
-- Rolling deploy. An instance older than this change creates a GL account without currency_code,
-- which fails with SQLSTATE 23502 (not_null_violation, a 500) until it is replaced. Chart creation
-- is a rare administrator act, so the window is accepted rather than covered by a default that
-- would have to be dropped a release later. Its postings and manual-journal drafts are unaffected:
-- every line it writes is in the functional currency, which is every account's backfilled
-- currency, and it leaves the manual-journal conversion pair NULL, which the pair CHECK admits.

SET LOCAL lock_timeout = '5s';

-- ---------------------------------------------------------------------------------------------
-- Pre-conditions: the expected starting shape, and a ledger the new keys accept
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    foreign_lines BIGINT;
    first_foreign_line UUID;
BEGIN
    IF to_regclass('public.gl_account') IS NULL
       OR to_regclass('public.journal_entry') IS NULL
       OR to_regclass('public.journal_line') IS NULL
       OR to_regclass('public.manual_journal_line') IS NULL THEN
        RAISE EXCEPTION 'V48 expects gl_account (V6), journal_entry and journal_line (V7) and '
                        'manual_journal_line (V10) to exist';
    END IF;
    IF EXISTS (SELECT 1 FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'gl_account'
                  AND column_name IN ('currency_code', 'designation')) THEN
        RAISE EXCEPTION 'V48 refused: gl_account already has a currency_code or designation '
                        'column; this migration creates both';
    END IF;
    IF EXISTS (SELECT 1 FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'manual_journal_line'
                  AND column_name IN ('exchange_rate', 'functional_amount')) THEN
        RAISE EXCEPTION 'V48 refused: manual_journal_line already has an exchange_rate or '
                        'functional_amount column; this migration creates both';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conrelid = 'public.journal_line'::regclass
                      AND conname = 'fk_journal_line_account')
       OR NOT EXISTS (SELECT 1 FROM pg_constraint
                       WHERE conrelid = 'public.journal_line'::regclass
                         AND conname = 'fk_journal_line_entry_agreement')
       OR NOT EXISTS (SELECT 1 FROM pg_constraint
                       WHERE conrelid = 'public.journal_entry'::regclass
                         AND conname = 'uq_journal_entry_line_agreement') THEN
        RAISE EXCEPTION 'V48 expects V7''s fk_journal_line_account and V40''s agreement key '
                        '(fk_journal_line_entry_agreement, uq_journal_entry_line_agreement)';
    END IF;

    SELECT count(*), (array_agg(line.id ORDER BY line.id))[1]
      INTO foreign_lines, first_foreign_line
    FROM journal_line line
    JOIN organisation org ON org.id = line.organisation_id
    WHERE line.currency_code <> org.base_currency_code;
    IF foreign_lines > 0 THEN
        RAISE EXCEPTION
            'V48 refused: % journal_line row(s) are in a currency other than their '
            'organisation''s base currency, which every account is backfilled with, so '
            'fk_journal_line_account_currency cannot hold (first journal_line: %). Repairing a '
            'journal is an accounting decision (a correcting reversal), not a migration''s; see '
            'docs/database/accounting-erd.md, "Per-account currency and declared rates".',
            foreign_lines, first_foreign_line
            USING ERRCODE = 'check_violation';
    END IF;
END
$$;

-- ---------------------------------------------------------------------------------------------
-- 1. gl_account.currency_code, backfilled, and the key the journal line references
-- ---------------------------------------------------------------------------------------------

ALTER TABLE gl_account ADD COLUMN currency_code CHAR(3);

-- Writes only currency_code: not updated_at, updated_by or row_version, because no person changed
-- the account.
UPDATE gl_account account
SET currency_code = org.base_currency_code
FROM organisation org
WHERE org.id = account.organisation_id;

ALTER TABLE gl_account
    ALTER COLUMN currency_code SET NOT NULL,
    ADD CONSTRAINT chk_gl_account_currency CHECK (currency_code ~ '^[A-Z]{3}$'),
    ADD CONSTRAINT uq_gl_account_currency_key UNIQUE (organisation_id, id, currency_code);

ALTER TABLE journal_line
    DROP CONSTRAINT fk_journal_line_account,
    ADD CONSTRAINT fk_journal_line_account_currency
        FOREIGN KEY (organisation_id, gl_account_id, currency_code)
        REFERENCES gl_account (organisation_id, id, currency_code);

-- ---------------------------------------------------------------------------------------------
-- 2. gl_account.designation, its closed set, its shape and one per tenant
-- ---------------------------------------------------------------------------------------------

ALTER TABLE gl_account
    ADD COLUMN designation TEXT,
    ADD CONSTRAINT chk_gl_account_designation CHECK (designation IN ('FX_ROUNDING')),
    ADD CONSTRAINT chk_gl_account_designation_fx_rounding
        CHECK (
            designation IS DISTINCT FROM 'FX_ROUNDING'
            OR (
                account_class IN ('INCOME', 'EXPENSE')
                AND account_usage = 'POSTABLE'
                AND NOT is_control_account
                AND manual_posting_allowed
            )
        );

CREATE UNIQUE INDEX uq_gl_account_designation
    ON gl_account (organisation_id, designation)
    WHERE designation IS NOT NULL AND status <> 'CANCELLED';

-- ---------------------------------------------------------------------------------------------
-- 3. The agreement key, rebuilt without currency_code
-- ---------------------------------------------------------------------------------------------

ALTER TABLE journal_line DROP CONSTRAINT fk_journal_line_entry_agreement;

ALTER TABLE journal_entry
    DROP CONSTRAINT uq_journal_entry_line_agreement,
    ADD CONSTRAINT uq_journal_entry_line_agreement UNIQUE (
        organisation_id, id, fiscal_period_id, posting_date, functional_currency_code, branch_key
    );

ALTER TABLE journal_line
    ADD CONSTRAINT fk_journal_line_entry_agreement
        FOREIGN KEY (
            organisation_id, journal_entry_id, fiscal_period_id, posting_date,
            functional_currency_code, branch_key
        )
        REFERENCES journal_entry (
            organisation_id, id, fiscal_period_id, posting_date, functional_currency_code,
            branch_key
        );

-- ---------------------------------------------------------------------------------------------
-- 4. manual_journal_line's conversion pair, backfilled on functional-currency lines
-- ---------------------------------------------------------------------------------------------

ALTER TABLE manual_journal_line
    ADD COLUMN exchange_rate NUMERIC(20, 10),
    ADD COLUMN functional_amount NUMERIC(23, 6),
    ADD CONSTRAINT chk_manual_journal_line_conversion_pair
        CHECK ((exchange_rate IS NULL) = (functional_amount IS NULL)),
    ADD CONSTRAINT chk_manual_journal_line_exchange_rate CHECK (exchange_rate > 0),
    ADD CONSTRAINT chk_manual_journal_line_functional_amount CHECK (functional_amount > 0);

-- Writes only the two new columns: not updated_at, updated_by or row_version, so a draft's
-- optimistic version is not moved under its author. A line in any other currency stays NULL and
-- must be completed before submission (ADR 0050 decision 8).
UPDATE manual_journal_line line
SET exchange_rate = 1,
    functional_amount = line.amount
FROM organisation org
WHERE org.id = line.organisation_id
  AND line.currency_code = org.base_currency_code;

-- ---------------------------------------------------------------------------------------------
-- Comments
-- ---------------------------------------------------------------------------------------------

COMMENT ON COLUMN gl_account.currency_code IS
    'The one ISO 4217 currency the account holds (V48, #122). Backfilled from '
    'organisation.base_currency_code; no default, so the chart service fills an omitted currency '
    'with the functional currency. Editable only while DRAFT (application rule), and refused by '
    'fk_journal_line_account_currency (23503) once a journal line references the account.';
COMMENT ON COLUMN gl_account.designation IS
    'A role in the tenant''s chart that one account holds: FX_ROUNDING on the account a caller '
    'posts a cross-currency rounding residue to (V48, #122, ADR 0050). NULL on every other '
    'account. Set on a DRAFT, approved with the account, fixed once ACTIVE; the designated account '
    'cannot be deactivated. Shared with #370''s RETAINED_EARNINGS, which widens '
    'chk_gl_account_designation.';
COMMENT ON CONSTRAINT chk_gl_account_currency ON gl_account IS
    'The schema''s currency convention; MoneyPolicy.requireSettlementCurrency validates the code '
    'itself (V48).';
COMMENT ON CONSTRAINT uq_gl_account_currency_key ON gl_account IS
    'Unique only because (organisation_id, id) already is. It exists to be the target of '
    'fk_journal_line_account_currency, so a line carries its account''s currency (V48).';
COMMENT ON CONSTRAINT chk_gl_account_designation ON gl_account IS
    'A closed set of designations, widened by a forward migration when one is added (V48: '
    'FX_ROUNDING).';
COMMENT ON CONSTRAINT chk_gl_account_designation_fx_rounding ON gl_account IS
    'A rounding residue is a profit-and-loss amount posted on a manual journal, so the '
    'FX_ROUNDING account is an INCOME or EXPENSE, POSTABLE, non-control account that allows '
    'manual posting. That it is in the functional currency is the application''s check: no CHECK '
    'can read the organisation (V48).';
COMMENT ON INDEX uq_gl_account_designation IS
    'One account per designation per tenant (the V11 precedent); a CANCELLED draft frees the '
    'designation (the V45 precedent) (V48).';
COMMENT ON CONSTRAINT fk_journal_line_account_currency ON journal_line IS
    'Replaces V7''s fk_journal_line_account. A line posts to an account of its own tenant AND in '
    'that account''s currency, and a referenced account''s currency cannot be updated (23503): '
    'the currency freeze, with no trigger (V48, #122).';
COMMENT ON CONSTRAINT uq_journal_entry_line_agreement ON journal_entry IS
    'Unique only because (organisation_id, id) already is. It exists to be the target of '
    'fk_journal_line_entry_agreement, so a line can be tied to its header''s period, posting '
    'date, functional currency and branch, and carries posting_date for a future partitioning '
    '(V40; rebuilt without currency_code by V48, so one journal may hold several transaction '
    'currencies).';
COMMENT ON CONSTRAINT fk_journal_line_entry_agreement ON journal_line IS
    'Replaces V7''s fk_journal_line_entry. A line belongs to a journal of its own tenant AND '
    'carries that journal''s fiscal period, posting date, functional currency and branch, so the '
    'columns it denormalises for the reporting reads cannot disagree with the header. Since V48 '
    'it does not include the transaction currency: one journal may hold lines in several '
    'currencies, each its account''s. Not deferrable: checked per row, before the V13 append '
    'guard. Says nothing about amounts, the line count or the period''s dates (V40, V48).';
COMMENT ON TABLE journal_line IS
    'One debit or credit against one GL account. Append-only under a hard no-update rule. It '
    'denormalises branch_id, fiscal_period_id, posting_date and functional_currency_code from its '
    'header so reads need no join, and fk_journal_line_entry_agreement holds the copies equal to '
    'the header''s (V40), so they cannot disagree at insert or drift by an UPDATE of either side. '
    'Its transaction currency_code is its account''s, held by fk_journal_line_account_currency '
    '(V48), and may differ from the header''s and from the other lines''. It does not hold the '
    'lines to the header''s totals: that is V46''s commit-time check, the posting engine''s '
    'verification read and the operational proof queries.';
COMMENT ON COLUMN journal_line.currency_code IS
    'The line''s transaction currency: its account''s currency, which '
    'fk_journal_line_account_currency enforces (V48). Lines of one journal may differ.';
COMMENT ON COLUMN journal_line.exchange_rate IS
    'Functional units per one unit of the line''s currency: the rate the caller declared as '
    'functionalPerUnitRate (JSON functional_per_unit_rate), as stored. 1 only on a line in the '
    'functional currency, which chk_journal_line_same_currency_identity holds to par (V48, ADR '
    '0050 decision 3).';
COMMENT ON COLUMN journal_entry.currency_code IS
    'The transaction currency every line of the journal shares, or the functional currency when '
    'the lines are in several currencies (ADR 0050 decision 7). The engine''s verification read '
    'and the header-versus-lines proof check it; the database cannot compare it across rows (V48).';
COMMENT ON COLUMN posting_request.currency_code IS
    'The transaction currency every fact of the request shares, or the functional currency when '
    'they are mixed or when the request carries no facts (a manual journal, a reversal); the '
    'journal it produces follows the same rule (ADR 0050 decision 7, V48).';
COMMENT ON COLUMN manual_journal_line.exchange_rate IS
    'The declared functional-per-unit rate: functional units per one unit of the line''s currency, '
    '1 on a functional-currency line. NULL together with functional_amount on a foreign line not '
    'yet completed, which cannot be submitted (V48, ADR 0050 decision 8).';
COMMENT ON COLUMN manual_journal_line.functional_amount IS
    'The declared functional amount; equals amount on a functional-currency line. NULL together '
    'with exchange_rate on a foreign line not yet completed (V48).';
COMMENT ON CONSTRAINT chk_manual_journal_line_conversion_pair ON manual_journal_line IS
    'Both declarations or neither: a rate without a functional amount, or the reverse, is half a '
    'conversion (V48).';

-- ---------------------------------------------------------------------------------------------
-- Post-conditions: the finished shape
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    unbacked BIGINT;
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_attribute
                    WHERE attrelid = 'public.gl_account'::regclass
                      AND attname = 'currency_code' AND attnotnull AND NOT attisdropped
                      AND atthasdef = FALSE) THEN
        RAISE EXCEPTION 'V48 post-condition: gl_account.currency_code must be NOT NULL with no '
                        'default';
    END IF;
    IF EXISTS (SELECT 1 FROM gl_account WHERE currency_code IS NULL) THEN
        RAISE EXCEPTION 'V48 post-condition: a gl_account row has no currency';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_constraint
                WHERE conrelid = 'public.journal_line'::regclass
                  AND conname = 'fk_journal_line_account') THEN
        RAISE EXCEPTION 'V48 post-condition: fk_journal_line_account should have been replaced';
    END IF;
    IF (SELECT count(*) FROM pg_constraint
         WHERE conrelid = 'public.journal_line'::regclass
           AND conname IN ('fk_journal_line_account_currency', 'fk_journal_line_entry_agreement')
           AND contype = 'f' AND convalidated AND NOT condeferrable) <> 2 THEN
        RAISE EXCEPTION 'V48 post-condition: a journal_line foreign key is missing, not '
                        'validated or deferrable';
    END IF;
    IF (SELECT count(*) FROM pg_constraint
         WHERE conname IN ('chk_gl_account_currency', 'uq_gl_account_currency_key',
                           'chk_gl_account_designation', 'chk_gl_account_designation_fx_rounding')
           AND conrelid = 'public.gl_account'::regclass AND convalidated) <> 4
       OR (SELECT count(*) FROM pg_constraint
            WHERE conname IN ('chk_manual_journal_line_conversion_pair',
                              'chk_manual_journal_line_exchange_rate',
                              'chk_manual_journal_line_functional_amount')
              AND conrelid = 'public.manual_journal_line'::regclass AND convalidated) <> 3
       OR NOT EXISTS (SELECT 1 FROM pg_constraint
                       WHERE conrelid = 'public.journal_entry'::regclass
                         AND conname = 'uq_journal_entry_line_agreement' AND contype = 'u') THEN
        RAISE EXCEPTION 'V48 post-condition: a V48 constraint is missing or not validated';
    END IF;
    -- The rebuilt key names six columns, none of them the transaction currency.
    IF EXISTS (
        SELECT 1
        FROM pg_constraint c
        WHERE c.conname IN ('uq_journal_entry_line_agreement', 'fk_journal_line_entry_agreement')
          AND (
              array_length(c.conkey, 1) <> 6
              OR EXISTS (
                  SELECT 1 FROM unnest(c.conkey) AS k(attnum)
                  JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = k.attnum
                  WHERE a.attname = 'currency_code'
              )
          )
    ) THEN
        RAISE EXCEPTION 'V48 post-condition: the agreement key must be the six columns without '
                        'currency_code';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_indexes
        WHERE schemaname = 'public' AND tablename = 'gl_account'
          AND indexname = 'uq_gl_account_designation'
          AND indexdef LIKE 'CREATE UNIQUE INDEX%'
          AND indexdef LIKE '%WHERE%designation IS NOT NULL%'
          AND indexdef LIKE '%status <> ''CANCELLED''%'
    ) THEN
        RAISE EXCEPTION 'V48 post-condition: uq_gl_account_designation must be a partial unique '
                        'index over the live designated accounts';
    END IF;
    SELECT count(*) INTO unbacked
    FROM manual_journal_line line
    JOIN organisation org ON org.id = line.organisation_id
    WHERE line.currency_code = org.base_currency_code
      AND (line.exchange_rate IS DISTINCT FROM 1
           OR line.functional_amount IS DISTINCT FROM line.amount);
    IF unbacked > 0 THEN
        RAISE EXCEPTION 'V48 post-condition: % functional-currency manual_journal_line row(s) '
                        'were not backfilled at par', unbacked;
    END IF;
END
$$;
