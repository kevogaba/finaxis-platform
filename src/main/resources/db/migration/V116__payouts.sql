-- Issue #572 (E4.6, epic #566): a member's payout details, payouts and their batch files.
-- Design authority: docs/database/payments-erd.md ("Payouts (#572)") and ADR 0067 (M1, M2, M4, M7).
-- If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS, in two parts.
--   1. member_payout_account (where a member is paid by bank or mobile money), payout_batch (what
--      one file asks a bank or provider to pay) and payout_instruction (money a product owes a
--      member, once for each source reference), and the key statement_line was waiting for (V115).
--   2. The permission section (from the marker to the end): five codes (ids 013 to 017 of the
--      45000000-... block), their view requirements and their grants to the administrator roles
--      (V23's rule).
--
-- THE SECOND PERSON is the services' rule, behind each tenant's switch (ADR 0066): a row
-- approved by its proposer has to say so. A payout is approved with its batch, which holds that
-- mark.
--
-- FOR LATER. Cash (till_session_id) is written by #578 and cheques by #580.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT on all
-- three, and a column-level UPDATE of what an act decides. Who is owed, by whom, how much and
-- where a batch goes are never rewritten. No DELETE.
--
-- RE-RUNS. Part 1 is not re-runnable (the pre-condition refuses a second run). Part 2 is
-- idempotent (ON CONFLICT DO NOTHING) and PayoutPermissionMigrationTests re-runs it alone.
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
        RAISE EXCEPTION 'V116: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.statement_line') IS NULL THEN
        RAISE EXCEPTION 'V116 expects statement_line (V115)';
    END IF;
    SELECT pg_catalog.array_agg(t ORDER BY t) INTO existing
    FROM unnest(ARRAY['member_payout_account', 'payout_batch', 'payout_instruction']) AS t
    WHERE pg_catalog.to_regclass('public.' || t) IS NOT NULL;
    IF existing IS NOT NULL THEN
        RAISE EXCEPTION 'V116: tables % already exist', array_to_string(existing, ', ');
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id BETWEEN '45000000-0000-0000-0000-000000000013'
                     AND '45000000-0000-0000-0000-000000000017'
           OR permission_code IN ('payout.view', 'payout.prepare', 'payout.approve',
                                  'member_payout_account.propose', 'member_payout_account.approve')
    ) THEN
        RAISE EXCEPTION 'V116: 45000000-...-013 to -017 or one of its codes is already taken';
    END IF;
END $$;

CREATE TABLE public.member_payout_account (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    member_id UUID NOT NULL,
    channel TEXT NOT NULL,
    beneficiary_enc TEXT,
    account_masked TEXT NOT NULL,
    preferred BOOLEAN NOT NULL,
    status TEXT NOT NULL,
    proposed_by UUID NOT NULL,
    proposed_at TIMESTAMPTZ NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    self_approved BOOLEAN NOT NULL DEFAULT FALSE,
    ended_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_member_payout_account_guid UNIQUE (guid),
    CONSTRAINT uq_member_payout_account_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_member_payout_account_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    -- A payout is held to an account of its own member.
    CONSTRAINT uq_member_payout_account_member UNIQUE (organisation_id, member_id, id),
    CONSTRAINT fk_member_payout_account_member
        FOREIGN KEY (organisation_id, member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT chk_member_payout_account_channel CHECK (channel IN ('BANK', 'MOBILE_MONEY')),
    -- Erasure destroys the envelope of an account no longer in use.
    CONSTRAINT chk_member_payout_account_beneficiary_enc
        CHECK (CASE
            WHEN beneficiary_enc IS NULL THEN status NOT IN ('PENDING', 'APPROVED')
            ELSE char_length(beneficiary_enc) > 0
        END),
    CONSTRAINT chk_member_payout_account_account_masked
        CHECK (char_length(account_masked) BETWEEN 1 AND 40),
    CONSTRAINT chk_member_payout_account_status CHECK (status IN (
        'PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN', 'ENDED')),
    CONSTRAINT chk_member_payout_account_decision
        CHECK ((status = 'PENDING') = (decided_by IS NULL)
            AND (status = 'PENDING') = (decided_at IS NULL)),
    CONSTRAINT chk_member_payout_account_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_member_payout_account_second_actor
        CHECK (status <> 'REJECTED' OR decided_by <> proposed_by),
    CONSTRAINT chk_member_payout_account_withdrawn
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    -- A tenant may let the person who asked approve (ADR 0066); the row then has to say so.
    CONSTRAINT chk_member_payout_account_self_approved
        CHECK (self_approved = (status IN ('APPROVED', 'ENDED')
            AND decided_by IS NOT NULL AND decided_by = proposed_by)),
    CONSTRAINT chk_member_payout_account_ended
        CHECK ((status = 'ENDED') = (ended_at IS NOT NULL)),
    CONSTRAINT chk_member_payout_account_row_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_member_payout_account_pending
    ON public.member_payout_account (organisation_id, member_id, channel)
    WHERE status = 'PENDING';

CREATE UNIQUE INDEX uq_member_payout_account_approved
    ON public.member_payout_account (organisation_id, member_id, channel)
    WHERE status = 'APPROVED';

CREATE UNIQUE INDEX uq_member_payout_account_preferred
    ON public.member_payout_account (organisation_id, member_id)
    WHERE status = 'APPROVED' AND preferred;

CREATE INDEX idx_member_payout_account_waiting
    ON public.member_payout_account (organisation_id, proposed_at)
    WHERE status = 'PENDING';

CREATE TABLE public.payout_batch (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    settlement_account_id UUID NOT NULL,
    file_profile_id UUID NOT NULL,
    payout_count INTEGER NOT NULL,
    total_amount NUMERIC(23, 6) NOT NULL,
    status TEXT NOT NULL,
    proposed_by UUID NOT NULL,
    proposed_at TIMESTAMPTZ NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    self_approved BOOLEAN NOT NULL DEFAULT FALSE,
    stored_object_id UUID,
    exported_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_payout_batch_guid UNIQUE (guid),
    CONSTRAINT uq_payout_batch_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_payout_batch_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT uq_payout_batch_stored_object UNIQUE (organisation_id, stored_object_id),
    CONSTRAINT fk_payout_batch_settlement_account
        FOREIGN KEY (organisation_id, settlement_account_id)
        REFERENCES public.settlement_account (organisation_id, id),
    CONSTRAINT fk_payout_batch_file_profile
        FOREIGN KEY (organisation_id, file_profile_id)
        REFERENCES public.file_profile (organisation_id, id),
    CONSTRAINT fk_payout_batch_stored_object
        FOREIGN KEY (organisation_id, stored_object_id)
        REFERENCES public.stored_object (organisation_id, id),
    CONSTRAINT chk_payout_batch_payout_count CHECK (payout_count BETWEEN 1 AND 1000),
    CONSTRAINT chk_payout_batch_total_amount CHECK (total_amount > 0),
    CONSTRAINT chk_payout_batch_status CHECK (status IN (
        'PENDING', 'APPROVED', 'EXPORTED', 'SETTLED', 'REJECTED', 'WITHDRAWN')),
    CONSTRAINT chk_payout_batch_decision
        CHECK ((status = 'PENDING') = (decided_by IS NULL)
            AND (status = 'PENDING') = (decided_at IS NULL)),
    CONSTRAINT chk_payout_batch_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_payout_batch_second_actor
        CHECK (status <> 'REJECTED' OR decided_by <> proposed_by),
    CONSTRAINT chk_payout_batch_withdrawn
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    -- A tenant may let the person who asked approve (ADR 0066); the row then has to say so.
    CONSTRAINT chk_payout_batch_self_approved
        CHECK (self_approved = (status IN ('APPROVED', 'EXPORTED', 'SETTLED')
            AND decided_by IS NOT NULL AND decided_by = proposed_by)),
    CONSTRAINT chk_payout_batch_exported
        -- A batch whose payouts all failed before its file was made is settled without one.
        CHECK ((stored_object_id IS NULL) = (exported_at IS NULL)
            AND CASE status
                WHEN 'EXPORTED' THEN stored_object_id IS NOT NULL
                WHEN 'SETTLED' THEN TRUE
                ELSE stored_object_id IS NULL
            END),
    CONSTRAINT chk_payout_batch_row_version CHECK (row_version >= 0)
);

CREATE INDEX idx_payout_batch_status
    ON public.payout_batch (organisation_id, status, proposed_at DESC);

CREATE TABLE public.payout_instruction (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    payout_number TEXT NOT NULL,
    source_module TEXT NOT NULL,
    source_reference TEXT NOT NULL,
    member_id UUID NOT NULL,
    branch_id UUID NOT NULL,
    amount NUMERIC(23, 6) NOT NULL,
    currency_code CHAR(3) NOT NULL,
    channel TEXT NOT NULL,
    member_payout_account_id UUID,
    beneficiary_enc TEXT,
    payout_batch_id UUID,
    till_session_id UUID,
    settlement_account_id UUID,
    source_journal_id UUID NOT NULL,
    issue_journal_id UUID,
    external_reference TEXT,
    failure_code TEXT,
    status TEXT NOT NULL,
    proposed_by UUID NOT NULL,
    proposed_at TIMESTAMPTZ NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_payout_instruction_guid UNIQUE (guid),
    CONSTRAINT uq_payout_instruction_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_payout_instruction_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT uq_payout_instruction_number UNIQUE (organisation_id, payout_number),
    CONSTRAINT uq_payout_instruction_source
        UNIQUE (organisation_id, source_module, source_reference),
    CONSTRAINT fk_payout_instruction_member
        FOREIGN KEY (organisation_id, member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT fk_payout_instruction_branch
        FOREIGN KEY (organisation_id, branch_id)
        REFERENCES public.branch (organisation_id, id),
    CONSTRAINT fk_payout_instruction_member_payout_account
        FOREIGN KEY (organisation_id, member_id, member_payout_account_id)
        REFERENCES public.member_payout_account (organisation_id, member_id, id),
    CONSTRAINT fk_payout_instruction_batch
        FOREIGN KEY (organisation_id, payout_batch_id)
        REFERENCES public.payout_batch (organisation_id, id),
    CONSTRAINT fk_payout_instruction_till_session
        FOREIGN KEY (organisation_id, till_session_id)
        REFERENCES public.till_session (organisation_id, id),
    CONSTRAINT fk_payout_instruction_settlement_account
        FOREIGN KEY (organisation_id, settlement_account_id)
        REFERENCES public.settlement_account (organisation_id, id),
    CONSTRAINT fk_payout_instruction_source_journal
        FOREIGN KEY (organisation_id, source_journal_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT fk_payout_instruction_issue_journal
        FOREIGN KEY (organisation_id, issue_journal_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT chk_payout_instruction_number CHECK (payout_number ~ '^P[0-9]{8,19}$'),
    CONSTRAINT chk_payout_instruction_source_module
        CHECK (source_module ~ '^[a-z][a-z0-9_]{0,63}$'),
    CONSTRAINT chk_payout_instruction_source_reference
        CHECK (char_length(source_reference) BETWEEN 1 AND 200
            AND source_reference ~ '[^[:space:]]'),
    CONSTRAINT chk_payout_instruction_amount CHECK (amount > 0),
    CONSTRAINT chk_payout_instruction_currency CHECK (currency_code ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_payout_instruction_channel
        CHECK (channel IN ('CASH', 'BANK', 'MOBILE_MONEY', 'CHEQUE')),
    CONSTRAINT chk_payout_instruction_status CHECK (status IN (
        'PENDING', 'APPROVED', 'ISSUED', 'CONFIRMED', 'FAILED', 'CANCELLED')),
    CONSTRAINT chk_payout_instruction_decision
        CHECK ((status = 'PENDING') = (decided_by IS NULL)
            AND (status = 'PENDING') = (decided_at IS NULL)),
    CONSTRAINT chk_payout_instruction_decision_reason
        CHECK ((status = 'CANCELLED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    -- Only what a file pays names an account, from its approval on. Erasure destroys the copy of it
    -- once the money has gone.
    CONSTRAINT chk_payout_instruction_beneficiary
        CHECK ((status IN ('APPROVED', 'ISSUED', 'CONFIRMED', 'FAILED')
                AND channel IN ('BANK', 'MOBILE_MONEY')) = (member_payout_account_id IS NOT NULL)
            AND CASE
                WHEN member_payout_account_id IS NULL THEN beneficiary_enc IS NULL
                WHEN beneficiary_enc IS NULL THEN status IN ('CONFIRMED', 'FAILED')
                ELSE char_length(beneficiary_enc) > 0
            END),
    CONSTRAINT chk_payout_instruction_batch
        CHECK (CASE
            WHEN channel IN ('BANK', 'MOBILE_MONEY')
                AND status IN ('APPROVED', 'ISSUED', 'CONFIRMED', 'FAILED')
                THEN payout_batch_id IS NOT NULL
            WHEN channel IN ('BANK', 'MOBILE_MONEY') AND status = 'PENDING' THEN TRUE
            ELSE payout_batch_id IS NULL
        END),
    CONSTRAINT chk_payout_instruction_issued
        CHECK ((status IN ('ISSUED', 'CONFIRMED', 'FAILED')) = (issue_journal_id IS NOT NULL)
            AND (status IN ('ISSUED', 'CONFIRMED', 'FAILED') AND channel = 'CASH')
                = (till_session_id IS NOT NULL)
            AND (status IN ('ISSUED', 'CONFIRMED', 'FAILED') AND channel <> 'CASH')
                = (settlement_account_id IS NOT NULL)),
    CONSTRAINT chk_payout_instruction_external_reference
        CHECK (external_reference IS NULL OR (status IN ('ISSUED', 'CONFIRMED', 'FAILED')
            AND char_length(external_reference) BETWEEN 1 AND 100
            AND external_reference ~ '[^[:space:]]')),
    CONSTRAINT chk_payout_instruction_failure
        CHECK ((status = 'FAILED') = (failure_code IS NOT NULL)
            AND (failure_code IS NULL OR failure_code IN (
                'ACCOUNT_INVALID', 'NAME_MISMATCH', 'LIMIT_EXCEEDED', 'REJECTED', 'RETURNED',
                'NOT_SENT', 'OTHER'))),
    CONSTRAINT chk_payout_instruction_row_version CHECK (row_version >= 0)
);

CREATE INDEX idx_payout_instruction_status
    ON public.payout_instruction (organisation_id, status, proposed_at DESC);

CREATE INDEX idx_payout_instruction_member
    ON public.payout_instruction (organisation_id, member_id);

CREATE INDEX idx_payout_instruction_batch
    ON public.payout_instruction (organisation_id, payout_batch_id)
    WHERE payout_batch_id IS NOT NULL;

ALTER TABLE public.statement_line
    ADD CONSTRAINT fk_statement_line_payout_instruction
        FOREIGN KEY (organisation_id, payout_instruction_id)
        REFERENCES public.payout_instruction (organisation_id, id);

COMMENT ON TABLE public.member_payout_account IS
    'Where a member is paid by bank or mobile money, changed only by a second person (M4).';
COMMENT ON COLUMN public.member_payout_account.beneficiary_enc IS
    'The holder, the bank and the account or phone number, sealed by the tenant data key.';
COMMENT ON TABLE public.payout_batch IS
    'Payouts one file asks a bank or provider to make. Its file is made once.';
COMMENT ON TABLE public.payout_instruction IS
    'Money a product owes a member and asked to be paid, once for each source reference (M7).';
COMMENT ON COLUMN public.payout_instruction.payout_number IS
    'The payout''s own short reference, written in the file and expected on the statement.';
COMMENT ON COLUMN public.payout_instruction.beneficiary_enc IS
    'A copy of the member''s details made at approval, so a later change redirects nothing.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.member_payout_account FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.member_payout_account TO %I', app_role);
    EXECUTE format('GRANT UPDATE (account_masked, beneficiary_enc, decided_at, decided_by, '
        || 'decision_reason, ended_at, preferred, row_version, '
        || 'self_approved, status, updated_at, updated_by)'
        || ' ON TABLE public.member_payout_account TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.payout_batch FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.payout_batch TO %I', app_role);
    EXECUTE format('GRANT UPDATE (decided_at, decided_by, decision_reason, exported_at, '
        || 'row_version, self_approved, status, stored_object_id, '
        || 'updated_at, updated_by)'
        || ' ON TABLE public.payout_batch TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.payout_instruction FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.payout_instruction TO %I', app_role);
    EXECUTE format('GRANT UPDATE (beneficiary_enc, channel, decided_at, decided_by, '
        || 'decision_reason, external_reference, failure_code, '
        || 'issue_journal_id, member_payout_account_id, payout_batch_id, '
        || 'row_version, settlement_account_id, status, till_session_id, '
        || 'updated_at, updated_by)'
        || ' ON TABLE public.payout_instruction TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    checked record;
    privilege text;
    updatable text[];
BEGIN
    FOR checked IN
        SELECT 'member_payout_account' AS name,
            ARRAY['account_masked', 'beneficiary_enc', 'decided_at', 'decided_by',
                'decision_reason', 'ended_at', 'preferred', 'row_version', 'self_approved',
                'status', 'updated_at', 'updated_by']::text[] AS columns
        UNION ALL
        SELECT 'payout_batch',
            ARRAY['decided_at', 'decided_by', 'decision_reason', 'exported_at', 'row_version',
                'self_approved', 'status', 'stored_object_id', 'updated_at', 'updated_by']::text[]
        UNION ALL
        SELECT 'payout_instruction',
            ARRAY['beneficiary_enc', 'channel', 'decided_at', 'decided_by', 'decision_reason',
                'external_reference', 'failure_code', 'issue_journal_id',
                'member_payout_account_id', 'payout_batch_id', 'row_version',
                'settlement_account_id', 'status', 'till_session_id', 'updated_at',
                'updated_by']::text[]
    LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, 'INSERT')
        THEN
            RAISE EXCEPTION 'V116 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, checked.name;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, privilege) THEN
                RAISE EXCEPTION 'V116 post-condition failed: % holds table-level % on %',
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
            RAISE EXCEPTION 'V116 post-condition failed: % may update % on %',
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
    ('45000000-0000-0000-0000-000000000013', 'payout.view',
     'View payouts', 'payments',
     'Read payouts, their batches and members'' payout details, masked (ADR 0067 M4).',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('45000000-0000-0000-0000-000000000014', 'payout.prepare',
     'Prepare payouts', 'payments',
     'Put payouts in a batch file, choose how they are paid and record what became of them.',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('45000000-0000-0000-0000-000000000015', 'payout.approve',
     'Approve payouts', 'payments',
     'Approve or reject a payout batch, or cancel a payout before it is approved.',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('45000000-0000-0000-0000-000000000016', 'member_payout_account.propose',
     'Propose payout details', 'payments',
     'Propose the bank or mobile-money account a member is paid on.',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('45000000-0000-0000-0000-000000000017', 'member_payout_account.approve',
     'Approve payout details', 'payments',
     'Approve, reject or end the account a member is paid on.',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view
    ON required_view.permission_code = 'payout.view'
    OR (required_view.permission_code = 'member.view'
        AND mutation.permission_code LIKE 'member_payout_account.%')
WHERE mutation.permission_code IN ('payout.prepare', 'payout.approve',
                                   'member_payout_account.propose',
                                   'member_payout_account.approve')
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue, and every seeded tenant administrator and the
-- bootstrap local-admin hold the five codes (V23's rule). No other seeded bundle receives one.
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
  AND p.permission_code IN ('payout.view', 'payout.prepare', 'payout.approve',
                            'member_payout_account.propose', 'member_payout_account.approve')
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    codes CONSTANT text[] := ARRAY['payout.view', 'payout.prepare', 'payout.approve',
                                   'member_payout_account.propose',
                                   'member_payout_account.approve'];
    seeded BIGINT;
    paired BIGINT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded FROM public.permission
    WHERE module_code = 'payments' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND ((id = '45000000-0000-0000-0000-000000000013'
            AND permission_code = 'payout.view'
            AND kind = 'VIEW' AND risk_level = 'LOW')
        OR (id = '45000000-0000-0000-0000-000000000014'
            AND permission_code = 'payout.prepare'
            AND kind = 'MUTATION' AND risk_level = 'MEDIUM')
        OR (id = '45000000-0000-0000-0000-000000000015'
            AND permission_code = 'payout.approve'
            AND kind = 'MUTATION' AND risk_level = 'HIGH')
        OR (id = '45000000-0000-0000-0000-000000000016'
            AND permission_code = 'member_payout_account.propose'
            AND kind = 'MUTATION' AND risk_level = 'MEDIUM')
        OR (id = '45000000-0000-0000-0000-000000000017'
            AND permission_code = 'member_payout_account.approve'
            AND kind = 'MUTATION' AND risk_level = 'HIGH'));
    IF seeded <> 5 THEN
        RAISE EXCEPTION 'V116 post-condition failed: the five permissions are not seeded as '
            'planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE m.permission_code = ANY (codes)
      AND (v.permission_code = 'payout.view'
           OR (v.permission_code = 'member.view'
               AND m.permission_code LIKE 'member_payout_account.%'));
    IF paired <> 6 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code = ANY (codes)) <> 6 THEN
        RAISE EXCEPTION 'V116 post-condition failed: expected exactly six view requirements, '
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
           WHERE rp.role_id = r.id AND p.permission_code = ANY (codes)) <> 5;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V116 post-condition failed: % administrator role(s) lack a code', missing;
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
        RAISE EXCEPTION 'V116 post-condition failed: % grant(s) sit outside the administrator '
            'roles', widened;
    END IF;
END $$;
