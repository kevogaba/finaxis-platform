-- V58: the year-end close (#370, ADR 0059; refreshes ADR 0049).
--
-- The final period's close, with ADR 0048's request and approval, IS the year-end close: no stored
-- year status, no table, no permission and no grant. What the schema needs is two things.
--   1. The RETAINED_EARNINGS designation (ADR 0059 decision 3): chk_gl_account_designation widened
--      (V48: FX_ROUNDING; V54: FX_REVALUATION; V57: FX_REALISED) and its shape,
--      chk_gl_account_designation_retained_earnings: an EQUITY, POSTABLE, non-contra, non-control
--      account. uq_gl_account_designation (V48) already holds one live account per designation per
--      tenant, and manual_posting_allowed stays free, because dividends and appropriations are
--      ordinary manual journals out of it. That the account is in the functional currency is the
--      chart service's check, because no CHECK reads the organisation.
--   2. The CLOSING entry type: chk_journal_entry_type widened to STANDARD, MANUAL, REVERSAL,
--      REVALUATION and CLOSING.
--
-- The ADR's second journal_entry CHECK, "a CLOSING journal has source_module = 'accounting'", is
-- NOT built: journal_entry has no source_module column (V7 keeps it on posting_request and
-- journal_line), so no declarative CHECK can read it. The rule is the engine's instead (a CLOSING
-- request whose source module is not 'accounting' is refused) and an architecture rule keeps one
-- caller (docs/database/accounting-erd.md, "#370").
--
-- How it runs. NON-TRANSACTIONAL (the V25-V28 convention, V58__....sql.conf holds
-- executeInTransaction=false), because journal_entry is a hot table: ADD CONSTRAINT takes ACCESS
-- EXCLUSIVE, which PostgreSQL holds until the transaction ends, so a VALIDATE in the same
-- transaction would scan the table under it (V40's "How it runs"). Each statement commits on its
-- own. The type CHECK is added NOT VALID (ACCESS EXCLUSIVE only for the catalogue change, under a
-- 5 s lock timeout) and then VALIDATEd (SHARE UPDATE EXCLUSIVE, which blocks neither reads nor
-- postings). Between the two, new rows are already checked. Every step is a single statement that
-- either applies whole or not at all, and a re-run repeats it harmlessly, so a migration that fails
-- part-way is re-run rather than repaired by hand. No trigger (ADR 0024 does not apply), no table,
-- no grant: the application role's privileges are unchanged.

SET lock_timeout = '5s';

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
                    WHERE conrelid = 'public.journal_entry'::regclass
                      AND conname = 'chk_journal_entry_type')
       OR NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
                       WHERE conrelid = 'public.gl_account'::regclass
                         AND conname = 'chk_gl_account_designation')
       OR NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
                       WHERE conrelid = 'public.gl_account'::regclass
                         AND conname = 'chk_gl_account_designation_fx_realised')
    THEN
        RAISE EXCEPTION 'V58 expects V7''s chk_journal_entry_type and V48''s and V57''s '
            'designation CHECKs to exist';
    END IF;
END $$;

-- 1. The designation. gl_account is a small configuration table, so its CHECKs are added
--    validated in the same statement (V45's precedent); no row can hold the new value yet.
ALTER TABLE public.gl_account
    DROP CONSTRAINT IF EXISTS chk_gl_account_designation,
    DROP CONSTRAINT IF EXISTS chk_gl_account_designation_retained_earnings,
    ADD CONSTRAINT chk_gl_account_designation
        CHECK (designation IN (
            'FX_ROUNDING', 'FX_REVALUATION', 'FX_REALISED', 'RETAINED_EARNINGS')),
    ADD CONSTRAINT chk_gl_account_designation_retained_earnings
        CHECK (
            designation IS DISTINCT FROM 'RETAINED_EARNINGS'
            OR (
                account_class = 'EQUITY'
                AND account_usage = 'POSTABLE'
                AND NOT is_contra_account
                AND NOT is_control_account
            )
        );

-- 2. The entry type, on the hot table: NOT VALID, then (a commit later) VALIDATE.
ALTER TABLE public.journal_entry
    DROP CONSTRAINT IF EXISTS chk_journal_entry_type,
    ADD CONSTRAINT chk_journal_entry_type
        CHECK (entry_type IN ('STANDARD', 'MANUAL', 'REVERSAL', 'REVALUATION', 'CLOSING'))
        NOT VALID;

ALTER TABLE public.journal_entry VALIDATE CONSTRAINT chk_journal_entry_type;

COMMENT ON CONSTRAINT chk_gl_account_designation ON public.gl_account IS
    'A closed set of designations, widened by a forward migration when one is added (V48: '
    'FX_ROUNDING; V54: FX_REVALUATION; V57: FX_REALISED; V58: RETAINED_EARNINGS).';
COMMENT ON CONSTRAINT chk_gl_account_designation_retained_earnings ON public.gl_account IS
    'The retained-earnings account a year-end close moves the year''s earnings into: an EQUITY, '
    'POSTABLE, non-contra, non-control account. It keeps manual_posting_allowed (dividends are '
    'manual journals out of it); that it is in the functional currency is the chart service''s '
    'check (V58, ADR 0059 decision 3).';
COMMENT ON CONSTRAINT chk_journal_entry_type ON public.journal_entry IS
    'STANDARD, MANUAL, REVERSAL, REVALUATION (V54) and, since V58, CLOSING (the year-end close, '
    'ADR 0059): one functional-currency journal per branch scope, written only by the final '
    'period''s close and never reversed.';

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
                    WHERE conrelid = 'public.journal_entry'::regclass
                      AND conname = 'chk_journal_entry_type'
                      AND convalidated
                      AND pg_catalog.pg_get_constraintdef(oid) LIKE '%CLOSING%')
       OR NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
                       WHERE conrelid = 'public.gl_account'::regclass
                         AND conname = 'chk_gl_account_designation_retained_earnings'
                         AND convalidated)
       OR NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
                       WHERE conrelid = 'public.gl_account'::regclass
                         AND conname = 'chk_gl_account_designation'
                         AND pg_catalog.pg_get_constraintdef(oid) LIKE '%RETAINED_EARNINGS%')
    THEN
        RAISE EXCEPTION 'V58 post-condition failed: the CLOSING entry type and the '
            'RETAINED_EARNINGS designation must both be in place and validated';
    END IF;
END $$;

RESET lock_timeout;
