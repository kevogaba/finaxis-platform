-- Loan proof: what members owe on their loans agrees with the loans' own movements and with the
-- general ledger (issue #609, ADR 0069 N9). A sound tenant returns ZERO rows. Read-only.
--
-- Seven checks, told apart by the finding column:
--   * BALANCE_NOT_MOVEMENTS: a loan of which a part of the stored balance (stored) is not the sum
--     of its movements (expected). The part column names which.
--   * INTEREST_NOT_DAYS: a product version in a branch whose loans hold interest (stored, without
--     what no run has counted yet) that is not what its days earned and its movements moved
--     (expected). Which loan earned a day's interest is on no row, so they are compared together.
--   * DAY_LEFT_OUT: a product version in a branch with fewer daily runs (stored) than days from its
--     first to its last (expected).
--   * MOVEMENTS_NOT_CONTROL: a currency whose movements and posted days (stored) are not the
--     balance of the control account of that part (expected): LOAN_PRINCIPAL or
--     ACCRUED_INTEREST_RECEIVABLE.
--   * JOURNAL_NOT_MOVEMENTS: a journal that put on the fees account (expected) something else than
--     the fees and penalties of its movements (stored). No control account reconciles that account.
--   * JOURNAL_WITHOUT_MOVEMENT: a journal of lending that no movement and no daily run names.
--   * PLEDGE_LEFT: deposits still pledged (stored) for a loan that is closed, or for an application
--     that was withdrawn (expected nothing). The part is the reference of the pledge.
-- The daily proof sweep counts the first three (subledgerPositionViolations), finds the fourth by
-- reconciling the control accounts, and counts the next two over the days it looks back
-- (LoanFeesProof). The last one is found by this file alone. This file names the rows, over every date.
--
-- Parameter, bound by name: :organisation_id. With psql, pass the value quoted:
--   psql -v organisation_id="'<uuid>'" --csv -f loan-positions.sql
--
-- The part of INTEREST_NOT_DAYS and DAY_LEFT_OUT is the id of the product version.
-- Columns: finding, part, loan_account_id, journal_entry_id, currency_code, stored and expected;
-- NULL where a check has none.

WITH moved AS (
    SELECT la.id AS loan_account_id,
           la.currency_code,
           coalesce(sum(lm.principal), 0) AS principal,
           coalesce(sum(lm.interest), 0) AS interest,
           coalesce(sum(lm.fees), 0) AS fees,
           coalesce(sum(lm.penalty), 0) AS penalty
    FROM public.loan_account la
    LEFT JOIN public.loan_movement lm
      ON lm.organisation_id = la.organisation_id AND lm.loan_account_id = la.id
    WHERE la.organisation_id = :organisation_id
    GROUP BY la.id, la.currency_code
),
parts AS (
    SELECT m.loan_account_id, m.currency_code, p.part, p.stored, p.expected
    FROM moved m
    LEFT JOIN public.loan_balance lb ON lb.loan_account_id = m.loan_account_id
    CROSS JOIN LATERAL (VALUES
        ('PRINCIPAL', lb.principal_outstanding, m.principal),
        ('FEES', lb.fees_due, m.fees),
        ('PENALTY', lb.penalty_due, m.penalty)
    ) AS p (part, stored, expected)
),
days AS (
    SELECT ar.loan_product_version_id,
           ar.branch_id,
           lp.currency_code,
           sum(ar.total_accrued) AS earned,
           coalesce(sum(ar.carried_in + ar.total_accrued - ar.carried_out), 0) AS posted,
           count(*) AS runs,
           max(ar.accrued_on) - min(ar.accrued_on) + 1 AS span
    FROM public.loan_accrual_run ar
    JOIN public.loan_product_version pv
      ON pv.organisation_id = ar.organisation_id AND pv.id = ar.loan_product_version_id
    JOIN public.loan_product lp
      ON lp.organisation_id = pv.organisation_id AND lp.id = pv.loan_product_id
    WHERE ar.organisation_id = :organisation_id
    GROUP BY ar.loan_product_version_id, ar.branch_id, lp.currency_code
),
held AS (
    SELECT la.loan_product_version_id,
           la.branch_id,
           la.currency_code,
           sum(lb.interest_accrued - lb.accrued_ahead) AS interest,
           sum(m.interest) AS moved
    FROM moved m
    JOIN public.loan_account la ON la.id = m.loan_account_id
    JOIN public.loan_balance lb ON lb.loan_account_id = m.loan_account_id
    GROUP BY la.loan_product_version_id, la.branch_id, la.currency_code
),
owed AS (
    SELECT p.kind, p.currency_code, sum(p.amount) AS total
    FROM (
        SELECT 'LOAN_PRINCIPAL', m.currency_code, m.principal FROM moved m
        UNION ALL
        SELECT 'ACCRUED_INTEREST_RECEIVABLE', m.currency_code, m.interest FROM moved m
        UNION ALL
        SELECT 'ACCRUED_INTEREST_RECEIVABLE', d.currency_code, d.posted FROM days d
    ) AS p (kind, currency_code, amount)
    GROUP BY p.kind, p.currency_code
),
control AS (
    SELECT ga.control_subledger_kind AS kind,
           ga.currency_code,
           sum(CASE WHEN jl.direction = 'DEBIT' THEN jl.amount ELSE -jl.amount END) AS total
    FROM public.journal_line jl
    JOIN public.gl_account ga
      ON ga.organisation_id = jl.organisation_id AND ga.id = jl.gl_account_id
    WHERE jl.organisation_id = :organisation_id
      AND ga.control_subledger_kind IN ('LOAN_PRINCIPAL', 'ACCRUED_INTEREST_RECEIVABLE')
    GROUP BY ga.control_subledger_kind, ga.currency_code
),
charged AS (
    SELECT lm.journal_entry_id,
           la.currency_code,
           gm.gl_account_id,
           sum(lm.fees + lm.penalty) AS total
    FROM public.loan_movement lm
    JOIN public.loan_account la
      ON la.organisation_id = lm.organisation_id AND la.id = lm.loan_account_id
    JOIN public.loan_product_version pv
      ON pv.organisation_id = la.organisation_id AND pv.id = la.loan_product_version_id
    LEFT JOIN public.gl_account_mapping gm
      ON gm.organisation_id = pv.organisation_id
     AND gm.mapping_set_id = pv.mapping_set_id
     AND gm.account_role = 'FEES_RECEIVABLE'
    WHERE lm.organisation_id = :organisation_id
    GROUP BY lm.journal_entry_id, la.currency_code, gm.gl_account_id
),
posted AS (
    SELECT c.*,
           (SELECT coalesce(
                sum(CASE WHEN jl.direction = 'DEBIT' THEN jl.amount ELSE -jl.amount END), 0)
            FROM public.journal_line jl
            WHERE jl.organisation_id = :organisation_id
              AND jl.journal_entry_id = c.journal_entry_id
              AND jl.gl_account_id = c.gl_account_id) AS on_account
    FROM charged c
)
SELECT 'BALANCE_NOT_MOVEMENTS' AS finding,
       part,
       loan_account_id,
       NULL::uuid AS journal_entry_id,
       currency_code,
       stored,
       expected
FROM parts
WHERE stored IS DISTINCT FROM expected

UNION ALL

SELECT 'INTEREST_NOT_DAYS',
       h.loan_product_version_id::text,
       NULL::uuid,
       NULL::uuid,
       h.currency_code,
       h.interest,
       h.moved + coalesce(d.earned, 0)
FROM held h
LEFT JOIN days d
  ON d.loan_product_version_id = h.loan_product_version_id AND d.branch_id = h.branch_id
WHERE h.interest <> h.moved + coalesce(d.earned, 0)

UNION ALL

SELECT 'DAY_LEFT_OUT',
       d.loan_product_version_id::text,
       NULL::uuid,
       NULL::uuid,
       d.currency_code,
       d.runs,
       d.span
FROM days d
WHERE d.runs <> d.span

UNION ALL

SELECT 'MOVEMENTS_NOT_CONTROL',
       coalesce(o.kind, c.kind),
       NULL::uuid,
       NULL::uuid,
       coalesce(o.currency_code, c.currency_code),
       o.total,
       c.total
FROM owed o
FULL JOIN control c ON c.kind = o.kind AND c.currency_code = o.currency_code
WHERE coalesce(o.total, 0) <> coalesce(c.total, 0)

UNION ALL

SELECT 'JOURNAL_NOT_MOVEMENTS',
       'FEES_AND_PENALTY',
       NULL::uuid,
       journal_entry_id,
       currency_code,
       total,
       on_account
FROM posted
WHERE total <> on_account

UNION ALL

SELECT 'JOURNAL_WITHOUT_MOVEMENT', NULL, NULL::uuid, je.id, je.currency_code, NULL, NULL
FROM public.journal_entry je
JOIN public.posting_request pr
  ON pr.organisation_id = je.organisation_id AND pr.id = je.posting_request_id
WHERE je.organisation_id = :organisation_id
  AND pr.source_module = 'lending'
  AND NOT EXISTS (
      SELECT 1
      FROM public.loan_movement lm
      WHERE lm.organisation_id = je.organisation_id AND lm.journal_entry_id = je.id
  )
  AND NOT EXISTS (
      SELECT 1
      FROM public.loan_accrual_run ar
      WHERE ar.organisation_id = je.organisation_id AND ar.journal_entry_id = je.id
  )

UNION ALL

SELECT 'PLEDGE_LEFT', dh.obligation_reference, la.id, NULL, la.currency_code, dh.amount, 0
FROM public.deposit_hold dh
LEFT JOIN public.loan_account la
  ON la.organisation_id = dh.organisation_id
 AND coalesce(la.loan_application_id, la.id)::text
     = pg_catalog.split_part(dh.obligation_reference, ':', 1)
 AND la.status <> 'CANCELLED'
LEFT JOIN public.loan_application ap
  ON ap.organisation_id = dh.organisation_id
 AND ap.id::text = pg_catalog.split_part(dh.obligation_reference, ':', 1)
WHERE dh.organisation_id = :organisation_id
  AND dh.hold_kind = 'LOAN_COLLATERAL'
  AND dh.status = 'ACTIVE'
  AND (la.status = 'CLOSED' OR ap.status = 'WITHDRAWN')
ORDER BY finding, part, loan_account_id, journal_entry_id;
