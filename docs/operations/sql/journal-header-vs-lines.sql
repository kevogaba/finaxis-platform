-- Journal integrity proof 1 of 3: header versus lines (issue #360, INV-4).
--
-- One row for every journal of one tenant, posted inside a date range, whose lines do not agree
-- with its header. A sound ledger returns ZERO rows. Read-only. See
-- docs/operations/journal-integrity-proofs.md for how to run it and read a row.
--
-- The database refuses a line that disagrees with its header about WHERE it is booked (V40), and
-- since V46 (issue #361) refuses at commit a new journal whose lines do not SUM to its header or do
-- not number line_count - for the application role. This query is the detector for what is written
-- past that: by the owner, under session_replication_role = replica, with the trigger disabled, or
-- by lines added later to a journal planted incomplete. A journal is listed when ANY of these
-- holds:
--   * the lines' debit total differs from total_debit_functional, or their credit total from
--     total_credit_functional;
--   * the lines' own debit total differs from their credit total. Implied by the first condition
--     while chk_journal_entry_balanced holds, and stated on its own so INV-4 is checked directly
--     (two debits under a balanced header, for example, fail both);
--   * the number of lines differs from line_count - a header with no lines at all included;
--   * a line's period, posting date, functional currency or branch differs from the header's. V40's
--     foreign key (rebuilt by V48) makes this impossible while it holds; the count is kept so a
--     dropped, NOT VALID or bypassed (session_replication_role = replica) key is still caught;
--   * the header's currency is not the functional currency and a line is in another currency.
--     Since V48 (issue #122, ADR 0050 decision 7) one journal may hold lines in several currencies:
--     the header's currency is the one every line shares, or the functional currency when they
--     are mixed, so a functional-currency header admits any mix and a foreign one admits only its
--     own. No key enforces this; the engine's verification read and this query do.
--
-- Parameters, bound by name: :organisation_id, :from_date and :to_date (the journal's posting
-- date, inclusive). Run it per period, never unbounded: the window is what keeps it an index range
-- scan on idx_journal_entry_posting_date, and each listed journal's lines are read through
-- uq_journal_line_entry_number. With psql, pass the values quoted:
--   psql -v organisation_id="'<uuid>'" -v from_date="'2026-08-01'" -v to_date="'2026-08-31'" \
--        --csv -f journal-header-vs-lines.sql
--
-- Columns: journal_entry_id, entry_number, posting_date, declared_lines (line_count),
-- present_lines, header_debit, header_credit, lines_debit, lines_credit and divergent_lines (the
-- lines that disagree with the header on a copied column).

SELECT je.id AS journal_entry_id,
       je.entry_number,
       je.posting_date,
       je.line_count AS declared_lines,
       agg.present_lines,
       je.total_debit_functional AS header_debit,
       je.total_credit_functional AS header_credit,
       agg.lines_debit,
       agg.lines_credit,
       agg.divergent_lines
FROM journal_entry je
CROSS JOIN LATERAL (
    SELECT count(*) AS present_lines,
           COALESCE(sum(jl.functional_amount) FILTER (WHERE jl.direction = 'DEBIT'), 0)
               AS lines_debit,
           COALESCE(sum(jl.functional_amount) FILTER (WHERE jl.direction = 'CREDIT'), 0)
               AS lines_credit,
           count(*) FILTER (
               WHERE jl.fiscal_period_id <> je.fiscal_period_id
                  OR jl.posting_date <> je.posting_date
                  OR (je.currency_code <> je.functional_currency_code
                      AND jl.currency_code <> je.currency_code)
                  OR jl.functional_currency_code <> je.functional_currency_code
                  OR jl.branch_id IS DISTINCT FROM je.branch_id
           ) AS divergent_lines
    FROM journal_line jl
    WHERE jl.organisation_id = je.organisation_id
      AND jl.journal_entry_id = je.id
) AS agg
WHERE je.organisation_id = :organisation_id
  AND je.posting_date BETWEEN :from_date AND :to_date
  AND (je.total_debit_functional <> agg.lines_debit
    OR je.total_credit_functional <> agg.lines_credit
    OR agg.lines_debit <> agg.lines_credit
    OR je.line_count <> agg.present_lines
    OR agg.divergent_lines > 0)
ORDER BY je.posting_date, je.entry_number;
