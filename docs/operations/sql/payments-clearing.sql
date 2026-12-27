-- Payments clearing proof: money passes through the receipts and payouts clearing accounts and
-- leaves them again (issue #573, ADR 0067 D2). A sound tenant returns ZERO rows. Read-only.
--
-- Five checks, told apart by the finding column. Every net but the last is credits minus debits:
--   * RECEIPT_NOT_CLEARED: a receipt of the date range and a branch whose clearing lines do not sum
--     to zero. The lines are those of every journal of the postings the receipt and its items in
--     suspense (#577) name, and of what reversed them. A cheque that has not cleared (UNCLEARED)
--     and an employer's payment that is being shared out (SPLIT), with its members' receipts, are
--     left to the account's check.
--   * RECEIPT_NOT_WHOLE: a receipt of the date range whose parts in force do not sum to its amount
--     while it is ALLOCATED, or to nothing once it is REVERSED.
--   * RECEIPTS_ACCOUNT: a branch whose receipts clearing account does not hold exactly its
--     uncleared cheques and what its employers' payments have not credited yet.
--   * PAYOUTS_ACCOUNT: a branch whose payouts clearing account does not hold exactly the payouts
--     that were raised and not yet issued.
--   * TRANSIT_ACCOUNT: a branch whose account for money on its way between a vault, a bank and a
--     float (#576) does not hold exactly the transfers sent and not yet received, debits minus
--     credits. The accounts are those a transfer was sent into.
-- The daily proof sweep counts the same rows (moduleLedgerViolations). This file names them.
--
-- Parameters, bound by name: :organisation_id, :from_date and :to_date (the receipt's business
-- date, inclusive; the three account checks are of the whole account). With psql, pass them quoted:
--   psql -v organisation_id="'<uuid>'" -v from_date="'2027-01-01'" -v to_date="'2027-01-31'" \
--        --csv -f payments-clearing.sql
--
-- Columns: finding, receipt_id (NULL for an account), branch_id (NULL for a whole receipt), found
-- and expected.

WITH proven AS (
    SELECT r.organisation_id, r.id, r.status, r.amount, r.settlement_journal_id
    FROM public.receipt r
    WHERE r.organisation_id = :organisation_id
      AND r.business_date BETWEEN :from_date AND :to_date
      AND r.parent_receipt_id IS NULL
      AND r.status NOT IN ('UNCLEARED', 'SPLIT')
),
named AS (
    SELECT p.organisation_id, p.id AS receipt_id, p.settlement_journal_id AS journal_id
    FROM proven p
    UNION
    SELECT ra.organisation_id, ra.receipt_id, journal_id
    FROM proven p
    JOIN public.receipt_allocation ra
      ON ra.organisation_id = p.organisation_id AND ra.receipt_id = p.id
    CROSS JOIN LATERAL pg_catalog.unnest(ARRAY[
        ra.journal_entry_id, ra.clearing_journal_id, ra.reversal_journal_id
    ]) AS journal_id
    WHERE journal_id IS NOT NULL
    UNION
    SELECT si.organisation_id, si.receipt_id, journal_id
    FROM proven p
    JOIN public.suspense_item si
      ON si.organisation_id = p.organisation_id AND si.receipt_id = p.id
    CROSS JOIN LATERAL pg_catalog.unnest(ARRAY[
        si.opening_journal_id, si.release_journal_id
    ]) AS journal_id
    WHERE journal_id IS NOT NULL
),
posted AS (
    SELECT DISTINCT n.organisation_id, n.receipt_id, je.id AS journal_id
    FROM named n
    JOIN public.journal_entry one
      ON one.organisation_id = n.organisation_id AND one.id = n.journal_id
    JOIN public.journal_entry je
      ON je.organisation_id = one.organisation_id
     AND je.posting_request_id = one.posting_request_id
),
journals AS (
    SELECT organisation_id, receipt_id, journal_id
    FROM posted
    UNION
    SELECT p.organisation_id, p.receipt_id, je.id
    FROM posted p
    JOIN public.journal_entry je
      ON je.organisation_id = p.organisation_id
     AND je.reverses_journal_entry_id = p.journal_id
),
accounts AS (
    SELECT ga.organisation_id, ga.designation, jl.branch_id,
           pg_catalog.sum(CASE WHEN jl.direction = 'CREDIT' THEN jl.functional_amount
                    ELSE -jl.functional_amount END) AS net
    FROM public.gl_account ga
    JOIN public.journal_line jl
      ON jl.organisation_id = ga.organisation_id AND jl.gl_account_id = ga.id
    WHERE ga.organisation_id = :organisation_id
      AND ga.designation IN ('RECEIPTS_CLEARING', 'PAYOUTS_CLEARING')
    GROUP BY ga.organisation_id, ga.designation, jl.branch_id
),
waiting AS (
    SELECT 'RECEIPTS_CLEARING' AS designation,
           r.branch_id,
           pg_catalog.sum(r.amount - coalesce(
        (SELECT pg_catalog.sum(credited.amount)
         FROM public.receipt credited
         WHERE credited.organisation_id = r.organisation_id
           AND credited.parent_receipt_id = r.id
           AND credited.status <> 'REVERSED'), 0)) AS amount
    FROM public.receipt r
    WHERE r.organisation_id = :organisation_id AND r.status IN ('UNCLEARED', 'SPLIT')
    GROUP BY r.branch_id
    UNION ALL
    SELECT 'PAYOUTS_CLEARING', pi.branch_id, pg_catalog.sum(pi.amount)
    FROM public.payout_instruction pi
    WHERE pi.organisation_id = :organisation_id AND pi.status IN ('PENDING', 'APPROVED')
    GROUP BY pi.branch_id
),
transit AS (
    SELECT DISTINCT jl.gl_account_id
    FROM public.cash_transfer ct
    JOIN public.journal_line jl
      ON jl.organisation_id = ct.organisation_id AND jl.journal_entry_id = ct.sent_journal_id
    WHERE ct.organisation_id = :organisation_id AND jl.direction = 'DEBIT'
),
in_transit AS (
    SELECT jl.gl_account_id, jl.branch_id,
           pg_catalog.sum(CASE WHEN jl.direction = 'DEBIT' THEN jl.functional_amount
                    ELSE -jl.functional_amount END) AS net
    FROM transit t
    JOIN public.journal_line jl
      ON jl.organisation_id = :organisation_id AND jl.gl_account_id = t.gl_account_id
    GROUP BY jl.gl_account_id, jl.branch_id
),
on_its_way AS (
    SELECT jl.gl_account_id, jl.branch_id, pg_catalog.sum(jl.functional_amount) AS amount
    FROM public.cash_transfer ct
    JOIN public.journal_line jl
      ON jl.organisation_id = ct.organisation_id AND jl.journal_entry_id = ct.sent_journal_id
    WHERE ct.organisation_id = :organisation_id
      AND ct.status = 'SENT'
      AND jl.direction = 'DEBIT'
    GROUP BY jl.gl_account_id, jl.branch_id
)
SELECT 'RECEIPT_NOT_CLEARED' AS finding,
       j.receipt_id,
       jl.branch_id,
       pg_catalog.sum(CASE WHEN jl.direction = 'CREDIT' THEN jl.functional_amount
                ELSE -jl.functional_amount END) AS found,
       0::numeric AS expected
FROM journals j
JOIN public.journal_line jl
  ON jl.organisation_id = j.organisation_id AND jl.journal_entry_id = j.journal_id
JOIN public.gl_account ga
  ON ga.organisation_id = jl.organisation_id AND ga.id = jl.gl_account_id
WHERE ga.designation = 'RECEIPTS_CLEARING'
GROUP BY j.receipt_id, jl.branch_id
HAVING pg_catalog.sum(CASE WHEN jl.direction = 'CREDIT' THEN jl.functional_amount
                ELSE -jl.functional_amount END) <> 0

UNION ALL

SELECT 'RECEIPT_NOT_WHOLE',
       whole.id,
       NULL::uuid,
       whole.applied,
       CASE whole.status WHEN 'ALLOCATED' THEN whole.amount ELSE 0 END
FROM (
    SELECT p.id, p.status, p.amount,
           (SELECT coalesce(pg_catalog.sum(ra.amount), 0)
            FROM public.receipt_allocation ra
            WHERE ra.organisation_id = p.organisation_id
              AND ra.receipt_id = p.id
              AND ra.reversal_journal_id IS NULL) AS applied
    FROM proven p
    WHERE p.status IN ('ALLOCATED', 'REVERSED')
) AS whole
WHERE whole.applied <> CASE whole.status WHEN 'ALLOCATED' THEN whole.amount ELSE 0 END

UNION ALL

SELECT CASE coalesce(a.designation, w.designation)
           WHEN 'RECEIPTS_CLEARING' THEN 'RECEIPTS_ACCOUNT' ELSE 'PAYOUTS_ACCOUNT' END,
       NULL::uuid,
       coalesce(a.branch_id, w.branch_id),
       coalesce(a.net, 0),
       coalesce(w.amount, 0)
FROM accounts a
FULL JOIN waiting w ON w.designation = a.designation AND w.branch_id = a.branch_id
WHERE coalesce(a.net, 0) <> coalesce(w.amount, 0)

UNION ALL

SELECT 'TRANSIT_ACCOUNT',
       NULL::uuid,
       t.branch_id,
       t.net,
       coalesce(w.amount, 0)
FROM in_transit t
LEFT JOIN on_its_way w ON w.gl_account_id = t.gl_account_id AND w.branch_id = t.branch_id
WHERE t.net <> coalesce(w.amount, 0)
ORDER BY finding, branch_id, receipt_id;
