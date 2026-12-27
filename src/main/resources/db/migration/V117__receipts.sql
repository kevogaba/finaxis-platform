-- Issue #573 (E4.7, epic #566): money received, what it paid, and undoing it.
-- Design authority: docs/database/payments-erd.md ("Receipts (#573)") and ADR 0067 (M3, M5 to M7).
-- If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS, in two parts.
--   1. receipt (money in, once for each account or session and reference), receipt_allocation (each
--      part of it and the journal that applied it) and receipt_reversal (a request to undo one and
--      its decision), and the key statement_line was waiting for (V115).
--   2. The permission section (from the marker to the end): four codes (ids 018 to 021 of the
--      45000000-... block), their view requirements and their grants to the administrator roles
--      (V23's rule).
--
-- THE SECOND PERSON of a reversal is the service's rule, behind the tenant's switch (ADR 0066): a
-- row approved by who asked for it has to say so.
--
-- FOR LATER. Cash (till_session_id) is written by #578, UNCLEARED and BOUNCED by #580, IN_SUSPENSE
-- by #577, and the employer's payment and its parts by #581.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT on all
-- three, and a column-level UPDATE of what a later act decides. The amount, the channel, the
-- account and the reference are never rewritten. No DELETE.
--
-- RE-RUNS. Part 1 is not re-runnable (the pre-condition refuses a second run). Part 2 is
-- idempotent (ON CONFLICT DO NOTHING) and ReceiptPermissionMigrationTests re-runs it alone.
-- Pre- and post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent). The one existing table it touches is
-- statement_line, which gains a key over a column nothing has written, so it is safe on tenants in
-- use.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    existing text[];
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V117: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.payout_instruction') IS NULL THEN
        RAISE EXCEPTION 'V117 expects payout_instruction (V116)';
    END IF;
    SELECT pg_catalog.array_agg(t ORDER BY t) INTO existing
    FROM unnest(ARRAY['receipt', 'receipt_allocation', 'receipt_reversal']) AS t
    WHERE pg_catalog.to_regclass('public.' || t) IS NOT NULL;
    IF existing IS NOT NULL THEN
        RAISE EXCEPTION 'V117: tables % already exist', array_to_string(existing, ', ');
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id BETWEEN '45000000-0000-0000-0000-000000000018'
                     AND '45000000-0000-0000-0000-000000000021'
           OR permission_code IN ('receipt.view', 'receipt.record', 'receipt.request_reversal',
                                  'receipt.approve_reversal')
    ) THEN
        RAISE EXCEPTION 'V117: 45000000-...-018 to -021 or one of its codes is already taken';
    END IF;
END $$;

CREATE TABLE public.receipt (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    receipt_number TEXT NOT NULL,
    channel TEXT NOT NULL,
    branch_id UUID NOT NULL,
    settlement_account_id UUID,
    till_session_id UUID,
    parent_receipt_id UUID,
    member_id UUID,
    employer_id UUID,
    amount NUMERIC(23, 6) NOT NULL,
    currency_code CHAR(3) NOT NULL,
    business_date DATE NOT NULL,
    value_date DATE NOT NULL,
    external_reference TEXT NOT NULL,
    payer_reference_enc TEXT,
    source TEXT NOT NULL,
    status TEXT NOT NULL,
    split_by TEXT,
    settlement_journal_id UUID,
    reversed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_receipt_guid UNIQUE (guid),
    CONSTRAINT uq_receipt_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_receipt_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT uq_receipt_number UNIQUE (organisation_id, receipt_number),
    CONSTRAINT fk_receipt_branch
        FOREIGN KEY (organisation_id, branch_id)
        REFERENCES public.branch (organisation_id, id),
    CONSTRAINT fk_receipt_settlement_account
        FOREIGN KEY (organisation_id, settlement_account_id)
        REFERENCES public.settlement_account (organisation_id, id),
    CONSTRAINT fk_receipt_till_session
        FOREIGN KEY (organisation_id, till_session_id)
        REFERENCES public.till_session (organisation_id, id),
    CONSTRAINT fk_receipt_parent
        FOREIGN KEY (organisation_id, parent_receipt_id)
        REFERENCES public.receipt (organisation_id, id),
    CONSTRAINT fk_receipt_member
        FOREIGN KEY (organisation_id, member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT fk_receipt_employer
        FOREIGN KEY (organisation_id, employer_id)
        REFERENCES public.employer (organisation_id, id),
    CONSTRAINT fk_receipt_settlement_journal
        FOREIGN KEY (organisation_id, settlement_journal_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT chk_receipt_number CHECK (receipt_number ~ '^R[0-9]{8,19}$'),
    CONSTRAINT chk_receipt_channel CHECK (channel IN (
        'CASH', 'BANK', 'MOBILE_MONEY', 'CHEQUE', 'CHECK_OFF', 'INTERNAL')),
    -- Where the money is: an account, a till, the employer's payment, or money already held.
    CONSTRAINT chk_receipt_place
        CHECK ((channel IN ('BANK', 'MOBILE_MONEY', 'CHEQUE')) = (settlement_account_id IS NOT NULL)
            AND (channel = 'CASH') = (till_session_id IS NOT NULL)
            AND (channel = 'CHECK_OFF') = (parent_receipt_id IS NOT NULL)),
    CONSTRAINT chk_receipt_amount CHECK (amount > 0),
    CONSTRAINT chk_receipt_currency CHECK (currency_code ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_receipt_value_date CHECK (value_date <= business_date),
    CONSTRAINT chk_receipt_external_reference
        CHECK (char_length(external_reference) BETWEEN 1 AND 100
            AND external_reference ~ '[^[:space:]]'),
    CONSTRAINT chk_receipt_payer_reference_enc
        CHECK (payer_reference_enc IS NULL OR char_length(payer_reference_enc) > 0),
    CONSTRAINT chk_receipt_source CHECK (source IN ('CAPTURED', 'STATEMENT', 'REMITTANCE')),
    CONSTRAINT chk_receipt_status CHECK (status IN (
        'UNCLEARED', 'ALLOCATED', 'IN_SUSPENSE', 'SPLIT', 'BOUNCED', 'REVERSED')),
    -- An employer's payment is split among its members and is nobody's own.
    CONSTRAINT chk_receipt_payer
        CHECK (CASE
            WHEN employer_id IS NOT NULL THEN member_id IS NULL
            ELSE member_id IS NOT NULL OR status IN ('IN_SUSPENSE', 'REVERSED')
        END AND (status <> 'SPLIT' OR employer_id IS NOT NULL)),
    CONSTRAINT chk_receipt_split_by
        CHECK ((split_by IS NULL OR split_by IN ('EXPLICIT', 'PRIORITY'))
            AND CASE status
                WHEN 'ALLOCATED' THEN split_by IS NOT NULL
                WHEN 'REVERSED' THEN TRUE
                ELSE split_by IS NULL
            END),
    CONSTRAINT chk_receipt_settlement_journal
        CHECK ((channel = 'CHECK_OFF') = (settlement_journal_id IS NULL)),
    CONSTRAINT chk_receipt_reversed CHECK ((status = 'REVERSED') = (reversed_at IS NOT NULL)),
    CONSTRAINT chk_receipt_row_version CHECK (row_version >= 0)
);

-- One payment is received once, whatever became of it. A bounced cheque may be presented again.
CREATE UNIQUE INDEX uq_receipt_settlement_reference
    ON public.receipt (organisation_id, settlement_account_id, external_reference)
    WHERE settlement_account_id IS NOT NULL AND status <> 'BOUNCED';

CREATE UNIQUE INDEX uq_receipt_session_reference
    ON public.receipt (organisation_id, till_session_id, external_reference)
    WHERE till_session_id IS NOT NULL;

CREATE UNIQUE INDEX uq_receipt_internal_reference
    ON public.receipt (organisation_id, external_reference)
    WHERE channel = 'INTERNAL';

CREATE UNIQUE INDEX uq_receipt_parent_reference
    ON public.receipt (organisation_id, parent_receipt_id, external_reference)
    WHERE parent_receipt_id IS NOT NULL;

CREATE INDEX idx_receipt_member
    ON public.receipt (organisation_id, member_id, business_date DESC, id DESC)
    WHERE member_id IS NOT NULL;

CREATE INDEX idx_receipt_branch
    ON public.receipt (organisation_id, branch_id, business_date DESC, id DESC);

CREATE INDEX idx_receipt_business_date
    ON public.receipt (organisation_id, business_date DESC, id DESC);

CREATE INDEX idx_receipt_open
    ON public.receipt (organisation_id, status)
    WHERE status IN ('UNCLEARED', 'IN_SUSPENSE', 'SPLIT');

CREATE TABLE public.receipt_allocation (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    receipt_id UUID NOT NULL,
    sequence INTEGER NOT NULL,
    obligation_type TEXT NOT NULL,
    obligation_reference TEXT NOT NULL,
    branch_id UUID NOT NULL,
    amount NUMERIC(23, 6) NOT NULL,
    journal_entry_id UUID NOT NULL,
    clearing_journal_id UUID,
    reversal_journal_id UUID,
    reversed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_receipt_allocation_guid UNIQUE (guid),
    CONSTRAINT uq_receipt_allocation_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_receipt_allocation_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT uq_receipt_allocation_sequence UNIQUE (organisation_id, receipt_id, sequence),
    CONSTRAINT fk_receipt_allocation_receipt
        FOREIGN KEY (organisation_id, receipt_id)
        REFERENCES public.receipt (organisation_id, id),
    CONSTRAINT fk_receipt_allocation_branch
        FOREIGN KEY (organisation_id, branch_id)
        REFERENCES public.branch (organisation_id, id),
    CONSTRAINT fk_receipt_allocation_journal
        FOREIGN KEY (organisation_id, journal_entry_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT fk_receipt_allocation_clearing_journal
        FOREIGN KEY (organisation_id, clearing_journal_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT fk_receipt_allocation_reversal_journal
        FOREIGN KEY (organisation_id, reversal_journal_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT chk_receipt_allocation_sequence CHECK (sequence > 0),
    CONSTRAINT chk_receipt_allocation_obligation_type
        CHECK (obligation_type IN ('FEE', 'SHARES', 'DEPOSIT', 'LOAN', 'HELD')),
    CONSTRAINT chk_receipt_allocation_obligation_reference
        CHECK (char_length(obligation_reference) BETWEEN 1 AND 200
            AND obligation_reference ~ '[^[:space:]]'),
    CONSTRAINT chk_receipt_allocation_amount CHECK (amount > 0),
    CONSTRAINT chk_receipt_allocation_reversal
        CHECK ((reversal_journal_id IS NULL) = (reversed_at IS NULL)),
    CONSTRAINT chk_receipt_allocation_row_version CHECK (row_version >= 0)
);

CREATE TABLE public.receipt_reversal (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    receipt_id UUID NOT NULL,
    request_reason TEXT NOT NULL,
    outcome TEXT,
    status TEXT NOT NULL,
    proposed_by UUID NOT NULL,
    proposed_at TIMESTAMPTZ NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    self_approved BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_receipt_reversal_guid UNIQUE (guid),
    CONSTRAINT uq_receipt_reversal_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_receipt_reversal_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_receipt_reversal_receipt
        FOREIGN KEY (organisation_id, receipt_id)
        REFERENCES public.receipt (organisation_id, id),
    CONSTRAINT chk_receipt_reversal_request_reason
        CHECK (char_length(request_reason) BETWEEN 1 AND 500
            AND request_reason ~ '[^[:space:]]'),
    CONSTRAINT chk_receipt_reversal_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN')),
    CONSTRAINT chk_receipt_reversal_outcome
        CHECK ((status = 'APPROVED') = (outcome IS NOT NULL)
            AND (outcome IS NULL OR outcome IN ('REVERSED', 'TO_SUSPENSE'))),
    CONSTRAINT chk_receipt_reversal_decision
        CHECK ((status = 'PENDING') = (decided_by IS NULL)
            AND (status = 'PENDING') = (decided_at IS NULL)),
    CONSTRAINT chk_receipt_reversal_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_receipt_reversal_second_actor
        CHECK (status <> 'REJECTED' OR decided_by <> proposed_by),
    CONSTRAINT chk_receipt_reversal_withdrawn
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    -- A tenant may let the person who asked approve (ADR 0066); the row then has to say so.
    CONSTRAINT chk_receipt_reversal_self_approved
        CHECK (self_approved = (status = 'APPROVED'
            AND decided_by IS NOT NULL AND decided_by = proposed_by)),
    CONSTRAINT chk_receipt_reversal_row_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_receipt_reversal_pending
    ON public.receipt_reversal (organisation_id, receipt_id)
    WHERE status = 'PENDING';

CREATE INDEX idx_receipt_reversal_receipt
    ON public.receipt_reversal (organisation_id, receipt_id);

CREATE INDEX idx_receipt_reversal_status
    ON public.receipt_reversal (organisation_id, status, proposed_at DESC);

ALTER TABLE public.statement_line
    ADD CONSTRAINT fk_statement_line_receipt
        FOREIGN KEY (organisation_id, receipt_id)
        REFERENCES public.receipt (organisation_id, id);

COMMENT ON TABLE public.receipt IS
    'Money the society received, or applied from what it held, once for each reference (M7).';
COMMENT ON COLUMN public.receipt.external_reference IS
    'The bank''s or provider''s own reference, normalised; for CASH and INTERNAL, the caller''s.';
COMMENT ON COLUMN public.receipt.value_date IS
    'The day the channel says the money moved. The posting date is business_date.';
COMMENT ON COLUMN public.receipt.payer_reference_enc IS
    'What the payer typed and who paid, sealed by the tenant data key.';
COMMENT ON TABLE public.receipt_allocation IS
    'One part of a receipt: the obligation it paid, or what is held for the member (M5, M6).';
COMMENT ON COLUMN public.receipt_allocation.clearing_journal_id IS
    'The journal that moved this part to the obligation''s own branch first (M3).';
COMMENT ON TABLE public.receipt_reversal IS
    'A request to undo a receipt and its decision by a second person (M7).';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.receipt FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.receipt TO %I', app_role);
    EXECUTE format('GRANT UPDATE (member_id, payer_reference_enc, reversed_at, row_version, '
        || 'split_by, status, updated_at, updated_by)'
        || ' ON TABLE public.receipt TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.receipt_allocation FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.receipt_allocation TO %I', app_role);
    EXECUTE format('GRANT UPDATE (reversal_journal_id, reversed_at, row_version, updated_at, '
        || 'updated_by)'
        || ' ON TABLE public.receipt_allocation TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.receipt_reversal FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.receipt_reversal TO %I', app_role);
    EXECUTE format('GRANT UPDATE (decided_at, decided_by, decision_reason, outcome, '
        || 'request_reason, row_version, self_approved, status, '
        || 'updated_at, updated_by)'
        || ' ON TABLE public.receipt_reversal TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    checked record;
    privilege text;
    updatable text[];
BEGIN
    FOR checked IN
        SELECT 'receipt' AS name,
            ARRAY['member_id', 'payer_reference_enc', 'reversed_at', 'row_version',
                'split_by', 'status', 'updated_at', 'updated_by']::text[] AS columns
        UNION ALL
        SELECT 'receipt_allocation',
            ARRAY['reversal_journal_id', 'reversed_at', 'row_version', 'updated_at',
                'updated_by']::text[]
        UNION ALL
        SELECT 'receipt_reversal',
            ARRAY['decided_at', 'decided_by', 'decision_reason', 'outcome',
                'request_reason', 'row_version', 'self_approved', 'status',
                'updated_at', 'updated_by']::text[]
    LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, 'INSERT')
        THEN
            RAISE EXCEPTION 'V117 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, checked.name;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, privilege) THEN
                RAISE EXCEPTION 'V117 post-condition failed: % holds table-level % on %',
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
            RAISE EXCEPTION 'V117 post-condition failed: % may update % on %',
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
    ('45000000-0000-0000-0000-000000000018', 'receipt.view',
     'View receipts', 'payments',
     'Read what members and others paid, what each payment covered and money held (ADR 0067).',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('45000000-0000-0000-0000-000000000019', 'receipt.record',
     'Record receipts', 'payments',
     'Record money received and apply money the society holds for a member.',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('45000000-0000-0000-0000-000000000020', 'receipt.request_reversal',
     'Ask to undo a receipt', 'payments',
     'Ask, with a reason, for a receipt to be undone.',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('45000000-0000-0000-0000-000000000021', 'receipt.approve_reversal',
     'Undo receipts', 'payments',
     'Approve or reject a request to undo a receipt.',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view
    ON required_view.permission_code = 'receipt.view'
    OR (required_view.permission_code = 'member.view'
        AND mutation.permission_code = 'receipt.record')
WHERE mutation.permission_code IN ('receipt.record', 'receipt.request_reversal',
                                   'receipt.approve_reversal')
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue, and every seeded tenant administrator and the
-- bootstrap local-admin hold the four codes (V23's rule). No other seeded bundle receives one.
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
  AND p.permission_code IN ('receipt.view', 'receipt.record', 'receipt.request_reversal',
                            'receipt.approve_reversal')
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    codes CONSTANT text[] := ARRAY['receipt.view', 'receipt.record', 'receipt.request_reversal',
                                   'receipt.approve_reversal'];
    seeded BIGINT;
    paired BIGINT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded FROM public.permission
    WHERE module_code = 'payments' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND ((id = '45000000-0000-0000-0000-000000000018'
            AND permission_code = 'receipt.view'
            AND kind = 'VIEW' AND risk_level = 'LOW')
        OR (id = '45000000-0000-0000-0000-000000000019'
            AND permission_code = 'receipt.record'
            AND kind = 'MUTATION' AND risk_level = 'MEDIUM')
        OR (id = '45000000-0000-0000-0000-000000000020'
            AND permission_code = 'receipt.request_reversal'
            AND kind = 'MUTATION' AND risk_level = 'MEDIUM')
        OR (id = '45000000-0000-0000-0000-000000000021'
            AND permission_code = 'receipt.approve_reversal'
            AND kind = 'MUTATION' AND risk_level = 'HIGH'));
    IF seeded <> 4 THEN
        RAISE EXCEPTION 'V117 post-condition failed: the four permissions are not seeded as '
            'planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE m.permission_code = ANY (codes)
      AND (v.permission_code = 'receipt.view'
           OR (v.permission_code = 'member.view'
               AND m.permission_code = 'receipt.record'));
    IF paired <> 4 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code = ANY (codes)) <> 4 THEN
        RAISE EXCEPTION 'V117 post-condition failed: expected exactly four view requirements, '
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
           WHERE rp.role_id = r.id AND p.permission_code = ANY (codes)) <> 4;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V117 post-condition failed: % administrator role(s) lack a code', missing;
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
        RAISE EXCEPTION 'V117 post-condition failed: % grant(s) sit outside the administrator '
            'roles', widened;
    END IF;
END $$;
