-- Realised FX proof: a restated settlement line against its realised line (issue #489, ADR 0058).
--
-- One row for every journal of one tenant, posted inside a date range, whose net realised amount
-- is not what its restated lines declare. A sound ledger returns ZERO rows. Read-only.
--
-- A year-end CLOSING journal (ADR 0059) is not a settlement and is never listed: it may clear a
-- non-zero realised balance and carries no market amount. (A REVERSAL of one is still checked
-- against it.) An OPENING journal (V71, #520, ADR 0061 B6) is not a settlement either: it may open
-- the realised account with a balance no settlement produced, and is never listed. (A REVERSAL of
-- one is still checked against it.)
--
-- A line that settles at carrying value keeps its market value in market_functional_amount (M) and
-- is booked at the carried value, its functional_amount (C). The engine writes one realised line
-- on the tenant's FX_REALISED account for |M - C|: on the restated line's side when M > C, on the
-- other side when M < C, none when they are equal. So, signed credit minus debit, the realised
-- account's net in the journal must equal the sum over its restated lines of
-- (M - C) for a CREDIT line and (C - M) for a DEBIT line. A reversal mirrors both and carries no
-- market amount, so only the realised line is listed there: a REVERSAL journal is checked against
-- the journal it reverses instead (its net must be the exact opposite). A journal is listed when:
--   * its net on the FX_REALISED account differs from the expectation above;
--   * a journal of any other type than REVERSAL, CLOSING or OPENING has a line on the FX_REALISED
--     account and no restated line.
--
-- Parameters, bound by name: :organisation_id, :from_date and :to_date (the posting date,
-- inclusive). Run it per period, never unbounded. With psql, pass the values quoted:
--   psql -v organisation_id="'<uuid>'" -v from_date="'2026-08-01'" -v to_date="'2026-08-31'" \
--        --csv -f journal-realised-fx.sql
--
-- Columns: journal_entry_id, entry_number, entry_type, posting_date, expected_net (credit minus
-- debit) and actual_net.

WITH net AS (
    SELECT je.id AS journal_entry_id,
           je.entry_number,
           je.entry_type,
           je.posting_date,
           je.reverses_journal_entry_id,
           COALESCE(sum(CASE WHEN jl.direction = 'CREDIT' THEN jl.functional_amount
                             ELSE -jl.functional_amount END)
                    FILTER (WHERE ga.designation = 'FX_REALISED'), 0) AS actual_net,
           COALESCE(sum(CASE WHEN jl.direction = 'CREDIT'
                             THEN jl.market_functional_amount - jl.functional_amount
                             ELSE jl.functional_amount - jl.market_functional_amount END)
                    FILTER (WHERE jl.market_functional_amount IS NOT NULL), 0) AS expected_net
    FROM public.journal_entry je
    JOIN public.journal_line jl
      ON jl.organisation_id = je.organisation_id AND jl.journal_entry_id = je.id
    JOIN public.gl_account ga
      ON ga.organisation_id = jl.organisation_id AND ga.id = jl.gl_account_id
    WHERE je.organisation_id = :organisation_id
      AND je.posting_date BETWEEN :from_date AND :to_date
    GROUP BY je.id, je.entry_number, je.entry_type, je.posting_date, je.reverses_journal_entry_id
)
SELECT n.journal_entry_id,
       n.entry_number,
       n.entry_type,
       n.posting_date,
       CASE WHEN n.entry_type = 'REVERSAL' THEN -COALESCE(orig.actual_net, 0)
            ELSE n.expected_net END AS expected_net,
       n.actual_net
FROM net n
LEFT JOIN LATERAL (
    SELECT COALESCE(sum(CASE WHEN jl.direction = 'CREDIT' THEN jl.functional_amount
                             ELSE -jl.functional_amount END), 0) AS actual_net
    FROM public.journal_line jl
    JOIN public.gl_account ga
      ON ga.organisation_id = jl.organisation_id AND ga.id = jl.gl_account_id
    WHERE jl.organisation_id = :organisation_id
      AND jl.journal_entry_id = n.reverses_journal_entry_id
      AND ga.designation = 'FX_REALISED'
) AS orig ON n.entry_type = 'REVERSAL'
WHERE (n.entry_type = 'REVERSAL' AND n.actual_net <> -COALESCE(orig.actual_net, 0))
   OR (n.entry_type NOT IN ('REVERSAL', 'CLOSING', 'OPENING') AND n.actual_net <> n.expected_net)
ORDER BY n.posting_date, n.entry_number;
