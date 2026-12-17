-- Year-end close proof: no income or expense balance survives a closed year (issue #370, ADR 0059).
--
-- One row for every branch scope and income or expense account whose signed functional balance at
-- the last day of one fiscal year is not zero, **when that year's final period is CLOSED or
-- LOCKED**. A sound ledger returns ZERO rows: closing the final period posted a CLOSING journal per
-- branch scope that cleared every such balance, and a reopen followed by a re-close cleared what
-- moved. A year whose final period is still OPEN or PROVISIONED returns no rows, because nothing
-- has promised it yet. A row is a close that is stale, a journal dated inside the closed year past
-- the close (only a break-glass backdate can write one), or a CLOSING journal that was removed.
-- Read-only.
--
-- Signed balance: debits positive, credits negative, in the functional currency, summed over every
-- journal line dated on or before the year's last day. A NULL branch_id is head office, a scope of
-- its own, never "every branch".
--
-- Parameters, bound by name: :organisation_id and :fiscal_year_id. With psql, pass the values
-- quoted:
--   psql -v organisation_id="'<uuid>'" -v fiscal_year_id="'<uuid>'" \
--        --csv -f fiscal-year-close-zero-pnl.sql
--
-- Columns: branch_id, gl_account_id, account_code, account_class and signed_balance.

WITH year AS (
    SELECT fy.id, fy.organisation_id, fy.end_date
    FROM public.accounting_fiscal_year fy
    WHERE fy.organisation_id = :organisation_id
      AND fy.id = :fiscal_year_id
      AND EXISTS (
          SELECT 1
          FROM public.accounting_fiscal_period fp
          WHERE fp.organisation_id = fy.organisation_id
            AND fp.fiscal_year_id = fy.id
            AND fp.end_date = fy.end_date
            AND fp.status IN ('CLOSED', 'LOCKED')
      )
)
SELECT jl.branch_id,
       jl.gl_account_id,
       ga.account_code,
       ga.account_class,
       sum(CASE WHEN jl.direction = 'DEBIT' THEN jl.functional_amount
                ELSE -jl.functional_amount END) AS signed_balance
FROM year y
JOIN public.journal_line jl
  ON jl.organisation_id = y.organisation_id
 AND jl.posting_date <= y.end_date
JOIN public.gl_account ga
  ON ga.organisation_id = jl.organisation_id
 AND ga.id = jl.gl_account_id
 AND ga.account_class IN ('INCOME', 'EXPENSE')
GROUP BY jl.branch_id, jl.gl_account_id, ga.account_code, ga.account_class
HAVING sum(CASE WHEN jl.direction = 'DEBIT' THEN jl.functional_amount
                ELSE -jl.functional_amount END) <> 0
ORDER BY jl.branch_id NULLS FIRST, ga.account_code;
