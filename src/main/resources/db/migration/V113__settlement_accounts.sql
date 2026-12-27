-- Issue #568 (E4.2, epic #566): file profiles, settlement accounts and three GL designations.
-- Design authority: docs/database/payments-erd.md ("Profiles and settlement accounts (#568)") and
-- ADR 0067 (M2, M3, M9, M18). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS, in three parts.
--   1. file_profile (one file layout of a tenant; it never changes, and is only retired) and
--      settlement_account (one bank account, mobile-money float or cheque-clearing account and the
--      GL account behind it: proposed by one person, approved or rejected by another or withdrawn
--      by the proposer, and closed for good; no transition log, as V77).
--   2. The designations RECEIPTS_CLEARING, PAYOUTS_CLEARING and CASH_OVER_SHORT on gl_account, each
--      with its shape. One live holder per tenant comes from V48's uq_gl_account_designation. No
--      row holds one yet, so both checks validate at once whatever a tenant's chart holds.
--   3. The permission section (from the marker to the end): settlement_account.view, .propose and
--      .approve and file_profile.manage (ids 001 to 004 of the 45000000-... block), their view
--      requirements and their grants to the administrator roles (V23's rule).
--
-- THE CURRENCY. fk_settlement_account_gl_account takes the currency with the account
-- (uq_gl_account_currency_key, V48), so a settlement account is in its GL account's currency. The
-- service states the tenant's functional currency.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT on both
-- tables; a column-level UPDATE of a profile's status and stamps, and of a settlement account's
-- decision, name, profiles, float limits, statement_expected, account_number_enc (a key rotation
-- seals it again) and stamps. What an approval decided on is never rewritten. No DELETE.
--
-- RE-RUNS. Parts 1 and 2 are not re-runnable (the pre-condition refuses a second run). Part 3 is
-- idempotent (ON CONFLICT DO NOTHING) and its test re-runs it alone
-- (SettlementAccountPermissionMigrationTests). Pre- and post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent).

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    existing text[];
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V113: the application role % does not exist; V42 creates it', app_role;
    END IF;
    SELECT pg_catalog.array_agg(t ORDER BY t) INTO existing
    FROM unnest(ARRAY['file_profile', 'settlement_account']) AS t
    WHERE pg_catalog.to_regclass('public.' || t) IS NOT NULL;
    IF existing IS NOT NULL THEN
        RAISE EXCEPTION 'V113: tables % already exist', array_to_string(existing, ', ');
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint
        WHERE conrelid = 'public.gl_account'::regclass
          AND conname = 'chk_gl_account_designation'
          AND pg_catalog.pg_get_constraintdef(oid) LIKE '%STATUTORY_RESERVE%'
    ) THEN
        RAISE EXCEPTION 'V113 expects chk_gl_account_designation to admit STATUTORY_RESERVE (V74)';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id BETWEEN '45000000-0000-0000-0000-000000000001'
                     AND '45000000-0000-0000-0000-000000000004'
           OR permission_code IN ('settlement_account.view', 'settlement_account.propose',
                                   'settlement_account.approve', 'file_profile.manage')
    ) THEN
        RAISE EXCEPTION 'V113: 45000000-...-001 to -004 or one of its codes is already taken';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V113: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
END $$;

CREATE TABLE public.file_profile (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    code TEXT NOT NULL,
    name TEXT NOT NULL,
    kind TEXT NOT NULL,
    format TEXT NOT NULL,
    definition JSONB NOT NULL,
    status TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_file_profile_guid UNIQUE (guid),
    CONSTRAINT uq_file_profile_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_file_profile_code UNIQUE (organisation_id, code),
    CONSTRAINT fk_file_profile_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT chk_file_profile_code CHECK (code ~ '^[A-Z][A-Z0-9_]{0,39}$'),
    CONSTRAINT chk_file_profile_name
        CHECK (char_length(name) BETWEEN 1 AND 200 AND name ~ '[^[:space:]]'),
    CONSTRAINT chk_file_profile_kind CHECK (kind IN (
        'STATEMENT', 'PAYOUT_BATCH', 'CHECKOFF_SCHEDULE', 'CHECKOFF_REMITTANCE')),
    CONSTRAINT chk_file_profile_format CHECK (format IN ('CSV', 'CAMT_053', 'MT940')
        AND (format = 'CSV' OR kind = 'STATEMENT')),
    CONSTRAINT chk_file_profile_definition CHECK (jsonb_typeof(definition) = 'object'
        AND octet_length(definition::text) <= 16384
        AND (format = 'CSV') = (definition <> '{}'::jsonb)),
    CONSTRAINT chk_file_profile_status CHECK (status IN ('ACTIVE', 'RETIRED')),
    CONSTRAINT chk_file_profile_row_version CHECK (row_version >= 0)
);

CREATE TABLE public.settlement_account (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    code TEXT NOT NULL,
    name TEXT NOT NULL,
    kind TEXT NOT NULL,
    branch_id UUID NOT NULL,
    currency_code CHAR(3) NOT NULL,
    mapping_set_id UUID NOT NULL,
    gl_account_id UUID NOT NULL,
    provider_code TEXT,
    account_number_enc TEXT,
    account_number_masked TEXT,
    statement_profile_id UUID,
    payout_profile_id UUID,
    statement_expected BOOLEAN NOT NULL,
    float_minimum NUMERIC(23, 6),
    float_maximum NUMERIC(23, 6),
    status TEXT NOT NULL,
    proposed_by UUID NOT NULL,
    proposed_at TIMESTAMPTZ NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    self_approved BOOLEAN NOT NULL DEFAULT FALSE,
    closed_by UUID,
    closed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_settlement_account_guid UNIQUE (guid),
    CONSTRAINT uq_settlement_account_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_settlement_account_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_settlement_account_branch
        FOREIGN KEY (organisation_id, branch_id) REFERENCES public.branch (organisation_id, id),
    CONSTRAINT fk_settlement_account_mapping_set
        FOREIGN KEY (organisation_id, mapping_set_id)
        REFERENCES public.gl_account_mapping_set (organisation_id, id),
    CONSTRAINT fk_settlement_account_gl_account
        FOREIGN KEY (organisation_id, gl_account_id, currency_code)
        REFERENCES public.gl_account (organisation_id, id, currency_code),
    CONSTRAINT fk_settlement_account_statement_profile
        FOREIGN KEY (organisation_id, statement_profile_id)
        REFERENCES public.file_profile (organisation_id, id),
    CONSTRAINT fk_settlement_account_payout_profile
        FOREIGN KEY (organisation_id, payout_profile_id)
        REFERENCES public.file_profile (organisation_id, id),
    CONSTRAINT chk_settlement_account_code CHECK (code ~ '^[A-Z][A-Z0-9_]{0,39}$'),
    CONSTRAINT chk_settlement_account_name
        CHECK (char_length(name) BETWEEN 1 AND 200 AND name ~ '[^[:space:]]'),
    CONSTRAINT chk_settlement_account_kind
        CHECK (kind IN ('BANK', 'MOBILE_MONEY_FLOAT', 'CHEQUE_CLEARING')),
    CONSTRAINT chk_settlement_account_currency CHECK (currency_code ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_settlement_account_provider_code
        CHECK (provider_code IS NULL OR (char_length(provider_code) BETWEEN 1 AND 40
            AND provider_code ~ '[^[:space:]]')),
    CONSTRAINT chk_settlement_account_number
        CHECK ((account_number_enc IS NULL) = (account_number_masked IS NULL)
            AND char_length(account_number_masked) BETWEEN 1 AND 40),
    CONSTRAINT chk_settlement_account_statement_expected
        CHECK (NOT statement_expected OR statement_profile_id IS NOT NULL),
    CONSTRAINT chk_settlement_account_float
        CHECK (float_minimum >= 0 AND float_maximum >= 0 AND float_maximum >= float_minimum),
    CONSTRAINT chk_settlement_account_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN', 'CLOSED')),
    CONSTRAINT chk_settlement_account_decision
        CHECK ((status = 'PENDING') = (decided_by IS NULL)
            AND (status = 'PENDING') = (decided_at IS NULL)),
    CONSTRAINT chk_settlement_account_second_actor
        CHECK (status <> 'REJECTED' OR decided_by <> proposed_by),
    -- A tenant may let a proposer approve (ADR 0066); the row then has to say so.
    CONSTRAINT chk_settlement_account_self_approved
        CHECK (self_approved = (status IN ('APPROVED', 'CLOSED')
            AND decided_by IS NOT NULL AND decided_by = proposed_by)),
    CONSTRAINT chk_settlement_account_withdrawn
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    CONSTRAINT chk_settlement_account_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_settlement_account_closed
        CHECK ((status = 'CLOSED') = (closed_by IS NOT NULL)
            AND (status = 'CLOSED') = (closed_at IS NOT NULL)),
    CONSTRAINT chk_settlement_account_row_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_settlement_account_code
    ON public.settlement_account (organisation_id, code)
    WHERE status IN ('PENDING', 'APPROVED', 'CLOSED');

CREATE UNIQUE INDEX uq_settlement_account_gl_account
    ON public.settlement_account (organisation_id, gl_account_id)
    WHERE status IN ('PENDING', 'APPROVED');

COMMENT ON TABLE public.file_profile IS
    'How one kind of file is laid out (ADR 0067 M9). It never changes: a new layout is a new row, '
    'so an imported file always names the layout that read it.';
COMMENT ON TABLE public.settlement_account IS
    'A bank account, mobile-money float or cheque-clearing account of a tenant (ADR 0067 M2, M3) '
    'and the GL account behind it. Its kind, branch, currency, mapping set and GL account never '
    'change.';
COMMENT ON COLUMN public.settlement_account.provider_code IS
    'The tenant''s own label of its bank or provider. No code reads it.';
COMMENT ON COLUMN public.settlement_account.account_number_enc IS
    'The society''s own account number, a TenantDataCipher envelope (ADR 0060 D11).';

ALTER TABLE public.gl_account
    DROP CONSTRAINT chk_gl_account_designation,
    ADD CONSTRAINT chk_gl_account_designation CHECK (designation IN (
        'FX_ROUNDING', 'FX_REVALUATION', 'FX_REALISED', 'RETAINED_EARNINGS', 'INTER_BRANCH',
        'STATUTORY_RESERVE', 'RECEIPTS_CLEARING', 'PAYOUTS_CLEARING', 'CASH_OVER_SHORT')),
    ADD CONSTRAINT chk_gl_account_designation_payments_clearing CHECK (
        designation IS NULL OR designation NOT IN ('RECEIPTS_CLEARING', 'PAYOUTS_CLEARING')
        OR (account_class IN ('ASSET', 'LIABILITY') AND account_usage = 'POSTABLE'
            AND NOT is_contra_account AND NOT is_control_account AND NOT manual_posting_allowed
            AND balance_watch IS NOT DISTINCT FROM 'CLEARING')),
    ADD CONSTRAINT chk_gl_account_designation_cash_over_short CHECK (
        designation IS DISTINCT FROM 'CASH_OVER_SHORT'
        OR (account_class IN ('INCOME', 'EXPENSE') AND account_usage = 'POSTABLE'
            AND NOT is_contra_account AND NOT is_control_account AND NOT manual_posting_allowed));

COMMENT ON CONSTRAINT chk_gl_account_designation ON public.gl_account IS
    'FX_ROUNDING (V48), FX_REVALUATION (V54), FX_REALISED (V57), RETAINED_EARNINGS (V58), '
    'INTER_BRANCH (V70), STATUTORY_RESERVE (V74) and, since V113, RECEIPTS_CLEARING, '
    'PAYOUTS_CLEARING and CASH_OVER_SHORT: one live holder per tenant.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.file_profile FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.file_profile TO %I', app_role);
    EXECUTE format('GRANT UPDATE (status, updated_at, updated_by, row_version) '
        || 'ON TABLE public.file_profile TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.settlement_account FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.settlement_account TO %I', app_role);
    EXECUTE format('GRANT UPDATE (name, account_number_enc, statement_profile_id, '
        || 'payout_profile_id, statement_expected, float_minimum, float_maximum, status, '
        || 'decided_by, decided_at, decision_reason, self_approved, closed_by, closed_at, '
        || 'updated_at, updated_by, row_version) ON TABLE public.settlement_account TO %I',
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
        SELECT 'file_profile' AS name,
               ARRAY['row_version', 'status', 'updated_at', 'updated_by'] AS columns
        UNION ALL
        SELECT 'settlement_account', ARRAY['account_number_enc', 'closed_at', 'closed_by',
            'decided_at', 'decided_by', 'decision_reason', 'float_maximum', 'float_minimum',
            'name', 'payout_profile_id', 'row_version', 'self_approved', 'statement_expected',
            'statement_profile_id', 'status', 'updated_at', 'updated_by']
    LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, 'INSERT')
        THEN
            RAISE EXCEPTION 'V113 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, checked.name;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, privilege) THEN
                RAISE EXCEPTION 'V113 post-condition failed: % holds table-level % on %',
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
            RAISE EXCEPTION 'V113 post-condition failed: % may update % on %',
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
    ('45000000-0000-0000-0000-000000000001', 'settlement_account.view',
     'View settlement accounts', 'payments',
     'Read the settlement accounts of the tenant and its file profiles (ADR 0067).',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('45000000-0000-0000-0000-000000000002', 'settlement_account.propose',
     'Propose settlement accounts', 'payments',
     'Propose a settlement account, withdraw your own proposal and edit the settings of an '
     'approved one (ADR 0067 M2).', 'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('45000000-0000-0000-0000-000000000003', 'settlement_account.approve',
     'Approve settlement accounts', 'payments',
     'Approve or reject a settlement account another person proposed, and close one '
     '(ADR 0067 M2).', 'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('45000000-0000-0000-0000-000000000004', 'file_profile.manage',
     'Manage file profiles', 'payments',
     'Create and retire the layouts of statement, payout and check-off files (ADR 0067 M9).',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'settlement_account.view'
WHERE mutation.permission_code IN
    ('settlement_account.propose', 'settlement_account.approve', 'file_profile.manage')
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
  AND p.permission_code IN ('settlement_account.view', 'settlement_account.propose',
                            'settlement_account.approve', 'file_profile.manage')
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    codes CONSTANT text[] := ARRAY['settlement_account.view', 'settlement_account.propose',
                                   'settlement_account.approve', 'file_profile.manage'];
    seeded BIGINT;
    paired BIGINT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded FROM public.permission
    WHERE module_code = 'payments' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND ((id = '45000000-0000-0000-0000-000000000001'
            AND permission_code = 'settlement_account.view'
            AND kind = 'VIEW' AND risk_level = 'LOW')
        OR (id = '45000000-0000-0000-0000-000000000002'
            AND permission_code = 'settlement_account.propose'
            AND kind = 'MUTATION' AND risk_level = 'MEDIUM')
        OR (id = '45000000-0000-0000-0000-000000000003'
            AND permission_code = 'settlement_account.approve'
            AND kind = 'MUTATION' AND risk_level = 'HIGH')
        OR (id = '45000000-0000-0000-0000-000000000004'
            AND permission_code = 'file_profile.manage'
            AND kind = 'MUTATION' AND risk_level = 'MEDIUM'));
    IF seeded <> 4 THEN
        RAISE EXCEPTION 'V113 post-condition failed: the four permissions are not seeded as '
            'planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE v.permission_code = 'settlement_account.view' AND m.permission_code = ANY (codes);
    IF paired <> 3 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code = ANY (codes)) <> 3 THEN
        RAISE EXCEPTION 'V113 post-condition failed: expected exactly three view requirements, '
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
        RAISE EXCEPTION 'V113 post-condition failed: % administrator role(s) lack a code', missing;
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
        RAISE EXCEPTION 'V113 post-condition failed: % grant(s) sit outside the administrator '
            'roles', widened;
    END IF;
END $$;
