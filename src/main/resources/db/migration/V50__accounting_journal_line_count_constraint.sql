-- Issue #419: V13's append-guard trigger becomes a declarative key, so two tenants posting at once
-- no longer abort each other under SERIALIZABLE.
--
-- Transcribed from docs/database/accounting-erd.md (design authority) and decided in
-- docs/adr/0052-journal-line-count-constraint-replaces-append-guard.md, which amends ADR 0024.
--
-- ---------------------------------------------------------------------------------------------
-- Why V13's trigger goes
-- ---------------------------------------------------------------------------------------------
--
-- fn_journal_line_append_guard joins the statement's transition table to journal_entry. Its plan
-- reads journal_entry by a sequential scan or a full journal_entry_pkey scan, and under
-- SERIALIZABLE that read takes a relation-level SIREAD lock on journal_entry that covers EVERY
-- tenant's headers.
-- Any other tenant's concurrent journal_entry insert then forms a rw-conflict with it, and two
-- tenants that share nothing abort each other with SQLSTATE 40001 (measured in the ADR).
--
-- ---------------------------------------------------------------------------------------------
-- What replaces it
-- ---------------------------------------------------------------------------------------------
--
-- journal_line gains entry_line_count, a copy of its header's line_count, and the agreement key V40
-- built (rebuilt by V48) carries it: fk_journal_line_entry_agreement now ties a line to a header
-- declaring that same count. With V7's uq_journal_line_entry_number (organisation_id,
-- journal_entry_id, line_number) and chk_journal_line_number_within_count (line_number between 1
-- and entry_line_count), a journal can never hold more lines than its header declares: the line
-- numbered line_count + 1 fails the CHECK (23514), a repeated number fails the unique (23505), and
-- a line claiming another count fails the key (23503). A header's line_count cannot be updated
-- under its lines either (23503), which is the limit (a) of V13's header made real for every role.
-- The exact count and the sums are still V46's, at commit.
--
-- Nothing here is a trigger. The constraint is checked per row, by index probes on one tenant's
-- own rows, so it takes no relation lock.
--
-- ---------------------------------------------------------------------------------------------
-- Cost and refusal
-- ---------------------------------------------------------------------------------------------
--
-- Backfilling entry_line_count rewrites journal_line, and the key is rebuilt over both journal
-- tables, under ACCESS EXCLUSIVE with lock_timeout 5 s, as V40 and V48 do. It is meant for a ledger
-- that is small or empty. It refuses, naming the first offending line, to migrate a ledger
-- holding a line numbered above its header's count: a repair is an accounting decision, as in V13
-- and V40.
-- One transaction, not idempotent.

SET LOCAL lock_timeout = '5s';

-- ---------------------------------------------------------------------------------------------
-- Pre-conditions
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    offending_total BIGINT;
    offending_line UUID;
    offending_number INTEGER;
    declared_count INTEGER;
BEGIN
    IF to_regclass('public.journal_entry') IS NULL
       OR to_regclass('public.journal_line') IS NULL THEN
        RAISE EXCEPTION 'V50 expects journal_entry and journal_line (V7) to exist';
    END IF;
    IF EXISTS (SELECT 1 FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'journal_line'
                  AND column_name = 'entry_line_count') THEN
        RAISE EXCEPTION 'V50 refused: journal_line already has an entry_line_count column; this '
                        'migration creates it';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conrelid = 'public.journal_line'::regclass
                      AND conname = 'fk_journal_line_entry_agreement')
       OR NOT EXISTS (SELECT 1 FROM pg_constraint
                       WHERE conrelid = 'public.journal_entry'::regclass
                         AND conname = 'uq_journal_entry_line_agreement')
       OR NOT EXISTS (SELECT 1 FROM pg_constraint
                       WHERE conrelid = 'public.journal_line'::regclass
                         AND conname = 'uq_journal_line_entry_number')
       OR NOT EXISTS (SELECT 1 FROM pg_trigger
                       WHERE tgrelid = 'public.journal_line'::regclass
                         AND tgname = 'trg_journal_line_append_guard' AND NOT tgisinternal) THEN
        RAISE EXCEPTION 'V50 expects the agreement key (V40, V48), uq_journal_line_entry_number '
                        '(V7) and V13''s trg_journal_line_append_guard';
    END IF;

    SELECT count(*) OVER (), line.id, line.line_number, entry.line_count
      INTO offending_total, offending_line, offending_number, declared_count
    FROM journal_line line
    JOIN journal_entry entry
      ON entry.organisation_id = line.organisation_id AND entry.id = line.journal_entry_id
    WHERE line.line_number > entry.line_count
    ORDER BY line.id
    LIMIT 1;

    IF FOUND THEN
        RAISE EXCEPTION
            '% journal_line row(s) are numbered above their header''s line_count; the first is '
            'journal_line %, numbered % in a journal declaring line_count %'
            , offending_total, offending_line, offending_number, declared_count
        USING ERRCODE = 'check_violation',
              HINT = 'V50 does not constrain a ledger that already breaks the rule. Reconcile the '
                     'named journals first; a correcting reversal is an accounting decision, so '
                     'this migration deliberately does not repair them for you.';
    END IF;
END;
$$;

-- ---------------------------------------------------------------------------------------------
-- 1. The column: backfilled from the header, then NOT NULL, bounded by the line number
-- ---------------------------------------------------------------------------------------------

ALTER TABLE journal_line ADD COLUMN entry_line_count INTEGER;

UPDATE journal_line line
SET entry_line_count = entry.line_count
FROM journal_entry entry
WHERE entry.organisation_id = line.organisation_id
  AND entry.id = line.journal_entry_id;

ALTER TABLE journal_line
    ALTER COLUMN entry_line_count SET NOT NULL,
    ADD CONSTRAINT chk_journal_line_number_within_count
        CHECK (line_number BETWEEN 1 AND entry_line_count);

-- ---------------------------------------------------------------------------------------------
-- 2. The agreement key, rebuilt with the declared count (same names)
-- ---------------------------------------------------------------------------------------------

ALTER TABLE journal_line DROP CONSTRAINT fk_journal_line_entry_agreement;

ALTER TABLE journal_entry
    DROP CONSTRAINT uq_journal_entry_line_agreement,
    ADD CONSTRAINT uq_journal_entry_line_agreement UNIQUE (
        organisation_id, id, fiscal_period_id, posting_date, functional_currency_code, branch_key,
        line_count
    );

ALTER TABLE journal_line
    ADD CONSTRAINT fk_journal_line_entry_agreement
        FOREIGN KEY (
            organisation_id, journal_entry_id, fiscal_period_id, posting_date,
            functional_currency_code, branch_key, entry_line_count
        )
        REFERENCES journal_entry (
            organisation_id, id, fiscal_period_id, posting_date, functional_currency_code,
            branch_key, line_count
        );

-- ---------------------------------------------------------------------------------------------
-- 3. V13's trigger and its function
-- ---------------------------------------------------------------------------------------------

DROP TRIGGER trg_journal_line_append_guard ON journal_line;
DROP FUNCTION fn_journal_line_append_guard();

COMMENT ON COLUMN journal_line.entry_line_count IS
    'A copy of the header''s line_count, held equal by fk_journal_line_entry_agreement. With '
    'chk_journal_line_number_within_count and uq_journal_line_entry_number it bounds a journal to '
    'the lines its header declares, with no trigger (V50, #419).';
COMMENT ON CONSTRAINT chk_journal_line_number_within_count ON journal_line IS
    'A line is numbered from 1 up to its journal''s declared line count, so the line after the '
    'last is refused (23514). Replaces V13''s append guard (V50, #419).';
COMMENT ON CONSTRAINT uq_journal_entry_line_agreement ON journal_entry IS
    'Unique only because (organisation_id, id) already is. It exists to be the target of '
    'fk_journal_line_entry_agreement, so a line can be tied to its header''s period, posting '
    'date, functional currency, branch and declared line count, and carries posting_date for a '
    'future partitioning (V40; rebuilt without currency_code by V48 and with line_count by V50).';
COMMENT ON CONSTRAINT fk_journal_line_entry_agreement ON journal_line IS
    'A line belongs to a journal of its own tenant AND carries that journal''s fiscal period, '
    'posting date, functional currency, branch and declared line count, so the columns it '
    'denormalises cannot disagree with the header, and the header''s line_count cannot be updated '
    'under its lines. Not deferrable: checked per row. Says nothing about amounts or the exact '
    'count of lines, which are V46''s at commit (V40, V48, V50).';
COMMENT ON TABLE journal_line IS
    'One debit or credit against one GL account. Append-only under a hard no-update rule. It '
    'denormalises branch_id, fiscal_period_id, posting_date and functional_currency_code from its '
    'header so reads need no join, and fk_journal_line_entry_agreement holds the copies equal to '
    'the header''s (V40), so they cannot disagree at insert or drift by an UPDATE of either side. '
    'Its transaction currency_code is its account''s, held by fk_journal_line_account_currency '
    '(V48), and may differ from the header''s and from the other lines''. It carries the header''s '
    'declared line_count as entry_line_count, so a journal cannot hold more lines than declared '
    '(V50, replacing V13''s trigger). It does not hold the lines to the header''s totals or to '
    'its exact count: that is V46''s commit-time check, the posting engine''s verification read '
    'and the operational proof queries.';

-- ---------------------------------------------------------------------------------------------
-- Post-conditions
-- ---------------------------------------------------------------------------------------------

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_attribute
                    WHERE attrelid = 'public.journal_line'::regclass
                      AND attname = 'entry_line_count' AND attnotnull AND NOT attisdropped) THEN
        RAISE EXCEPTION 'V50 post-condition: journal_line.entry_line_count must be NOT NULL';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_trigger
                WHERE tgrelid = 'public.journal_line'::regclass AND NOT tgisinternal)
       OR to_regprocedure('public.fn_journal_line_append_guard()') IS NOT NULL THEN
        RAISE EXCEPTION 'V50 post-condition: V13''s trigger and function should be gone';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conrelid = 'public.journal_line'::regclass
                      AND conname = 'chk_journal_line_number_within_count'
                      AND contype = 'c' AND convalidated) THEN
        RAISE EXCEPTION 'V50 post-condition: chk_journal_line_number_within_count is missing';
    END IF;
    -- The key's columns, in order, by name: the last must be the declared line count on each side.
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint c
         WHERE c.conrelid = 'public.journal_entry'::regclass
           AND c.conname = 'uq_journal_entry_line_agreement' AND c.contype = 'u'
           AND ARRAY(SELECT a.attname::text
                       FROM unnest(c.conkey) WITH ORDINALITY AS k (attnum, ord)
                       JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = k.attnum
                      ORDER BY k.ord)
               = ARRAY['organisation_id', 'id', 'fiscal_period_id', 'posting_date',
                       'functional_currency_code', 'branch_key', 'line_count']) THEN
        RAISE EXCEPTION 'V50 post-condition: uq_journal_entry_line_agreement must be '
                        '(organisation_id, id, fiscal_period_id, posting_date, '
                        'functional_currency_code, branch_key, line_count)';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint c
         WHERE c.conrelid = 'public.journal_line'::regclass
           AND c.conname = 'fk_journal_line_entry_agreement'
           AND c.contype = 'f' AND c.convalidated AND NOT c.condeferrable
           AND c.confrelid = 'public.journal_entry'::regclass
           AND ARRAY(SELECT a.attname::text
                       FROM unnest(c.conkey) WITH ORDINALITY AS k (attnum, ord)
                       JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = k.attnum
                      ORDER BY k.ord)
               = ARRAY['organisation_id', 'journal_entry_id', 'fiscal_period_id', 'posting_date',
                       'functional_currency_code', 'branch_key', 'entry_line_count']
           AND ARRAY(SELECT a.attname::text
                       FROM unnest(c.confkey) WITH ORDINALITY AS k (attnum, ord)
                       JOIN pg_attribute a ON a.attrelid = c.confrelid AND a.attnum = k.attnum
                      ORDER BY k.ord)
               = ARRAY['organisation_id', 'id', 'fiscal_period_id', 'posting_date',
                       'functional_currency_code', 'branch_key', 'line_count']) THEN
        RAISE EXCEPTION 'V50 post-condition: fk_journal_line_entry_agreement must end in '
                        'entry_line_count, referencing the key that ends in line_count';
    END IF;
    IF EXISTS (SELECT 1 FROM journal_line WHERE entry_line_count IS NULL) THEN
        RAISE EXCEPTION 'V50 post-condition: a journal_line row has no entry_line_count';
    END IF;
END;
$$;
