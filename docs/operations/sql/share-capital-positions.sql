-- Share capital proof: the members' shares agree with their own movements and with the general
-- ledger (issue #557, ADR 0064 D1 and S12). A sound tenant returns ZERO rows. Read-only.
--
-- Three checks, told apart by the finding column:
--   * BALANCE_NOT_MOVEMENTS: an account whose stored balance is not the sum of its movements.
--   * TOTAL_NOT_BALANCES: a currency whose stored total, which the ownership cap is judged on, is
--     not the sum of the balances, or is missing while members hold shares in it.
--   * TOTAL_NOT_CONTROL: a currency whose total is not the balance of its SHARE_CAPITAL control
--     account, or which has the one and not the other.
-- The daily proof sweep counts the first two (subledgerPositionViolations) and finds the third by
-- reconciling the control account. This file names the rows.
--
-- Parameter, bound by name: :organisation_id. With psql, pass the value quoted:
--   psql -v organisation_id="'<uuid>'" --csv -f share-capital-positions.sql
--
-- Columns: finding, share_account_id (NULL for a currency), currency_code, stored and expected
-- (NULL when there is none).

WITH held AS (
    SELECT sa.id AS share_account_id,
           sp.currency_code,
           sb.paid_amount,
           (SELECT coalesce(sum(sm.amount), 0)
            FROM public.share_movement sm
            WHERE sm.organisation_id = sa.organisation_id AND sm.share_account_id = sa.id) AS moved
    FROM public.share_account sa
    JOIN public.share_product sp
      ON sp.organisation_id = sa.organisation_id AND sp.id = sa.share_product_id
    LEFT JOIN public.share_balance sb
      ON sb.organisation_id = sa.organisation_id AND sb.share_account_id = sa.id
    WHERE sa.organisation_id = :organisation_id
),
totals AS (
    SELECT currency_code, paid_amount
    FROM public.share_capital_total
    WHERE organisation_id = :organisation_id
),
control AS (
    SELECT ga.currency_code,
           sum(CASE WHEN jl.direction = 'CREDIT' THEN jl.amount ELSE -jl.amount END) AS balance
    FROM public.journal_line jl
    JOIN public.gl_account ga
      ON ga.organisation_id = jl.organisation_id AND ga.id = jl.gl_account_id
    WHERE jl.organisation_id = :organisation_id
      AND ga.control_subledger_kind = 'SHARE_CAPITAL'
    GROUP BY ga.currency_code
)
SELECT 'BALANCE_NOT_MOVEMENTS' AS finding,
       share_account_id,
       currency_code,
       paid_amount AS stored,
       moved AS expected
FROM held
WHERE paid_amount IS DISTINCT FROM moved

UNION ALL

SELECT 'TOTAL_NOT_BALANCES',
       NULL::uuid,
       coalesce(t.currency_code, h.currency_code),
       t.paid_amount,
       h.paid_amount
FROM totals t
FULL JOIN (SELECT currency_code, sum(paid_amount) AS paid_amount FROM held GROUP BY currency_code) h
  ON h.currency_code = t.currency_code
WHERE coalesce(t.paid_amount, 0) <> coalesce(h.paid_amount, 0)

UNION ALL

SELECT 'TOTAL_NOT_CONTROL',
       NULL::uuid,
       coalesce(t.currency_code, c.currency_code),
       t.paid_amount,
       c.balance
FROM totals t
FULL JOIN control c ON c.currency_code = t.currency_code
WHERE coalesce(t.paid_amount, 0) <> coalesce(c.balance, 0)
ORDER BY finding, currency_code, share_account_id;
