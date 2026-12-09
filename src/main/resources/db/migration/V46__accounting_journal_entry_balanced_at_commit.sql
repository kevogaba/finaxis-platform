-- V46: a journal balances against its lines at commit (issue #361, ADR 0047).
--
-- ---------------------------------------------------------------------------------------------
-- What this closes
-- ---------------------------------------------------------------------------------------------
--
-- chk_journal_entry_balanced keeps a HEADER balanced (total_debit_functional =
-- total_credit_functional). PostingEngine.verifyHeaderAgainstLines checks, inside the posting
-- transaction, that the LINES sum to that header. Until this migration nothing in the database held
-- the lines to the header. A writer that bypassed the engine could commit a header declaring
-- 100.00 a side over lines summing to 90.00 and 100.00, or over no lines at all (V40's "not
-- enforced" list). The scheduled header-versus-lines proof (accounting-proof-sweep, #361's first
-- half) detected it, a day late.
--
-- trg_journal_entry_balanced refuses such a commit. Once per journal inserted in the transaction,
-- at COMMIT, it counts the journal's lines and sums each side in functional currency. It raises
-- when the count is not line_count or a side is not the header's total. With
-- chk_journal_entry_balanced, that makes every committed journal balanced line by line. V13 (no
-- line may be appended past line_count) and V42 (the application may not UPDATE or DELETE a
-- journal row) keep it so afterwards.
--
-- ---------------------------------------------------------------------------------------------
-- Why a deferred constraint trigger, which ADR 0024 condition four used to refuse
-- ---------------------------------------------------------------------------------------------
--
-- The property is not true at any single statement. A journal is a header and its lines, written
-- by separate statements in one transaction, and between the header and its last line it is
-- legitimately unbalanced. An immediate trigger must either refuse correct postings or carry a
-- weaker predicate, which is why V13 carries "no more than declared" and cannot see an
-- under-count. A deferred check is the only form that can state this property. ADR 0047 amends
-- condition four for exactly this case and records the cost, measured by the #119 posting
-- benchmark (variant journal-balance-trigger): below the harness's resolution at 2, 10 and 200
-- legs, with no added serialization conflicts. Its read is an index range over the journal's own
-- lines (uq_journal_line_entry_number), which no other transaction writes.
--
-- The remaining conditions hold:
--   (1) no CHECK, index, foreign key, exclusion or immediate trigger can state it (above);
--   (2) it restates what the engine already enforces, so no correct caller can observe it;
--   (3) it only refuses: it writes nothing and returns NULL;
--   (5) its limits are below, in ADR 0047 and in docs/database/accounting-erd.md.
--
-- ---------------------------------------------------------------------------------------------
-- Limits, stated rather than glossed
-- ---------------------------------------------------------------------------------------------
--
-- (1) INSERT only. Since V42 the application role cannot UPDATE journal_entry or journal_line. A
--     committed journal cannot be rewritten into imbalance by the application, and an owner's
--     UPDATE is outside what any trigger binds (limit 2).
-- (2) The owner and superusers are not bound. The owner can ALTER TABLE ... DISABLE TRIGGER. A
--     superuser can SET session_replication_role = replica, which skips every trigger, constraint
--     triggers included. Both are V13's and V42's limit too. The application holds neither;
--     Flyway's credentials are the owner's alone.
-- (3) SET CONSTRAINTS ... IMMEDIATE does not bypass it. It moves the check to the end of the
--     current statement, where a journal still being built fails.
-- (4) It names the transaction's journal, not the statement that broke it. That is acceptable
--     because no correct caller reaches it: the engine's verification read refuses the same
--     journal earlier, at the statement, with an accounting error code. This is the backstop for
--     writers that skip the engine.
-- (5) It does not replace the detector. The scheduled proof keeps running for what this cannot
--     see: a write by an unbound role (limit 2).
--
-- ERRCODE check_violation (23514), as V13 does, so a refusal lands in the class of the CHECK
-- constraints beside it. Raised at COMMIT, the application's JdbcTransactionManager translates it
-- into a DataIntegrityViolationException from commit(). That is not a ConcurrencyFailureException,
-- so PostingTransactionBoundary does not retry it. The message carries the journal id and never an
-- amount.
--
-- SECURITY INVOKER with a pinned search_path, every table and function schema-qualified (#405):
-- the function reads only journal_line, which the application role may read, and an object planted
-- in platform_runtime or pg_temp cannot stand in for one it names.
--
-- ---------------------------------------------------------------------------------------------
-- The ledger is proven first
-- ---------------------------------------------------------------------------------------------
--
-- CREATE TRIGGER does not evaluate existing rows. The migration therefore checks every journal
-- with the trigger's own predicate and refuses to install it over a ledger that already breaks
-- it, naming the count and the first offender, as V13 and V40 do. A repair is an accounting
-- decision (which row is wrong, what the correcting reversal says), not something a migration may
-- guess. Production cannot have produced such a journal, since every journal is written by
-- PostingEngine.writeJournal and verified in the same transaction, so the check is expected to
-- pass. It reads every journal once. On a large ledger that is a full scan of journal_line under
-- the migration's lock, and it is the price of not installing a guard that lies.
--
-- One transaction, applied once; not idempotent (CREATE without IF NOT EXISTS), so a pre-existing
-- function or trigger of either name fails the migration rather than being silently accepted.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    offending_entry UUID;
    offending_total BIGINT;
BEGIN
    SELECT pg_catalog.count(*) OVER (), entry.id
      INTO offending_total, offending_entry
    FROM public.journal_entry entry
    CROSS JOIN LATERAL (
        SELECT pg_catalog.count(*) AS present,
               COALESCE(pg_catalog.sum(line.functional_amount)
                   FILTER (WHERE line.direction = 'DEBIT'), 0) AS debit,
               COALESCE(pg_catalog.sum(line.functional_amount)
                   FILTER (WHERE line.direction = 'CREDIT'), 0) AS credit
        FROM public.journal_line line
        WHERE line.organisation_id = entry.organisation_id
          AND line.journal_entry_id = entry.id
    ) lines
    WHERE lines.present <> entry.line_count
       OR lines.debit <> entry.total_debit_functional
       OR lines.credit <> entry.total_credit_functional
    ORDER BY entry.id
    LIMIT 1;

    IF FOUND THEN
        RAISE EXCEPTION
            '% journal(s) already disagree with their lines; the first is journal_entry %'
            , offending_total, offending_entry
        USING ERRCODE = 'check_violation',
              HINT = 'V46 does not install a commit-time balance check over a ledger that already '
                     'violates it. Reconcile the named journals first; see '
                     'docs/operations/journal-integrity-proofs.md.';
    END IF;
END;
$$;

CREATE FUNCTION public.fn_journal_entry_balanced() RETURNS trigger
    LANGUAGE plpgsql
    SECURITY INVOKER
    SET search_path = pg_catalog, public, pg_temp
AS $$
DECLARE
    present_lines BIGINT;
    lines_debit NUMERIC;
    lines_credit NUMERIC;
BEGIN
    SELECT pg_catalog.count(*),
           COALESCE(pg_catalog.sum(line.functional_amount)
               FILTER (WHERE line.direction = 'DEBIT'), 0),
           COALESCE(pg_catalog.sum(line.functional_amount)
               FILTER (WHERE line.direction = 'CREDIT'), 0)
      INTO present_lines, lines_debit, lines_credit
    FROM public.journal_line line
    WHERE line.organisation_id = NEW.organisation_id
      AND line.journal_entry_id = NEW.id;

    IF present_lines <> NEW.line_count
        OR lines_debit <> NEW.total_debit_functional
        OR lines_credit <> NEW.total_credit_functional THEN
        RAISE EXCEPTION
            'journal_entry % does not agree with its lines at commit', NEW.id
        USING ERRCODE = 'check_violation',
              CONSTRAINT = 'trg_journal_entry_balanced',
              HINT = 'A journal commits with exactly line_count lines whose debits and credits '
                     'equal its header totals. Post through the engine.';
    END IF;

    -- AFTER ROW, deferred: the return value is ignored, and NULL is the convention for saying so.
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER trg_journal_entry_balanced
    AFTER INSERT ON public.journal_entry
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    EXECUTE FUNCTION public.fn_journal_entry_balanced();

COMMENT ON FUNCTION public.fn_journal_entry_balanced() IS
    'Refuses, at commit, a journal whose journal_line rows do not number line_count or do not sum '
    'to total_debit_functional and total_credit_functional. One indexed aggregate per journal. '
    'Raises check_violation (23514) naming the journal, never an amount. SECURITY INVOKER with a '
    'pinned search_path. Issue #361, ADR 0047.';
COMMENT ON TRIGGER trg_journal_entry_balanced ON public.journal_entry IS
    'The schema''s second trigger, beside V13''s append guard: holds every journal to its lines at '
    'commit. Deferred because a journal is only whole at the end of its transaction (ADR 0047 '
    'amends ADR 0024 condition four). Binds the application role; the owner and superusers can '
    'disable it, so the scheduled header-versus-lines proof keeps running.';

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM pg_catalog.pg_trigger trigger_row
        JOIN pg_catalog.pg_class relation ON relation.oid = trigger_row.tgrelid
        JOIN pg_catalog.pg_namespace namespace ON namespace.oid = relation.relnamespace
        WHERE namespace.nspname = 'public'
          AND relation.relname = 'journal_entry'
          AND trigger_row.tgname = 'trg_journal_entry_balanced'
          AND trigger_row.tgconstraint <> 0
          AND trigger_row.tgdeferrable
          AND trigger_row.tginitdeferred
          AND trigger_row.tgenabled = 'O'
    ) THEN
        RAISE EXCEPTION 'V46 post-condition failed: trg_journal_entry_balanced is not a deferred, '
                        'enabled constraint trigger on public.journal_entry';
    END IF;
END;
$$;
