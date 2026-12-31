-- Issue #610 (E6.7, epic #603): the payouts of loans.
-- Design authority: docs/database/lending-erd.md ("Payout (#610)") and ADR 0069 (N8, N13). If this
-- file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS.
--   1. loan_disbursement: one payout of a loan, whole or a tranche of it, what was held back from
--      it and the way it went. One that never reached the member is RETURNED, never removed.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT, and a
-- column-level UPDATE of the status, the day it came back and the bookkeeping columns, so what was
-- paid, to whom and by whom is never rewritten. No DELETE.
--
-- NO PERMISSION. V138 seeded loan.disburse, which writes it, and loan.view, which reads it.
--
-- RE-RUNS. Not re-runnable (the pre-condition refuses a second run). Pre- and post-conditions are
-- asserted in-file. No tenant's row changes: nobody has a loan yet. No trigger (ADR 0024 does not
-- apply). CREATE TABLE without IF NOT EXISTS on purpose (V43's precedent).

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    existing text[];
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V142: the application role % does not exist; V42 creates it', app_role;
    END IF;
    SELECT pg_catalog.array_agg(t ORDER BY t) INTO existing
    FROM unnest(ARRAY[
        'loan_disbursement'
    ]) AS t
    WHERE pg_catalog.to_regclass('public.' || t) IS NOT NULL;
    IF existing IS NOT NULL THEN
        RAISE EXCEPTION 'V142: tables % already exist', array_to_string(existing, ', ');
    END IF;
END $$;

CREATE TABLE public.loan_disbursement (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    loan_account_id UUID NOT NULL,
    tranche_number SMALLINT NOT NULL,
    gross_amount NUMERIC(23, 6) NOT NULL,
    charges_amount NUMERIC(23, 6) NOT NULL,
    cleared_amount NUMERIC(23, 6) NOT NULL,
    net_amount NUMERIC(23, 6) NOT NULL,
    channel TEXT,
    deposit_account_id UUID,
    payout_id UUID,
    authorised_by UUID NOT NULL,
    status TEXT NOT NULL,
    returned_on DATE,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_loan_disbursement_guid UNIQUE (guid),
    CONSTRAINT uq_loan_disbursement_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_loan_disbursement_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT chk_loan_disbursement_row_version CHECK (row_version >= 0),
    CONSTRAINT uq_loan_disbursement_tranche
        UNIQUE (organisation_id, loan_account_id, tranche_number),
    CONSTRAINT uq_loan_disbursement_payout UNIQUE (organisation_id, payout_id),
    CONSTRAINT fk_loan_disbursement_account
        FOREIGN KEY (organisation_id, loan_account_id)
        REFERENCES public.loan_account (organisation_id, id),
    CONSTRAINT chk_loan_disbursement_tranche CHECK (tranche_number >= 1),
    CONSTRAINT chk_loan_disbursement_amounts
        CHECK (gross_amount > 0 AND charges_amount >= 0 AND cleared_amount >= 0
            AND net_amount >= 0
            AND net_amount = gross_amount - charges_amount - cleared_amount),
    CONSTRAINT chk_loan_disbursement_channel
        CHECK ((channel IS NULL) = (net_amount = 0)
            AND (channel IS NULL OR channel IN ('SAVINGS', 'BANK', 'MOBILE_MONEY', 'CHEQUE'))
            AND (deposit_account_id IS NOT NULL) = (channel IS NOT DISTINCT FROM 'SAVINGS')
            AND (payout_id IS NOT NULL)
                = (channel IS NOT NULL AND channel IS DISTINCT FROM 'SAVINGS')),
    CONSTRAINT chk_loan_disbursement_status CHECK (status IN ('PAID', 'RETURNED')),
    CONSTRAINT chk_loan_disbursement_returned
        CHECK ((status = 'RETURNED') = (returned_on IS NOT NULL))
);

COMMENT ON TABLE public.loan_disbursement IS
    'One payout of a loan (ADR 0069 N8): what was added to the debt, what was held back and the '
    'way the rest went.';
COMMENT ON COLUMN public.loan_disbursement.gross_amount IS
    'What the payout added to the principal, charges included.';
COMMENT ON COLUMN public.loan_disbursement.deposit_account_id IS
    'The savings account it went into; an id of the deposits module, without a foreign key.';
COMMENT ON COLUMN public.loan_disbursement.payout_id IS
    'The payout that took it to the member; an id of the payments module, without a foreign '
    'key.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.loan_disbursement FROM %I', app_role);
    EXECUTE format(
        'GRANT SELECT, INSERT ON TABLE public.loan_disbursement TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (status, returned_on, updated_at, updated_by, row_version) '
        || 'ON TABLE public.loan_disbursement TO %I',
        app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    checked record;
    privilege text;
    updatable text[];
BEGIN
    FOR checked IN
        SELECT 'loan_disbursement' AS name,
            ARRAY['SELECT', 'INSERT'] AS held,
            ARRAY['returned_on', 'row_version', 'status', 'updated_at', 'updated_by']::text[]
                AS columns
    LOOP
        FOREACH privilege IN ARRAY ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'TRUNCATE',
            'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, privilege)
                IS DISTINCT FROM (privilege = ANY (checked.held))
            THEN
                RAISE EXCEPTION 'V142 post-condition failed: % has the wrong table-level % on %',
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
            RAISE EXCEPTION 'V142 post-condition failed: % may update % on %',
                app_role, updatable, checked.name;
        END IF;
    END LOOP;
END $$;
