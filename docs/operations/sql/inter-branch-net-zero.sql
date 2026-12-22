-- Inter-branch net-zero proof: a posting across branches must leave its INTER_BRANCH account
-- netting to zero (issue #519, ADR 0061 A1 and R5).
--
-- A posting that spans branches writes one balanced journal per branch, and each branch's journal
-- balances against the tenant's INTER_BRANCH account. Summed over every journal a request wrote,
-- those balancing lines must net to zero, because the request's debits and credits do. This file
-- returns the rows where they do not. A sound ledger returns ZERO rows. Read-only.
--
-- Two scopes, told apart by the scope column:
--   * TENANT: the whole tenant's net on the INTER_BRANCH account. Unbounded by date, so run it
--     when you need the total; the scheduled proof does not read it (the close guard reads the
--     same total from a checkpoint and the journal after it).
--   * REQUEST: one row per posting request posted inside the date range whose journals' net on the
--     INTER_BRANCH account is not zero, with the number of its primary journal (the lowest entry
--     number the request wrote). All journals of one request share a posting date, so a range of
--     posting dates holds whole requests.
--
-- Parameters, bound by name: :organisation_id, :from_date and :to_date (the posting date,
-- inclusive). Run the REQUEST part per period, never unbounded. With psql, pass the values quoted:
--   psql -v organisation_id="'<uuid>'" -v from_date="'2026-08-01'" -v to_date="'2026-08-31'" \
--        --csv -f inter-branch-net-zero.sql
--
-- Columns: scope, posting_request_id (NULL for TENANT), primary_entry_number (NULL for TENANT) and
-- net (debits minus credits, functional currency).

SELECT 'TENANT' AS scope,
       NULL::uuid AS posting_request_id,
       NULL::bigint AS primary_entry_number,
       sum(CASE WHEN jl.direction = 'DEBIT' THEN jl.functional_amount
                ELSE -jl.functional_amount END) AS net
FROM public.journal_line jl
JOIN public.gl_account ga
  ON ga.organisation_id = jl.organisation_id AND ga.id = jl.gl_account_id
WHERE jl.organisation_id = :organisation_id
  AND ga.designation = 'INTER_BRANCH'
HAVING sum(CASE WHEN jl.direction = 'DEBIT' THEN jl.functional_amount
                ELSE -jl.functional_amount END) <> 0

UNION ALL

SELECT 'REQUEST' AS scope,
       je.posting_request_id,
       min(je.entry_number) AS primary_entry_number,
       sum(CASE WHEN jl.direction = 'DEBIT' THEN jl.functional_amount
                ELSE -jl.functional_amount END) AS net
FROM public.journal_entry je
JOIN public.journal_line jl
  ON jl.organisation_id = je.organisation_id AND jl.journal_entry_id = je.id
JOIN public.gl_account ga
  ON ga.organisation_id = jl.organisation_id AND ga.id = jl.gl_account_id
WHERE je.organisation_id = :organisation_id
  AND ga.designation = 'INTER_BRANCH'
  AND je.posting_date BETWEEN :from_date AND :to_date
GROUP BY je.posting_request_id
HAVING sum(CASE WHEN jl.direction = 'DEBIT' THEN jl.functional_amount
                ELSE -jl.functional_amount END) <> 0
ORDER BY scope, primary_entry_number;
