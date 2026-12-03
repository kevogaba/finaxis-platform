-- Journal integrity proof 2 of 3: the entry-number counter (issue #360, gapless numbering).
--
-- Entry numbers are allocated gaplessly per tenant from reference_sequence code JOURNAL, under a
-- row lock, in the posting transaction (ADR 0020). If that held, then for one tenant
--
--     count(journal_entry) = max(entry_number) = reference_sequence.next_value - 1
--
-- with all three zero for a tenant that has posted nothing (next_value is then 1). This returns one
-- row for the tenant when any of the three disagrees, or when the tenant has no JOURNAL counter at
-- all (its first posting would have nothing to lock). A sound tenant returns ZERO rows. Read-only.
-- See docs/operations/journal-integrity-proofs.md.
--
-- It reads the journals and the counter in ONE statement, so both come from one snapshot: a posting
-- in flight moves the journal and the counter in one transaction, so a reader sees both or neither.
-- count(*) and max() are one index-only scan of uq_journal_entry_number for the tenant, which is
-- why this takes no date window; the question is about the whole sequence. Where it reports a row,
-- journal-numbering-gaps.sql finds WHERE the sequence breaks.
--
-- Parameter, bound by name: :organisation_id. With psql, pass it quoted:
--   psql -v organisation_id="'<uuid>'" --csv -f journal-numbering-counter.sql
--
-- Columns: journal_count, highest_entry_number, counter_next_value (NULL when the tenant has no
-- JOURNAL counter) and last_allocated_number (counter_next_value - 1).

WITH journals AS (
    SELECT count(*) AS journal_count,
           COALESCE(max(entry_number), 0) AS highest_entry_number
    FROM journal_entry
    WHERE organisation_id = :organisation_id
),
counter AS (
    SELECT next_value
    FROM reference_sequence
    WHERE organisation_id = :organisation_id
      AND sequence_code = 'JOURNAL'
)
SELECT journals.journal_count,
       journals.highest_entry_number,
       counter.next_value AS counter_next_value,
       counter.next_value - 1 AS last_allocated_number
FROM journals
LEFT JOIN counter ON TRUE
WHERE counter.next_value IS NULL
   OR journals.journal_count <> journals.highest_entry_number
   OR journals.highest_entry_number <> counter.next_value - 1;
