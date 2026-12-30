-- Issue #609 (E6.6, epic #603): the loan accounts, their schedules, movements and balances.
-- Design authority: docs/database/lending-erd.md ("The loan (#609)") and ADR 0069 (N7, N9, N10,
-- N16). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS.
--   1. loan_account: one loan of one member, in the branch it was granted in. Its product
--      version, rate and approved principal are copied and never change.
--   2. loan_schedule_line: the instalments of one version of its schedule; append-only.
--   3. loan_movement: the append-only sub-ledger, one row for each thing that happened to a loan.
--      What a movement does to the principal, the interest, the fees and the penalties is signed,
--      and the signs each type may have are a CHECK.
--   4. loan_balance: what the movements and the daily interest come to, keyed by the loan, with
--      what is due and how late it is.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT on all
-- four tables; a column-level UPDATE of how far a loan is and of its running schedule, never of
-- its number, member, branch, product, rate or principal; UPDATE on the balance. Nothing on a
-- schedule line or a movement is ever updated. No DELETE anywhere.
--
-- NO PERMISSION. V138 seeded loan.view, which reads them; the acts that write them come later.
--
-- RE-RUNS. Not re-runnable (the pre-condition refuses a second run). Pre- and post-conditions are
-- asserted in-file. No tenant's row changes: nobody has a loan yet. No trigger (ADR 0024 does not
-- apply): that a balance equals its movements is the proof's to show. CREATE TABLE without IF NOT
-- EXISTS on purpose (V43's precedent).

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    existing text[];
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V141: the application role % does not exist; V42 creates it', app_role;
    END IF;
    SELECT pg_catalog.array_agg(t ORDER BY t) INTO existing
    FROM unnest(ARRAY[
        'loan_account', 'loan_schedule_line', 'loan_movement', 'loan_balance'
    ]) AS t
    WHERE pg_catalog.to_regclass('public.' || t) IS NOT NULL;
    IF existing IS NOT NULL THEN
        RAISE EXCEPTION 'V141: tables % already exist', array_to_string(existing, ', ');
    END IF;
END $$;

CREATE TABLE public.loan_account (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    loan_number TEXT NOT NULL,
    member_id UUID NOT NULL,
    branch_id UUID NOT NULL,
    loan_application_id UUID,
    loan_product_version_id UUID NOT NULL,
    currency_code CHAR(3) NOT NULL,
    annual_rate NUMERIC(9, 6) NOT NULL,
    approved_principal NUMERIC(23, 6) NOT NULL,
    instalments SMALLINT NOT NULL,
    schedule_version INTEGER NOT NULL,
    replaces_loan_id UUID,
    status TEXT NOT NULL,
    disbursed_on DATE NOT NULL,
    matures_on DATE NOT NULL,
    closed_on DATE,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_loan_account_guid UNIQUE (guid),
    CONSTRAINT uq_loan_account_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_loan_account_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT chk_loan_account_row_version CHECK (row_version >= 0),
    CONSTRAINT uq_loan_account_number UNIQUE (organisation_id, loan_number),
    CONSTRAINT fk_loan_account_member
        FOREIGN KEY (organisation_id, member_id) REFERENCES public.member (organisation_id, id),
    CONSTRAINT fk_loan_account_branch
        FOREIGN KEY (organisation_id, branch_id) REFERENCES public.branch (organisation_id, id),
    CONSTRAINT fk_loan_account_application
        FOREIGN KEY (organisation_id, loan_application_id)
        REFERENCES public.loan_application (organisation_id, id),
    CONSTRAINT fk_loan_account_version
        FOREIGN KEY (organisation_id, loan_product_version_id)
        REFERENCES public.loan_product_version (organisation_id, id),
    CONSTRAINT fk_loan_account_replaces
        FOREIGN KEY (organisation_id, replaces_loan_id)
        REFERENCES public.loan_account (organisation_id, id),
    CONSTRAINT chk_loan_account_number CHECK (char_length(loan_number) BETWEEN 1 AND 70),
    CONSTRAINT chk_loan_account_currency CHECK (currency_code ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_loan_account_rate CHECK (annual_rate BETWEEN 0 AND 200),
    CONSTRAINT chk_loan_account_principal CHECK (approved_principal > 0),
    CONSTRAINT chk_loan_account_schedule CHECK (instalments > 0 AND schedule_version >= 1),
    CONSTRAINT chk_loan_account_replaces CHECK (replaces_loan_id <> id),
    CONSTRAINT chk_loan_account_status CHECK (status IN ('ACTIVE', 'CLOSED', 'CANCELLED')),
    CONSTRAINT chk_loan_account_dates
        CHECK (matures_on >= disbursed_on AND (closed_on IS NULL OR closed_on >= disbursed_on)
            AND (closed_on IS NULL) = (status = 'ACTIVE'))
);

-- An application has one loan; one whose payout was undone leaves room for another.
CREATE UNIQUE INDEX uq_loan_account_application
    ON public.loan_account (organisation_id, loan_application_id)
    WHERE status <> 'CANCELLED';
CREATE INDEX idx_loan_account_member
    ON public.loan_account (organisation_id, member_id);
CREATE INDEX idx_loan_account_branch
    ON public.loan_account (organisation_id, branch_id, status, id);
CREATE INDEX idx_loan_account_version
    ON public.loan_account (organisation_id, loan_product_version_id, branch_id, id);

COMMENT ON TABLE public.loan_account IS
    'A loan of a member (ADR 0069 N9). It keeps the terms, the rate and the branch it was '
    'granted with.';

CREATE TABLE public.loan_schedule_line (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    loan_account_id UUID NOT NULL,
    schedule_version INTEGER NOT NULL,
    instalment_number SMALLINT NOT NULL,
    period_from DATE NOT NULL,
    due_on DATE NOT NULL,
    principal_due NUMERIC(23, 6) NOT NULL,
    interest_due NUMERIC(23, 6) NOT NULL,
    fees_due NUMERIC(23, 6) NOT NULL,
    interest_earned NUMERIC(23, 6) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    CONSTRAINT uq_loan_schedule_line_guid UNIQUE (guid),
    CONSTRAINT uq_loan_schedule_line_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_loan_schedule_line_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT uq_loan_schedule_line_instalment
        UNIQUE (organisation_id, loan_account_id, schedule_version, instalment_number),
    CONSTRAINT fk_loan_schedule_line_account
        FOREIGN KEY (organisation_id, loan_account_id)
        REFERENCES public.loan_account (organisation_id, id),
    CONSTRAINT chk_loan_schedule_line_order
        CHECK (schedule_version >= 1 AND instalment_number >= 1 AND period_from < due_on),
    -- An instalment in grace may ask for nothing, and without interest it earns nothing either.
    CONSTRAINT chk_loan_schedule_line_amounts
        CHECK (principal_due >= 0 AND interest_due >= 0 AND fees_due >= 0
            AND interest_earned >= 0)
);

COMMENT ON TABLE public.loan_schedule_line IS
    'One instalment of one version of a loan''s schedule (ADR 0069 N7); append-only.';

CREATE TABLE public.loan_movement (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    loan_account_id UUID NOT NULL,
    movement_type TEXT NOT NULL,
    principal NUMERIC(23, 6) NOT NULL,
    interest NUMERIC(23, 6) NOT NULL,
    fees NUMERIC(23, 6) NOT NULL,
    penalty NUMERIC(23, 6) NOT NULL,
    value_date DATE NOT NULL,
    source_reference TEXT NOT NULL,
    paid_from TEXT,
    clears_loan BOOLEAN NOT NULL,
    schedule_version INTEGER NOT NULL,
    interest_adjustment NUMERIC(23, 6),
    journal_entry_id UUID NOT NULL,
    reverses_movement_id UUID,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    CONSTRAINT uq_loan_movement_guid UNIQUE (guid),
    CONSTRAINT uq_loan_movement_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_loan_movement_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT uq_loan_movement_source
        UNIQUE (organisation_id, source_reference, loan_account_id),
    CONSTRAINT uq_loan_movement_account UNIQUE (organisation_id, id, loan_account_id),
    CONSTRAINT uq_loan_movement_reverses UNIQUE (organisation_id, reverses_movement_id),
    CONSTRAINT fk_loan_movement_account
        FOREIGN KEY (organisation_id, loan_account_id)
        REFERENCES public.loan_account (organisation_id, id),
    CONSTRAINT fk_loan_movement_journal_entry
        FOREIGN KEY (organisation_id, journal_entry_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT fk_loan_movement_reverses
        FOREIGN KEY (organisation_id, reverses_movement_id, loan_account_id)
        REFERENCES public.loan_movement (organisation_id, id, loan_account_id),
    CONSTRAINT chk_loan_movement_type
        CHECK (movement_type IN ('DISBURSEMENT', 'CHARGE', 'REPAYMENT', 'FEE', 'PENALTY', 'WAIVER',
            'ARREARS_CAPITALISED', 'OPENING', 'REVERSAL')),
    CONSTRAINT chk_loan_movement_not_empty
        CHECK (principal <> 0 OR interest <> 0 OR fees <> 0 OR penalty <> 0),
    CONSTRAINT chk_loan_movement_signs
        CHECK (CASE movement_type
            WHEN 'DISBURSEMENT' THEN principal > 0 AND interest = 0 AND fees = 0 AND penalty = 0
            WHEN 'CHARGE' THEN principal > 0 AND interest = 0 AND fees = 0 AND penalty = 0
            WHEN 'REPAYMENT' THEN principal <= 0 AND interest <= 0 AND fees <= 0 AND penalty <= 0
            WHEN 'FEE' THEN principal = 0 AND interest = 0 AND fees > 0 AND penalty = 0
            WHEN 'PENALTY' THEN principal = 0 AND interest = 0 AND fees = 0 AND penalty > 0
            WHEN 'WAIVER' THEN principal = 0 AND interest <= 0 AND fees <= 0 AND penalty <= 0
            WHEN 'ARREARS_CAPITALISED' THEN principal > 0 AND interest <= 0 AND fees <= 0
                AND penalty <= 0 AND principal + interest + fees + penalty = 0
            WHEN 'OPENING' THEN principal >= 0 AND interest >= 0 AND fees >= 0 AND penalty >= 0
            ELSE TRUE END),
    CONSTRAINT chk_loan_movement_source
        CHECK (char_length(source_reference) BETWEEN 1 AND 200),
    CONSTRAINT chk_loan_movement_paid_from
        CHECK ((movement_type = 'REPAYMENT') = (paid_from IS NOT NULL)
            AND (paid_from IS NULL OR paid_from IN ('RECEIPT', 'DEPOSITS', 'SHARES', 'NEW_LOAN'))),
    CONSTRAINT chk_loan_movement_clears
        CHECK (NOT clears_loan OR movement_type = 'REPAYMENT'),
    CONSTRAINT chk_loan_movement_schedule CHECK (schedule_version >= 1),
    CONSTRAINT chk_loan_movement_reversal
        CHECK ((movement_type = 'REVERSAL') = (reverses_movement_id IS NOT NULL))
);

CREATE INDEX idx_loan_movement_account_date
    ON public.loan_movement (organisation_id, loan_account_id, value_date, id);
CREATE INDEX idx_loan_movement_journal_entry
    ON public.loan_movement (organisation_id, journal_entry_id);

COMMENT ON TABLE public.loan_movement IS
    'What happened to a loan and what it did to each part of the debt (ADR 0069 N9); append- '
    'only.';
COMMENT ON COLUMN public.loan_movement.interest_adjustment IS
    'What rounding or an undone payout took from or gave to the accrued interest beside '
    'interest.';

CREATE TABLE public.loan_balance (
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    loan_account_id UUID PRIMARY KEY,
    principal_outstanding NUMERIC(23, 6) NOT NULL,
    interest_accrued NUMERIC(23, 6) NOT NULL,
    fees_due NUMERIC(23, 6) NOT NULL,
    penalty_due NUMERIC(23, 6) NOT NULL,
    scheduled_paid NUMERIC(23, 6) NOT NULL,
    scheduled_principal_paid NUMERIC(23, 6) NOT NULL,
    principal_due NUMERIC(23, 6) NOT NULL,
    interest_due NUMERIC(23, 6) NOT NULL,
    accrued_to DATE,
    past_due_since DATE,
    days_past_due INTEGER NOT NULL,
    delinquent_since DATE,
    owed_when_delinquent NUMERIC(23, 6),
    charged_since NUMERIC(23, 6),
    accrual_suspended_from DATE,
    last_movement_id UUID,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_loan_balance_guid UNIQUE (guid),
    CONSTRAINT fk_loan_balance_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT chk_loan_balance_row_version CHECK (row_version >= 0),
    CONSTRAINT fk_loan_balance_account
        FOREIGN KEY (organisation_id, loan_account_id)
        REFERENCES public.loan_account (organisation_id, id),
    CONSTRAINT fk_loan_balance_last_movement
        FOREIGN KEY (organisation_id, last_movement_id, loan_account_id)
        REFERENCES public.loan_movement (organisation_id, id, loan_account_id),
    CONSTRAINT chk_loan_balance_parts
        CHECK (principal_outstanding >= 0 AND interest_accrued >= 0 AND fees_due >= 0
            AND penalty_due >= 0),
    CONSTRAINT chk_loan_balance_scheduled
        CHECK (scheduled_principal_paid >= 0 AND scheduled_principal_paid <= scheduled_paid),
    CONSTRAINT chk_loan_balance_due CHECK (principal_due >= 0 AND interest_due >= 0),
    CONSTRAINT chk_loan_balance_past_due
        CHECK (days_past_due >= 0 AND (days_past_due = 0 OR past_due_since IS NOT NULL)),
    CONSTRAINT chk_loan_balance_delinquent
        CHECK ((delinquent_since IS NULL) = (owed_when_delinquent IS NULL)
            AND (delinquent_since IS NULL) = (charged_since IS NULL)
            AND (delinquent_since IS NULL
                OR (owed_when_delinquent >= 0 AND charged_since >= 0)))
);

CREATE INDEX idx_loan_balance_past_due
    ON public.loan_balance (organisation_id, days_past_due)
    WHERE days_past_due > 0;

COMMENT ON TABLE public.loan_balance IS
    'What a loan comes to today: its movements and the interest earned since (ADR 0069 N9, '
    'N10).';
COMMENT ON COLUMN public.loan_balance.scheduled_paid IS
    'Principal and interest repaid, and interest waived, under the running schedule.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.loan_account FROM %I', app_role);
    EXECUTE format(
        'GRANT SELECT, INSERT ON TABLE public.loan_account TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (schedule_version, instalments, status, matures_on, closed_on, updated_at, '
        || 'updated_by, row_version) '
        || 'ON TABLE public.loan_account TO %I',
        app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.loan_schedule_line FROM %I', app_role);
    EXECUTE format(
        'GRANT SELECT, INSERT ON TABLE public.loan_schedule_line TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.loan_movement FROM %I', app_role);
    EXECUTE format(
        'GRANT SELECT, INSERT ON TABLE public.loan_movement TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.loan_balance FROM %I', app_role);
    EXECUTE format(
        'GRANT SELECT, INSERT, UPDATE ON TABLE public.loan_balance TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    checked record;
    privilege text;
    updatable text[];
BEGIN
    FOR checked IN
        SELECT 'loan_account' AS name,
            ARRAY['SELECT', 'INSERT'] AS held,
            ARRAY['closed_on', 'instalments', 'matures_on', 'row_version', 'schedule_version',
            'status', 'updated_at', 'updated_by']::text[] AS columns
        UNION ALL
        SELECT 'loan_schedule_line',
            ARRAY['SELECT', 'INSERT'],
            ARRAY[]::text[]
        UNION ALL
        SELECT 'loan_movement',
            ARRAY['SELECT', 'INSERT'],
            ARRAY[]::text[]
        UNION ALL
        SELECT 'loan_balance',
            ARRAY['SELECT', 'INSERT', 'UPDATE'],
            NULL::text[]
    LOOP
        FOREACH privilege IN ARRAY ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'TRUNCATE',
            'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, privilege)
                IS DISTINCT FROM (privilege = ANY (checked.held))
            THEN
                RAISE EXCEPTION 'V141 post-condition failed: % has the wrong table-level % on %',
                    app_role, privilege, checked.name;
            END IF;
        END LOOP;
        CONTINUE WHEN checked.columns IS NULL;
        SELECT COALESCE(
            pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name::text COLLATE "C"),
            ARRAY[]::text[])
        INTO updatable
        FROM information_schema.columns c
        WHERE c.table_schema = 'public' AND c.table_name = checked.name
          AND pg_catalog.has_column_privilege(app_role, 'public.' || checked.name,
              c.column_name, 'UPDATE');
        IF updatable IS DISTINCT FROM checked.columns THEN
            RAISE EXCEPTION 'V141 post-condition failed: % may update % on %',
                app_role, updatable, checked.name;
        END IF;
    END LOOP;
END $$;
