-- Issue #360: a journal line agrees with its header, structurally, and a line in the functional
-- currency converts at par.
--
-- Transcribed from docs/database/accounting-erd.md ("Header agreement and the journal proofs
-- (V40)"), which is the design authority. If this file and that document disagree, this file is
-- wrong. Correct the migration to match it (forward-only, in a later version) rather than quietly
-- diverging.
--
-- ---------------------------------------------------------------------------------------------
-- What this closes
-- ---------------------------------------------------------------------------------------------
--
-- journal_line denormalises five columns from its header - fiscal_period_id, posting_date,
-- currency_code, functional_currency_code and branch_id - because every reporting read filters and
-- groups on the line alone. V7 tied the period and the branch only to a VALID row of the tenant,
-- never to ITS header's, and tied the date and the currencies to nothing, so a line could be filed
-- against another period, posting date, currency pair or branch than the journal it belongs to, and
-- only the posting engine's verification read (PostingEngine.verifyHeaderAgainstLines, at write
-- time) noticed. V7's own comment on journal_line calls the copies safe "only because" rows never
-- change, a premise the schema does not enforce. This migration makes the agreement a foreign key.
--
-- It also constrains the dual-currency columns, which V7 left free apart from positivity: a line
-- whose transaction currency IS the functional currency now has to carry amount = functional_amount
-- and exchange_rate = 1. Until #122 posts lines in other currencies that is every line the engine
-- writes, and a second writer, a conversion defect or hand SQL could otherwise produce a line of
-- 100 with a rate of 7 and a functional amount of 777, which balances in the wrong amounts.
--
-- ---------------------------------------------------------------------------------------------
-- What this does NOT close
-- ---------------------------------------------------------------------------------------------
--
-- It does not make the journal balance in the database: whether the lines sum to the header's
-- totals, and whether a journal holds exactly the lines it declares, are still the engine's
-- verification read and the operational proof queries under docs/operations/sql/ (commit-time
-- enforcement is #361). It does not make the journal tables immutable (#359). It does not check
-- that posting_date lies inside the period's dates, that the period was open, or that a journal
-- agrees with its posting_request. The ERD lists each of these, with what detects it.
--
-- ---------------------------------------------------------------------------------------------
-- Design
-- ---------------------------------------------------------------------------------------------
--
-- No trigger. A generated column, a unique key, a foreign key and three CHECKs, all declarative
-- (docs/adr/0024-journal-line-append-guard-and-trigger-policy.md does not apply).
--
-- branch_key. A composite foreign key is MATCH SIMPLE by default: a NULL in ANY referencing column
-- skips the check for the row, so putting branch_id itself in the key would exempt exactly the
-- head-office and tenant-level lines, which carry no branch. MATCH FULL refuses a key that
-- contains a NULL, which would forbid them. Both tables therefore compute the same NOT NULL value
-- from branch_id (the branch, or the all-zero UUID for "no branch") and the key uses that, so NULL
-- matches NULL and a NULL line under a branched header is refused in both directions. It is STORED
-- because a virtual generated column cannot be part of a key.
--
-- The two *_branch_not_nil CHECKs keep the all-zero UUID from also being a real branch, which would
-- make that branch match every branchless line of its tenant. branch.id defaults to uuidv7(), so
-- no such branch exists, and the CHECKs turn "nobody will insert it" into a constraint.
--
-- fk_journal_line_entry (V7) is DROPPED and replaced, not kept beside the new key. The new key
-- already names the same tenant and the same journal, so keeping both would make every inserted
-- line pay two lookups for one fact and leave two foreign keys between the same two tables, which
-- jOOQ's generator names ambiguously. Violations it used to report under that name are reported
-- under fk_journal_line_entry_agreement.
--
-- uq_journal_entry_line_agreement is unique only because (organisation_id, id) already is; it
-- exists to be the key's target. It leads with organisation_id and carries posting_date, so a
-- journal_line foreign key to a range-partitioned journal_entry would not need the child re-keyed.
-- That does NOT make either table partitionable today: both primary keys are (id), and PostgreSQL
-- refuses a unique constraint on a partitioned table that omits the partition column.
--
-- The foreign key is NOT DEFERRABLE, so it is checked as each row is inserted and, in particular,
-- before the statement-level trg_journal_line_append_guard (V13) runs. The cross-tenant tests rely
-- on that ordering.
--
-- ---------------------------------------------------------------------------------------------
-- How it runs
-- ---------------------------------------------------------------------------------------------
--
-- Transactional. ADD COLUMN ... GENERATED ... STORED rewrites the table under ACCESS EXCLUSIVE, so
-- the migration is meant to run while the journal tables are small or empty, which they are in the
-- greenfield. A rewrite on a large live table would need a different plan (a nullable column
-- backfilled in batches, then NOT VALID and VALIDATE CONSTRAINT), and this file does not pretend to
-- be it. For the same reason it does not use NOT VALID: that split exists to shorten a validating
-- scan under a weaker lock, and the rewrite has already taken the stronger one for the whole
-- transaction.
--
-- Lock wait, bounded (the V29 precedent). The ACCESS EXCLUSIVE request queues behind any open
-- transaction that touches the table, and every statement arriving meanwhile queues behind it;
-- SET LOCAL lock_timeout bounds that to five seconds. If the lock is not granted in time the ALTER
-- fails with SQLSTATE 55P03, the transaction rolls back, this file included, and the operator
-- retries the deploy.
--
-- Not idempotent, deliberately. Flyway applies it once, and it is one transaction, so a
-- half-applied run cannot exist; ADD COLUMN and ADD CONSTRAINT have no IF NOT EXISTS, and wrapping
-- every ALTER in guarded DO blocks would hide the DDL a reviewer needs to read. The post-condition
-- block at the end is what fails loudly if a hand-run left the shape wrong.
--
-- The ledger is proven before it is constrained. ADD CONSTRAINT validates existing rows and would
-- fail on a violation anyway, but with a bare constraint name and no way to find the row. So a DO
-- block first counts the rows that would fail each constraint and raises, naming the count and the
-- first offender. It REFUSES rather than repairs, as V13 does: which side of a disagreement is
-- wrong, and what the correcting reversal should say, is an accounting decision a migration must
-- not guess at. Production cannot hold such a row - the engine writes both sides from one prepared
-- set and re-reads them in the same transaction - so the check is expected to pass everywhere, and
-- on a fresh database it reads empty tables. A DO block afterwards asserts the finished shape.

SET LOCAL lock_timeout = '5s';

-- ---------------------------------------------------------------------------------------------
-- Pre-conditions: refuse to constrain a ledger that already breaks the constraints
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    disagreeing BIGINT;
    first_disagreeing UUID;
    identity_breaches BIGINT;
    first_identity_breach UUID;
    nil_branches BIGINT;
BEGIN
    IF to_regclass('public.journal_entry') IS NULL
       OR to_regclass('public.journal_line') IS NULL THEN
        RAISE EXCEPTION 'V40 expects journal_entry and journal_line (V7) to exist';
    END IF;

    SELECT count(*), (array_agg(line.id))[1]
      INTO disagreeing, first_disagreeing
    FROM journal_line line
    JOIN journal_entry entry
      ON entry.organisation_id = line.organisation_id
     AND entry.id = line.journal_entry_id
    WHERE line.fiscal_period_id <> entry.fiscal_period_id
       OR line.posting_date <> entry.posting_date
       OR line.currency_code <> entry.currency_code
       OR line.functional_currency_code <> entry.functional_currency_code
       OR line.branch_id IS DISTINCT FROM entry.branch_id;
    IF disagreeing > 0 THEN
        RAISE EXCEPTION
            'V40 refused: % journal_line row(s) disagree with their journal_entry on period, '
            'posting date, currency, functional currency or branch (first journal_line: %). '
            'Repairing a journal is an accounting decision (a correcting reversal), not a '
            'migration''s; see docs/database/accounting-erd.md, "Header agreement".',
            disagreeing, first_disagreeing
            USING ERRCODE = 'check_violation';
    END IF;

    SELECT count(*), (array_agg(line.id))[1]
      INTO identity_breaches, first_identity_breach
    FROM journal_line line
    WHERE line.currency_code = line.functional_currency_code
      AND NOT (line.amount = line.functional_amount AND line.exchange_rate = 1);
    IF identity_breaches > 0 THEN
        RAISE EXCEPTION
            'V40 refused: % journal_line row(s) are in the functional currency but do not '
            'convert at par (amount <> functional_amount or exchange_rate <> 1); first '
            'journal_line: %.',
            identity_breaches, first_identity_breach
            USING ERRCODE = 'check_violation';
    END IF;

    SELECT (SELECT count(*) FROM journal_entry
             WHERE branch_id = '00000000-0000-0000-0000-000000000000')
         + (SELECT count(*) FROM journal_line
             WHERE branch_id = '00000000-0000-0000-0000-000000000000')
      INTO nil_branches;
    IF nil_branches > 0 THEN
        RAISE EXCEPTION
            'V40 refused: % journal row(s) carry the all-zero branch identifier, which the '
            'branch key reserves for "no branch".', nil_branches
            USING ERRCODE = 'check_violation';
    END IF;
END
$$;

-- ---------------------------------------------------------------------------------------------
-- The NULL-safe branch key, on both tables
-- ---------------------------------------------------------------------------------------------

ALTER TABLE journal_entry
    ADD COLUMN branch_key UUID NOT NULL GENERATED ALWAYS AS (
        COALESCE(branch_id, '00000000-0000-0000-0000-000000000000'::uuid)
    ) STORED,
    ADD CONSTRAINT chk_journal_entry_branch_not_nil
        CHECK (branch_id IS DISTINCT FROM '00000000-0000-0000-0000-000000000000');

ALTER TABLE journal_line
    ADD COLUMN branch_key UUID NOT NULL GENERATED ALWAYS AS (
        COALESCE(branch_id, '00000000-0000-0000-0000-000000000000'::uuid)
    ) STORED,
    ADD CONSTRAINT chk_journal_line_branch_not_nil
        CHECK (branch_id IS DISTINCT FROM '00000000-0000-0000-0000-000000000000');

-- ---------------------------------------------------------------------------------------------
-- The agreement key
-- ---------------------------------------------------------------------------------------------

ALTER TABLE journal_entry
    ADD CONSTRAINT uq_journal_entry_line_agreement UNIQUE (
        organisation_id, id, fiscal_period_id, posting_date, currency_code,
        functional_currency_code, branch_key
    );

ALTER TABLE journal_line
    DROP CONSTRAINT fk_journal_line_entry,
    ADD CONSTRAINT fk_journal_line_entry_agreement
        FOREIGN KEY (
            organisation_id, journal_entry_id, fiscal_period_id, posting_date, currency_code,
            functional_currency_code, branch_key
        )
        REFERENCES journal_entry (
            organisation_id, id, fiscal_period_id, posting_date, currency_code,
            functional_currency_code, branch_key
        ),
    ADD CONSTRAINT chk_journal_line_same_currency_identity
        CHECK (
            currency_code <> functional_currency_code
            OR (amount = functional_amount AND exchange_rate = 1)
        );

-- ---------------------------------------------------------------------------------------------
-- Comments
-- ---------------------------------------------------------------------------------------------

COMMENT ON COLUMN journal_entry.branch_key IS
    'Generated, never written: branch_id, or the all-zero UUID when the journal has no branch. '
    'The NULL-safe form of the branch, so fk_journal_line_entry_agreement can compare it - a '
    'composite foreign key skips any row with a NULL in it (V40).';
COMMENT ON COLUMN journal_line.branch_key IS
    'Generated, never written: branch_id, or the all-zero UUID when the line has no branch. Its '
    'value must equal the header''s, which fk_journal_line_entry_agreement enforces (V40).';
COMMENT ON CONSTRAINT chk_journal_entry_branch_not_nil ON journal_entry IS
    'The all-zero UUID stands for "no branch" in branch_key, so no row may name it as a real one.';
COMMENT ON CONSTRAINT chk_journal_line_branch_not_nil ON journal_line IS
    'The all-zero UUID stands for "no branch" in branch_key, so no row may name it as a real one.';
COMMENT ON CONSTRAINT uq_journal_entry_line_agreement ON journal_entry IS
    'Unique only because (organisation_id, id) already is. It exists to be the target of '
    'fk_journal_line_entry_agreement, so a line can be tied to its header''s period, posting '
    'date, currency pair and branch, and carries posting_date for a future partitioning (V40).';
COMMENT ON CONSTRAINT fk_journal_line_entry_agreement ON journal_line IS
    'Replaces V7''s fk_journal_line_entry. A line belongs to a journal of its own tenant AND '
    'carries that journal''s fiscal period, posting date, currency, functional currency and '
    'branch, so the columns it denormalises for the reporting reads cannot disagree with the '
    'header. Not deferrable: checked per row, before the V13 append guard. Says nothing about '
    'amounts, the line count or the period''s dates (V40).';
COMMENT ON CONSTRAINT chk_journal_line_same_currency_identity ON journal_line IS
    'A line in the functional currency converts to itself at par. Relaxed deliberately by #122 for '
    'lines in other currencies; it says nothing about them (V40).';
COMMENT ON TABLE journal_line IS
    'One debit or credit against one GL account. Append-only under a hard no-update rule. It '
    'denormalises branch_id, fiscal_period_id, posting_date and the currency codes from its '
    'header so reads need no join, and from V40 fk_journal_line_entry_agreement holds the copies '
    'equal to the header''s, so they cannot disagree at insert or drift by an UPDATE of either '
    'side. It does not hold the lines to the header''s totals: that is the posting engine''s '
    'verification read and the operational proof queries.';

-- ---------------------------------------------------------------------------------------------
-- Post-conditions: the finished shape
-- ---------------------------------------------------------------------------------------------

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conrelid = 'journal_line'::regclass
                      AND conname = 'fk_journal_line_entry_agreement' AND contype = 'f'
                      AND convalidated AND NOT condeferrable) THEN
        RAISE EXCEPTION 'V40 post-condition: fk_journal_line_entry_agreement is missing, not '
                        'validated or deferrable';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_constraint
                WHERE conrelid = 'journal_line'::regclass
                  AND conname = 'fk_journal_line_entry') THEN
        RAISE EXCEPTION 'V40 post-condition: fk_journal_line_entry should have been replaced';
    END IF;
    IF (SELECT count(*) FROM pg_constraint
         WHERE conname IN ('chk_journal_line_same_currency_identity',
                           'chk_journal_line_branch_not_nil',
                           'chk_journal_entry_branch_not_nil',
                           'uq_journal_entry_line_agreement')
           AND convalidated) <> 4 THEN
        RAISE EXCEPTION 'V40 post-condition: a V40 constraint is missing or not validated';
    END IF;
    IF (SELECT count(*) FROM pg_attribute
         WHERE attrelid IN ('journal_entry'::regclass, 'journal_line'::regclass)
           AND attname = 'branch_key' AND attgenerated = 's' AND attnotnull) <> 2 THEN
        RAISE EXCEPTION 'V40 post-condition: branch_key must be a NOT NULL stored generated '
                        'column on both journal tables';
    END IF;
END
$$;
