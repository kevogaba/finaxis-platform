-- Issue #570 (E4.4, epic #566): tills, the vault, their sessions and cash transfers.
-- Design authority: docs/database/payments-erd.md ("Tills and cash") and ADR 0067 (M3, M10, M18).
-- If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS, in two parts.
--   1. till (a teller's till or a branch's vault, with its cash balance), till_session (one person
--      holding one till on one business date), till_movement (the TELLER_CASH sub-ledger,
--      append-only) and cash_transfer (cash asked for, approved and posted once received). No
--      transition log, as V77.
--   2. The permission section (from the marker to the end): six codes (ids 005 to 010 of the
--      45000000-... block), their view requirement and their grants to the administrator roles
--      (V23's rule).
--
-- FOR LATER. The variance columns of a session are decided by #574. The settlement-account ends,
-- expected_on, external_reference and sent_journal_id of a transfer are written by #576, with no
-- migration of their own.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT on the
-- four tables, and a column-level UPDATE of what changes on three of them. A movement is never
-- rewritten. No DELETE.
--
-- RE-RUNS. Part 1 is not re-runnable (the pre-condition refuses a second run). Part 2 is
-- idempotent (ON CONFLICT DO NOTHING) and its test re-runs it alone (TillPermissionMigrationTests).
-- Pre- and post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent). It adds tables only, so it is safe on tenants
-- in use.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    existing text[];
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V114: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.settlement_account') IS NULL THEN
        RAISE EXCEPTION 'V114 expects settlement_account (V113)';
    END IF;
    SELECT pg_catalog.array_agg(t ORDER BY t) INTO existing
    FROM unnest(ARRAY['till', 'till_session', 'till_movement', 'cash_transfer']) AS t
    WHERE pg_catalog.to_regclass('public.' || t) IS NOT NULL;
    IF existing IS NOT NULL THEN
        RAISE EXCEPTION 'V114: tables % already exist', array_to_string(existing, ', ');
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id BETWEEN '45000000-0000-0000-0000-000000000005'
                     AND '45000000-0000-0000-0000-000000000010'
           OR permission_code IN ('till.view', 'till.manage',
                                  'till_session.operate', 'till_session.supervise',
                                  'cash_transfer.request', 'cash_transfer.approve')
    ) THEN
        RAISE EXCEPTION 'V114: 45000000-...-005 to -010 or one of its codes is already taken';
    END IF;
END $$;

CREATE TABLE public.till (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    branch_id UUID NOT NULL,
    code TEXT NOT NULL,
    name TEXT NOT NULL,
    kind TEXT NOT NULL,
    currency_code CHAR(3) NOT NULL,
    cash_limit NUMERIC(23, 6),
    cash_balance NUMERIC(23, 6) NOT NULL DEFAULT 0,
    status TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_till_guid UNIQUE (guid),
    CONSTRAINT uq_till_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_till_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT uq_till_code UNIQUE (organisation_id, code),
    CONSTRAINT fk_till_branch
        FOREIGN KEY (organisation_id, branch_id) REFERENCES public.branch (organisation_id, id),
    CONSTRAINT chk_till_code CHECK (code ~ '^[A-Z][A-Z0-9_-]{0,19}$'),
    CONSTRAINT chk_till_name
        CHECK (char_length(name) BETWEEN 1 AND 200 AND name ~ '[^[:space:]]'),
    CONSTRAINT chk_till_kind CHECK (kind IN ('TILL', 'VAULT')),
    CONSTRAINT chk_till_currency CHECK (currency_code ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_till_cash_limit
        CHECK (cash_limit > 0 AND (kind = 'VAULT' OR cash_limit IS NOT NULL)),
    CONSTRAINT chk_till_cash_balance
        CHECK (cash_balance >= 0 AND (status = 'ACTIVE' OR cash_balance = 0)),
    CONSTRAINT chk_till_status CHECK (status IN ('ACTIVE', 'CLOSED')),
    CONSTRAINT chk_till_row_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_till_active_vault
    ON public.till (organisation_id, branch_id, currency_code)
    WHERE kind = 'VAULT' AND status = 'ACTIVE';

CREATE TABLE public.till_session (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    till_id UUID NOT NULL,
    teller_user_id UUID NOT NULL,
    business_date DATE NOT NULL,
    status TEXT NOT NULL,
    opening_balance NUMERIC(23, 6) NOT NULL,
    expected_closing NUMERIC(23, 6),
    counted_closing NUMERIC(23, 6),
    denomination_counts JSONB,
    variance NUMERIC(23, 6),
    variance_status TEXT,
    variance_decided_by UUID,
    variance_decided_at TIMESTAMPTZ,
    variance_self_approved BOOLEAN NOT NULL DEFAULT FALSE,
    variance_reason TEXT,
    variance_journal_id UUID,
    reopened_by UUID,
    reopened_at TIMESTAMPTZ,
    reopen_reason TEXT,
    closed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_till_session_guid UNIQUE (guid),
    CONSTRAINT uq_till_session_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_till_session_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT uq_till_session_till UNIQUE (organisation_id, till_id, id),
    CONSTRAINT uq_till_session_teller_day
        UNIQUE (organisation_id, teller_user_id, business_date),
    CONSTRAINT fk_till_session_till
        FOREIGN KEY (organisation_id, till_id) REFERENCES public.till (organisation_id, id),
    CONSTRAINT fk_till_session_variance_journal
        FOREIGN KEY (organisation_id, variance_journal_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT chk_till_session_status CHECK (status IN ('OPEN', 'BALANCING', 'CLOSED')),
    CONSTRAINT chk_till_session_counted
        CHECK ((status <> 'OPEN') = (counted_closing IS NOT NULL)
            AND (counted_closing IS NULL) = (expected_closing IS NULL)
            AND (counted_closing IS NULL) = (denomination_counts IS NULL)
            AND (counted_closing IS NULL) = (variance IS NULL)),
    CONSTRAINT chk_till_session_amounts
        CHECK (opening_balance >= 0 AND expected_closing >= 0 AND counted_closing >= 0
            AND variance = counted_closing - expected_closing),
    CONSTRAINT chk_till_session_denominations
        CHECK (denomination_counts IS NULL OR (jsonb_typeof(denomination_counts) = 'array'
            AND octet_length(denomination_counts::text) <= 8192)),
    CONSTRAINT chk_till_session_variance
        CHECK ((COALESCE(variance, 0) <> 0) = (variance_status IS NOT NULL)
            AND (variance_status IS NULL) = (variance_reason IS NULL)
            AND variance_status IN ('PENDING', 'APPROVED')),
    CONSTRAINT chk_till_session_variance_decision
        CHECK ((variance_status IS NOT DISTINCT FROM 'APPROVED')
                = (variance_decided_by IS NOT NULL)
            AND (variance_decided_by IS NULL) = (variance_decided_at IS NULL)
            AND (variance_decided_by IS NULL) = (variance_journal_id IS NULL)
            AND variance_self_approved
                = (variance_decided_by IS NOT DISTINCT FROM teller_user_id)),
    CONSTRAINT chk_till_session_variance_reason
        CHECK (variance_reason IS NULL OR (char_length(variance_reason) BETWEEN 1 AND 500
            AND variance_reason ~ '[^[:space:]]')),
    CONSTRAINT chk_till_session_reopened
        CHECK ((reopened_by IS NULL) = (reopened_at IS NULL)
            AND (reopened_by IS NULL) = (reopen_reason IS NULL)
            AND reopened_by <> teller_user_id),
    CONSTRAINT chk_till_session_reopen_reason
        CHECK (reopen_reason IS NULL OR (char_length(reopen_reason) BETWEEN 1 AND 500
            AND reopen_reason ~ '[^[:space:]]')),
    CONSTRAINT chk_till_session_closed CHECK ((status = 'CLOSED') = (closed_at IS NOT NULL)),
    CONSTRAINT chk_till_session_closed_settled
        CHECK (status <> 'CLOSED' OR variance_status IS DISTINCT FROM 'PENDING'),
    CONSTRAINT chk_till_session_row_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_till_session_open_till
    ON public.till_session (organisation_id, till_id)
    WHERE status <> 'CLOSED';

CREATE INDEX idx_till_session_till_date
    ON public.till_session (organisation_id, till_id, business_date DESC);

CREATE TABLE public.till_movement (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    till_id UUID NOT NULL,
    till_session_id UUID NOT NULL,
    movement_type TEXT NOT NULL,
    amount NUMERIC(23, 6) NOT NULL,
    business_date DATE NOT NULL,
    source_reference TEXT NOT NULL,
    journal_entry_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    CONSTRAINT uq_till_movement_guid UNIQUE (guid),
    CONSTRAINT uq_till_movement_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_till_movement_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT uq_till_movement_source UNIQUE (organisation_id, till_id, source_reference),
    CONSTRAINT fk_till_movement_till
        FOREIGN KEY (organisation_id, till_id) REFERENCES public.till (organisation_id, id),
    CONSTRAINT fk_till_movement_session
        FOREIGN KEY (organisation_id, till_id, till_session_id)
        REFERENCES public.till_session (organisation_id, till_id, id),
    CONSTRAINT fk_till_movement_journal
        FOREIGN KEY (organisation_id, journal_entry_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT chk_till_movement_amount CHECK (
        CASE
            WHEN movement_type IN ('RECEIPT', 'TRANSFER_IN', 'OVER', 'OPENING') THEN amount > 0
            WHEN movement_type IN ('PAYOUT', 'TRANSFER_OUT', 'SHORT') THEN amount < 0
            ELSE movement_type = 'REVERSAL' AND amount <> 0
        END),
    CONSTRAINT chk_till_movement_source_reference
        CHECK (char_length(source_reference) BETWEEN 1 AND 200
            AND source_reference ~ '[^[:space:]]')
);

CREATE INDEX idx_till_movement_session
    ON public.till_movement (organisation_id, till_session_id, id);

CREATE TABLE public.cash_transfer (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    from_till_id UUID,
    from_settlement_account_id UUID,
    to_till_id UUID,
    to_settlement_account_id UUID,
    amount NUMERIC(23, 6) NOT NULL,
    request_reason TEXT,
    expected_on DATE,
    status TEXT NOT NULL,
    proposed_by UUID NOT NULL,
    proposed_at TIMESTAMPTZ NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    self_approved BOOLEAN NOT NULL DEFAULT FALSE,
    external_reference TEXT,
    sent_journal_id UUID,
    received_by UUID,
    received_at TIMESTAMPTZ,
    received_journal_id UUID,
    cancelled_by UUID,
    cancelled_at TIMESTAMPTZ,
    cancel_reason TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_cash_transfer_guid UNIQUE (guid),
    CONSTRAINT uq_cash_transfer_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_cash_transfer_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_cash_transfer_from_till
        FOREIGN KEY (organisation_id, from_till_id) REFERENCES public.till (organisation_id, id),
    CONSTRAINT fk_cash_transfer_to_till
        FOREIGN KEY (organisation_id, to_till_id) REFERENCES public.till (organisation_id, id),
    CONSTRAINT fk_cash_transfer_from_settlement_account
        FOREIGN KEY (organisation_id, from_settlement_account_id)
        REFERENCES public.settlement_account (organisation_id, id),
    CONSTRAINT fk_cash_transfer_to_settlement_account
        FOREIGN KEY (organisation_id, to_settlement_account_id)
        REFERENCES public.settlement_account (organisation_id, id),
    CONSTRAINT fk_cash_transfer_sent_journal
        FOREIGN KEY (organisation_id, sent_journal_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT fk_cash_transfer_received_journal
        FOREIGN KEY (organisation_id, received_journal_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT chk_cash_transfer_ends
        CHECK (num_nonnulls(from_till_id, from_settlement_account_id) = 1
            AND num_nonnulls(to_till_id, to_settlement_account_id) = 1
            AND (from_till_id <> to_till_id) IS NOT FALSE),
    CONSTRAINT chk_cash_transfer_amount CHECK (amount > 0),
    CONSTRAINT chk_cash_transfer_request_reason
        CHECK (request_reason IS NULL OR (char_length(request_reason) BETWEEN 1 AND 500
            AND request_reason ~ '[^[:space:]]')),
    CONSTRAINT chk_cash_transfer_expected_on
        CHECK (expected_on IS NOT NULL
            OR (from_settlement_account_id IS NULL AND to_settlement_account_id IS NULL)),
    CONSTRAINT chk_cash_transfer_status CHECK (status IN (
        'PENDING', 'APPROVED', 'SENT', 'RECEIVED', 'REJECTED', 'WITHDRAWN', 'CANCELLED')),
    CONSTRAINT chk_cash_transfer_decision
        CHECK ((status = 'PENDING') = (decided_by IS NULL)
            AND (status = 'PENDING') = (decided_at IS NULL)),
    CONSTRAINT chk_cash_transfer_second_actor
        CHECK (status <> 'REJECTED' OR decided_by <> proposed_by),
    -- A tenant may let the requester approve (ADR 0066); the row then has to say so.
    CONSTRAINT chk_cash_transfer_self_approved
        CHECK (self_approved = (status IN ('APPROVED', 'SENT', 'RECEIVED', 'CANCELLED')
            AND decided_by IS NOT NULL AND decided_by = proposed_by)),
    CONSTRAINT chk_cash_transfer_withdrawn
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    CONSTRAINT chk_cash_transfer_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_cash_transfer_external_reference
        CHECK (external_reference IS NULL OR (char_length(external_reference) BETWEEN 1 AND 100
            AND external_reference ~ '[^[:space:]]')),
    -- Cash between tills is posted once, when it arrives; only a bank or float end is sent first.
    CONSTRAINT chk_cash_transfer_sent
        CHECK ((sent_journal_id IS NULL OR from_till_id IS NULL OR to_till_id IS NULL)
            AND (status <> 'SENT' OR sent_journal_id IS NOT NULL)
            AND (sent_journal_id IS NULL OR status IN ('SENT', 'RECEIVED', 'CANCELLED'))),
    CONSTRAINT chk_cash_transfer_received
        CHECK ((status = 'RECEIVED') = (received_by IS NOT NULL)
            AND (status = 'RECEIVED') = (received_at IS NOT NULL)
            AND (status = 'RECEIVED') = (received_journal_id IS NOT NULL)),
    CONSTRAINT chk_cash_transfer_cancelled
        CHECK ((status = 'CANCELLED') = (cancelled_by IS NOT NULL)
            AND (status = 'CANCELLED') = (cancelled_at IS NOT NULL)
            AND (status = 'CANCELLED') = (cancel_reason IS NOT NULL)),
    CONSTRAINT chk_cash_transfer_cancel_reason
        CHECK (cancel_reason IS NULL OR (char_length(cancel_reason) BETWEEN 1 AND 500
            AND cancel_reason ~ '[^[:space:]]')),
    CONSTRAINT chk_cash_transfer_row_version CHECK (row_version >= 0)
);

CREATE INDEX idx_cash_transfer_status
    ON public.cash_transfer (organisation_id, status, proposed_at DESC);

COMMENT ON TABLE public.till IS
    'A teller''s till or a branch''s vault (ADR 0067 M10). Its branch, kind and currency never '
    'change. cash_balance is written with the movement that changes it, and never by hand.';
COMMENT ON TABLE public.till_session IS
    'One person holding one till on one business date, from opening to a counted close (M10).';
COMMENT ON TABLE public.till_movement IS
    'The TELLER_CASH sub-ledger: one signed row and one journal for each movement of cash (M10).';
COMMENT ON TABLE public.cash_transfer IS
    'Cash one person asks to move and another approves. Between tills it is posted once, when the '
    'destination confirms what it counted (M10).';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.till FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.till TO %I', app_role);
    EXECUTE format('GRANT UPDATE (name, cash_limit, cash_balance, status, updated_at, updated_by, '
        || 'row_version)'
        || ' ON TABLE public.till TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.till_session FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.till_session TO %I', app_role);
    EXECUTE format('GRANT UPDATE (status, expected_closing, counted_closing, denomination_counts, '
        || 'variance, variance_status, variance_decided_by, '
        || 'variance_decided_at, variance_self_approved, variance_reason, '
        || 'variance_journal_id, reopened_by, reopened_at, reopen_reason, '
        || 'closed_at, updated_at, updated_by, row_version)'
        || ' ON TABLE public.till_session TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.till_movement FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.till_movement TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.cash_transfer FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.cash_transfer TO %I', app_role);
    EXECUTE format('GRANT UPDATE (status, decided_by, decided_at, decision_reason, self_approved, '
        || 'external_reference, sent_journal_id, received_by, received_at, '
        || 'received_journal_id, cancelled_by, cancelled_at, cancel_reason, '
        || 'updated_at, updated_by, row_version)'
        || ' ON TABLE public.cash_transfer TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    checked record;
    privilege text;
    updatable text[];
BEGIN
    FOR checked IN
        SELECT 'till' AS name,
            ARRAY['cash_balance', 'cash_limit', 'name', 'row_version', 'status', 'updated_at',
            'updated_by']::text[] AS columns
        UNION ALL
        SELECT 'till_session',
            ARRAY['closed_at', 'counted_closing', 'denomination_counts', 'expected_closing',
            'reopen_reason', 'reopened_at', 'reopened_by', 'row_version', 'status',
            'updated_at', 'updated_by', 'variance', 'variance_decided_at',
            'variance_decided_by', 'variance_journal_id', 'variance_reason',
            'variance_self_approved', 'variance_status']::text[]
        UNION ALL
        SELECT 'till_movement', NULL::text[]
        UNION ALL
        SELECT 'cash_transfer',
            ARRAY['cancel_reason', 'cancelled_at', 'cancelled_by', 'decided_at', 'decided_by',
            'decision_reason', 'external_reference', 'received_at', 'received_by',
            'received_journal_id', 'row_version', 'self_approved', 'sent_journal_id', 'status',
            'updated_at', 'updated_by']::text[]
    LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, 'INSERT')
        THEN
            RAISE EXCEPTION 'V114 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, checked.name;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, privilege) THEN
                RAISE EXCEPTION 'V114 post-condition failed: % holds table-level % on %',
                    app_role, privilege, checked.name;
            END IF;
        END LOOP;
        SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name::text COLLATE "C")
        INTO updatable
        FROM information_schema.columns c
        WHERE c.table_schema = 'public' AND c.table_name = checked.name
          AND pg_catalog.has_column_privilege(app_role, 'public.' || checked.name,
              c.column_name, 'UPDATE');
        IF updatable IS DISTINCT FROM checked.columns THEN
            RAISE EXCEPTION 'V114 post-condition failed: % may update % on %',
                app_role, updatable, checked.name;
        END IF;
    END LOOP;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permissions (ADR 0067, block 45000000-..., module payments)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('45000000-0000-0000-0000-000000000005', 'till.view',
     'View tills', 'payments',
     'Read tills, the vault, their sessions, movements and cash transfers (ADR 0067 M10).',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('45000000-0000-0000-0000-000000000006', 'till.manage',
     'Manage tills', 'payments',
     'Create, edit and close a till or a vault (ADR 0067 M10).',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('45000000-0000-0000-0000-000000000007', 'till_session.operate',
     'Operate a till', 'payments',
     'Open, count and close your own session on a till or vault, and receive cash into it '
     '(ADR 0067 M10).',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('45000000-0000-0000-0000-000000000008', 'till_session.supervise',
     'Supervise till sessions', 'payments',
     'Reopen another person''s closed session of the same day (ADR 0067 M10).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('45000000-0000-0000-0000-000000000009', 'cash_transfer.request',
     'Request cash transfers', 'payments',
     'Ask to move cash out of the till or vault you hold, and withdraw your request '
     '(ADR 0067 M10).',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('45000000-0000-0000-0000-000000000010', 'cash_transfer.approve',
     'Approve cash transfers', 'payments',
     'Approve or reject a cash transfer another person requested, and cancel an approved one '
     '(ADR 0067 M10).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'till.view'
WHERE mutation.permission_code IN
    ('till.manage', 'till_session.operate', 'till_session.supervise', 'cash_transfer.request',
     'cash_transfer.approve')
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue, and every seeded tenant administrator and the
-- bootstrap local-admin hold the six codes (V23's rule). No other seeded bundle receives one.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT r.organisation_id, r.id, p.id, NOW(), NOW(), NOW()
FROM role r
CROSS JOIN permission p
WHERE r.system_role
  AND (
      r.id = '50000000-0000-0000-0000-000000000001'
      OR (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
          AND (r.role_code = 'TENANT_ADMIN'
               OR (r.role_code = 'local-admin'
                   AND r.organisation_id = '22222222-2222-2222-2222-222222222222')))
  )
  AND p.permission_code IN ('till.view', 'till.manage',
                            'till_session.operate', 'till_session.supervise',
                            'cash_transfer.request', 'cash_transfer.approve')
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    codes CONSTANT text[] := ARRAY['till.view', 'till.manage',
                                   'till_session.operate', 'till_session.supervise',
                                   'cash_transfer.request', 'cash_transfer.approve'];
    seeded BIGINT;
    paired BIGINT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded FROM public.permission
    WHERE module_code = 'payments' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND ((id = '45000000-0000-0000-0000-000000000005'
            AND permission_code = 'till.view'
            AND kind = 'VIEW' AND risk_level = 'LOW')
        OR (id = '45000000-0000-0000-0000-000000000006'
            AND permission_code = 'till.manage'
            AND kind = 'MUTATION' AND risk_level = 'MEDIUM')
        OR (id = '45000000-0000-0000-0000-000000000007'
            AND permission_code = 'till_session.operate'
            AND kind = 'MUTATION' AND risk_level = 'MEDIUM')
        OR (id = '45000000-0000-0000-0000-000000000008'
            AND permission_code = 'till_session.supervise'
            AND kind = 'MUTATION' AND risk_level = 'HIGH')
        OR (id = '45000000-0000-0000-0000-000000000009'
            AND permission_code = 'cash_transfer.request'
            AND kind = 'MUTATION' AND risk_level = 'MEDIUM')
        OR (id = '45000000-0000-0000-0000-000000000010'
            AND permission_code = 'cash_transfer.approve'
            AND kind = 'MUTATION' AND risk_level = 'HIGH'));
    IF seeded <> 6 THEN
        RAISE EXCEPTION 'V114 post-condition failed: the six permissions are not seeded as '
            'planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE v.permission_code = 'till.view' AND m.permission_code = ANY (codes);
    IF paired <> 5 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code = ANY (codes)) <> 5 THEN
        RAISE EXCEPTION 'V114 post-condition failed: expected exactly five view requirements, '
            'found %', paired;
    END IF;

    SELECT COUNT(*) INTO missing
    FROM public.role r
    WHERE r.system_role
      AND (r.id = '50000000-0000-0000-0000-000000000001'
           OR (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222'))))
      AND (SELECT COUNT(*) FROM public.role_permission rp
           JOIN public.permission p ON p.id = rp.permission_id
           WHERE rp.role_id = r.id AND p.permission_code = ANY (codes)) <> 6;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V114 post-condition failed: % administrator role(s) lack a code', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code = ANY (codes)
      AND r.system_role
      AND r.id <> '50000000-0000-0000-0000-000000000001'
      AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222')));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V114 post-condition failed: % grant(s) sit outside the administrator '
            'roles', widened;
    END IF;
END $$;
