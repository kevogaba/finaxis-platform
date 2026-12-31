-- Issue #618 (E6.15, epic #603): the loans that already ran when the society moved to Finaxis.
-- Design authority: docs/database/lending-erd.md ("Opening (#618)") and ADR 0069 (N17).
-- If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS: loan_opening_line, one row for each loan an opening batch (V71) brings in. The
-- principal of the lines must total the batch's line on LOAN_PRINCIPAL in each branch, and their
-- accrued interest the one on ACCRUED_INTEREST_RECEIVABLE. The batch's approval opens the loans
-- and turns each line into an OPENING movement (loan_movement, V141), which is the lasting record.
-- A loan has the id of its line.
--
-- WHAT IT CHANGES: a loan's number is unique among the loans that were not cancelled, no longer
-- among all. A reversed opening batch cancels its loans, and the corrected batch brings them in
-- again under the same old numbers.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT, INSERT and DELETE (a
-- draft's line is replaced whole), and a column-level UPDATE of the stamps, which a row lock needs.
-- Whose loan, and what is owed on it, is never rewritten in place.
--
-- RE-RUNS. Not re-runnable (its pre-condition refuses a second run). Pre- and post-conditions are
-- asserted in-file. No data, no permission (openings use accounting's own), no trigger (ADR 0024
-- does not apply). One transaction under a 5 s lock timeout. CREATE TABLE without IF NOT EXISTS on
-- purpose (V43's precedent). No tenant has a loan yet, so nothing of theirs changes.

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = '${app-role}') THEN
        RAISE EXCEPTION 'V148: the application role does not exist; V42 creates it';
    END IF;
    IF pg_catalog.to_regclass('public.loan_opening_line') IS NOT NULL THEN
        RAISE EXCEPTION 'V148: table loan_opening_line already exists';
    END IF;
END $$;

CREATE TABLE public.loan_opening_line (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    opening_balance_batch_id UUID NOT NULL,
    member_id UUID NOT NULL,
    branch_id UUID NOT NULL,
    loan_product_id UUID NOT NULL,
    legacy_number TEXT NOT NULL,
    disbursed_on DATE NOT NULL,
    original_principal NUMERIC(23, 6) NOT NULL,
    principal NUMERIC(23, 6) NOT NULL,
    accrued_interest NUMERIC(23, 6) NOT NULL,
    fees_due NUMERIC(23, 6) NOT NULL,
    penalty_due NUMERIC(23, 6) NOT NULL,
    principal_overdue NUMERIC(23, 6) NOT NULL,
    interest_overdue NUMERIC(23, 6) NOT NULL,
    annual_rate NUMERIC(9, 6) NOT NULL,
    instalments_left SMALLINT NOT NULL,
    next_due_on DATE,
    past_due_since DATE,
    times_restructured SMALLINT NOT NULL,
    pledged_amount NUMERIC(23, 6) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_loan_opening_line_guid UNIQUE (guid),
    CONSTRAINT uq_loan_opening_line_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_loan_opening_line_number
        UNIQUE (organisation_id, opening_balance_batch_id, legacy_number),
    CONSTRAINT fk_loan_opening_line_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_loan_opening_line_batch
        FOREIGN KEY (organisation_id, opening_balance_batch_id)
        REFERENCES public.opening_balance_batch (organisation_id, id),
    CONSTRAINT fk_loan_opening_line_member
        FOREIGN KEY (organisation_id, member_id) REFERENCES public.member (organisation_id, id),
    CONSTRAINT fk_loan_opening_line_branch
        FOREIGN KEY (organisation_id, branch_id) REFERENCES public.branch (organisation_id, id),
    CONSTRAINT fk_loan_opening_line_product
        FOREIGN KEY (organisation_id, loan_product_id)
        REFERENCES public.loan_product (organisation_id, id),
    CONSTRAINT chk_loan_opening_line_number
        CHECK (legacy_number ~ '^[A-Za-z0-9][A-Za-z0-9 ./_-]{0,59}$'),
    CONSTRAINT chk_loan_opening_line_principal
        CHECK (principal > 0 AND principal <= original_principal),
    CONSTRAINT chk_loan_opening_line_owed
        CHECK (accrued_interest >= 0 AND fees_due >= 0 AND penalty_due >= 0),
    CONSTRAINT chk_loan_opening_line_overdue
        CHECK (principal_overdue BETWEEN 0 AND principal
            AND interest_overdue BETWEEN 0 AND accrued_interest),
    CONSTRAINT chk_loan_opening_line_past_due
        CHECK ((past_due_since IS NOT NULL) = (principal_overdue + interest_overdue > 0)
            AND (past_due_since IS NULL OR past_due_since > disbursed_on)),
    CONSTRAINT chk_loan_opening_line_rate CHECK (annual_rate BETWEEN 0 AND 200),
    -- A loan past its last instalment owes only what is overdue; any other has a part that isn't.
    CONSTRAINT chk_loan_opening_line_instalments
        CHECK (instalments_left >= 0 AND (next_due_on IS NOT NULL) = (instalments_left > 0)
            AND CASE WHEN instalments_left = 0
                THEN principal_overdue = principal AND interest_overdue = accrued_interest
                ELSE principal_overdue < principal
            END),
    CONSTRAINT chk_loan_opening_line_restructured CHECK (times_restructured >= 0),
    CONSTRAINT chk_loan_opening_line_pledged CHECK (pledged_amount >= 0),
    CONSTRAINT chk_loan_opening_line_row_version CHECK (row_version >= 0)
);

CREATE INDEX idx_loan_opening_line_member
    ON public.loan_opening_line (organisation_id, member_id);

COMMENT ON TABLE public.loan_opening_line IS
    'A loan that already ran when the society moved to Finaxis, as one opening batch states it '
    '(ADR 0069 N17). Changed only while the batch is a draft; its approval opens the loan, under '
    'the id of the line, and makes the OPENING movement, whose source_reference names the batch.';
COMMENT ON COLUMN public.loan_opening_line.legacy_number IS
    'The loan''s number in the old books, which it keeps.';
COMMENT ON COLUMN public.loan_opening_line.accrued_interest IS
    'What the loan earned up to and with the opening date and nobody paid yet, the overdue part '
    'included.';
COMMENT ON COLUMN public.loan_opening_line.past_due_since IS
    'When the oldest instalment that is not fully paid was due. All that is overdue counts from '
    'it.';
COMMENT ON COLUMN public.loan_opening_line.times_restructured IS
    'How often the loan was restructured in the old books, for its classification (E6B).';
COMMENT ON COLUMN public.loan_opening_line.pledged_amount IS
    'What the member''s own deposits secure of it; pledged when the batch posts.';

ALTER TABLE public.loan_account DROP CONSTRAINT uq_loan_account_number;
CREATE UNIQUE INDEX uq_loan_account_number
    ON public.loan_account (organisation_id, loan_number) WHERE status <> 'CANCELLED';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    planned CONSTANT text[] := ARRAY['row_version', 'updated_at', 'updated_by'];
    privilege text;
    updatable text[];
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.loan_opening_line FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT, DELETE ON TABLE public.loan_opening_line TO %I',
        app_role);
    EXECUTE format('GRANT UPDATE (%s) ON TABLE public.loan_opening_line TO %I',
        array_to_string(planned, ', '), app_role);

    FOREACH privilege IN ARRAY ARRAY['SELECT', 'INSERT', 'DELETE']
    LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, 'public.loan_opening_line', privilege)
        THEN
            RAISE EXCEPTION 'V148 post-condition failed: % must hold %', app_role, privilege;
        END IF;
    END LOOP;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
    LOOP
        IF pg_catalog.has_table_privilege(app_role, 'public.loan_opening_line', privilege) THEN
            RAISE EXCEPTION 'V148 post-condition failed: % holds table-level %',
                app_role, privilege;
        END IF;
    END LOOP;
    SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name::text COLLATE "C")
    INTO updatable
    FROM information_schema.columns c
    WHERE c.table_schema = 'public' AND c.table_name = 'loan_opening_line'
      AND pg_catalog.has_column_privilege(app_role, 'public.loan_opening_line',
          c.column_name, 'UPDATE');
    IF updatable IS DISTINCT FROM planned THEN
        RAISE EXCEPTION 'V148 post-condition failed: % may update %', app_role, updatable;
    END IF;
END $$;
