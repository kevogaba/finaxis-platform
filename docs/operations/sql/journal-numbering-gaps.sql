-- Journal integrity proof 3 of 3: where the entry numbers stop being consecutive (issue #360).
--
-- journal-numbering-counter.sql says THAT a tenant's numbering is broken; this says WHERE. Over the
-- tenant's entry numbers in a window, ordered, entry_number - row_number() is zero while the
-- numbers are consecutive and grows by exactly the size of each gap. A row is returned at each
-- point where that offset changes: the first entry number after the gap, and how many numbers are
-- missing before it. A sound window returns ZERO rows. Read-only. See
-- docs/operations/journal-integrity-proofs.md.
--
-- Numbers are unique per tenant (uq_journal_entry_number), so the offset never falls and every
-- change is a gap. A gap AFTER the window's last entry is not seen here; the counter proof's
-- "highest entry number = next_value - 1" is what covers the tail.
--
-- The window is what keeps it bounded: the scan is a range over uq_journal_entry_number, already
-- in order. Use from_entry_number = 1 and a large to_entry_number for the whole sequence. A window
-- that does not start at 1 is judged against ITS OWN first number, so a window starting at N
-- expects N, N+1, ... and reports a first entry that is not N.
--
-- Parameters, bound by name: :organisation_id, :from_entry_number and :to_entry_number (both
-- inclusive). With psql, pass them quoted or bare as the type needs:
--   psql -v organisation_id="'<uuid>'" -v from_entry_number=1 \
--        -v to_entry_number=9223372036854775807 --csv -f journal-numbering-gaps.sql
--
-- Columns: first_entry_after_gap, expected_entry_number and missing_numbers.

WITH numbered AS (
    SELECT entry_number,
           entry_number - (row_number() OVER (ORDER BY entry_number) + :from_entry_number - 1)
               AS offset_from_expected
    FROM journal_entry
    WHERE organisation_id = :organisation_id
      AND entry_number BETWEEN :from_entry_number AND :to_entry_number
),
changes AS (
    SELECT entry_number,
           offset_from_expected,
           lag(offset_from_expected, 1, 0::bigint) OVER (ORDER BY entry_number) AS previous_offset
    FROM numbered
)
SELECT entry_number AS first_entry_after_gap,
       entry_number - (offset_from_expected - previous_offset) AS expected_entry_number,
       offset_from_expected - previous_offset AS missing_numbers
FROM changes
WHERE offset_from_expected <> previous_offset
ORDER BY entry_number;
