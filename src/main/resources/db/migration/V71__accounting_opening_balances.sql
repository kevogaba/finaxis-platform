-- V71: opening-balance batches, their lines and their log, the four opening_balance permissions
-- and the OPENING journal entry type (#520, ADR 0061 D4, D5, W3, B4, B6;
-- docs/database/accounting-erd.md, "opening_balance_batch" and "opening_balance_line").
--
-- A tenant opens its books at go-live from one approved, balanced batch. A maker prepares the batch
-- (its lines, or a CSV that becomes its lines); a second person's approval posts one OPENING
-- journal per branch, dated the batch's opening date. This migration adds the three tables and the
-- rules the database can state, and nothing the services apply first.
--
-- WHAT IT ADDS.
--   * opening_balance_batch: one batch per tenant at a time (the partial unique index below), with
--     the lifecycle DRAFT, PENDING_APPROVAL, POSTED, CANCELLED and REVERSED. Its totals are not
--     stored: they are computed from its lines, so they cannot disagree with them.
--   * opening_balance_line: one line of a batch, in its account's currency (the composite key on
--     uq_gl_account_currency_key, V48, refuses another), in a branch or in head office (a null
--     branch). One line per account and branch, head office included.
--   * opening_balance_batch_transition_log: the append-only history of the batch's transitions,
--     written by the common transition executor in V10's shape.
--   * four permissions (41000000-...-042 to -045): opening_balance.approve, .prepare, .reverse and
--     .view. The reversal is a break-glass code, held by the administrators only.
--   * journal_entry.entry_type admits OPENING, the entry type of the approval's journals (ADR 0061
--     D5). The entry type is rebuilt last, NOT VALID and then VALIDATE, under a 5 s lock timeout
--     (R1): a ledger that holds no opening yet loses nothing to a short wait.
--
-- WHAT IT ENFORCES (the database's copy of what the services apply first).
--   * A status is one of the five states; a submitted batch names its submitter and the time of
--     submission together; a decision is recorded whole; a posted or reversed batch carries its
--     posting request, and only those do.
--   * A POSTED or REVERSED batch was decided by a person who created neither the batch nor its
--     submission; a reversal is not made by its decider.
--   * At most one DRAFT, PENDING_APPROVAL or POSTED batch per tenant
--     (uq_opening_balance_batch_open).
--   * A line is numbered from one, positive in every amount, in one of two directions, and its
--     declared item count, when given, is positive.
--   * A line's currency is its account's (the composite key, not a conversion).
--
-- GRANTS (V42's rule for a new table, V56's shape). The batch: SELECT and INSERT, and an UPDATE on
-- its lifecycle columns only, so who created it, its organisation and its identifier are never
-- rewritten. The lines: SELECT, INSERT and DELETE, because a draft's lines are replaced. The log:
-- SELECT and INSERT. NarrowedTablePrivileges carries the same sets.
--
-- PERMISSIONS (V23's rule and V53's operator and approver pattern). opening_balance.view (VIEW,
-- LOW), opening_balance.prepare (MUTATION, MEDIUM, requiring the view and gl_account.view),
-- opening_balance.approve and opening_balance.reverse (MUTATION, HIGH, requiring the view and
-- journal.view). Every seeded tenant administrator, the bootstrap local-admin and
-- PLATFORM_SUPER_ADMIN hold all four. The seeded ACCOUNTING_OPERATOR holds the view and prepare;
-- the seeded ACCOUNTING_APPROVER the view and approve. No other role holds one. Amount limits do not
-- apply to an opening (ADR 0061 B4): this approval is authorised by opening_balance.approve alone.
--
-- No trigger (ADR 0024 does not apply), no data. The batch and its lines are created empty; the
-- only existing rows it changes are the permission catalogue, its grants, and the entry type's
-- CHECK. One
-- transaction, lock_timeout 5 s; CREATE TABLE without IF NOT EXISTS on purpose (V43 and V47's
-- precedent). The permission inserts are ON CONFLICT DO NOTHING. Pre- and post-conditions are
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
        RAISE EXCEPTION 'V71: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.opening_balance_batch') IS NOT NULL
        OR pg_catalog.to_regclass('public.opening_balance_line') IS NOT NULL
        OR pg_catalog.to_regclass('public.opening_balance_batch_transition_log') IS NOT NULL
    THEN
        RAISE EXCEPTION 'V71: an opening_balance table already exists; it was not created here';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint
        WHERE conrelid = 'public.journal_entry'::regclass
          AND conname = 'chk_journal_entry_type'
          AND pg_catalog.pg_get_constraintdef(oid) LIKE '%CLOSING%'
    ) THEN
        RAISE EXCEPTION 'V71 expects chk_journal_entry_type to admit CLOSING (V58)';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint
        WHERE conrelid = 'public.journal_entry'::regclass
          AND conname = 'uq_journal_entry_posting_request_branch'
    ) THEN
        RAISE EXCEPTION 'V71 expects uq_journal_entry_posting_request_branch (V70)';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint
        WHERE conrelid = 'public.gl_account'::regclass
          AND conname = 'uq_gl_account_currency_key'
    ) THEN
        RAISE EXCEPTION 'V71 expects uq_gl_account_currency_key (V48)';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V71: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
    IF EXISTS (
        SELECT 1 FROM permission
        WHERE id BETWEEN '41000000-0000-0000-0000-000000000042'
                     AND '41000000-0000-0000-0000-000000000045'
          AND permission_code NOT LIKE 'opening\_balance.%'
    ) THEN
        RAISE EXCEPTION 'V71: an accounting identifier 41000000-...-042 to -045 is taken by '
            'another code';
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 2. The batch, its lines and its log.
-- ---------------------------------------------------------------------------------------------

CREATE TABLE public.opening_balance_batch (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL REFERENCES public.organisation (id),
    opening_date DATE NOT NULL,
    description TEXT,
    functional_currency_code CHAR(3) NOT NULL,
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
    CONSTRAINT uq_opening_balance_batch_guid UNIQUE (guid),
    CONSTRAINT uq_opening_balance_batch_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_opening_balance_batch_posting_request
        FOREIGN KEY (organisation_id, posting_request_id)
        REFERENCES public.posting_request (organisation_id, id),
    CONSTRAINT fk_opening_balance_batch_reversal_posting_request
        FOREIGN KEY (organisation_id, reversal_posting_request_id)
        REFERENCES public.posting_request (organisation_id, id),
    CONSTRAINT chk_opening_balance_batch_status CHECK (
        status IN ('DRAFT', 'PENDING_APPROVAL', 'POSTED', 'CANCELLED', 'REVERSED')),
    CONSTRAINT chk_opening_balance_batch_currency
        CHECK (functional_currency_code ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_opening_balance_batch_description CHECK (
        description IS NULL
        OR (char_length(description) BETWEEN 1 AND 500 AND description ~ '[^[:space:]]')),
    CONSTRAINT chk_opening_balance_batch_reason CHECK (
        status_reason IS NULL
        OR (char_length(status_reason) BETWEEN 1 AND 500 AND status_reason ~ '[^[:space:]]')),
    CONSTRAINT chk_opening_balance_batch_submission CHECK (
        (submitted_by IS NULL) = (submitted_at IS NULL)
        AND (status NOT IN ('PENDING_APPROVAL', 'POSTED', 'REVERSED')
             OR submitted_by IS NOT NULL)),
    CONSTRAINT chk_opening_balance_batch_decision CHECK (
        (decided_by IS NULL) = (decided_at IS NULL)),
    CONSTRAINT chk_opening_balance_batch_second_actor CHECK (
        status NOT IN ('POSTED', 'REVERSED')
        OR (decided_by IS NOT NULL AND decided_by <> created_by
            AND decided_by <> submitted_by)),
    CONSTRAINT chk_opening_balance_batch_posted CHECK (
        (status IN ('POSTED', 'REVERSED')) = (posting_request_id IS NOT NULL)),
    CONSTRAINT chk_opening_balance_batch_reversed CHECK (
        (status = 'REVERSED') = (reversed_by IS NOT NULL)
        AND (status = 'REVERSED') = (reversed_at IS NOT NULL)
        AND (status = 'REVERSED') = (reversal_posting_request_id IS NOT NULL)
        AND (reversed_by IS NULL OR reversed_by <> decided_by)),
    CONSTRAINT chk_opening_balance_batch_version CHECK (row_version >= 0)
);

-- One open batch per tenant: a draft, a batch awaiting approval, or a posted one. A cancelled or
-- reversed batch does not count, so a tenant whose opening was reversed may open again.
CREATE UNIQUE INDEX uq_opening_balance_batch_open
    ON public.opening_balance_batch (organisation_id)
    WHERE status IN ('DRAFT', 'PENDING_APPROVAL', 'POSTED');

CREATE INDEX idx_opening_balance_batch_organisation_created
    ON public.opening_balance_batch (organisation_id, created_at DESC, id DESC);

CREATE TABLE public.opening_balance_line (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL REFERENCES public.organisation (id),
    batch_id UUID NOT NULL,
    line_number INTEGER NOT NULL,
    branch_id UUID,
    gl_account_id UUID NOT NULL,
    currency_code CHAR(3) NOT NULL,
    direction TEXT NOT NULL,
    amount NUMERIC(23, 6) NOT NULL,
    exchange_rate NUMERIC(20, 10) NOT NULL,
    functional_amount NUMERIC(23, 6) NOT NULL,
    subledger_item_count INTEGER,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_opening_balance_line_guid UNIQUE (guid),
    CONSTRAINT uq_opening_balance_line_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_opening_balance_line_number UNIQUE (batch_id, line_number),
    CONSTRAINT uq_opening_balance_line_account
        UNIQUE NULLS NOT DISTINCT (batch_id, branch_id, gl_account_id),
    CONSTRAINT fk_opening_balance_line_batch FOREIGN KEY (organisation_id, batch_id)
        REFERENCES public.opening_balance_batch (organisation_id, id),
    CONSTRAINT fk_opening_balance_line_branch FOREIGN KEY (organisation_id, branch_id)
        REFERENCES public.branch (organisation_id, id),
    CONSTRAINT fk_opening_balance_line_account
        FOREIGN KEY (organisation_id, gl_account_id, currency_code)
        REFERENCES public.gl_account (organisation_id, id, currency_code),
    CONSTRAINT chk_opening_balance_line_number CHECK (line_number > 0),
    CONSTRAINT chk_opening_balance_line_currency CHECK (currency_code ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_opening_balance_line_direction CHECK (direction IN ('DEBIT', 'CREDIT')),
    CONSTRAINT chk_opening_balance_line_amounts CHECK (
        amount > 0 AND exchange_rate > 0 AND functional_amount > 0),
    CONSTRAINT chk_opening_balance_line_item_count CHECK (
        subledger_item_count IS NULL OR subledger_item_count > 0),
    CONSTRAINT chk_opening_balance_line_version CHECK (row_version >= 0)
);

CREATE INDEX idx_opening_balance_line_account
    ON public.opening_balance_line (organisation_id, gl_account_id);

-- V10's shape, with every name replaced. The index name is the longest one, and is kept under the
-- 63-byte identifier limit.
CREATE TABLE public.opening_balance_batch_transition_log (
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
    CONSTRAINT uq_opening_balance_batch_transition_log_guid UNIQUE (guid),
    CONSTRAINT fk_opening_balance_batch_transition_log_batch
        FOREIGN KEY (organisation_id, entity_id)
        REFERENCES public.opening_balance_batch (organisation_id, id),
    CONSTRAINT chk_opening_balance_batch_transition_log_version CHECK (row_version >= 0)
);

CREATE INDEX idx_opening_balance_batch_transition_log_entity
    ON public.opening_balance_batch_transition_log (organisation_id, entity_id, created_at DESC);

COMMENT ON TABLE public.opening_balance_batch IS
    'One tenant''s opening balances at go-live (#520, ADR 0061 D4). Its lines are the balances; '
    'its approval posts one OPENING journal per branch dated opening_date. At most one open '
    'batch per tenant. Totals are computed from the lines, never stored.';
COMMENT ON COLUMN public.opening_balance_batch.opening_date IS
    'The date the opening journals are dated. Strictly before the tenant''s business date (ADR '
    '0061 A8); the services apply that, and the posting engine re-checks it at approval.';
COMMENT ON TABLE public.opening_balance_line IS
    'One line of an opening-balance batch, in its account''s currency, in a branch or in head '
    'office (a null branch). The rate and functional amount are written with the line (R6); a '
    'line never waits for submission to be completed.';
COMMENT ON TABLE public.opening_balance_batch_transition_log IS
    'Append-only history of an opening-balance batch''s transitions, written by the common '
    'transition executor. created_by is what makes "the approver is not the maker" answerable '
    'from data.';

-- ---------------------------------------------------------------------------------------------
-- 3. Grants (V42's rule for a new table, V56's shape).
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.opening_balance_batch FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.opening_balance_batch TO %I', app_role);
    EXECUTE format('GRANT UPDATE (status, status_reason, submitted_by, submitted_at, decided_by, '
        'decided_at, opening_date, description, posting_request_id, reversed_by, reversed_at, '
        'reversal_posting_request_id, updated_at, updated_by, row_version) '
        'ON TABLE public.opening_balance_batch TO %I', app_role);

    EXECUTE format('REVOKE ALL ON TABLE public.opening_balance_line FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT, DELETE ON TABLE public.opening_balance_line TO %I',
        app_role);

    EXECUTE format('REVOKE ALL ON TABLE public.opening_balance_batch_transition_log FROM %I',
        app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.opening_balance_batch_transition_log '
        'TO %I', app_role);
END $$;

-- ---------------------------------------------------------------------------------------------
-- 4. The permissions: kind, grant scope and the view requirements in the same file (ADR 0030).
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('41000000-0000-0000-0000-000000000045', 'opening_balance.view',
     'View opening balances', 'accounting',
     'Read the opening-balance batches and their lines: held by the operator and the approver.',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('41000000-0000-0000-0000-000000000043', 'opening_balance.prepare',
     'Prepare opening balances', 'accounting',
     'Create, amend, submit and withdraw one''s own opening-balance batch, by lines or CSV.',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('41000000-0000-0000-0000-000000000042', 'opening_balance.approve',
     'Approve opening balances', 'accounting',
     'Approve or reject an opening-balance batch another person prepared; the approval posts the '
     || 'opening journals.',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('41000000-0000-0000-0000-000000000044', 'opening_balance.reverse',
     'Reverse opening balances', 'accounting',
     'Reverse a posted opening-balance batch before the tenant trades. Break-glass: held by the '
     || 'administrators only.',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT (permission_code) DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'opening_balance.view'
WHERE mutation.permission_code IN ('opening_balance.prepare', 'opening_balance.approve',
    'opening_balance.reverse')
ON CONFLICT ON CONSTRAINT uq_permission_view_requirement DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'gl_account.view'
WHERE mutation.permission_code = 'opening_balance.prepare'
ON CONFLICT ON CONSTRAINT uq_permission_view_requirement DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'journal.view'
WHERE mutation.permission_code IN ('opening_balance.approve', 'opening_balance.reverse')
ON CONFLICT ON CONSTRAINT uq_permission_view_requirement DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code LIKE 'opening\_balance.%'
ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

-- Every seeded tenant administrator and the bootstrap local-admin hold every code (V23's rule).
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT r.organisation_id, r.id, p.id, NOW(), NOW(), NOW()
FROM role r
CROSS JOIN permission p
WHERE r.system_role
  AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
  AND (
      r.role_code = 'TENANT_ADMIN'
      OR (r.role_code = 'local-admin'
          AND r.organisation_id = '22222222-2222-2222-2222-222222222222')
  )
  AND p.permission_code LIKE 'opening\_balance.%'
ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

-- The seeded maker prepares and reads; the seeded checker approves and reads (V53's pattern).
-- Neither reverses, which is a break-glass code.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT r.organisation_id, r.id, p.id, NOW(), NOW(), NOW()
FROM role r
JOIN permission p ON (
    (r.role_code = 'ACCOUNTING_OPERATOR'
        AND p.permission_code IN ('opening_balance.view', 'opening_balance.prepare'))
    OR (r.role_code = 'ACCOUNTING_APPROVER'
        AND p.permission_code IN ('opening_balance.view', 'opening_balance.approve'))
)
WHERE r.system_role
  AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- 5. The OPENING entry type (ADR 0061 D5). Rebuilt last: NOT VALID, then VALIDATE (R1, V54's
--    precedent). A ledger that holds no opening yet is the common case, so the scan is short.
-- ---------------------------------------------------------------------------------------------

ALTER TABLE public.journal_entry
    DROP CONSTRAINT chk_journal_entry_type,
    ADD CONSTRAINT chk_journal_entry_type CHECK (entry_type IN (
        'STANDARD', 'MANUAL', 'REVERSAL', 'REVALUATION', 'CLOSING', 'OPENING'))
    NOT VALID;

ALTER TABLE public.journal_entry VALIDATE CONSTRAINT chk_journal_entry_type;

COMMENT ON CONSTRAINT chk_journal_entry_type ON public.journal_entry IS
    'STANDARD, MANUAL, REVERSAL, REVALUATION (V54), CLOSING (V58) and, since V71, OPENING: the '
    'opening journals of an approved opening-balance batch (#520, ADR 0061 D5). The source-module '
    'checks are patterns, so they need no widening.';

-- ---------------------------------------------------------------------------------------------
-- 6. Post-conditions.
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    col text;
    paired BIGINT;
    outsiders BIGINT;
BEGIN
    -- The batch: SELECT and INSERT, no DELETE or TRUNCATE, and no table-level UPDATE.
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.opening_balance_batch', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.opening_balance_batch', 'INSERT')
        OR pg_catalog.has_table_privilege(app_role, 'public.opening_balance_batch', 'DELETE')
        OR pg_catalog.has_table_privilege(app_role, 'public.opening_balance_batch', 'TRUNCATE')
    THEN
        RAISE EXCEPTION 'V71 post-condition failed: % must hold SELECT, INSERT and no DELETE or '
            'TRUNCATE on opening_balance_batch', app_role;
    END IF;
    FOREACH col IN ARRAY ARRAY['organisation_id', 'created_by', 'created_at', 'guid'] LOOP
        IF pg_catalog.has_column_privilege(app_role, 'public.opening_balance_batch', col,
                'UPDATE') THEN
            RAISE EXCEPTION 'V71 post-condition failed: % may update opening_balance_batch.%',
                app_role, col;
        END IF;
    END LOOP;
    FOREACH col IN ARRAY ARRAY['status', 'posting_request_id', 'row_version'] LOOP
        IF NOT pg_catalog.has_column_privilege(app_role, 'public.opening_balance_batch', col,
                'UPDATE') THEN
            RAISE EXCEPTION 'V71 post-condition failed: % may not update opening_balance_batch.%',
                app_role, col;
        END IF;
    END LOOP;

    -- The lines: DELETE is granted for a draft's replacement; no UPDATE of any kind.
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.opening_balance_line', 'DELETE')
        OR pg_catalog.has_table_privilege(app_role, 'public.opening_balance_line', 'UPDATE')
    THEN
        RAISE EXCEPTION 'V71 post-condition failed: % must delete and not update '
            'opening_balance_line', app_role;
    END IF;

    -- The log: append-only.
    IF NOT pg_catalog.has_table_privilege(app_role,
            'public.opening_balance_batch_transition_log', 'INSERT')
        OR pg_catalog.has_table_privilege(app_role,
            'public.opening_balance_batch_transition_log', 'UPDATE')
        OR pg_catalog.has_table_privilege(app_role,
            'public.opening_balance_batch_transition_log', 'DELETE')
    THEN
        RAISE EXCEPTION 'V71 post-condition failed: the opening-balance log is not append-only';
    END IF;

    -- Each new code has its catalogue metadata and the view requirements it names.
    IF (SELECT COUNT(*) FROM permission
        WHERE permission_code IN ('opening_balance.view', 'opening_balance.prepare',
            'opening_balance.approve', 'opening_balance.reverse')
          AND status = 'ACTIVE' AND grant_scope = 'TENANT') <> 4
    THEN
        RAISE EXCEPTION 'V71 post-condition failed: the four opening_balance codes are missing';
    END IF;
    SELECT COUNT(*) INTO paired
    FROM permission_view_requirement r
    JOIN permission m ON m.id = r.permission_id
    WHERE m.permission_code IN ('opening_balance.prepare', 'opening_balance.approve',
        'opening_balance.reverse');
    IF paired <> 6 THEN
        RAISE EXCEPTION 'V71 post-condition failed: expected 6 view requirements, found %', paired;
    END IF;

    -- The break-glass reversal is held by no role but the administrators (V23's rule).
    SELECT COUNT(*) INTO outsiders
    FROM role_permission rp
    JOIN permission p ON p.id = rp.permission_id
    JOIN role r ON r.id = rp.role_id AND r.organisation_id = rp.organisation_id
    WHERE p.permission_code = 'opening_balance.reverse'
      AND NOT (
          r.id = '50000000-0000-0000-0000-000000000001'
          OR (r.system_role AND r.role_code = 'TENANT_ADMIN')
          OR (r.role_code = 'local-admin'
              AND r.organisation_id = '22222222-2222-2222-2222-222222222222')
      );
    IF outsiders > 0 THEN
        RAISE EXCEPTION 'V71 post-condition failed: % role grants of opening_balance.reverse name '
            'a role that is not an administrator', outsiders;
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
                    WHERE conrelid = 'public.journal_entry'::regclass
                      AND conname = 'chk_journal_entry_type'
                      AND convalidated
                      AND pg_catalog.pg_get_constraintdef(oid) LIKE '%OPENING%')
    THEN
        RAISE EXCEPTION 'V71 post-condition failed: chk_journal_entry_type must admit and validate '
            'OPENING';
    END IF;
END $$;

