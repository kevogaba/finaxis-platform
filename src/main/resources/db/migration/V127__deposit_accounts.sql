-- Issue #588 (E5.3, epic #585): deposit accounts, their balances, movements, agreed monthly amounts
-- and account requests, for both families.
-- Design authority: docs/database/deposits-erd.md ("Accounts and movements (#588)") and ADR 0068
-- (D4, D5, N3, N4, N13, N16). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS, in two parts.
--   1. deposit_account (a member's account of one product, in the branch it opened in; its family
--      is copied under a key to the product and cannot be updated), deposit_movement (the
--      append-only sub-ledger, one row per posting and account), deposit_balance (what the
--      movements sum to, with the interest earned and not paid), deposit_contribution_plan (what a
--      member agreed to pay into BOSA each month; append-only) and deposit_account_request (an act
--      on an account that a second person approves).
--   2. The permission section (from the marker to the end): seven codes, 007 to 013 of the
--      46000000-... block, their view requirements and their grants to the administrator roles
--      (V23's rule). savings.transfer has no route yet: #589 adds it, with no migration.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT on every
-- table, and a column-level UPDATE of what an act changes on the account, the balance and the
-- request. Nothing on a movement or a plan is ever updated. No DELETE anywhere.
--
-- RE-RUNS. Part 1 is not re-runnable (its pre-condition refuses a second run). Part 2 is idempotent
-- (ON CONFLICT DO NOTHING) and its test re-runs it alone (DepositAccountPermissionMigrationTests).
-- Pre- and post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply): that a balance equals its movements is the proof's to show
-- (#591). One transaction under a 5 s lock timeout. CREATE TABLE without IF NOT EXISTS on purpose
-- (V43's precedent). No tenant has a deposit product yet, so nothing of theirs changes.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    existing text[];
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V127: the application role % does not exist; V42 creates it', app_role;
    END IF;
    SELECT pg_catalog.array_agg(t ORDER BY t) INTO existing
    FROM unnest(ARRAY['deposit_account', 'deposit_account_request', 'deposit_balance',
                      'deposit_contribution_plan', 'deposit_movement']) AS t
    WHERE pg_catalog.to_regclass('public.' || t) IS NOT NULL;
    IF existing IS NOT NULL THEN
        RAISE EXCEPTION 'V127: tables % already exist', array_to_string(existing, ', ');
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id::text BETWEEN '46000000-0000-0000-0000-000000000007'
            AND '46000000-0000-0000-0000-000000000013'
           OR permission_code LIKE 'bosa_deposit.%' OR permission_code LIKE 'savings.%'
    ) THEN
        RAISE EXCEPTION 'V127: 46000000-...-007 to -013 or a deposit account code is already taken';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V127: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
    IF (SELECT COUNT(*) FROM public.permission
        WHERE permission_code = 'member.view' AND kind = 'VIEW' AND status = 'ACTIVE') <> 1 THEN
        RAISE EXCEPTION 'V127: expected the active view member.view (V76)';
    END IF;
END $$;

CREATE TABLE public.deposit_account (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    member_id UUID NOT NULL,
    deposit_product_id UUID NOT NULL,
    deposit_family TEXT NOT NULL,
    branch_id UUID NOT NULL,
    account_number TEXT NOT NULL,
    name TEXT,
    beneficiary_name_enc TEXT,
    beneficiary_born_on_enc TEXT,
    target_amount NUMERIC(23, 6),
    target_on DATE,
    interest_route TEXT,
    status TEXT NOT NULL,
    opened_on DATE NOT NULL,
    dormant_since DATE,
    closed_on DATE,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_deposit_account_guid UNIQUE (guid),
    CONSTRAINT uq_deposit_account_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_deposit_account_family UNIQUE (organisation_id, id, deposit_family),
    CONSTRAINT uq_deposit_account_number UNIQUE (organisation_id, account_number),
    CONSTRAINT fk_deposit_account_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_deposit_account_member
        FOREIGN KEY (organisation_id, member_id) REFERENCES public.member (organisation_id, id),
    CONSTRAINT fk_deposit_account_product
        FOREIGN KEY (organisation_id, deposit_product_id, deposit_family)
        REFERENCES public.deposit_product (organisation_id, id, deposit_family),
    CONSTRAINT fk_deposit_account_branch
        FOREIGN KEY (organisation_id, branch_id) REFERENCES public.branch (organisation_id, id),
    CONSTRAINT chk_deposit_account_number
        CHECK (char_length(account_number) BETWEEN 1 AND 70
            AND account_number ~ '[^[:space:]]'),
    CONSTRAINT chk_deposit_account_name
        CHECK (name IS NULL OR (char_length(name) BETWEEN 1 AND 100 AND name ~ '[^[:space:]]')),
    CONSTRAINT chk_deposit_account_beneficiary
        CHECK ((beneficiary_name_enc IS NULL) = (beneficiary_born_on_enc IS NULL)),
    CONSTRAINT chk_deposit_account_target
        CHECK ((target_amount IS NULL) = (target_on IS NULL)
            AND (target_amount IS NULL OR target_amount > 0)),
    CONSTRAINT chk_deposit_account_interest_route
        CHECK (interest_route IN ('DEPOSITS', 'SAVINGS', 'CASH', 'PAYABLE')),
    -- Interest is declared for BOSA and has a route; a BOSA account has no savings details and
    -- cannot turn dormant.
    CONSTRAINT chk_deposit_account_family_details
        CHECK (CASE deposit_family
            WHEN 'BOSA' THEN name IS NULL AND beneficiary_name_enc IS NULL
                AND target_amount IS NULL AND status <> 'DORMANT'
            ELSE interest_route IS NULL
        END),
    CONSTRAINT chk_deposit_account_status
        CHECK (status IN ('OPEN', 'FROZEN', 'DORMANT', 'CLOSED')),
    CONSTRAINT chk_deposit_account_dormant
        CHECK ((status = 'DORMANT') = (dormant_since IS NOT NULL)),
    CONSTRAINT chk_deposit_account_closed
        CHECK ((status = 'CLOSED') = (closed_on IS NOT NULL)
            AND (closed_on IS NULL OR closed_on >= opened_on)),
    CONSTRAINT chk_deposit_account_row_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_deposit_account_bosa
    ON public.deposit_account (organisation_id, member_id, deposit_product_id)
    WHERE deposit_family = 'BOSA';
CREATE INDEX idx_deposit_account_member
    ON public.deposit_account (organisation_id, member_id);
CREATE INDEX idx_deposit_account_branch
    ON public.deposit_account (organisation_id, deposit_family, branch_id, account_number);
CREATE INDEX idx_deposit_account_product
    ON public.deposit_account (organisation_id, deposit_product_id, id);

CREATE TABLE public.deposit_movement (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    deposit_account_id UUID NOT NULL,
    deposit_family TEXT NOT NULL,
    movement_type TEXT NOT NULL,
    amount NUMERIC(23, 6) NOT NULL,
    value_date DATE NOT NULL,
    source_reference TEXT NOT NULL,
    journal_entry_id UUID NOT NULL,
    reverses_movement_id UUID,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    CONSTRAINT uq_deposit_movement_guid UNIQUE (guid),
    CONSTRAINT uq_deposit_movement_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_deposit_movement_source
        UNIQUE (organisation_id, source_reference, deposit_account_id),
    -- The reversed movement is the account's own: the key carries the account.
    CONSTRAINT uq_deposit_movement_account_id UNIQUE (organisation_id, deposit_account_id, id),
    CONSTRAINT uq_deposit_movement_reverses UNIQUE (reverses_movement_id),
    CONSTRAINT fk_deposit_movement_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_deposit_movement_account
        FOREIGN KEY (organisation_id, deposit_account_id, deposit_family)
        REFERENCES public.deposit_account (organisation_id, id, deposit_family),
    CONSTRAINT fk_deposit_movement_journal_entry
        FOREIGN KEY (organisation_id, journal_entry_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT fk_deposit_movement_reverses
        FOREIGN KEY (organisation_id, deposit_account_id, reverses_movement_id)
        REFERENCES public.deposit_movement (organisation_id, deposit_account_id, id),
    CONSTRAINT chk_deposit_movement_type
        CHECK (movement_type IN ('CREDIT', 'WITHDRAWAL', 'TRANSFER_IN', 'TRANSFER_OUT', 'INTEREST',
            'CHARGE', 'OFFSET', 'REFUND', 'UNCLAIMED', 'OPENING', 'REVERSAL')),
    -- Member deposits (BOSA) are not withdrawn, moved out or charged.
    CONSTRAINT chk_deposit_movement_family
        CHECK (deposit_family <> 'BOSA'
            OR movement_type NOT IN ('WITHDRAWAL', 'TRANSFER_OUT', 'CHARGE', 'UNCLAIMED')),
    CONSTRAINT chk_deposit_movement_amount
        CHECK (CASE
            WHEN movement_type IN ('CREDIT', 'TRANSFER_IN', 'INTEREST', 'OPENING') THEN amount > 0
            WHEN movement_type = 'REVERSAL' THEN amount <> 0
            ELSE amount < 0
        END),
    CONSTRAINT chk_deposit_movement_source_reference
        CHECK (char_length(source_reference) BETWEEN 1 AND 200
            AND source_reference ~ '[^[:space:]]'),
    CONSTRAINT chk_deposit_movement_reversal
        CHECK ((movement_type = 'REVERSAL') = (reverses_movement_id IS NOT NULL))
);

CREATE INDEX idx_deposit_movement_account_date
    ON public.deposit_movement (organisation_id, deposit_account_id, value_date, id);
CREATE INDEX idx_deposit_movement_journal_entry
    ON public.deposit_movement (organisation_id, journal_entry_id);

CREATE TABLE public.deposit_balance (
    deposit_account_id UUID PRIMARY KEY,
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    ledger_balance NUMERIC(23, 6) NOT NULL,
    accrued_interest NUMERIC(23, 6) NOT NULL,
    accrued_to DATE,
    last_member_activity_on DATE,
    last_movement_id UUID,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_deposit_balance_guid UNIQUE (guid),
    CONSTRAINT fk_deposit_balance_account
        FOREIGN KEY (organisation_id, deposit_account_id)
        REFERENCES public.deposit_account (organisation_id, id),
    CONSTRAINT fk_deposit_balance_movement
        FOREIGN KEY (organisation_id, deposit_account_id, last_movement_id)
        REFERENCES public.deposit_movement (organisation_id, deposit_account_id, id),
    CONSTRAINT chk_deposit_balance_ledger_balance CHECK (ledger_balance >= 0),
    CONSTRAINT chk_deposit_balance_accrued_interest CHECK (accrued_interest >= 0),
    CONSTRAINT chk_deposit_balance_row_version CHECK (row_version >= 0)
);

CREATE TABLE public.deposit_contribution_plan (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    deposit_account_id UUID NOT NULL,
    deposit_family TEXT NOT NULL,
    monthly_amount NUMERIC(23, 6) NOT NULL,
    effective_from DATE NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    CONSTRAINT uq_deposit_contribution_plan_guid UNIQUE (guid),
    CONSTRAINT uq_deposit_contribution_plan_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_deposit_contribution_plan_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_deposit_contribution_plan_account
        FOREIGN KEY (organisation_id, deposit_account_id, deposit_family)
        REFERENCES public.deposit_account (organisation_id, id, deposit_family),
    CONSTRAINT chk_deposit_contribution_plan_family CHECK (deposit_family = 'BOSA'),
    CONSTRAINT chk_deposit_contribution_plan_amount CHECK (monthly_amount >= 0),
    CONSTRAINT chk_deposit_contribution_plan_month
        CHECK (EXTRACT(DAY FROM effective_from) = 1)
);

CREATE INDEX idx_deposit_contribution_plan_account
    ON public.deposit_contribution_plan (organisation_id, deposit_account_id, effective_from, id);

CREATE TABLE public.deposit_account_request (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    deposit_account_id UUID NOT NULL,
    kind TEXT NOT NULL,
    status TEXT NOT NULL,
    request_reason TEXT NOT NULL,
    requested_by UUID NOT NULL,
    requested_at TIMESTAMPTZ NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    self_approved BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_deposit_account_request_guid UNIQUE (guid),
    CONSTRAINT uq_deposit_account_request_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_deposit_account_request_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_deposit_account_request_account
        FOREIGN KEY (organisation_id, deposit_account_id)
        REFERENCES public.deposit_account (organisation_id, id),
    CONSTRAINT chk_deposit_account_request_kind
        CHECK (kind IN ('FREEZE', 'UNFREEZE', 'REACTIVATE', 'END_TERM')),
    CONSTRAINT chk_deposit_account_request_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN')),
    CONSTRAINT chk_deposit_account_request_decision
        CHECK ((status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL)
            OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    CONSTRAINT chk_deposit_account_request_second_actor
        CHECK (status <> 'REJECTED' OR decided_by <> requested_by),
    -- A tenant may let the person who asked approve (ADR 0066); the row then has to say so.
    CONSTRAINT chk_deposit_account_request_self_approved
        CHECK (self_approved = (status = 'APPROVED' AND decided_by = requested_by)),
    CONSTRAINT chk_deposit_account_request_withdrawn
        CHECK (status <> 'WITHDRAWN' OR decided_by = requested_by),
    CONSTRAINT chk_deposit_account_request_reason
        CHECK (char_length(request_reason) BETWEEN 1 AND 500
            AND request_reason ~ '[^[:space:]]'),
    CONSTRAINT chk_deposit_account_request_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_deposit_account_request_row_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_deposit_account_request_pending
    ON public.deposit_account_request (organisation_id, deposit_account_id)
    WHERE status = 'PENDING';
CREATE INDEX idx_deposit_account_request_account
    ON public.deposit_account_request (organisation_id, deposit_account_id, requested_at);

COMMENT ON TABLE public.deposit_account IS
    'A member''s account of one deposit product (ADR 0068 D4), in the branch it opened in. It is '
    'the position its family''s control-account lines name by account_number.';
COMMENT ON COLUMN public.deposit_account.name IS
    'What the member calls a savings account: typed text, so personal data; erasure clears it.';
COMMENT ON COLUMN public.deposit_account.beneficiary_name_enc IS
    'The child a CHILDREN account is for, as a TenantDataCipher envelope (ADR 0068 N16).';
COMMENT ON TABLE public.deposit_movement IS
    'The deposit sub-ledger (ADR 0068 D5): one signed amount per posting and account, written with '
    'its journal. Never rewritten or deleted; a mistake is reversed by another movement.';
COMMENT ON TABLE public.deposit_balance IS
    'What an account''s movements sum to, written only with a movement and rebuildable from them, '
    'and the interest it has earned and not been paid.';
COMMENT ON TABLE public.deposit_contribution_plan IS
    'What a member agreed to pay into BOSA each month from effective_from on; the last row for a '
    'month counts (ADR 0068 N4).';
COMMENT ON TABLE public.deposit_account_request IS
    'An act on an account that a second person approves while the tenant wants one (ADR 0068 N13).';

-- One list drives the grants and their proof: the columns the application may update.
CREATE TEMPORARY TABLE v127_updatable ON COMMIT DROP AS
SELECT name, columns FROM (
    SELECT 'deposit_account' AS name,
        ARRAY['beneficiary_born_on_enc', 'beneficiary_name_enc', 'closed_on',
        'dormant_since', 'interest_route', 'name', 'row_version', 'status',
        'target_amount', 'target_on', 'updated_at', 'updated_by'] AS columns
    UNION ALL
    SELECT 'deposit_account_request',
        ARRAY['decided_at', 'decided_by', 'decision_reason', 'request_reason',
        'row_version', 'self_approved', 'status', 'updated_at', 'updated_by']
    UNION ALL
    SELECT 'deposit_balance',
        ARRAY['accrued_interest', 'accrued_to', 'last_member_activity_on',
        'last_movement_id', 'ledger_balance', 'row_version', 'updated_at',
        'updated_by']
    UNION ALL
    SELECT 'deposit_contribution_plan',
        ARRAY[]::text[]
    UNION ALL
    SELECT 'deposit_movement',
        ARRAY[]::text[]
) AS updatable;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    granted record;
    privilege text;
    updatable text[];
BEGIN
    FOR granted IN SELECT * FROM v127_updatable LOOP
        EXECUTE format('REVOKE ALL ON TABLE public.%I FROM %I', granted.name, app_role);
        EXECUTE format('GRANT SELECT, INSERT ON TABLE public.%I TO %I', granted.name, app_role);
        IF cardinality(granted.columns) > 0 THEN
            EXECUTE format('GRANT UPDATE (%s) ON TABLE public.%I TO %I',
                array_to_string(granted.columns, ', '), granted.name, app_role);
        END IF;

        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, 'INSERT')
        THEN
            RAISE EXCEPTION 'V127 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, granted.name;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, privilege) THEN
                RAISE EXCEPTION 'V127 post-condition failed: % holds table-level % on %',
                    app_role, privilege, granted.name;
            END IF;
        END LOOP;
        SELECT COALESCE(pg_catalog.array_agg(
            c.column_name::text ORDER BY c.column_name::text COLLATE "C"), ARRAY[]::text[])
        INTO updatable
        FROM information_schema.columns c
        WHERE c.table_schema = 'public' AND c.table_name = granted.name
          AND pg_catalog.has_column_privilege(app_role, 'public.' || granted.name,
              c.column_name, 'UPDATE');
        IF updatable IS DISTINCT FROM granted.columns THEN
            RAISE EXCEPTION 'V127 post-condition failed: % may update % on %',
                app_role, updatable, granted.name;
        END IF;
    END LOOP;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permissions (ADR 0068, block 46000000-..., module deposits)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('46000000-0000-0000-0000-000000000007', 'bosa_deposit.view',
     'View BOSA deposit accounts', 'deposits',
     'Read the members'' BOSA deposit accounts, their balances, movements, agreed amounts '
     'and requests (ADR 0068).',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('46000000-0000-0000-0000-000000000008', 'bosa_deposit.maintain',
     'Maintain BOSA deposit accounts', 'deposits',
     'Open a BOSA deposit account, set its agreed amount and interest route, and ask for '
     'it to be frozen or released (ADR 0068).',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('46000000-0000-0000-0000-000000000009', 'bosa_deposit.approve',
     'Approve BOSA account requests', 'deposits',
     'Approve or reject what another person asked for on a BOSA deposit account (ADR 0068 '
     'N13).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('46000000-0000-0000-0000-000000000010', 'savings.view',
     'View savings accounts', 'deposits',
     'Read the members'' savings accounts, their balances, movements and requests (ADR '
     '0068).',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('46000000-0000-0000-0000-000000000011', 'savings.maintain',
     'Maintain savings accounts', 'deposits',
     'Open a savings account, change its details, and ask for it to be frozen or released '
     '(ADR 0068).',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('46000000-0000-0000-0000-000000000012', 'savings.approve',
     'Approve savings account requests', 'deposits',
     'Approve or reject what another person asked for on a savings account (ADR 0068 '
     'N13).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('46000000-0000-0000-0000-000000000013', 'savings.transfer',
     'Transfer savings', 'deposits',
     'Move money from a member''s savings account to another account or to what they owe '
     '(ADR 0068 N8).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM (VALUES
    ('bosa_deposit.maintain', 'bosa_deposit.view'),
    ('bosa_deposit.maintain', 'member.view'),
    ('bosa_deposit.approve', 'bosa_deposit.view'),
    ('savings.maintain', 'savings.view'),
    ('savings.maintain', 'member.view'),
    ('savings.approve', 'savings.view'),
    ('savings.transfer', 'savings.view')
) AS pairing (mutation_code, view_code)
JOIN permission mutation ON mutation.permission_code = pairing.mutation_code
JOIN permission required_view ON required_view.permission_code = pairing.view_code
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23): all seven codes.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code IN
    ('bosa_deposit.view', 'bosa_deposit.maintain', 'bosa_deposit.approve',
     'savings.view', 'savings.maintain', 'savings.approve', 'savings.transfer')
ON CONFLICT DO NOTHING;

-- Every seeded tenant administrator and the bootstrap local-admin hold the seven codes (V23's
-- rule). No other seeded bundle receives one.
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
  AND p.permission_code IN
    ('bosa_deposit.view', 'bosa_deposit.maintain', 'bosa_deposit.approve',
     'savings.view', 'savings.maintain', 'savings.approve', 'savings.transfer')
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    codes CONSTANT text[] := ARRAY[
        'bosa_deposit.view', 'bosa_deposit.maintain', 'bosa_deposit.approve',
        'savings.view', 'savings.maintain', 'savings.approve', 'savings.transfer'];
    seeded BIGINT;
    paired BIGINT;
    held BIGINT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded
    FROM (VALUES
        ('46000000-0000-0000-0000-000000000007', 'bosa_deposit.view', 'VIEW', 'LOW'),
        ('46000000-0000-0000-0000-000000000008', 'bosa_deposit.maintain', 'MUTATION', 'MEDIUM'),
        ('46000000-0000-0000-0000-000000000009', 'bosa_deposit.approve', 'MUTATION', 'HIGH'),
        ('46000000-0000-0000-0000-000000000010', 'savings.view', 'VIEW', 'LOW'),
        ('46000000-0000-0000-0000-000000000011', 'savings.maintain', 'MUTATION', 'MEDIUM'),
        ('46000000-0000-0000-0000-000000000012', 'savings.approve', 'MUTATION', 'HIGH'),
        ('46000000-0000-0000-0000-000000000013', 'savings.transfer', 'MUTATION', 'HIGH')
    ) AS planned (id, code, kind, risk)
    JOIN public.permission p ON p.id = planned.id::uuid AND p.permission_code = planned.code
        AND p.kind = planned.kind AND p.risk_level = planned.risk
    WHERE p.module_code = 'deposits' AND p.grant_scope = 'TENANT' AND p.status = 'ACTIVE';
    IF seeded <> 7 THEN
        RAISE EXCEPTION 'V127 post-condition failed: the seven deposit account permissions are '
            'not seeded as planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM (VALUES
        ('bosa_deposit.maintain', 'bosa_deposit.view'),
        ('bosa_deposit.maintain', 'member.view'),
        ('bosa_deposit.approve', 'bosa_deposit.view'),
        ('savings.maintain', 'savings.view'),
        ('savings.maintain', 'member.view'),
        ('savings.approve', 'savings.view'),
        ('savings.transfer', 'savings.view')
    ) AS pairing (mutation_code, view_code)
    JOIN public.permission m ON m.permission_code = pairing.mutation_code
    JOIN public.permission v ON v.permission_code = pairing.view_code
    JOIN public.permission_view_requirement r
        ON r.permission_id = m.id AND r.required_view_permission_id = v.id;
    IF paired <> 7 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code = ANY (codes)) <> 7 THEN
        RAISE EXCEPTION 'V127 post-condition failed: expected exactly 7 view requirements '
            'for the deposit account mutations, found %', paired;
    END IF;

    SELECT COUNT(*) INTO held FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code = ANY (codes)
      AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    IF held <> 7 THEN
        RAISE EXCEPTION 'V127 post-condition failed: PLATFORM_SUPER_ADMIN holds % of 7 '
            'deposit account codes', held;
    END IF;

    SELECT COUNT(*) INTO missing
    FROM public.role r
    WHERE r.system_role
      AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
      AND (r.role_code = 'TENANT_ADMIN'
           OR (r.role_code = 'local-admin'
               AND r.organisation_id = '22222222-2222-2222-2222-222222222222'))
      AND (SELECT COUNT(*) FROM public.role_permission rp
           JOIN public.permission p ON p.id = rp.permission_id
           WHERE rp.role_id = r.id AND p.permission_code = ANY (codes)) <> 7;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V127 post-condition failed: % tenant administrator role(s) lack a '
            'deposit account code', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code = ANY (codes)
      AND r.id <> '50000000-0000-0000-0000-000000000001'
      AND r.system_role
      AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222')));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V127 post-condition failed: % grant(s) of a deposit account code sit '
            'outside the administrator roles', widened;
    END IF;
END $$;
