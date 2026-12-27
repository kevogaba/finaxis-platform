-- Teller cash proof: the cash of every till and vault agrees with its own movements and, for each
-- branch, with the general ledger (issue #574, ADR 0067 M10). A sound tenant returns ZERO rows.
-- Read-only.
--
-- Two checks, told apart by the finding column:
--   * BALANCE_NOT_MOVEMENTS: a till whose stored balance is not the sum of its movements.
--   * TILLS_NOT_CONTROL: a branch whose tills do not hold the balance of its TELLER_CASH control
--     account, or which has the one and not the other.
-- The daily proof sweep counts the first (subledgerPositionViolations) and finds the second, for
-- the whole tenant, by reconciling the control account. This file names the rows.
--
-- Parameter, bound by name: :organisation_id. With psql, pass the value quoted:
--   psql -v organisation_id="'<uuid>'" --csv -f teller-cash.sql
--
-- Columns: finding, branch_id (NULL for a posting of no branch), till_id (NULL for a branch),
-- currency_code, stored and expected (NULL when there is none).

WITH held AS (
    SELECT t.id AS till_id,
           t.branch_id,
           t.currency_code,
           t.cash_balance,
           (SELECT coalesce(sum(tm.amount), 0)
            FROM public.till_movement tm
            WHERE tm.organisation_id = t.organisation_id AND tm.till_id = t.id) AS moved
    FROM public.till t
    WHERE t.organisation_id = :organisation_id
),
branches AS (
    SELECT branch_id, currency_code, sum(cash_balance) AS cash_balance
    FROM held
    GROUP BY branch_id, currency_code
),
control AS (
    SELECT jl.branch_id,
           ga.currency_code,
           sum(CASE WHEN jl.direction = 'DEBIT' THEN jl.amount ELSE -jl.amount END) AS balance
    FROM public.journal_line jl
    JOIN public.gl_account ga
      ON ga.organisation_id = jl.organisation_id AND ga.id = jl.gl_account_id
    WHERE jl.organisation_id = :organisation_id
      AND ga.control_subledger_kind = 'TELLER_CASH'
    GROUP BY jl.branch_id, ga.currency_code
)
SELECT 'BALANCE_NOT_MOVEMENTS' AS finding,
       branch_id,
       till_id,
       currency_code,
       cash_balance AS stored,
       moved AS expected
FROM held
WHERE cash_balance <> moved

UNION ALL

SELECT 'TILLS_NOT_CONTROL',
       coalesce(b.branch_id, c.branch_id),
       NULL::uuid,
       coalesce(b.currency_code, c.currency_code),
       b.cash_balance,
       c.balance
FROM branches b
FULL JOIN control c ON c.branch_id = b.branch_id AND c.currency_code = b.currency_code
WHERE coalesce(b.cash_balance, 0) <> coalesce(c.balance, 0)
ORDER BY finding, branch_id, till_id;
