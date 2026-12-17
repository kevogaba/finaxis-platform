-- Issue #489 (ADR 0058, decisions 5-7 and 11): the schema for the realised FX gain or loss of a
-- settlement.
--
-- Design authority: docs/adr/0058-realised-fx-gain-loss-at-settlement.md and
-- docs/database/accounting-erd.md ("Realised FX at settlement (V57, #489)"). If this file and those
-- disagree, correct this file forward rather than diverging. (The ADR's "V56" is this file: V56 is
-- the balance-watch migration, #449.)
--
-- ---------------------------------------------------------------------------------------------
-- What it adds
-- ---------------------------------------------------------------------------------------------
--
--   1. The FX_REALISED designation (decision 7): chk_gl_account_designation widened, and
--      chk_gl_account_designation_fx_realised, its shape: an INCOME or EXPENSE account that is
--      postable, not a control account and NOT manual_posting_allowed. uq_gl_account_designation
--      (V48) already holds one live account per designation per tenant. That it is in the
--      functional currency is the application's check (no CHECK reads the organisation).
--   2. journal_line.market_functional_amount (decision 5): NUMERIC(23, 6), NULL, set only on a line
--      the engine restated at the carrying value. functional_amount stays the amount that moved the
--      account's functional balance; this column keeps the market value beside it, so the realised
--      figure is market_functional_amount - functional_amount and no second realised column can
--      disagree. chk_journal_line_market_amount: null, or a foreign line with a positive amount, a
--      positive market amount within half a functional unit of amount x exchange_rate (a loose
--      bound: exactness at the minor unit is the engine's, because the digits live in a lookup).
--   3. manual_journal_line.settles_at_carrying and posting_rule_leg.settles_at_carrying
--      (decisions 5 and 6): BOOLEAN NOT NULL, backfilled FALSE, the caller's (or the rule author's)
--      statement that the line settles a foreign monetary balance. A rounding leg is never one
--      (chk_posting_rule_leg_settles_not_rounding).
--
-- ---------------------------------------------------------------------------------------------
-- What it does NOT do
-- ---------------------------------------------------------------------------------------------
--
-- No permission (a settlement posts under the permissions that post it today and the account is an
-- ordinary chart account, so there is no V23 step and no catalogue change), no table (so
-- ApplicationRolePrivilegesTests is unaffected: the application role's INSERT on journal_line
-- already covers the new column), no trigger (ADR 0024 does not apply), no data beyond the two
-- FALSE backfills.
--
-- ---------------------------------------------------------------------------------------------
-- How it runs
-- ---------------------------------------------------------------------------------------------
--
-- One transaction, applied once, not idempotent (V48, V50 and V54's precedent): ADD COLUMN carries
-- no IF NOT EXISTS, so a hand-run that left the shape wrong fails the pre-condition. SET LOCAL
-- lock_timeout bounds every lock wait to five seconds. ADD COLUMN ... NULL with no default on
-- journal_line is a metadata-only change, and its CHECK is added NOT VALID then validated (V54's
-- form; Flyway's transaction still holds the lock to commit, so a ledger large enough to matter
-- needs V50's caution about ACCESS EXCLUSIVE). The lock time is not measured here.

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'journal_line'
                  AND column_name = 'market_functional_amount') THEN
        RAISE EXCEPTION 'V57: journal_line already has a market_functional_amount column; this '
            'migration creates it';
    END IF;
    IF EXISTS (SELECT 1 FROM information_schema.columns
                WHERE table_schema = 'public'
                  AND table_name IN ('manual_journal_line', 'posting_rule_leg')
                  AND column_name = 'settles_at_carrying') THEN
        RAISE EXCEPTION 'V57: a settles_at_carrying column already exists; this migration '
            'creates both';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
                    WHERE conrelid = 'public.gl_account'::regclass
                      AND conname = 'chk_gl_account_designation')
       OR NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
                       WHERE conrelid = 'public.gl_account'::regclass
                         AND conname = 'chk_gl_account_designation_fx_revaluation')
    THEN
        RAISE EXCEPTION 'V57 expects V48''s chk_gl_account_designation and V54''s '
            'chk_gl_account_designation_fx_revaluation to exist';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name = 'posting_rule_leg'
                      AND column_name = 'is_rounding') THEN
        RAISE EXCEPTION 'V57 expects posting_rule_leg.is_rounding (V55)';
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 1. The FX_REALISED designation and its shape
-- ---------------------------------------------------------------------------------------------

ALTER TABLE public.gl_account
    DROP CONSTRAINT chk_gl_account_designation,
    ADD CONSTRAINT chk_gl_account_designation
        CHECK (designation IN ('FX_ROUNDING', 'FX_REVALUATION', 'FX_REALISED')),
    ADD CONSTRAINT chk_gl_account_designation_fx_realised
        CHECK (
            designation IS DISTINCT FROM 'FX_REALISED'
            OR (
                account_class IN ('INCOME', 'EXPENSE')
                AND account_usage = 'POSTABLE'
                AND NOT is_control_account
                AND NOT manual_posting_allowed
            )
        );

-- ---------------------------------------------------------------------------------------------
-- 2. The market value of a restated line
-- ---------------------------------------------------------------------------------------------

ALTER TABLE public.journal_line ADD COLUMN market_functional_amount NUMERIC(23, 6);

ALTER TABLE public.journal_line
    ADD CONSTRAINT chk_journal_line_market_amount
        CHECK (
            market_functional_amount IS NULL
            OR (
                currency_code <> functional_currency_code
                AND amount > 0
                AND market_functional_amount > 0
                AND abs(market_functional_amount - amount * exchange_rate)
                    <= 0.5 * entry_line_count
            )
        )
        NOT VALID;
ALTER TABLE public.journal_line VALIDATE CONSTRAINT chk_journal_line_market_amount;

-- ---------------------------------------------------------------------------------------------
-- 3. The settles-at-carrying flags
-- ---------------------------------------------------------------------------------------------

ALTER TABLE public.manual_journal_line ADD COLUMN settles_at_carrying BOOLEAN;
UPDATE public.manual_journal_line SET settles_at_carrying = FALSE;
ALTER TABLE public.manual_journal_line
    ALTER COLUMN settles_at_carrying SET NOT NULL,
    ALTER COLUMN settles_at_carrying SET DEFAULT FALSE;

ALTER TABLE public.posting_rule_leg ADD COLUMN settles_at_carrying BOOLEAN;
UPDATE public.posting_rule_leg SET settles_at_carrying = FALSE;
ALTER TABLE public.posting_rule_leg
    ALTER COLUMN settles_at_carrying SET NOT NULL,
    ALTER COLUMN settles_at_carrying SET DEFAULT FALSE,
    ADD CONSTRAINT chk_posting_rule_leg_settles_not_rounding
        CHECK (NOT (settles_at_carrying AND is_rounding));

-- ---------------------------------------------------------------------------------------------
-- 4. Comments
-- ---------------------------------------------------------------------------------------------

COMMENT ON COLUMN public.gl_account.designation IS
    'A role in the tenant''s chart that one account holds: FX_ROUNDING (V48) on the account a '
    'caller posts a cross-currency rounding residue to, FX_REVALUATION (V54) on the one account a '
    'period-end revaluation books its net gain or loss to, and FX_REALISED (V57) on the one '
    'account the engine books a settlement''s realised gain or loss to. NULL on every other '
    'account. Set on a DRAFT, approved with the account, fixed once ACTIVE; the designated '
    'account cannot be deactivated. Shared with #370''s RETAINED_EARNINGS, which widens '
    'chk_gl_account_designation.';
COMMENT ON CONSTRAINT chk_gl_account_designation ON public.gl_account IS
    'A closed set of designations, widened by a forward migration when one is added (V48: '
    'FX_ROUNDING; V54: FX_REVALUATION; V57: FX_REALISED).';
COMMENT ON CONSTRAINT chk_gl_account_designation_fx_realised ON public.gl_account IS
    'The realised-FX account is a profit-and-loss account only the engine''s derived line, the '
    'reversal of one and a year-end close post to: an INCOME or EXPENSE, POSTABLE, non-control '
    'account that does NOT allow manual posting. A posting rule is stopped from naming it by '
    'GlAccountPostingPolicy, not by this flag. That it is in the functional currency is the '
    'application''s check (V57, ADR 0058 decision 7).';
COMMENT ON COLUMN public.journal_line.market_functional_amount IS
    'On a foreign line the engine restated at the carrying value (V57, ADR 0058): the line''s '
    'amount at the market rate the caller declared, rounded at the functional minor unit. '
    'functional_amount on the same line is the carried value that moved the account''s functional '
    'balance, and the realised gain or loss is the difference of the two. NULL on every other '
    'line, and on the mirror a reversal writes.';
COMMENT ON CONSTRAINT chk_journal_line_market_amount ON public.journal_line IS
    'A market amount is on a foreign line with a positive amount, positive, and within half a '
    'functional unit of amount x exchange_rate. A loose bound: exactness at the minor unit is the '
    'engine''s (V57, ADR 0058 decision 5).';
COMMENT ON COLUMN public.manual_journal_line.settles_at_carrying IS
    'The maker''s statement that this line settles a foreign monetary balance, so the engine '
    'restates it at the carrying value at posting and derives the realised line (V57, ADR 0058). '
    'FALSE is a line exactly as it was before V57.';
COMMENT ON COLUMN public.posting_rule_leg.settles_at_carrying IS
    'Rule configuration: the leg settles a foreign monetary balance and is restated at the '
    'carrying value at posting (V57, ADR 0058 decision 6). Read when the legs are resolved, so it '
    'is not part of the request fingerprint. Never a rounding leg.';

-- ---------------------------------------------------------------------------------------------
-- 5. Post-conditions
-- ---------------------------------------------------------------------------------------------

DO $$
BEGIN
    IF (SELECT count(*) FROM information_schema.columns
         WHERE table_schema = 'public'
           AND ((table_name = 'manual_journal_line' AND column_name = 'settles_at_carrying')
             OR (table_name = 'posting_rule_leg' AND column_name = 'settles_at_carrying'))
           AND is_nullable = 'NO') <> 2 THEN
        RAISE EXCEPTION 'V57 post-condition: both settles_at_carrying columns must be NOT NULL';
    END IF;
    IF EXISTS (SELECT 1 FROM public.manual_journal_line WHERE settles_at_carrying)
       OR EXISTS (SELECT 1 FROM public.posting_rule_leg WHERE settles_at_carrying) THEN
        RAISE EXCEPTION 'V57 post-condition: a settles_at_carrying flag was not backfilled FALSE';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name = 'journal_line'
                      AND column_name = 'market_functional_amount' AND is_nullable = 'YES') THEN
        RAISE EXCEPTION 'V57 post-condition: journal_line.market_functional_amount must be '
            'nullable';
    END IF;
    IF (SELECT count(*) FROM pg_catalog.pg_constraint
         WHERE contype = 'c' AND convalidated
           AND conrelid IN ('public.gl_account'::regclass, 'public.journal_line'::regclass,
                            'public.posting_rule_leg'::regclass)
           AND conname IN ('chk_gl_account_designation', 'chk_gl_account_designation_fx_realised',
                           'chk_journal_line_market_amount',
                           'chk_posting_rule_leg_settles_not_rounding')) <> 4 THEN
        RAISE EXCEPTION 'V57 post-condition: a V57 CHECK is missing or not validated';
    END IF;
    IF pg_catalog.pg_get_constraintdef(
           (SELECT oid FROM pg_catalog.pg_constraint
             WHERE conrelid = 'public.gl_account'::regclass
               AND conname = 'chk_gl_account_designation')) NOT LIKE '%FX_REALISED%' THEN
        RAISE EXCEPTION 'V57 post-condition: chk_gl_account_designation does not admit '
            'FX_REALISED';
    END IF;
END $$;
