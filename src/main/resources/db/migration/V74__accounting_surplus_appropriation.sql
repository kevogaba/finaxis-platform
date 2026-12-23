-- V74: the statutory reserve designation, the surplus appropriation and its lines and log, the
-- three appropriation permissions and the APPROPRIATION journal entry type (#524, ADR 0061 D11, W5,
-- B7, A2, A7, A9; docs/database/accounting-erd.md, "surplus_appropriation").
--
-- After the AGM one person prepares the appropriation of a closed year's surplus and another
-- approves it. The approval posts one head-office APPROPRIATION journal out of the retained
-- earnings account, with at least the pack's statutory minimum going to the statutory reserve.
-- This migration adds what the database can state about that, and nothing the services apply first.
--
-- WHAT IT ADDS.
--   * the STATUTORY_RESERVE designation: a postable, non-contra, non-control EQUITY account that
--     allows no manual posting (chk_gl_account_designation_statutory_reserve); one live holder per
--     tenant by V48's uq_gl_account_designation.
--   * surplus_appropriation: the header, with the lifecycle DRAFT, PENDING_APPROVAL, POSTED,
--     CANCELLED and REVERSED. One POSTED row per tenant and year end.
--   * surplus_appropriation_line: the credit side, STATUTORY_RESERVE (at most one) or
--     RESERVE_TRANSFER. E3 and E5 extend the kind with a forward migration.
--   * surplus_appropriation_transition_log: the append-only history of the transitions.
--   * three permissions (41000000-...-048 to -050): appropriation.view, .prepare and .approve.
--   * journal_entry.entry_type admits APPROPRIATION. Rebuilt last, NOT VALID and then VALIDATE,
--     under a 5 s lock timeout (R1): postings wait while the check scans the table.
--
-- WHAT IT ENFORCES (the database's copy of what the services apply first).
--   * The AGM follows the year end and the posting follows the AGM.
--   * A LEDGER surplus names its fiscal year.
--   * A POSTED or REVERSED row was decided by a person who created neither the row nor its
--     submission, and carries its posting request, pack version and percentage, and only it does.
--   * A reversal is by none of the creator, submitter and approver (R10).
--
-- GRANTS (V42's rule for a new table, V71's shape). The header: SELECT and INSERT, and an UPDATE on
-- its lifecycle and amendable columns only, never the organisation, the currency or the creator.
-- The lines: SELECT, INSERT and DELETE, because a draft's lines are replaced. The log: SELECT and
-- INSERT. NarrowedTablePrivileges carries the same sets.
--
-- PERMISSIONS (V23's rule). appropriation.view (VIEW, LOW), appropriation.prepare (MUTATION,
-- MEDIUM, requiring the view and gl_account.view) and appropriation.approve (MUTATION, HIGH,
-- requiring the view and journal.view). Every seeded tenant administrator, the bootstrap
-- local-admin and PLATFORM_SUPER_ADMIN hold all three; the seeded ACCOUNTING_OPERATOR the view and
-- prepare; the seeded ACCOUNTING_APPROVER the view and approve.
--
-- No trigger (ADR 0024 does not apply), no tenant data. One transaction, lock_timeout 5 s; CREATE
-- TABLE without IF NOT EXISTS on purpose (V43 and V47's precedent). Pre- and post-conditions are
-- asserted in-file. Not idempotent: a second run is refused by its pre-conditions.

SET LOCAL lock_timeout = '5s';

-- ---------------------------------------------------------------------------------------------
-- 1. Pre-conditions: the state this file was written against.
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V74: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.surplus_appropriation') IS NOT NULL
        OR pg_catalog.to_regclass('public.surplus_appropriation_line') IS NOT NULL
        OR pg_catalog.to_regclass('public.surplus_appropriation_transition_log') IS NOT NULL
    THEN
        RAISE EXCEPTION 'V74: a surplus_appropriation table already exists, not created here';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint
        WHERE conrelid = 'public.journal_entry'::regclass
          AND conname = 'chk_journal_entry_type'
          AND pg_catalog.pg_get_constraintdef(oid) LIKE '%OPENING%'
    ) THEN
        RAISE EXCEPTION 'V74 expects chk_journal_entry_type to admit OPENING (V71)';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint
        WHERE conrelid = 'public.gl_account'::regclass
          AND conname = 'chk_gl_account_designation'
          AND pg_catalog.pg_get_constraintdef(oid) LIKE '%INTER_BRANCH%'
    ) THEN
        RAISE EXCEPTION 'V74 expects chk_gl_account_designation to admit INTER_BRANCH (V70)';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id BETWEEN '41000000-0000-0000-0000-000000000048'
                     AND '41000000-0000-0000-0000-000000000050'
          AND permission_code NOT LIKE 'appropriation.%'
    ) THEN
        RAISE EXCEPTION 'V74: an accounting identifier 41000000-...-048 to -050 is taken by '
            'another code';
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 2. The designation, the tables and the grants.
-- ---------------------------------------------------------------------------------------------

ALTER TABLE public.gl_account
    DROP CONSTRAINT chk_gl_account_designation,
    ADD CONSTRAINT chk_gl_account_designation CHECK (designation IN (
        'FX_ROUNDING', 'FX_REVALUATION', 'FX_REALISED', 'RETAINED_EARNINGS', 'INTER_BRANCH',
        'STATUTORY_RESERVE')),
    ADD CONSTRAINT chk_gl_account_designation_statutory_reserve CHECK (
        designation IS DISTINCT FROM 'STATUTORY_RESERVE'
        OR (account_class = 'EQUITY' AND account_usage = 'POSTABLE' AND NOT is_contra_account
            AND NOT is_control_account AND NOT manual_posting_allowed));

CREATE TABLE public.surplus_appropriation (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL REFERENCES public.organisation (id),
    year_end_date DATE NOT NULL,
    fiscal_year_id UUID,
    agm_date DATE NOT NULL,
    posting_date DATE NOT NULL,
    surplus_source TEXT NOT NULL,
    net_surplus NUMERIC(23, 6) NOT NULL,
    functional_currency_code CHAR(3) NOT NULL,
    minimum_percent NUMERIC(7, 4),
    pack_version_id UUID REFERENCES public.regulatory_pack_version (id),
    narrative TEXT,
    status TEXT NOT NULL,
    status_reason TEXT,
    submitted_by UUID,
    submitted_at TIMESTAMPTZ,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    posting_request_id UUID,
    reversed_by UUID,
    reversed_at TIMESTAMPTZ,
    reversal_posting_request_id UUID,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_surplus_appropriation_guid UNIQUE (guid),
    CONSTRAINT uq_surplus_appropriation_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_surplus_appropriation_fiscal_year
        FOREIGN KEY (organisation_id, fiscal_year_id)
        REFERENCES public.accounting_fiscal_year (organisation_id, id),
    CONSTRAINT fk_surplus_appropriation_posting_request
        FOREIGN KEY (organisation_id, posting_request_id)
        REFERENCES public.posting_request (organisation_id, id),
    CONSTRAINT fk_surplus_appropriation_reversal_posting_request
        FOREIGN KEY (organisation_id, reversal_posting_request_id)
        REFERENCES public.posting_request (organisation_id, id),
    CONSTRAINT chk_surplus_appropriation_status CHECK (
        status IN ('DRAFT', 'PENDING_APPROVAL', 'POSTED', 'CANCELLED', 'REVERSED')),
    CONSTRAINT chk_surplus_appropriation_source CHECK (
        surplus_source IN ('LEDGER', 'DECLARED')
        AND (surplus_source <> 'LEDGER' OR fiscal_year_id IS NOT NULL)),
    CONSTRAINT chk_surplus_appropriation_dates CHECK (
        agm_date > year_end_date AND posting_date >= agm_date),
    CONSTRAINT chk_surplus_appropriation_currency CHECK (
        functional_currency_code ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_surplus_appropriation_percent CHECK (
        minimum_percent IS NULL OR minimum_percent BETWEEN 0 AND 100),
    CONSTRAINT chk_surplus_appropriation_narrative CHECK (
        narrative IS NULL
        OR (char_length(narrative) BETWEEN 1 AND 500 AND narrative ~ '[^[:space:]]')),
    CONSTRAINT chk_surplus_appropriation_reason CHECK (
        status_reason IS NULL
        OR (char_length(status_reason) BETWEEN 1 AND 500 AND status_reason ~ '[^[:space:]]')),
    CONSTRAINT chk_surplus_appropriation_submission CHECK (
        (submitted_by IS NULL) = (submitted_at IS NULL)
        AND (status NOT IN ('PENDING_APPROVAL', 'POSTED', 'REVERSED')
             OR submitted_by IS NOT NULL)),
    CONSTRAINT chk_surplus_appropriation_decision CHECK (
        (decided_by IS NULL) = (decided_at IS NULL)),
    CONSTRAINT chk_surplus_appropriation_second_actor CHECK (
        status NOT IN ('POSTED', 'REVERSED')
        OR (decided_by IS NOT NULL AND decided_by <> created_by
            AND decided_by <> submitted_by)),
    CONSTRAINT chk_surplus_appropriation_posted CHECK (
        (status IN ('POSTED', 'REVERSED')) = (posting_request_id IS NOT NULL)
        AND (posting_request_id IS NULL) = (pack_version_id IS NULL)
        AND (posting_request_id IS NULL) = (minimum_percent IS NULL)),
    CONSTRAINT chk_surplus_appropriation_reversed CHECK (
        (status = 'REVERSED') = (reversed_by IS NOT NULL)
        AND (status = 'REVERSED') = (reversed_at IS NOT NULL)
        AND (status = 'REVERSED') = (reversal_posting_request_id IS NOT NULL)
        AND (reversed_by IS NULL OR (reversed_by <> decided_by AND reversed_by <> created_by
             AND reversed_by <> submitted_by))),
    CONSTRAINT chk_surplus_appropriation_version CHECK (row_version >= 0)
);
CREATE UNIQUE INDEX uq_surplus_appropriation_posted
    ON public.surplus_appropriation (organisation_id, year_end_date) WHERE status = 'POSTED';
CREATE INDEX idx_surplus_appropriation_organisation_created
    ON public.surplus_appropriation (organisation_id, created_at DESC, id DESC);

CREATE TABLE public.surplus_appropriation_line (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL REFERENCES public.organisation (id),
    appropriation_id UUID NOT NULL,
    line_number INTEGER NOT NULL,
    kind TEXT NOT NULL,
    gl_account_id UUID NOT NULL,
    amount NUMERIC(23, 6) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_surplus_appropriation_line_guid UNIQUE (guid),
    CONSTRAINT uq_surplus_appropriation_line_number UNIQUE (appropriation_id, line_number),
    CONSTRAINT fk_surplus_appropriation_line_appropriation
        FOREIGN KEY (organisation_id, appropriation_id)
        REFERENCES public.surplus_appropriation (organisation_id, id),
    CONSTRAINT fk_surplus_appropriation_line_account
        FOREIGN KEY (organisation_id, gl_account_id)
        REFERENCES public.gl_account (organisation_id, id),
    CONSTRAINT chk_surplus_appropriation_line_number CHECK (line_number > 0),
    CONSTRAINT chk_surplus_appropriation_line_kind CHECK (
        kind IN ('STATUTORY_RESERVE', 'RESERVE_TRANSFER')),
    CONSTRAINT chk_surplus_appropriation_line_amount CHECK (amount > 0),
    CONSTRAINT chk_surplus_appropriation_line_version CHECK (row_version >= 0)
);
CREATE UNIQUE INDEX uq_surplus_appropriation_line_statutory
    ON public.surplus_appropriation_line (appropriation_id) WHERE kind = 'STATUTORY_RESERVE';
CREATE INDEX idx_surplus_appropriation_line_account
    ON public.surplus_appropriation_line (organisation_id, gl_account_id);

CREATE TABLE public.surplus_appropriation_transition_log (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    entity_id UUID NOT NULL,
    transition_name TEXT NOT NULL,
    status_from TEXT NOT NULL,
    status_to TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    metadata_jsonb JSONB NOT NULL DEFAULT '{}'::JSONB,
    reason TEXT,
    CONSTRAINT uq_surplus_appropriation_transition_log_guid UNIQUE (guid),
    CONSTRAINT fk_surplus_appropriation_transition_log_appropriation
        FOREIGN KEY (organisation_id, entity_id)
        REFERENCES public.surplus_appropriation (organisation_id, id),
    CONSTRAINT chk_surplus_appropriation_transition_log_version CHECK (row_version >= 0)
);

CREATE INDEX idx_surplus_appropriation_transition_log_entity
    ON public.surplus_appropriation_transition_log (organisation_id, entity_id, created_at DESC);

COMMENT ON TABLE public.surplus_appropriation IS
    'The appropriation of one closed year''s surplus (#524, ADR 0061 D11). Its approval posts one '
    'head-office APPROPRIATION journal dated posting_date. One POSTED row per tenant and year end.';
COMMENT ON COLUMN public.surplus_appropriation.net_surplus IS
    'The year''s surplus in the functional currency, credit positive: read from the CLOSING '
    'journals of the year (LEDGER) or declared by the maker (DECLARED). Negative for a loss.';
COMMENT ON COLUMN public.surplus_appropriation.minimum_percent IS
    'The statutory minimum the pack version set on the posting date, recorded at approval.';
COMMENT ON TABLE public.surplus_appropriation_line IS
    'The credit side of an appropriation: the statutory reserve transfer and any other reserve '
    'transfer, each in the functional currency.';
COMMENT ON TABLE public.surplus_appropriation_transition_log IS
    'Append-only history of an appropriation''s transitions, written by the common transition '
    'executor.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.surplus_appropriation FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.surplus_appropriation TO %I', app_role);
    EXECUTE format('GRANT UPDATE (year_end_date, fiscal_year_id, agm_date, posting_date, '
        'surplus_source, net_surplus, minimum_percent, pack_version_id, narrative, status, '
        'status_reason, submitted_by, submitted_at, decided_by, decided_at, posting_request_id, '
        'reversed_by, reversed_at, reversal_posting_request_id, updated_at, updated_by, '
        'row_version) ON TABLE public.surplus_appropriation TO %I', app_role);

    EXECUTE format('REVOKE ALL ON TABLE public.surplus_appropriation_line FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT, DELETE ON TABLE public.surplus_appropriation_line TO %I',
        app_role);

    EXECUTE format('REVOKE ALL ON TABLE public.surplus_appropriation_transition_log FROM %I',
        app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.surplus_appropriation_transition_log '
        'TO %I', app_role);
END $$;

-- ---------------------------------------------------------------------------------------------
-- 3. Permissions: kind, grant scope and the view requirements in the same file (ADR 0030).
-- ---------------------------------------------------------------------------------------------

INSERT INTO public.permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('41000000-0000-0000-0000-000000000048', 'appropriation.view',
     'View surplus appropriations', 'accounting',
     'Read the surplus appropriations and their lines: held by the operator and the approver.',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('41000000-0000-0000-0000-000000000049', 'appropriation.prepare',
     'Prepare a surplus appropriation', 'accounting',
     'Create, amend, submit and withdraw one''s own appropriation of a closed year''s surplus.',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('41000000-0000-0000-0000-000000000050', 'appropriation.approve',
     'Approve a surplus appropriation', 'accounting',
     'Approve or reject an appropriation another person prepared; the approval posts the journal.',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT (permission_code) DO NOTHING;

INSERT INTO public.permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM public.permission mutation
JOIN public.permission required_view ON required_view.permission_code = 'appropriation.view'
WHERE mutation.permission_code IN ('appropriation.prepare', 'appropriation.approve')
ON CONFLICT ON CONSTRAINT uq_permission_view_requirement DO NOTHING;

INSERT INTO public.permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM public.permission mutation
JOIN public.permission required_view ON required_view.permission_code = 'gl_account.view'
WHERE mutation.permission_code = 'appropriation.prepare'
ON CONFLICT ON CONSTRAINT uq_permission_view_requirement DO NOTHING;

INSERT INTO public.permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM public.permission mutation
JOIN public.permission required_view ON required_view.permission_code = 'journal.view'
WHERE mutation.permission_code = 'appropriation.approve'
ON CONFLICT ON CONSTRAINT uq_permission_view_requirement DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue.
INSERT INTO public.role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM public.permission p
WHERE p.permission_code LIKE 'appropriation.%'
ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

-- Every seeded tenant administrator and the bootstrap local-admin hold every code (V23's rule).
INSERT INTO public.role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT r.organisation_id, r.id, p.id, NOW(), NOW(), NOW()
FROM public.role r
CROSS JOIN public.permission p
WHERE r.system_role
  AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
  AND (
      r.role_code = 'TENANT_ADMIN'
      OR (r.role_code = 'local-admin'
          AND r.organisation_id = '22222222-2222-2222-2222-222222222222')
  )
  AND p.permission_code LIKE 'appropriation.%'
ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

-- The seeded maker prepares and reads; the seeded checker approves and reads (V53's pattern).
INSERT INTO public.role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT r.organisation_id, r.id, p.id, NOW(), NOW(), NOW()
FROM public.role r
JOIN public.permission p ON (
    (r.role_code = 'ACCOUNTING_OPERATOR'
        AND p.permission_code IN ('appropriation.view', 'appropriation.prepare'))
    OR (r.role_code = 'ACCOUNTING_APPROVER'
        AND p.permission_code IN ('appropriation.view', 'appropriation.approve'))
)
WHERE r.system_role
  AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- 4. The APPROPRIATION entry type, last: NOT VALID, then VALIDATE (R1, V54's precedent).
-- ---------------------------------------------------------------------------------------------

ALTER TABLE public.journal_entry
    DROP CONSTRAINT chk_journal_entry_type,
    ADD CONSTRAINT chk_journal_entry_type CHECK (entry_type IN (
        'STANDARD', 'MANUAL', 'REVERSAL', 'REVALUATION', 'CLOSING', 'OPENING', 'APPROPRIATION'))
    NOT VALID;

ALTER TABLE public.journal_entry VALIDATE CONSTRAINT chk_journal_entry_type;

COMMENT ON CONSTRAINT chk_journal_entry_type ON public.journal_entry IS
    'STANDARD, MANUAL, REVERSAL, REVALUATION (V54), CLOSING (V58), OPENING (V71) and, since V74, '
    'APPROPRIATION: the head-office journal of an approved surplus appropriation (#524). The '
    'source-module checks are patterns, so they need no widening.';
COMMENT ON CONSTRAINT chk_gl_account_designation ON public.gl_account IS
    'FX_ROUNDING (V48), FX_REVALUATION (V54), FX_REALISED (V57), RETAINED_EARNINGS (V58), '
    'INTER_BRANCH (V70) and, since V74, STATUTORY_RESERVE: one live holder per tenant.';

-- ---------------------------------------------------------------------------------------------
-- 5. Post-conditions.
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    col text;
    paired BIGINT;
    missing BIGINT;
BEGIN
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.surplus_appropriation', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.surplus_appropriation', 'INSERT')
        OR pg_catalog.has_table_privilege(app_role, 'public.surplus_appropriation', 'DELETE')
        OR pg_catalog.has_table_privilege(app_role, 'public.surplus_appropriation', 'TRUNCATE')
    THEN
        RAISE EXCEPTION 'V74 post-condition failed: wrong grants of % on surplus_appropriation',
            app_role;
    END IF;
    FOREACH col IN ARRAY ARRAY['organisation_id', 'functional_currency_code', 'created_by',
            'created_at', 'guid'] LOOP
        IF pg_catalog.has_column_privilege(app_role, 'public.surplus_appropriation', col,
                'UPDATE') THEN
            RAISE EXCEPTION 'V74 post-condition failed: % may update surplus_appropriation.%',
                app_role, col;
        END IF;
    END LOOP;
    FOREACH col IN ARRAY ARRAY['status', 'posting_request_id', 'row_version'] LOOP
        IF NOT pg_catalog.has_column_privilege(app_role, 'public.surplus_appropriation', col,
                'UPDATE') THEN
            RAISE EXCEPTION 'V74 post-condition failed: % may not update surplus_appropriation.%',
                app_role, col;
        END IF;
    END LOOP;
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.surplus_appropriation_line', 'DELETE')
        OR pg_catalog.has_table_privilege(app_role, 'public.surplus_appropriation_line', 'UPDATE')
    THEN
        RAISE EXCEPTION 'V74 post-condition failed: % must delete and not update the lines',
            app_role;
    END IF;
    IF NOT pg_catalog.has_table_privilege(app_role,
            'public.surplus_appropriation_transition_log', 'INSERT')
        OR pg_catalog.has_table_privilege(app_role,
            'public.surplus_appropriation_transition_log', 'UPDATE')
        OR pg_catalog.has_table_privilege(app_role,
            'public.surplus_appropriation_transition_log', 'DELETE')
    THEN
        RAISE EXCEPTION 'V74 post-condition failed: the appropriation log is not append-only';
    END IF;

    SELECT count(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    WHERE m.permission_code IN ('appropriation.prepare', 'appropriation.approve');
    IF paired <> 4 THEN
        RAISE EXCEPTION 'V74 post-condition failed: expected 4 view requirements, found %', paired;
    END IF;

    SELECT 3 - count(*) INTO missing
    FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE rp.role_id = '50000000-0000-0000-0000-000000000001'
      AND p.permission_code IN ('appropriation.view', 'appropriation.prepare',
          'appropriation.approve');
    IF missing <> 0 THEN
        RAISE EXCEPTION 'V74 post-condition failed: PLATFORM_SUPER_ADMIN lacks % code(s)', missing;
    END IF;

    SELECT count(*) INTO missing
    FROM public.role r
    CROSS JOIN public.permission p
    WHERE r.system_role
      AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
      AND (
          r.role_code = 'TENANT_ADMIN'
          OR (r.role_code = 'local-admin'
              AND r.organisation_id = '22222222-2222-2222-2222-222222222222')
      )
      AND p.permission_code IN ('appropriation.view', 'appropriation.prepare',
          'appropriation.approve')
      AND NOT EXISTS (
          SELECT 1 FROM public.role_permission rp
          WHERE rp.role_id = r.id AND rp.permission_id = p.id
      );
    IF missing > 0 THEN
        RAISE EXCEPTION 'V74 post-condition failed: % administrator grant(s) are missing', missing;
    END IF;
END $$;
