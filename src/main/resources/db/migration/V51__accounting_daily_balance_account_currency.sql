-- Issue #443: the daily-balance projection carries each account's balance in its own currency.
--
-- Transcribed from docs/database/accounting-erd.md ("Own-currency balances", the design authority)
-- and decided in docs/adr/0053-balances-in-each-accounts-own-currency.md, which amends ADR 0027's
-- "keyed by functional currency" by adding a second set of amounts to the same key.
--
-- Since V48 an account holds exactly one currency and a journal line is in its account's currency
-- (fk_journal_line_account_currency), yet every figure the projection holds is functional. This
-- migration adds six columns beside the functional ones, mirrored with _account_currency where they
-- say _functional:
--
--   account_currency_code             the account's own currency (gl_account.currency_code)
--   opening_signed_account_currency   the key's closing own-currency balance on its previous row
--   debit_account_currency            sum of amount over the day's DEBIT lines
--   credit_account_currency           sum of amount over the day's CREDIT lines
--   movement_signed_account_currency  generated: debit - credit
--   closing_signed_account_currency   generated: opening + debit - credit
--
-- currency_code keeps its meaning (the functional currency) and its place in
-- uq_gl_account_daily_balance_key. The key gains no column: account_currency_code is functionally
-- dependent on gl_account_id.
--
-- A functional-currency account stores the columns too, EQUAL to its functional figures, and the
-- equality is a CHECK rather than a convention (chk_gl_account_daily_balance_same_currency_identity,
-- the projection's mirror of V40's chk_journal_line_same_currency_identity). NULL own-currency
-- columns for it would put a branch on the account's currency into every reader.
--
-- No trigger, no new index (the key is unchanged and every read of the new columns reads a row it
-- already reads), no new table. The application role's table-level grants cover the added columns
-- and a generated column cannot be written by anyone, so privileges are unchanged (asserted below).
--
-- ---------------------------------------------------------------------------------------------
-- Cost, lock and refusal
-- ---------------------------------------------------------------------------------------------
--
-- ADD COLUMN ... GENERATED ALWAYS AS ... STORED rewrites the table under ACCESS EXCLUSIVE and the
-- backfill writes every row, as V40 and V48 do; lock_timeout is 5 s. The table is a projection and
-- not on the posting path, so while this runs reports, reconciliation runs, as-of reads and the
-- build wait and postings do not. It is meant for a small projection, which is why it should land
-- before the first production tenant; if it does not, the table must be migrated with nullable
-- columns, a batched backfill and NOT VALID checks instead (ADR 0053 decision 7).
--
-- The migration REFUSES, naming the account, branch and date, a foreign-currency account's row
-- that already disagrees with the journal on its line_count, its functional debit or credit, or its
-- functional opening. Own-currency figures derived from the journal beside stale functional ones
-- would make a row right in one currency and wrong in the other. The remedy is the operator
-- rebuild of that account (reconciliation.run), then migrating again. A functional-currency
-- account's row is never refused: its own-currency figures are copies of its functional ones, so a
-- row that has drifted is wrong in both together and the proof and the rebuild treat them together.
--
-- The replacing foreign key takes SHARE ROW EXCLUSIVE on gl_account while it validates, which
-- blocks chart-of-accounts edits for that time, not postings (a posting only reads accounts).
--
-- Rolling deploy: an instance of the previous release inserts rows without the new columns, so its
-- build fails NOT NULL (23502) after this migration. The build is one transaction, so the
-- projection is left as it was, and JobRunr retries it on an instance of the new release.
--
-- One transaction, not idempotent (the V40 and V48 precedent).

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF to_regclass('public.gl_account_daily_balance') IS NULL
       OR to_regclass('public.gl_account') IS NULL
       OR to_regclass('public.journal_line') IS NULL THEN
        RAISE EXCEPTION 'V51 expects gl_account_daily_balance (V14), gl_account (V6) and '
                        'journal_line (V7) to exist';
    END IF;
END
$$;

-- Nothing writes the projection but the build, so holding the table closed from here makes the
-- refusal's read and the backfill's write one consistent snapshot of it.
LOCK TABLE gl_account_daily_balance IN ACCESS EXCLUSIVE MODE;

-- ---------------------------------------------------------------------------------------------
-- Pre-conditions
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    stray_total BIGINT;
    stray_account UUID;
    stray_code TEXT;
    stray_branch UUID;
    stray_date DATE;
BEGIN
    IF EXISTS (SELECT 1 FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'gl_account_daily_balance'
                  AND column_name IN ('account_currency_code', 'opening_signed_account_currency',
                                      'debit_account_currency', 'credit_account_currency',
                                      'movement_signed_account_currency',
                                      'closing_signed_account_currency')) THEN
        RAISE EXCEPTION 'V51 refused: gl_account_daily_balance already has an own-currency '
                        'column; this migration creates all six';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conrelid = 'public.gl_account_daily_balance'::regclass
                      AND conname = 'fk_gl_account_daily_balance_account')
       OR NOT EXISTS (SELECT 1 FROM pg_constraint
                       WHERE conrelid = 'public.gl_account'::regclass
                         AND conname = 'uq_gl_account_currency_key') THEN
        RAISE EXCEPTION 'V51 expects fk_gl_account_daily_balance_account (V14) and '
                        'uq_gl_account_currency_key (V48)';
    END IF;

    -- The projection's currency_code is the tenant's functional currency, which is what lets a row
    -- of an account in the functional currency copy its functional figures as its own.
    SELECT count(*) OVER (), d.gl_account_id, a.account_code, d.branch_id, d.posting_date
      INTO stray_total, stray_account, stray_code, stray_branch, stray_date
    FROM gl_account_daily_balance d
    JOIN organisation o ON o.id = d.organisation_id
    JOIN gl_account a ON a.organisation_id = d.organisation_id AND a.id = d.gl_account_id
    WHERE d.currency_code <> o.base_currency_code
    ORDER BY d.id
    LIMIT 1;

    IF FOUND THEN
        RAISE EXCEPTION
            'V51 refused: % gl_account_daily_balance row(s) are not in their organisation''s base '
            'currency; the first is account % (%), branch %, date %', stray_total, stray_account,
            stray_code, COALESCE(stray_branch::text, 'head office'), stray_date
        USING ERRCODE = 'check_violation',
              HINT = 'The projection holds the functional currency only. Rebuild the named '
                     'accounts with the operator rebuild (reconciliation.run), then migrate '
                     'again.';
    END IF;
END;
$$;

-- ---------------------------------------------------------------------------------------------
-- 1. The stored columns, nullable until filled
-- ---------------------------------------------------------------------------------------------

ALTER TABLE gl_account_daily_balance
    ADD COLUMN account_currency_code CHAR(3),
    ADD COLUMN opening_signed_account_currency NUMERIC(23, 6),
    ADD COLUMN debit_account_currency NUMERIC(23, 6),
    ADD COLUMN credit_account_currency NUMERIC(23, 6);

UPDATE gl_account_daily_balance d
SET account_currency_code = a.currency_code
FROM gl_account a
WHERE a.organisation_id = d.organisation_id
  AND a.id = d.gl_account_id;

-- ---------------------------------------------------------------------------------------------
-- 2. A functional-currency account: its own-currency figures are its functional ones
-- ---------------------------------------------------------------------------------------------
--
-- Exact, by chk_journal_line_same_currency_identity (a functional-currency line converts at par).

UPDATE gl_account_daily_balance
SET opening_signed_account_currency = opening_signed_functional,
    debit_account_currency = debit_functional,
    credit_account_currency = credit_functional
WHERE account_currency_code = currency_code;

-- ---------------------------------------------------------------------------------------------
-- 3. A foreign-currency account: the journal's own-currency figures, after the refusal
-- ---------------------------------------------------------------------------------------------
--
-- One pass over the journal lines of the accounts that have a foreign projection row: each
-- (account, branch, posting date) with its line count, functional and own-currency sums, and the
-- signed balance of every EARLIER day of the same account and branch, in both currencies. Every
-- line of one account is in that account's one currency (fk_journal_line_account_currency), so the
-- sum of amount is exact and passes through no rate.

CREATE TEMPORARY TABLE v51_journal_day ON COMMIT DROP AS
SELECT day.organisation_id,
       day.gl_account_id,
       day.branch_id,
       day.posting_date,
       day.line_count,
       day.debit_functional,
       day.credit_functional,
       day.debit_account_currency,
       day.credit_account_currency,
       COALESCE(SUM(day.debit_functional - day.credit_functional) OVER earlier, 0)
           AS opening_signed_functional,
       COALESCE(SUM(day.debit_account_currency - day.credit_account_currency) OVER earlier, 0)
           AS opening_signed_account_currency
FROM (
    SELECT jl.organisation_id,
           jl.gl_account_id,
           jl.branch_id,
           jl.posting_date,
           COUNT(*) AS line_count,
           COALESCE(SUM(jl.functional_amount) FILTER (WHERE jl.direction = 'DEBIT'), 0)
               AS debit_functional,
           COALESCE(SUM(jl.functional_amount) FILTER (WHERE jl.direction = 'CREDIT'), 0)
               AS credit_functional,
           COALESCE(SUM(jl.amount) FILTER (WHERE jl.direction = 'DEBIT'), 0)
               AS debit_account_currency,
           COALESCE(SUM(jl.amount) FILTER (WHERE jl.direction = 'CREDIT'), 0)
               AS credit_account_currency
    FROM journal_line jl
    WHERE (jl.organisation_id, jl.gl_account_id) IN (
              SELECT d.organisation_id, d.gl_account_id
              FROM gl_account_daily_balance d
              WHERE d.account_currency_code <> d.currency_code
          )
    GROUP BY jl.organisation_id, jl.gl_account_id, jl.branch_id, jl.posting_date
) day
WINDOW earlier AS (
    PARTITION BY day.organisation_id, day.gl_account_id, day.branch_id
    ORDER BY day.posting_date
    ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING
);

DO $$
DECLARE
    disagreeing_total BIGINT;
    first_account UUID;
    first_code TEXT;
    first_branch UUID;
    first_date DATE;
    first_fields TEXT;
BEGIN
    SELECT count(*) OVER (), d.gl_account_id, a.account_code, d.branch_id, d.posting_date,
           concat_ws(', ',
               CASE WHEN d.line_count <> COALESCE(j.line_count, 0)
                    THEN 'line_count' END,
               CASE WHEN d.debit_functional <> COALESCE(j.debit_functional, 0)
                    THEN 'debit_functional' END,
               CASE WHEN d.credit_functional <> COALESCE(j.credit_functional, 0)
                    THEN 'credit_functional' END,
               CASE WHEN d.opening_signed_functional <> COALESCE(j.opening_signed_functional, 0)
                    THEN 'opening_signed_functional' END)
      INTO disagreeing_total, first_account, first_code, first_branch, first_date, first_fields
    FROM gl_account_daily_balance d
    JOIN gl_account a ON a.organisation_id = d.organisation_id AND a.id = d.gl_account_id
    LEFT JOIN v51_journal_day j
           ON j.organisation_id = d.organisation_id
          AND j.gl_account_id = d.gl_account_id
          AND j.branch_id IS NOT DISTINCT FROM d.branch_id
          AND j.posting_date = d.posting_date
    WHERE d.account_currency_code <> d.currency_code
      AND (d.line_count <> COALESCE(j.line_count, 0)
        OR d.debit_functional <> COALESCE(j.debit_functional, 0)
        OR d.credit_functional <> COALESCE(j.credit_functional, 0)
        OR d.opening_signed_functional <> COALESCE(j.opening_signed_functional, 0))
    ORDER BY d.organisation_id, d.gl_account_id, d.branch_id NULLS FIRST, d.posting_date
    LIMIT 1;

    IF FOUND THEN
        RAISE EXCEPTION
            'V51 refused: % foreign-currency gl_account_daily_balance row(s) disagree with the '
            'journal; the first is account % (%), branch %, posting date %, on %',
            disagreeing_total, first_account, first_code,
            COALESCE(first_branch::text, 'head office'), first_date, first_fields
        USING ERRCODE = 'check_violation',
              HINT = 'Run the operator rebuild for each named account (reconciliation.run) so '
                     'the projection agrees with the journal, then migrate again. V51 does not '
                     'derive own-currency figures beside functional figures it knows are wrong.';
    END IF;

    -- A journal day BEHIND a series' latest projected day that has no row (a build that never ran
    -- for it, or a row lost): its functional net can be zero, so the functional opening above
    -- cannot see it, while its own-currency net need not be (the two sides were converted at
    -- different rates). The days after a series' last row are not refused: the build runs behind
    -- the journal by design.
    SELECT count(*) OVER (), j.gl_account_id, a.account_code, j.branch_id, j.posting_date
      INTO disagreeing_total, first_account, first_code, first_branch, first_date
    FROM v51_journal_day j
    JOIN gl_account a ON a.organisation_id = j.organisation_id AND a.id = j.gl_account_id
    WHERE EXISTS (SELECT 1 FROM gl_account_daily_balance later
                   WHERE later.organisation_id = j.organisation_id
                     AND later.gl_account_id = j.gl_account_id
                     AND later.branch_id IS NOT DISTINCT FROM j.branch_id
                     AND later.posting_date > j.posting_date)
      AND NOT EXISTS (SELECT 1 FROM gl_account_daily_balance same_day
                       WHERE same_day.organisation_id = j.organisation_id
                         AND same_day.gl_account_id = j.gl_account_id
                         AND same_day.branch_id IS NOT DISTINCT FROM j.branch_id
                         AND same_day.posting_date = j.posting_date)
    ORDER BY j.organisation_id, j.gl_account_id, j.branch_id NULLS FIRST, j.posting_date
    LIMIT 1;

    IF FOUND THEN
        RAISE EXCEPTION
            'V51 refused: % foreign-currency journal day(s) behind a projected day have no '
            'gl_account_daily_balance row; the first is account % (%), branch %, posting date %',
            disagreeing_total, first_account, first_code,
            COALESCE(first_branch::text, 'head office'), first_date
        USING ERRCODE = 'check_violation',
              HINT = 'Run the operator rebuild for each named account (reconciliation.run) so '
                     'the projection agrees with the journal, then migrate again.';
    END IF;
END;
$$;

UPDATE gl_account_daily_balance d
SET opening_signed_account_currency = j.opening_signed_account_currency,
    debit_account_currency = j.debit_account_currency,
    credit_account_currency = j.credit_account_currency
FROM v51_journal_day j
WHERE d.account_currency_code <> d.currency_code
  AND j.organisation_id = d.organisation_id
  AND j.gl_account_id = d.gl_account_id
  AND j.branch_id IS NOT DISTINCT FROM d.branch_id
  AND j.posting_date = d.posting_date;

-- ---------------------------------------------------------------------------------------------
-- 4. NOT NULL, the generated columns, the constraints and the replacing foreign key
-- ---------------------------------------------------------------------------------------------

ALTER TABLE gl_account_daily_balance
    ALTER COLUMN account_currency_code SET NOT NULL,
    ALTER COLUMN opening_signed_account_currency SET NOT NULL,
    ALTER COLUMN debit_account_currency SET NOT NULL,
    ALTER COLUMN credit_account_currency SET NOT NULL,
    ADD COLUMN movement_signed_account_currency NUMERIC(23, 6) NOT NULL GENERATED ALWAYS AS (
        debit_account_currency - credit_account_currency
    ) STORED,
    ADD COLUMN closing_signed_account_currency NUMERIC(23, 6) NOT NULL GENERATED ALWAYS AS (
        opening_signed_account_currency + debit_account_currency - credit_account_currency
    ) STORED,
    DROP CONSTRAINT fk_gl_account_daily_balance_account,
    ADD CONSTRAINT fk_gl_account_daily_balance_account_currency
        FOREIGN KEY (organisation_id, gl_account_id, account_currency_code)
        REFERENCES gl_account (organisation_id, id, currency_code),
    ADD CONSTRAINT chk_gl_account_daily_balance_account_currency
        CHECK (account_currency_code ~ '^[A-Z]{3}$'),
    ADD CONSTRAINT chk_gl_account_daily_balance_account_currency_debit
        CHECK (debit_account_currency >= 0),
    ADD CONSTRAINT chk_gl_account_daily_balance_account_currency_credit
        CHECK (credit_account_currency >= 0),
    ADD CONSTRAINT chk_gl_account_daily_balance_account_currency_movement
        CHECK (debit_account_currency > 0 OR credit_account_currency > 0),
    ADD CONSTRAINT chk_gl_account_daily_balance_same_currency_identity
        CHECK (account_currency_code <> currency_code
               OR (opening_signed_account_currency = opening_signed_functional
                   AND debit_account_currency = debit_functional
                   AND credit_account_currency = credit_functional));

-- ---------------------------------------------------------------------------------------------
-- 5. Comments
-- ---------------------------------------------------------------------------------------------

COMMENT ON COLUMN gl_account_daily_balance.currency_code IS
    'The functional currency the functional amounts are expressed in, taken from the tenant''s '
    'frozen functional currency. Never the transaction currency: summing across transaction '
    'currencies would add incompatible units. The account''s own currency is '
    'account_currency_code, equal to this exactly when the account is in the functional '
    'currency (V51, #443).';
COMMENT ON COLUMN gl_account_daily_balance.account_currency_code IS
    'The account''s own currency, gl_account.currency_code, held equal to it by '
    'fk_gl_account_daily_balance_account_currency. Equal to currency_code exactly when the '
    'account is in the functional currency, and then every own-currency figure on the row equals '
    'its functional twin (chk_gl_account_daily_balance_same_currency_identity). Not part of the '
    'unique key: it is functionally dependent on gl_account_id (V51, #443).';
COMMENT ON COLUMN gl_account_daily_balance.opening_signed_account_currency IS
    'This key''s closing own-currency balance on its previous row, carried forward; zero when the '
    'key has no earlier row. The own-currency twin of opening_signed_functional (V51, #443).';
COMMENT ON COLUMN gl_account_daily_balance.debit_account_currency IS
    'Sum of journal_line.amount over the day''s DEBIT lines, in the account''s own currency. '
    'Exact: every line of one account is in that currency, and every amount was settled at its '
    'minor unit when posted, so no sum passes through a rate or is rounded (V51, #443).';
COMMENT ON COLUMN gl_account_daily_balance.credit_account_currency IS
    'Sum of journal_line.amount over the day''s CREDIT lines, in the account''s own currency '
    '(V51, #443).';
COMMENT ON COLUMN gl_account_daily_balance.movement_signed_account_currency IS
    'Generated: debit_account_currency - credit_account_currency (V51, #443).';
COMMENT ON COLUMN gl_account_daily_balance.closing_signed_account_currency IS
    'Generated: opening_signed_account_currency + debit_account_currency - '
    'credit_account_currency. The own-currency balance an as-of read takes as its checkpoint '
    '(V51, #443).';
COMMENT ON CONSTRAINT fk_gl_account_daily_balance_account_currency
    ON gl_account_daily_balance IS
    'Replaces V14''s fk_gl_account_daily_balance_account. The account is the tenant''s AND the '
    'row''s own currency is the account''s, in one key over V48''s uq_gl_account_currency_key, as '
    'fk_journal_line_account_currency does for a line; a referenced account''s currency cannot be '
    'updated under a row (V51, #443).';
COMMENT ON CONSTRAINT chk_gl_account_daily_balance_same_currency_identity
    ON gl_account_daily_balance IS
    'A functional-currency account''s two sets of figures are one set: the projection''s mirror of '
    'chk_journal_line_same_currency_identity. The functional currency is the organisation''s and '
    'no CHECK can read it, so it compares the row''s two codes (V51, #443).';
COMMENT ON CONSTRAINT chk_gl_account_daily_balance_account_currency_movement
    ON gl_account_daily_balance IS
    'Sparseness from the own-currency side: every line has amount > 0, so a row with a line moves '
    'in both currencies (V51, #443).';
COMMENT ON TABLE gl_account_daily_balance IS
    'Derived daily balance projection over journal_line: one row per account, branch, functional '
    'currency and posting date that had movement, carrying each amount in the functional currency '
    'and in the account''s own currency (V51, #443). Never a statutory source of truth and never '
    'the only place a number exists (INV-13) - rebuildable by the documented query in '
    'docs/database/accounting-erd.md, and rebuilt whenever it disagrees with the journal.';

-- ---------------------------------------------------------------------------------------------
-- Post-conditions
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    broken_total BIGINT;
BEGIN
    IF (SELECT count(*) FROM pg_attribute
         WHERE attrelid = 'public.gl_account_daily_balance'::regclass
           AND attname IN ('account_currency_code', 'opening_signed_account_currency',
                           'debit_account_currency', 'credit_account_currency',
                           'movement_signed_account_currency', 'closing_signed_account_currency')
           AND attnotnull AND NOT attisdropped) <> 6 THEN
        RAISE EXCEPTION 'V51 post-condition: all six own-currency columns must exist and be '
                        'NOT NULL';
    END IF;
    IF (SELECT count(*) FROM pg_attribute
         WHERE attrelid = 'public.gl_account_daily_balance'::regclass
           AND attname IN ('movement_signed_account_currency', 'closing_signed_account_currency')
           AND attgenerated = 's') <> 2 THEN
        RAISE EXCEPTION 'V51 post-condition: the movement and closing columns must be stored '
                        'generated columns';
    END IF;
    IF (SELECT count(*) FROM pg_constraint
         WHERE conrelid = 'public.gl_account_daily_balance'::regclass AND convalidated
           AND conname IN ('chk_gl_account_daily_balance_account_currency',
                           'chk_gl_account_daily_balance_account_currency_debit',
                           'chk_gl_account_daily_balance_account_currency_credit',
                           'chk_gl_account_daily_balance_account_currency_movement',
                           'chk_gl_account_daily_balance_same_currency_identity',
                           'fk_gl_account_daily_balance_account_currency')) <> 6 THEN
        RAISE EXCEPTION 'V51 post-condition: the six new constraints must exist and be validated';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_constraint
                WHERE conrelid = 'public.gl_account_daily_balance'::regclass
                  AND conname = 'fk_gl_account_daily_balance_account') THEN
        RAISE EXCEPTION 'V51 post-condition: fk_gl_account_daily_balance_account must be '
                        'replaced';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint c
         WHERE c.conrelid = 'public.gl_account_daily_balance'::regclass
           AND c.conname = 'fk_gl_account_daily_balance_account_currency'
           AND c.contype = 'f' AND c.confrelid = 'public.gl_account'::regclass
           AND ARRAY(SELECT a.attname::text
                       FROM unnest(c.conkey) WITH ORDINALITY AS k (attnum, ord)
                       JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = k.attnum
                      ORDER BY k.ord)
               = ARRAY['organisation_id', 'gl_account_id', 'account_currency_code']
           AND ARRAY(SELECT a.attname::text
                       FROM unnest(c.confkey) WITH ORDINALITY AS k (attnum, ord)
                       JOIN pg_attribute a ON a.attrelid = c.confrelid AND a.attnum = k.attnum
                      ORDER BY k.ord)
               = ARRAY['organisation_id', 'id', 'currency_code']) THEN
        RAISE EXCEPTION 'V51 post-condition: fk_gl_account_daily_balance_account_currency must be '
                        '(organisation_id, gl_account_id, account_currency_code) onto '
                        'gl_account (organisation_id, id, currency_code)';
    END IF;

    -- Each foreign key's own-currency opening chain is continuous, and its earliest row opens at
    -- zero: the anchor ADR 0027 explains, now in both currencies. (A functional-currency key's
    -- chain is its functional chain, which this migration does not judge.)
    SELECT count(*) INTO broken_total
    FROM (
        SELECT d.opening_signed_account_currency
                   IS DISTINCT FROM COALESCE(
                       lag(d.closing_signed_account_currency) OVER (
                           PARTITION BY d.organisation_id, d.gl_account_id, d.branch_id,
                                        d.currency_code
                           ORDER BY d.posting_date),
                       0) AS broken
        FROM gl_account_daily_balance d
        WHERE d.account_currency_code <> d.currency_code
    ) chained
    WHERE chained.broken;
    IF broken_total > 0 THEN
        RAISE EXCEPTION 'V51 post-condition: % row(s) do not open at the previous row''s own-'
                        'currency closing balance (or at zero, for a key''s first row)',
                        broken_total;
    END IF;

    -- Privileges are unchanged: table-level grants cover added columns (V42).
    IF NOT (has_table_privilege(app_role, 'public.gl_account_daily_balance', 'SELECT')
            AND has_table_privilege(app_role, 'public.gl_account_daily_balance', 'INSERT')
            AND has_table_privilege(app_role, 'public.gl_account_daily_balance', 'UPDATE')
            AND has_table_privilege(app_role, 'public.gl_account_daily_balance', 'DELETE')) THEN
        RAISE EXCEPTION 'V51 post-condition: % must keep SELECT, INSERT, UPDATE and DELETE on '
                        'gl_account_daily_balance', app_role;
    END IF;
    IF has_table_privilege(app_role, 'public.gl_account_daily_balance', 'TRUNCATE')
       OR has_table_privilege(app_role, 'public.gl_account_daily_balance', 'REFERENCES')
       OR has_table_privilege(app_role, 'public.gl_account_daily_balance', 'TRIGGER') THEN
        RAISE EXCEPTION 'V51 post-condition: % must not gain TRUNCATE, REFERENCES or TRIGGER on '
                        'gl_account_daily_balance', app_role;
    END IF;
END;
$$;
