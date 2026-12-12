-- Issue #438: the manual-journal list filters by posting date (GET
-- /api/v1/accounting/manual-journals takes optional from and to, inclusive, on
-- manual_journal.posting_date). ADR 0051 deferred the
-- filter until an index existed; this is that index.
--
-- WHAT IT ADDS. One partial index, idx_manual_journal_organisation_posting_date, on
-- (organisation_id, posting_date) WHERE posting_date IS NOT NULL. posting_date is nullable (a draft
-- need not have one) and a date range never matches NULL, so the index holds only dated rows, which
-- is exactly what a range reads. The unfiltered list does not use it.
--
-- manual_journal is a low-volume table (a tenant's hand-entered adjustments), so the index is built
-- in this transaction (not CONCURRENTLY) under a bounded lock wait, as V45 does for gl_account. No
-- trigger, no data change, no table (so no grant to the application role is needed). Not
-- idempotent, on purpose (V43 and V47's precedent): an index of that name already present fails
-- the precondition.

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = 'public' AND table_name = 'manual_journal'
          AND column_name = 'posting_date' AND is_nullable = 'YES'
    ) THEN
        RAISE EXCEPTION 'Expected public.manual_journal.posting_date to exist and be nullable';
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_class
        WHERE relname = 'idx_manual_journal_organisation_posting_date'
          AND relnamespace = 'public'::regnamespace
    ) THEN
        RAISE EXCEPTION 'idx_manual_journal_organisation_posting_date already exists';
    END IF;
END $$;

CREATE INDEX idx_manual_journal_organisation_posting_date
    ON public.manual_journal (organisation_id, posting_date)
    WHERE posting_date IS NOT NULL;

COMMENT ON INDEX public.idx_manual_journal_organisation_posting_date IS
    'Serves the manual-journal list''s posting-date range (from, to). Partial: a draft with no '
    'posting date is outside any range. Issue #438.';

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_index i
        JOIN pg_catalog.pg_class c ON c.oid = i.indexrelid
        WHERE c.relname = 'idx_manual_journal_organisation_posting_date'
          AND c.relnamespace = 'public'::regnamespace
          AND i.indisvalid AND i.indpred IS NOT NULL
    ) THEN
        RAISE EXCEPTION 'idx_manual_journal_organisation_posting_date is missing, invalid or not '
            'partial';
    END IF;
    IF pg_catalog.pg_get_indexdef('public.idx_manual_journal_organisation_posting_date'::regclass)
        NOT LIKE '%(organisation_id, posting_date)%WHERE (posting_date IS NOT NULL)'
    THEN
        RAISE EXCEPTION 'idx_manual_journal_organisation_posting_date has an unexpected definition';
    END IF;
END $$;
