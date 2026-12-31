-- Applications that change a loan the member already has (issue #615, ADR 0069 N13).
--
-- WHAT IT DOES
--   1. loan_application.kind admits TOP_UP, REFINANCE, RESCHEDULE and RESTRUCTURE beside NEW, and
--      changes_loan_id names the loan that such an application is about. One loan has at most one
--      open application of this sort.
--   2. loan_restructure: a schedule that was replaced by a decision: which application decided it,
--      from which version of the schedule to which, how late the loan was, and what was added to
--      its principal. The schedules themselves stay readable in loan_schedule_line.
--
-- GRANTS. The application role inserts and reads loan_restructure and never changes a row. Neither
-- kind nor changes_loan_id may be updated: both are said once, when the application is written down.
--
-- EXISTING TENANTS. No row a tenant already has is changed: every application so far is NEW.
--
-- LOCKS AND RERUNS. One transaction under a 5 s lock timeout. The column is nullable with no
-- default, so nothing is rewritten; the new CHECKs read a table that is new. Not idempotent. No
-- permission: applying a decided change is loan.disburse's. No trigger (ADR 0024 does not apply).

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = '${app-role}') THEN
        RAISE EXCEPTION 'V146: the application role ${app-role} does not exist; V42 creates it';
    END IF;
    IF pg_catalog.to_regclass('public.loan_adjustment') IS NULL THEN
        RAISE EXCEPTION 'V146: loan_adjustment does not exist; V145 creates it';
    END IF;
    IF pg_catalog.to_regclass('public.loan_restructure') IS NOT NULL THEN
        RAISE EXCEPTION 'V146: loan_restructure already exists';
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 1. What an application is about
-- ---------------------------------------------------------------------------------------------

ALTER TABLE public.loan_application
    ADD COLUMN changes_loan_id UUID,
    DROP CONSTRAINT chk_loan_application_kind,
    ADD CONSTRAINT chk_loan_application_kind
        CHECK (kind IN ('NEW', 'TOP_UP', 'REFINANCE', 'RESCHEDULE', 'RESTRUCTURE')),
    ADD CONSTRAINT chk_loan_application_changes_loan
        CHECK ((kind = 'NEW') = (changes_loan_id IS NULL)),
    ADD CONSTRAINT fk_loan_application_changes_loan
        FOREIGN KEY (organisation_id, changes_loan_id)
        REFERENCES public.loan_account (organisation_id, id);

-- Two decisions about one loan could not both be carried out.
CREATE UNIQUE INDEX uq_loan_application_open_change
    ON public.loan_application (organisation_id, changes_loan_id)
    WHERE changes_loan_id IS NOT NULL
        AND status IN ('DRAFT', 'SUBMITTED', 'IN_REVIEW', 'APPROVED', 'OFFERED', 'ACCEPTED');

COMMENT ON COLUMN public.loan_application.changes_loan_id IS
    'The running loan that the application pays off or gives a new schedule; empty for NEW.';

-- ---------------------------------------------------------------------------------------------
-- 2. The schedules that were replaced by a decision
-- ---------------------------------------------------------------------------------------------

CREATE TABLE public.loan_restructure (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    loan_account_id UUID NOT NULL,
    loan_application_id UUID NOT NULL,
    kind TEXT NOT NULL,
    from_schedule_version INTEGER NOT NULL,
    to_schedule_version INTEGER NOT NULL,
    days_past_due_before INTEGER NOT NULL,
    capitalised_movement_id UUID,
    applied_on DATE NOT NULL,
    applied_by UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_loan_restructure_guid UNIQUE (guid),
    CONSTRAINT uq_loan_restructure_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_loan_restructure_application UNIQUE (organisation_id, loan_application_id),
    CONSTRAINT uq_loan_restructure_version
        UNIQUE (organisation_id, loan_account_id, to_schedule_version),
    CONSTRAINT fk_loan_restructure_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_loan_restructure_account
        FOREIGN KEY (organisation_id, loan_account_id)
        REFERENCES public.loan_account (organisation_id, id),
    CONSTRAINT fk_loan_restructure_application
        FOREIGN KEY (organisation_id, loan_application_id)
        REFERENCES public.loan_application (organisation_id, id),
    CONSTRAINT fk_loan_restructure_movement
        FOREIGN KEY (organisation_id, capitalised_movement_id, loan_account_id)
        REFERENCES public.loan_movement (organisation_id, id, loan_account_id),
    CONSTRAINT chk_loan_restructure_kind CHECK (kind IN ('RESCHEDULE', 'RESTRUCTURE')),
    -- Not always the next number: a schedule that was undone keeps its own.
    CONSTRAINT chk_loan_restructure_versions
        CHECK (from_schedule_version >= 1 AND to_schedule_version > from_schedule_version),
    CONSTRAINT chk_loan_restructure_days_past_due CHECK (days_past_due_before >= 0),
    CONSTRAINT chk_loan_restructure_capitalised
        CHECK (capitalised_movement_id IS NULL OR kind = 'RESTRUCTURE'),
    CONSTRAINT chk_loan_restructure_row_version CHECK (row_version >= 0)
);

COMMENT ON TABLE public.loan_restructure IS
    'A schedule of a running loan that was replaced by a decision (ADR 0069 N13). Append-only.';

DO $$
DECLARE
    app_role CONSTANT NAME := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.loan_restructure FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.loan_restructure TO %I', app_role);
    IF pg_catalog.has_any_column_privilege(app_role, 'public.loan_restructure', 'UPDATE')
        OR pg_catalog.has_table_privilege(app_role, 'public.loan_restructure', 'DELETE')
        OR pg_catalog.has_column_privilege(
            app_role, 'public.loan_application', 'changes_loan_id', 'UPDATE')
        OR pg_catalog.has_column_privilege(app_role, 'public.loan_application', 'kind', 'UPDATE')
    THEN
        RAISE EXCEPTION 'V146 post-condition failed: % holds too much', app_role;
    END IF;
END $$;
