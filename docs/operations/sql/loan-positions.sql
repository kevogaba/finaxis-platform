-- Loan proof: what members owe on their loans agrees with the loans' own movements and with the
-- general ledger (issue #609, ADR 0069 N9). A sound tenant returns ZERO rows. Read-only.
--
-- Four checks, told apart by the finding column:
--   * BALANCE_NOT_MOVEMENTS: a loan of which a part of the stored balance (stored) is not the sum
--     of its movements (expected). The part column names which.
--   * MOVEMENTS_NOT_CONTROL: a currency whose movements (stored) are not the balance of the control
--     account of that part (expected): LOAN_PRINCIPAL or ACCRUED_INTEREST_RECEIVABLE.
--   * JOURNAL_NOT_MOVEMENTS: a journal that put on the fees account (expected) something else than
--     the fees and penalties of its movements (stored). No control account reconciles that account.
--   * JOURNAL_WITHOUT_MOVEMENT: a journal of lending that no movement names.
-- The daily proof sweep counts the first (subledgerPositionViolations), finds the second by
-- reconciling the control accounts, and counts the last two over the days it looks back
-- (LoanFeesProof). This file names the rows, over every date.
--
-- Parameter, bound by name: :organisation_id. With psql, pass the value quoted:
--   psql -v organisation_id="'<uuid>'" --csv -f loan-positions.sql
--
-- Columns: finding, part, loan_account_id, journal_entry_id, currency_code, stored and expected;
-- NULL where a check has none.

WITH moved AS (
    SELECT la.id AS loan_account_id,
           la.currency_code,
           coalesce(sum(lm.principal), 0) AS principal,
           coalesce(sum(lm.interest), 0) AS interest,
           coalesce(sum(lm.interest + coalesce(lm.interest_adjustment, 0)), 0) AS accrued,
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
        ('INTEREST', lb.interest_accrued, m.accrued),
        ('FEES', lb.fees_due, m.fees),
        ('PENALTY', lb.penalty_due, m.penalty)
    ) AS p (part, stored, expected)
),
owed AS (
    SELECT p.kind, m.currency_code, sum(p.amount) AS total
    FROM moved m
    CROSS JOIN LATERAL (VALUES
        ('LOAN_PRINCIPAL', m.principal),
        ('ACCRUED_INTEREST_RECEIVABLE', m.interest)
    ) AS p (kind, amount)
    GROUP BY p.kind, m.currency_code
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
ORDER BY finding, part, loan_account_id, journal_entry_id;
