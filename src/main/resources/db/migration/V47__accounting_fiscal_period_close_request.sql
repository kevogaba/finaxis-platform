-- Issue #379, ADR 0048: the fiscal-period close request, the aggregate a per-tenant switch
-- (require_maker_checker_for_period_close) turns a close into. The design authority is
-- docs/database/accounting-erd.md, "Column definitions for the issue #379 table".
--
-- WHAT IT ADDS. One table, fiscal_period_close_request: a request to close one period, PENDING
-- until a different person approves or rejects it, or its requester withdraws it. An approval
-- runs the close itself (FiscalPeriodLifecycleService, under the period lock); this table records
-- who asked, why, and who decided. It is not a period state: the period keeps FUTURE, OPEN, CLOSED
-- and LOCKED, and posting into a period whose close is pending stays legal.
--
-- WHAT IT ENFORCES.
--   * At most one PENDING request per period (uq_fiscal_period_close_request_pending, partial).
--   * A decision is recorded exactly when there is one (decided_by and decided_at).
--   * The approver and the rejecter are never the requester, and only the requester withdraws:
--     the database's copy of the rule the service applies first, with a DENIED audit row.
--   * Both reasons are bounded, non-blank free text; only a rejection carries a decision reason.
--     The text lives here, never in audit_event (#366).
--
-- WHAT THE APPLICATION ROLE MAY DO (V42's rule for a new table). SELECT, INSERT, and UPDATE on
-- the decision columns only (status, decided_by, decided_at, decision_reason, updated_at,
-- updated_by, row_version) - which is also what its FOR UPDATE read needs. No DELETE, and no UPDATE
-- of the requester, the period, the request reason or the early-close override, so a decided
-- request cannot be re-attributed and a pending one cannot be retargeted. Granted explicitly after
-- a REVOKE ALL, so the grant holds whichever owner runs this file (V42's ALTER DEFAULT PRIVILEGES
-- binds only the role that ran V42). NarrowedTablePrivileges carries the same column set.
--
-- No trigger (ADR 0024 does not apply), no data, no permission: every act needs
-- fiscal_period.close. One transaction; CREATE TABLE without IF NOT EXISTS on purpose, so a table
-- of this name that this file did not create fails the precondition. Pre- and post-conditions are
-- asserted in-file.

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V47: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_tables
        WHERE schemaname = 'public' AND tablename = 'accounting_fiscal_period'
          AND tableowner = current_user
    ) THEN
        RAISE EXCEPTION 'V47: % does not own accounting_fiscal_period; run Flyway as the schema '
            'owner (spring.flyway.user)', current_user;
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint
        WHERE conname = 'uq_accounting_fiscal_period_organisation_id'
          AND conrelid = 'public.accounting_fiscal_period'::regclass
    ) THEN
        RAISE EXCEPTION 'V47: accounting_fiscal_period has no (organisation_id, id) key to '
            'reference';
    END IF;
    IF pg_catalog.to_regclass('public.fiscal_period_close_request') IS NOT NULL THEN
        RAISE EXCEPTION 'V47: fiscal_period_close_request already exists; it was not created by '
            'this migration';
    END IF;
END $$;

CREATE TABLE public.fiscal_period_close_request (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL REFERENCES public.organisation (id),
    fiscal_period_id UUID NOT NULL,
    status TEXT NOT NULL,
    close_before_period_end BOOLEAN NOT NULL,
    request_reason TEXT NOT NULL,
    requested_by UUID NOT NULL,
    requested_at TIMESTAMPTZ NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_fiscal_period_close_request_guid UNIQUE (guid),
    CONSTRAINT uq_fiscal_period_close_request_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_fiscal_period_close_request_period
        FOREIGN KEY (organisation_id, fiscal_period_id)
        REFERENCES public.accounting_fiscal_period (organisation_id, id),
    CONSTRAINT chk_fiscal_period_close_request_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN')),
    CONSTRAINT chk_fiscal_period_close_request_decision
        CHECK ((status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL)
            OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    CONSTRAINT chk_fiscal_period_close_request_second_actor
        CHECK (status NOT IN ('APPROVED', 'REJECTED') OR decided_by <> requested_by),
    CONSTRAINT chk_fiscal_period_close_request_withdrawn_by_requester
        CHECK (status <> 'WITHDRAWN' OR decided_by = requested_by),
    CONSTRAINT chk_fiscal_period_close_request_reason
        CHECK (char_length(request_reason) BETWEEN 1 AND 500
            AND request_reason ~ '[^[:space:]]'),
    CONSTRAINT chk_fiscal_period_close_request_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_fiscal_period_close_request_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_fiscal_period_close_request_pending
    ON public.fiscal_period_close_request (organisation_id, fiscal_period_id)
    WHERE status = 'PENDING';

CREATE INDEX idx_fiscal_period_close_request_period
    ON public.fiscal_period_close_request (organisation_id, fiscal_period_id, requested_at DESC,
        id DESC);

COMMENT ON TABLE public.fiscal_period_close_request IS
    'A request to close one fiscal period, approved, rejected or withdrawn by a person other than '
    'its requester (withdrawn only by the requester). Its approval runs the close under the '
    'period lock. At most one is PENDING per period. Issue #379, ADR 0048.';
COMMENT ON COLUMN public.fiscal_period_close_request.request_reason IS
    'Why the period should close; becomes the close''s status_reason on approval. Never copied '
    'to audit_event (#366).';
COMMENT ON COLUMN public.fiscal_period_close_request.decision_reason IS
    'A rejection''s reason, required for REJECTED and absent otherwise.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.fiscal_period_close_request FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.fiscal_period_close_request TO %I',
        app_role);
    EXECUTE format('GRANT UPDATE (status, decided_by, decided_at, decision_reason, updated_at, '
        'updated_by, row_version) ON TABLE public.fiscal_period_close_request TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    col text;
BEGIN
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.fiscal_period_close_request',
            'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.fiscal_period_close_request',
            'INSERT')
        OR pg_catalog.has_table_privilege(app_role, 'public.fiscal_period_close_request',
            'DELETE')
        OR pg_catalog.has_table_privilege(app_role, 'public.fiscal_period_close_request',
            'TRUNCATE') THEN
        RAISE EXCEPTION 'V47 post-condition failed: % must hold SELECT, INSERT and no DELETE or '
            'TRUNCATE on fiscal_period_close_request', app_role;
    END IF;
    FOREACH col IN ARRAY ARRAY['status', 'decided_by', 'decided_at', 'decision_reason',
        'updated_at', 'updated_by', 'row_version'] LOOP
        IF NOT pg_catalog.has_column_privilege(app_role, 'public.fiscal_period_close_request',
                col, 'UPDATE') THEN
            RAISE EXCEPTION 'V47 post-condition failed: % cannot update '
                'fiscal_period_close_request.%', app_role, col;
        END IF;
    END LOOP;
    FOREACH col IN ARRAY ARRAY['organisation_id', 'fiscal_period_id', 'requested_by',
        'requested_at', 'request_reason', 'close_before_period_end', 'created_at',
        'created_by'] LOOP
        IF pg_catalog.has_column_privilege(app_role, 'public.fiscal_period_close_request',
                col, 'UPDATE') THEN
            RAISE EXCEPTION 'V47 post-condition failed: % may still update '
                'fiscal_period_close_request.%', app_role, col;
        END IF;
    END LOOP;
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_indexes
        WHERE schemaname = 'public' AND tablename = 'fiscal_period_close_request'
          AND indexname = 'uq_fiscal_period_close_request_pending'
    ) THEN
        RAISE EXCEPTION 'V47 post-condition failed: uq_fiscal_period_close_request_pending '
            'is missing';
    END IF;
END $$;
