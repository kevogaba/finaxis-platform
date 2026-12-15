-- Issue #446: a control account may be in a foreign currency, and a tenant may hold one control
-- account per subsidiary-ledger class AND currency.
--
-- Transcribed from docs/database/accounting-erd.md ("Proposed for issues #444-#447") and ADR 0056,
-- the design authority. If this file and those documents disagree, this file is wrong: correct the
-- migration forward rather than quietly diverging.
--
-- WHY THE KEY WIDENS. V11 made the class unique per tenant because SubledgerProofQuery names a
-- class and no account, so a second control account of the class would be compared against an
-- aggregate that is not its own. Since V48 the query also names the CURRENCY the aggregate is
-- denominated in, so the pair (class, currency) is what identifies the position being proven. A
-- tenant with a KES loan book and a USD loan book has two control accounts of the class LOAN_PRINCIPAL,
-- each proven against the aggregate in its own currency. V11's reason holds one level down: exactly
-- one account must answer for each pair.
--
-- WHAT IT CHANGES. uq_gl_account_control_kind keeps its name and is rebuilt over
-- (organisation_id, control_subledger_kind, currency_code) WHERE is_control_account, as V40/V48/V50
-- rebuilt a key under its old name. Nothing else changes: every existing control account is in the
-- functional currency (the rule this migration's code change lifts), so no existing row can violate
-- the wider key. gl_account is a small configuration table, so the rebuild runs in this transaction
-- under a bounded lock wait (V45's precedent); no data, no table, no trigger, no grant.
--
-- WHAT IT RESTATES. control_account_reconciliation_run.currency_code has always been a shape-checked
-- CHAR(3), so a run can already record a foreign currency; only its description said "functional".
-- The comments below say what the column now is: the currency proven, which the three amounts share.
-- (V16 restated a column comment alone in the same way.)
--
-- Not idempotent, on purpose (V43, V47 and V49's precedent): the precondition expects V11's index.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    old_definition TEXT;
    duplicate_pairs BIGINT;
BEGIN
    SELECT indexdef INTO old_definition
    FROM pg_catalog.pg_indexes
    WHERE schemaname = 'public' AND indexname = 'uq_gl_account_control_kind';
    IF old_definition IS NULL THEN
        RAISE EXCEPTION 'Expected V11''s uq_gl_account_control_kind to exist';
    END IF;
    IF old_definition NOT LIKE '%(organisation_id, control_subledger_kind)%' THEN
        RAISE EXCEPTION 'uq_gl_account_control_kind is not V11''s two-column key: %', old_definition;
    END IF;
    SELECT count(*) INTO duplicate_pairs
    FROM (
        SELECT organisation_id, control_subledger_kind, currency_code
        FROM public.gl_account
        WHERE is_control_account
        GROUP BY organisation_id, control_subledger_kind, currency_code
        HAVING count(*) > 1
    ) AS pairs;
    IF duplicate_pairs <> 0 THEN
        RAISE EXCEPTION '% (organisation, class, currency) group(s) hold more than one control account',
            duplicate_pairs;
    END IF;
END $$;

DROP INDEX public.uq_gl_account_control_kind;

CREATE UNIQUE INDEX uq_gl_account_control_kind
    ON public.gl_account (organisation_id, control_subledger_kind, currency_code)
    WHERE is_control_account;

COMMENT ON INDEX public.uq_gl_account_control_kind IS
    'One control account per subsidiary-ledger class AND currency per tenant, and the lookup for '
    '"the control account of this tenant for this class in this currency". Unique because '
    'SubledgerProofProvider answers for a class in one currency rather than for an account: a second '
    'control account of the same pair would be compared against an aggregate that is not its own '
    '(INV-14). A foreign-currency control account is proven in its own currency (ADR 0056).';

COMMENT ON COLUMN public.control_account_reconciliation_run.currency_code IS
    'The currency proven: the control account''s own currency, which gl_balance, subledger_balance, '
    'difference and tolerance are all in. The functional currency for a functional control account.';
COMMENT ON COLUMN public.control_account_reconciliation_run.gl_balance IS
    'Signed balance from journal_line as of as_of_date, in currency_code (the account''s own '
    'currency): debits positive, credits negative, so a liability control account carries a negative '
    'balance here. For a functional account this is the functional balance, as it always was.';

DO $$
DECLARE
    new_definition TEXT;
BEGIN
    SELECT indexdef INTO new_definition
    FROM pg_catalog.pg_indexes
    WHERE schemaname = 'public' AND indexname = 'uq_gl_account_control_kind';
    IF new_definition IS NULL
       OR new_definition NOT LIKE 'CREATE UNIQUE INDEX%'
       OR new_definition NOT LIKE '%(organisation_id, control_subledger_kind, currency_code)%'
       OR new_definition NOT LIKE '%WHERE is_control_account%' THEN
        RAISE EXCEPTION 'uq_gl_account_control_kind was not rebuilt over class and currency: %',
            new_definition;
    END IF;
    IF NOT EXISTS (
        SELECT 1
        FROM pg_catalog.pg_description d
        JOIN pg_catalog.pg_attribute a ON a.attrelid = d.objoid AND a.attnum = d.objsubid
        WHERE d.objoid = 'public.control_account_reconciliation_run'::regclass
          AND a.attname = 'currency_code'
          AND d.description LIKE 'The currency proven%'
    ) THEN
        RAISE EXCEPTION 'The reconciliation run currency_code comment was not restated';
    END IF;
END $$;
