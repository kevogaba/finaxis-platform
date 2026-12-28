-- Issue #595 (E5.10, epic #585): members withdraw their savings.
-- Design authority: docs/database/deposits-erd.md ("Withdrawals (#595)") and ADR 0068 (N8).
-- If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS.
--   1. savings_withdrawal: money a member takes out of a savings account, or announced that they
--      will. What left the account is a deposit_movement, and how it reaches the member a payout.
--   2. payout_instruction.teller_decides: cash a teller pays within their own limit, with no
--      approval of the payout itself. False for every payout there is.
--   3. The permission section (from the marker to the end): savings.withdraw (id 016 of the
--      46000000-... block), its view requirement and its grants to the administrator roles (V23's
--      rule).
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT, and a
-- column-level UPDATE of what paying, returning or cancelling sets. Nobody rewrites the account,
-- the amount or the notice. No DELETE. The new payout column falls under V116's INSERT, and nobody
-- may update it.
--
-- RE-RUNS. Parts 1 and 2 are not re-runnable (the pre-condition refuses a second run). Part 3 is
-- idempotent (ON CONFLICT DO NOTHING) and its test re-runs it alone
-- (SavingsWithdrawPermissionMigrationTests). Pre- and post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout; the new column
-- has a constant default, so no row of payout_instruction is rewritten.

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = '${app-role}') THEN
        RAISE EXCEPTION 'V132: the application role ${app-role} does not exist; V42 creates it';
    END IF;
    IF pg_catalog.to_regclass('public.savings_withdrawal') IS NOT NULL THEN
        RAISE EXCEPTION 'V132: table savings_withdrawal already exists';
    END IF;
    IF EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = 'public' AND table_name = 'payout_instruction'
          AND column_name = 'teller_decides'
    ) THEN
        RAISE EXCEPTION 'V132: payout_instruction.teller_decides already exists';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id = '46000000-0000-0000-0000-000000000016'
           OR permission_code = 'savings.withdraw'
    ) THEN
        RAISE EXCEPTION 'V132: 46000000-...-016 or savings.withdraw is already taken';
    END IF;
    IF (SELECT COUNT(*) FROM public.permission
        WHERE permission_code = 'savings.view' AND kind = 'VIEW' AND status = 'ACTIVE') <> 1
    THEN
        RAISE EXCEPTION 'V132: expected the active view savings.view (V127)';
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 1. The withdrawals
-- ---------------------------------------------------------------------------------------------

CREATE TABLE public.savings_withdrawal (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    deposit_account_id UUID NOT NULL,
    deposit_family TEXT NOT NULL,
    amount NUMERIC(23, 6) NOT NULL,
    status TEXT NOT NULL,
    notice_given_on DATE,
    available_on DATE,
    channel TEXT,
    signed_by UUID[],
    movement_id UUID,
    payout_id UUID,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_savings_withdrawal_guid UNIQUE (guid),
    CONSTRAINT uq_savings_withdrawal_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_savings_withdrawal_movement UNIQUE (organisation_id, movement_id),
    CONSTRAINT uq_savings_withdrawal_payout UNIQUE (organisation_id, payout_id),
    CONSTRAINT fk_savings_withdrawal_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_savings_withdrawal_account
        FOREIGN KEY (organisation_id, deposit_account_id, deposit_family)
        REFERENCES public.deposit_account (organisation_id, id, deposit_family),
    CONSTRAINT fk_savings_withdrawal_movement
        FOREIGN KEY (organisation_id, deposit_account_id, movement_id)
        REFERENCES public.deposit_movement (organisation_id, deposit_account_id, id),
    CONSTRAINT chk_savings_withdrawal_family CHECK (deposit_family = 'FOSA'),
    CONSTRAINT chk_savings_withdrawal_amount CHECK (amount > 0),
    CONSTRAINT chk_savings_withdrawal_status
        CHECK (status IN ('NOTICE', 'POSTED', 'RETURNED', 'CANCELLED')),
    CONSTRAINT chk_savings_withdrawal_notice
        CHECK (num_nulls(notice_given_on, available_on) IN (0, 2)
            AND (available_on IS NULL OR available_on >= notice_given_on)
            AND (status NOT IN ('NOTICE', 'CANCELLED') OR notice_given_on IS NOT NULL)),
    CONSTRAINT chk_savings_withdrawal_channel
        CHECK (channel IN ('CASH', 'BANK', 'MOBILE_MONEY', 'CHEQUE')),
    CONSTRAINT chk_savings_withdrawal_signed_by
        CHECK (signed_by IS NULL OR (cardinality(signed_by) BETWEEN 1 AND 50
            AND array_position(signed_by, NULL) IS NULL)),
    CONSTRAINT chk_savings_withdrawal_paid
        CHECK (CASE WHEN status IN ('POSTED', 'RETURNED')
            THEN num_nulls(channel, movement_id, payout_id) = 0
            ELSE num_nonnulls(channel, signed_by, movement_id, payout_id) = 0
        END),
    CONSTRAINT chk_savings_withdrawal_row_version CHECK (row_version >= 0)
);

-- The withdrawals of an account, and how many it had this month.
CREATE INDEX idx_savings_withdrawal_account
    ON public.savings_withdrawal (organisation_id, deposit_account_id, created_at DESC, id DESC);
CREATE INDEX idx_savings_withdrawal_created
    ON public.savings_withdrawal (organisation_id, created_at DESC, id DESC);
CREATE INDEX idx_savings_withdrawal_notice
    ON public.savings_withdrawal (organisation_id, available_on) WHERE status = 'NOTICE';

COMMENT ON TABLE public.savings_withdrawal IS
    'Savings a member takes out, or announced that they will (ADR 0068 N8). A notice holds no '
    'money and is used once.';
COMMENT ON COLUMN public.savings_withdrawal.channel IS
    'How it was to be paid when it was asked for; staff may change a payout that still waits.';
COMMENT ON COLUMN public.savings_withdrawal.payout_id IS
    'What payments calls the payout. No foreign key: deposits does not depend on payments.';
COMMENT ON COLUMN public.savings_withdrawal.signed_by IS
    'The signatories who signed for a joint, group or company member, by member id.';

-- One list drives the grants and their proof: the columns the application may update.
CREATE TEMPORARY TABLE v132_updatable ON COMMIT DROP AS
SELECT 'savings_withdrawal' AS name,
    ARRAY['channel', 'movement_id', 'payout_id', 'row_version', 'signed_by', 'status',
    'updated_at', 'updated_by'] AS columns;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    granted record;
    privilege text;
    updatable text[];
BEGIN
    FOR granted IN SELECT * FROM v132_updatable LOOP
        EXECUTE format('REVOKE ALL ON TABLE public.%I FROM %I', granted.name, app_role);
        EXECUTE format('GRANT SELECT, INSERT ON TABLE public.%I TO %I', granted.name, app_role);
        IF cardinality(granted.columns) > 0 THEN
            EXECUTE format('GRANT UPDATE (%s) ON TABLE public.%I TO %I',
                array_to_string(granted.columns, ', '), granted.name, app_role);
        END IF;

        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, 'INSERT')
        THEN
            RAISE EXCEPTION 'V132 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, granted.name;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, privilege) THEN
                RAISE EXCEPTION 'V132 post-condition failed: % holds table-level % on %',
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
            RAISE EXCEPTION 'V132 post-condition failed: % may update % on %',
                app_role, updatable, granted.name;
        END IF;
    END LOOP;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 2. Cash that a teller's own limit decides
-- ---------------------------------------------------------------------------------------------

ALTER TABLE public.payout_instruction
    ADD COLUMN teller_decides BOOLEAN NOT NULL DEFAULT FALSE;

COMMENT ON COLUMN public.payout_instruction.teller_decides IS
    'Whether a teller pays it in cash without an approval of the payout: within their own limit, '
    'or with a teller approval above it or without one (ADR 0068 O8).';

DO $$
BEGIN
    IF NOT pg_catalog.has_column_privilege(
            '${app-role}', 'public.payout_instruction', 'teller_decides', 'INSERT')
        OR pg_catalog.has_column_privilege(
            '${app-role}', 'public.payout_instruction', 'teller_decides', 'UPDATE') THEN
        RAISE EXCEPTION 'V132 post-condition failed: % must insert teller_decides and never '
            'update it', '${app-role}';
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 3. The permission (ADR 0068, block 46000000-..., module deposits)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('46000000-0000-0000-0000-000000000016', 'savings.withdraw', 'Withdraw savings',
     'deposits', 'Take savings out of an account for its member and have them paid, or record '
     'that the member gave notice of it (ADR 0068 N8).', 'HIGH', 'ACTIVE', 'MUTATION', 'TENANT',
     NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'savings.view'
WHERE mutation.permission_code = 'savings.withdraw'
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23): the new code.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code = 'savings.withdraw'
ON CONFLICT DO NOTHING;

-- Every seeded tenant administrator and the bootstrap local-admin hold it (V23's rule). No
-- other seeded bundle does.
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
  AND p.permission_code = 'savings.withdraw'
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    seeded BIGINT;
    paired BIGINT;
    held BIGINT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded FROM public.permission
    WHERE module_code = 'deposits' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND kind = 'MUTATION'
      AND risk_level = 'HIGH' AND id = '46000000-0000-0000-0000-000000000016'
      AND permission_code = 'savings.withdraw';
    IF seeded <> 1 THEN
        RAISE EXCEPTION 'V132 post-condition failed: savings.withdraw is not seeded as planned';
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE v.permission_code = 'savings.view'
      AND m.permission_code = 'savings.withdraw';
    IF paired <> 1 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code = 'savings.withdraw') <> 1 THEN
        RAISE EXCEPTION 'V132 post-condition failed: expected exactly one view requirement of '
            'savings.withdraw, found %', paired;
    END IF;

    SELECT COUNT(*) INTO held FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code = 'savings.withdraw'
      AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    IF held <> 1 THEN
        RAISE EXCEPTION 'V132 post-condition failed: PLATFORM_SUPER_ADMIN lacks '
            'savings.withdraw';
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
           WHERE rp.role_id = r.id
             AND p.permission_code = 'savings.withdraw') <> 1;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V132 post-condition failed: % tenant administrator role(s) lack '
            'savings.withdraw', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code = 'savings.withdraw'
      AND r.id <> '50000000-0000-0000-0000-000000000001'
      AND r.system_role
      AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222')));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V132 post-condition failed: % grant(s) of savings.withdraw sit '
            'outside the administrator roles', widened;
    END IF;
END $$;
