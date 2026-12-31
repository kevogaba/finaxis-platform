-- Issue #612 (E6.9, epic #603): the daily interest of loans, and what is due.
-- Design authority: docs/database/lending-erd.md ("Daily interest (#612)") and ADR 0069 (N7, N8).
-- If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS.
--   1. loan_accrual_run: one day of one product version in one branch. It says how far the day's
--      batches are, what they came to, what was posted (whole units only) and what was carried on
--      to the next day.
--   2. loan_balance.accrued_ahead: interest that the balance already holds, or was relieved of,
--      and that no run has counted yet. An act on a loan first brings its interest up to
--      yesterday; the run then takes this amount into its day.
--   3. loan_balance.fees_charged_to: the due date up to which the charges of the instalments are
--      charged.
--
-- GRANTS. loan_accrual_run: after a REVOKE ALL, SELECT, INSERT and a column-level UPDATE of what a
-- run changes; whose day it is, is never rewritten. No DELETE. V141 already grants UPDATE on the
-- whole balance.
--
-- RE-RUNS. Not re-runnable (its pre-condition refuses a second run). Pre- and post-conditions are
-- asserted in-file. No data, no permission, no trigger (ADR 0024 does not apply). One transaction
-- under a 5 s lock timeout. No tenant has a loan yet, so nothing of theirs changes.

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = '${app-role}') THEN
        RAISE EXCEPTION 'V144: the application role does not exist; V42 creates it';
    END IF;
    IF pg_catalog.to_regclass('public.loan_balance') IS NULL THEN
        RAISE EXCEPTION 'V144: loan_balance does not exist; V141 creates it';
    END IF;
    IF pg_catalog.to_regclass('public.loan_accrual_run') IS NOT NULL THEN
        RAISE EXCEPTION 'V144: table loan_accrual_run already exists';
    END IF;
END $$;

CREATE TABLE public.loan_accrual_run (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    accrued_on DATE NOT NULL,
    loan_product_version_id UUID NOT NULL,
    branch_id UUID NOT NULL,
    status TEXT NOT NULL,
    last_loan_id UUID,
    loans INTEGER NOT NULL DEFAULT 0,
    total_accrued NUMERIC(23, 6) NOT NULL DEFAULT 0,
    carried_in NUMERIC(23, 6) NOT NULL,
    carried_out NUMERIC(23, 6),
    journal_entry_id UUID,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_loan_accrual_run_guid UNIQUE (guid),
    CONSTRAINT uq_loan_accrual_run_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_loan_accrual_run
        UNIQUE (organisation_id, loan_product_version_id, branch_id, accrued_on),
    CONSTRAINT fk_loan_accrual_run_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_loan_accrual_run_version
        FOREIGN KEY (organisation_id, loan_product_version_id)
        REFERENCES public.loan_product_version (organisation_id, id),
    CONSTRAINT fk_loan_accrual_run_branch
        FOREIGN KEY (organisation_id, branch_id) REFERENCES public.branch (organisation_id, id),
    CONSTRAINT fk_loan_accrual_run_last_loan
        FOREIGN KEY (organisation_id, last_loan_id)
        REFERENCES public.loan_account (organisation_id, id),
    CONSTRAINT fk_loan_accrual_run_journal_entry
        FOREIGN KEY (organisation_id, journal_entry_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT chk_loan_accrual_run_status CHECK (status IN ('RUNNING', 'POSTED')),
    CONSTRAINT chk_loan_accrual_run_loans CHECK (loans >= 0),
    -- Giving back what an undone payout had earned can make a day's sum, and so what is carried on,
    -- negative; nothing is posted until the days after it have made up for it.
    CONSTRAINT chk_loan_accrual_run_carried
        CHECK (carried_in < 1 AND (carried_out IS NULL OR carried_out < 1)),
    CONSTRAINT chk_loan_accrual_run_finished
        CHECK ((status = 'RUNNING') = (carried_out IS NULL)),
    CONSTRAINT chk_loan_accrual_run_journal
        CHECK (CASE
            WHEN status = 'RUNNING' THEN journal_entry_id IS NULL
            ELSE (journal_entry_id IS NOT NULL) = (carried_in + total_accrued - carried_out > 0)
                AND carried_in + total_accrued - carried_out >= 0
        END),
    CONSTRAINT chk_loan_accrual_run_row_version CHECK (row_version >= 0)
);

-- The days of a version in one branch are worked out one after the other.
CREATE UNIQUE INDEX uq_loan_accrual_run_running
    ON public.loan_accrual_run (organisation_id, loan_product_version_id, branch_id)
    WHERE status = 'RUNNING';
CREATE INDEX idx_loan_accrual_run_day
    ON public.loan_accrual_run (organisation_id, accrued_on, id);
-- The proofs look up the run of a journal.
CREATE INDEX idx_loan_accrual_run_journal
    ON public.loan_accrual_run (organisation_id, journal_entry_id)
    WHERE journal_entry_id IS NOT NULL;

ALTER TABLE public.loan_balance
    ADD COLUMN accrued_ahead NUMERIC(23, 6) NOT NULL DEFAULT 0,
    ADD COLUMN fees_charged_to DATE;

COMMENT ON TABLE public.loan_accrual_run IS
    'One calendar day''s interest of the loans of one product version in one branch (ADR 0069 '
    'N7). What was posted is carried_in + total_accrued - carried_out, in whole units.';
COMMENT ON COLUMN public.loan_accrual_run.total_accrued IS
    'What the day adds to the interest that loans owe; negative when more was given back.';
COMMENT ON COLUMN public.loan_balance.accrued_ahead IS
    'What the accrued interest gained or lost that no daily run has counted yet (N7).';
COMMENT ON COLUMN public.loan_balance.fees_charged_to IS
    'The due date up to which the charges of the instalments are charged; null before the first.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    planned CONSTANT text[] := ARRAY[
        'carried_out', 'journal_entry_id', 'last_loan_id', 'loans', 'row_version', 'status',
        'total_accrued', 'updated_at', 'updated_by'
    ];
    updatable text[];
    privilege text;
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.loan_accrual_run FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.loan_accrual_run TO %I', app_role);
    EXECUTE format('GRANT UPDATE (%s) ON TABLE public.loan_accrual_run TO %I',
        array_to_string(planned, ', '), app_role);

    FOREACH privilege IN ARRAY ARRAY['SELECT', 'INSERT']
    LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, 'public.loan_accrual_run', privilege)
        THEN
            RAISE EXCEPTION 'V144 post-condition failed: % must hold %', app_role, privilege;
        END IF;
    END LOOP;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
    LOOP
        IF pg_catalog.has_table_privilege(app_role, 'public.loan_accrual_run', privilege) THEN
            RAISE EXCEPTION 'V144 post-condition failed: % holds table-level %',
                app_role, privilege;
        END IF;
    END LOOP;
    SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name::text COLLATE "C")
    INTO updatable
    FROM information_schema.columns c
    WHERE c.table_schema = 'public' AND c.table_name = 'loan_accrual_run'
      AND pg_catalog.has_column_privilege(app_role, 'public.loan_accrual_run',
          c.column_name, 'UPDATE');
    IF updatable IS DISTINCT FROM planned THEN
        RAISE EXCEPTION 'V144 post-condition failed: % may update %', app_role, updatable;
    END IF;
END $$;
