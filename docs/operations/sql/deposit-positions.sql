-- Deposit proof: members' deposit and savings accounts agree with their own movements, with what is
-- pledged of them and with the general ledger (issue #591, ADR 0068 D2 and D5). A sound tenant
-- returns ZERO rows. Read-only. The two families never share a row: each is proven alone.
--
-- Three checks, told apart by the finding column:
--   * BALANCE_NOT_MOVEMENTS: an account whose stored balance is not the sum of its movements.
--   * PLEDGED_ABOVE_BALANCE: an account that holds less than the active pledges on it (expected). A
--     legal order may name more than an account has and is not counted.
--   * MOVEMENTS_NOT_CONTROL: a family and currency whose movements (stored) are not the balance of
--     its control account (expected): MEMBER_DEPOSITS for BOSA, SAVINGS_DEPOSITS for FOSA.
-- The daily proof sweep counts the first two (subledgerPositionViolations) and finds the third by
-- reconciling the control account. This file names the rows.
--
-- Parameter, bound by name: :organisation_id. With psql, pass the value quoted:
--   psql -v organisation_id="'<uuid>'" --csv -f deposit-positions.sql
--
-- Columns: deposit_family, finding, deposit_account_id (NULL for a currency), currency_code, stored
-- and expected (NULL when there is none).

WITH held AS (
    SELECT da.id AS deposit_account_id,
           da.deposit_family,
           dp.currency_code,
           db.ledger_balance,
           (SELECT coalesce(sum(dm.amount), 0)
            FROM public.deposit_movement dm
            WHERE dm.organisation_id = da.organisation_id
              AND dm.deposit_account_id = da.id) AS moved,
           (SELECT coalesce(sum(dh.amount), 0)
            FROM public.deposit_hold dh
            WHERE dh.organisation_id = da.organisation_id
              AND dh.deposit_account_id = da.id
              AND dh.status = 'ACTIVE'
              AND dh.hold_kind <> 'LEGAL') AS pledged
    FROM public.deposit_account da
    JOIN public.deposit_product dp
      ON dp.organisation_id = da.organisation_id AND dp.id = da.deposit_product_id
    LEFT JOIN public.deposit_balance db
      ON db.organisation_id = da.organisation_id AND db.deposit_account_id = da.id
    WHERE da.organisation_id = :organisation_id
),
moved AS (
    SELECT deposit_family, currency_code, sum(moved) AS total
    FROM held
    GROUP BY deposit_family, currency_code
),
control AS (
    SELECT CASE ga.control_subledger_kind
               WHEN 'MEMBER_DEPOSITS' THEN 'BOSA' ELSE 'FOSA' END AS deposit_family,
           ga.currency_code,
           sum(CASE WHEN jl.direction = 'CREDIT' THEN jl.amount ELSE -jl.amount END) AS total
    FROM public.journal_line jl
    JOIN public.gl_account ga
      ON ga.organisation_id = jl.organisation_id AND ga.id = jl.gl_account_id
    WHERE jl.organisation_id = :organisation_id
      AND ga.control_subledger_kind IN ('MEMBER_DEPOSITS', 'SAVINGS_DEPOSITS')
    GROUP BY ga.control_subledger_kind, ga.currency_code
)
SELECT deposit_family,
       'BALANCE_NOT_MOVEMENTS' AS finding,
       deposit_account_id,
       currency_code,
       ledger_balance AS stored,
       moved AS expected
FROM held
WHERE ledger_balance IS DISTINCT FROM moved

UNION ALL

SELECT deposit_family,
       'PLEDGED_ABOVE_BALANCE',
       deposit_account_id,
       currency_code,
       ledger_balance,
       pledged
FROM held
WHERE ledger_balance < pledged

UNION ALL

SELECT coalesce(m.deposit_family, c.deposit_family),
       'MOVEMENTS_NOT_CONTROL',
       NULL::uuid,
       coalesce(m.currency_code, c.currency_code),
       m.total,
       c.total
FROM moved m
FULL JOIN control c
  ON c.deposit_family = m.deposit_family AND c.currency_code = m.currency_code
WHERE coalesce(m.total, 0) <> coalesce(c.total, 0)
ORDER BY deposit_family, finding, currency_code, deposit_account_id;
