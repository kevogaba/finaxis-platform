-- The #361 candidate, measured as a benchmark variant before any migration commits to it: a
-- deferred constraint trigger that holds a journal to its lines once, at commit. It counts the
-- journal's lines and sums each side in functional currency, and refuses the commit when the count
-- is not the header's line_count or a side is not the header's total. The message names the
-- journal only: no amount leaves the database in an error.
CREATE FUNCTION public.fn_journal_entry_balanced()
    RETURNS trigger
    LANGUAGE plpgsql
    SECURITY INVOKER
    SET search_path = pg_catalog, public, pg_temp
AS $$
DECLARE
    present_lines integer;
    lines_debit numeric;
    lines_credit numeric;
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
        RAISE EXCEPTION USING
            ERRCODE = 'check_violation',
            CONSTRAINT = 'trg_journal_entry_balanced',
            MESSAGE = pg_catalog.format(
                'journal_entry %s does not agree with its lines at commit', NEW.id);
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER trg_journal_entry_balanced
    AFTER INSERT ON public.journal_entry
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    EXECUTE FUNCTION public.fn_journal_entry_balanced();
