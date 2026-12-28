-- Issue #592 (E5.7, epic #585): the daily interest of savings and its payment.
-- Design authority: docs/database/deposits-erd.md ("Savings interest (#592)") and ADR 0068 (N5).
-- If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS.
--   1. interest_accrual_run: one day of one product in one branch. It says how far the day's
--      batches are, what they came to, what was posted (whole units only) and what was carried on
--      to the next day.
--   2. deposit_movement.accrued_interest_change: by how much a movement moved the interest an
--      account has earned and not been paid. An INTEREST movement takes away what it pays, tax
--      included; an OPENING one brings in what the old books owed. Null for every other type.
--   3. deposit_opening_line.accrued_interest: that amount, as the opening batch states it.
--   4. The journal entry type ACCRUAL: the interest of a day that is over, dated on that day.
--
-- GRANTS. interest_accrual_run: after a REVOKE ALL, SELECT, INSERT and a column-level UPDATE of
-- what a run changes; whose day it is, is never rewritten. The two new columns are written on
-- insert only, which V127 and V129 already grant for the whole row.
--
-- RE-RUNS. Not re-runnable (its pre-condition refuses a second run). Pre- and post-conditions are
-- asserted in-file. No data, no permission (savings_product.view reads the runs), no trigger (ADR
-- 0024 does not apply). One transaction under a 5 s lock timeout; the entry-type CHECK is added
-- NOT VALID and validated last, V74's precedent. No tenant has a deposit yet, so nothing of theirs
-- changes.

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = '${app-role}') THEN
        RAISE EXCEPTION 'V130: the application role does not exist; V42 creates it';
    END IF;
    IF pg_catalog.to_regclass('public.interest_accrual_run') IS NOT NULL THEN
        RAISE EXCEPTION 'V130: table interest_accrual_run already exists';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint
        WHERE conrelid = 'public.journal_entry'::regclass
          AND conname = 'chk_journal_entry_type'
          AND pg_catalog.pg_get_constraintdef(oid) LIKE '%APPROPRIATION%'
          AND pg_catalog.pg_get_constraintdef(oid) NOT LIKE '%ACCRUAL%'
    ) THEN
        RAISE EXCEPTION 'V130 expects chk_journal_entry_type to admit APPROPRIATION (V74) and '
            'not yet ACCRUAL';
    END IF;
END $$;

CREATE TABLE public.interest_accrual_run (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    accrued_on DATE NOT NULL,
    deposit_product_id UUID NOT NULL,
    branch_id UUID NOT NULL,
    status TEXT NOT NULL,
    last_account_id UUID,
    accounts INTEGER NOT NULL DEFAULT 0,
    total_accrued NUMERIC(23, 6) NOT NULL DEFAULT 0,
    carried_in NUMERIC(23, 6) NOT NULL,
    carried_out NUMERIC(23, 6),
    not_taken_back NUMERIC(23, 6) NOT NULL DEFAULT 0,
    journal_entry_id UUID,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_interest_accrual_run_guid UNIQUE (guid),
    CONSTRAINT uq_interest_accrual_run_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_interest_accrual_run
        UNIQUE (organisation_id, deposit_product_id, branch_id, accrued_on),
    CONSTRAINT fk_interest_accrual_run_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_interest_accrual_run_product
        FOREIGN KEY (organisation_id, deposit_product_id)
        REFERENCES public.deposit_product (organisation_id, id),
    CONSTRAINT fk_interest_accrual_run_branch
        FOREIGN KEY (organisation_id, branch_id) REFERENCES public.branch (organisation_id, id),
    CONSTRAINT fk_interest_accrual_run_last_account
        FOREIGN KEY (organisation_id, last_account_id)
        REFERENCES public.deposit_account (organisation_id, id),
    CONSTRAINT fk_interest_accrual_run_journal_entry
        FOREIGN KEY (organisation_id, journal_entry_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT chk_interest_accrual_run_status
        CHECK (status IN ('RUNNING', 'POSTED', 'PAYMENT_DUE', 'PAID')),
    CONSTRAINT chk_interest_accrual_run_accounts CHECK (accounts >= 0),
    -- Taking back what an undone credit had earned can make a day's sum, and so what is carried
    -- on, negative; nothing is posted until the days after it have made up for it.
    CONSTRAINT chk_interest_accrual_run_carried
        CHECK (carried_in < 1 AND (carried_out IS NULL OR carried_out < 1)),
    CONSTRAINT chk_interest_accrual_run_not_taken_back CHECK (not_taken_back >= 0),
    CONSTRAINT chk_interest_accrual_run_finished
        CHECK ((status = 'RUNNING') = (carried_out IS NULL)),
    CONSTRAINT chk_interest_accrual_run_journal
        CHECK (CASE
            WHEN status = 'RUNNING' THEN journal_entry_id IS NULL
            ELSE (journal_entry_id IS NOT NULL) = (carried_in + total_accrued - carried_out > 0)
                AND carried_in + total_accrued - carried_out >= 0
        END),
    CONSTRAINT chk_interest_accrual_run_row_version CHECK (row_version >= 0)
);

-- A product's days in one branch are worked out one after the other.
CREATE UNIQUE INDEX uq_interest_accrual_run_running
    ON public.interest_accrual_run (organisation_id, deposit_product_id, branch_id)
    WHERE status = 'RUNNING';
CREATE INDEX idx_interest_accrual_run_payment_due
    ON public.interest_accrual_run (organisation_id, deposit_product_id, branch_id)
    WHERE status = 'PAYMENT_DUE';
CREATE INDEX idx_interest_accrual_run_day
    ON public.interest_accrual_run (organisation_id, accrued_on, id);

-- A batch reads the accounts of one product and branch in the order of their ids.
CREATE INDEX idx_deposit_account_product_branch
    ON public.deposit_account (organisation_id, deposit_product_id, branch_id, id);

ALTER TABLE public.deposit_movement
    -- An INTEREST movement adds nothing when the tax, rounded, takes all of it.
    DROP CONSTRAINT chk_deposit_movement_amount,
    ADD CONSTRAINT chk_deposit_movement_amount
        CHECK (CASE
            WHEN movement_type = 'INTEREST' THEN amount >= 0
            WHEN movement_type IN ('CREDIT', 'TRANSFER_IN', 'OPENING') THEN amount > 0
            WHEN movement_type = 'REVERSAL' THEN amount <> 0
            ELSE amount < 0
        END),
    ADD COLUMN accrued_interest_change NUMERIC(23, 6),
    -- What an INTEREST movement takes away is what the member gets and the tax withheld from it.
    ADD CONSTRAINT chk_deposit_movement_accrued_interest_change
        CHECK (CASE movement_type
            WHEN 'INTEREST' THEN deposit_family = 'BOSA'
                OR (accrued_interest_change IS NOT NULL AND accrued_interest_change <= -amount)
            WHEN 'OPENING' THEN accrued_interest_change IS NULL OR accrued_interest_change > 0
            WHEN 'REVERSAL' THEN accrued_interest_change IS NULL OR accrued_interest_change < 0
            ELSE accrued_interest_change IS NULL
        END);

ALTER TABLE public.deposit_opening_line
    ADD COLUMN accrued_interest NUMERIC(23, 6),
    ADD CONSTRAINT chk_deposit_opening_line_accrued_interest
        CHECK (accrued_interest IS NULL OR (accrued_interest > 0 AND deposit_family = 'FOSA'));

COMMENT ON TABLE public.interest_accrual_run IS
    'One calendar day''s interest of one savings product in one branch (ADR 0068 N5). What was '
    'posted is carried_in + total_accrued - carried_out, whole minor units only.';
COMMENT ON COLUMN public.interest_accrual_run.status IS
    'RUNNING while its batches are worked out; then POSTED, or PAYMENT_DUE on the last day of a '
    'month, quarter or year the product pays on, and PAID once the accounts were credited.';
COMMENT ON COLUMN public.interest_accrual_run.total_accrued IS
    'The day''s sum over the accounts, less what undone credits had earned.';
COMMENT ON COLUMN public.interest_accrual_run.not_taken_back IS
    'What undone credits had earned that the members had already been paid.';
COMMENT ON COLUMN public.deposit_movement.accrued_interest_change IS
    'By how much the movement moved the account''s earned, unpaid interest: what an INTEREST '
    'movement paid with its tax, or what an opening brought in and its undoing took back.';
COMMENT ON COLUMN public.deposit_opening_line.accrued_interest IS
    'What the old books owed the savings account in interest up to and with the opening date.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    planned CONSTANT text[] := ARRAY['accounts', 'carried_out', 'journal_entry_id',
        'last_account_id', 'not_taken_back', 'row_version', 'status', 'total_accrued',
        'updated_at', 'updated_by'];
    privilege text;
    updatable text[];
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.interest_accrual_run FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.interest_accrual_run TO %I', app_role);
    EXECUTE format('GRANT UPDATE (%s) ON TABLE public.interest_accrual_run TO %I',
        array_to_string(planned, ', '), app_role);

    FOREACH privilege IN ARRAY ARRAY['SELECT', 'INSERT']
    LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, 'public.interest_accrual_run', privilege)
        THEN
            RAISE EXCEPTION 'V130 post-condition failed: % must hold %', app_role, privilege;
        END IF;
    END LOOP;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
    LOOP
        IF pg_catalog.has_table_privilege(app_role, 'public.interest_accrual_run', privilege) THEN
            RAISE EXCEPTION 'V130 post-condition failed: % holds table-level %',
                app_role, privilege;
        END IF;
    END LOOP;
    SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name::text COLLATE "C")
    INTO updatable
    FROM information_schema.columns c
    WHERE c.table_schema = 'public' AND c.table_name = 'interest_accrual_run'
      AND pg_catalog.has_column_privilege(app_role, 'public.interest_accrual_run',
          c.column_name, 'UPDATE');
    IF updatable IS DISTINCT FROM planned THEN
        RAISE EXCEPTION 'V130 post-condition failed: % may update %', app_role, updatable;
    END IF;
    IF NOT pg_catalog.has_column_privilege(app_role, 'public.deposit_movement',
            'accrued_interest_change', 'INSERT')
        OR pg_catalog.has_column_privilege(app_role, 'public.deposit_movement',
            'accrued_interest_change', 'UPDATE')
    THEN
        RAISE EXCEPTION 'V130 post-condition failed: a movement is inserted and never rewritten';
    END IF;
END $$;

ALTER TABLE public.journal_entry
    DROP CONSTRAINT chk_journal_entry_type,
    ADD CONSTRAINT chk_journal_entry_type CHECK (entry_type IN (
        'STANDARD', 'MANUAL', 'REVERSAL', 'REVALUATION', 'CLOSING', 'OPENING', 'APPROPRIATION',
        'ACCRUAL'))
    NOT VALID;

ALTER TABLE public.journal_entry VALIDATE CONSTRAINT chk_journal_entry_type;

COMMENT ON CONSTRAINT chk_journal_entry_type ON public.journal_entry IS
    'STANDARD, MANUAL, REVERSAL, REVALUATION (V54), CLOSING (V58), OPENING (V71), APPROPRIATION '
    '(V74) and, since V130, ACCRUAL: what a day that is over earned or cost, dated on that day '
    '(#592). The source-module checks are patterns, so they need no widening.';
