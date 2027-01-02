-- V149: the ledger and permission vocabulary of credit risk (#623, ADR 0070 N1).
--
-- WHAT IT DOES
--   1. chk_gl_account_control_kind admits LOAN_LOSS_PROVISION (what is set aside for loans that
--      may not come back) and INTEREST_IN_SUSPENSE (interest owed that is no income yet).
--   2. The permission section (from the marker to the end): credit_risk.view, the first code of the
--      48000000-... block, and its grants to the administrator roles (V23's rule).
--
-- EXISTING TENANTS. No row a tenant already has is changed. A widened CHECK admits every row the
-- old one did, and no account is of a new kind until somebody creates one.
--
-- LOCKS AND RERUNS. One transaction under a 5 s lock timeout; gl_account is a small configuration
-- table (V45). Not idempotent but for its permission section (ON CONFLICT DO NOTHING). No table, no
-- grant of the application role, no trigger (ADR 0024 does not apply).

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    definition text;
BEGIN
    SELECT pg_catalog.pg_get_constraintdef(oid) INTO definition
    FROM pg_catalog.pg_constraint
    WHERE conrelid = 'public.gl_account'::regclass AND conname = 'chk_gl_account_control_kind';
    IF definition IS NULL OR definition NOT LIKE '%MEMBER_DEPOSITS%' THEN
        RAISE EXCEPTION 'V149: expected V126''s chk_gl_account_control_kind to exist';
    END IF;
    IF definition LIKE '%LOAN_LOSS_PROVISION%' THEN
        RAISE EXCEPTION 'V149: chk_gl_account_control_kind already admits LOAN_LOSS_PROVISION';
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 1. The control classes
-- ---------------------------------------------------------------------------------------------

ALTER TABLE public.gl_account
    DROP CONSTRAINT chk_gl_account_control_kind,
    ADD CONSTRAINT chk_gl_account_control_kind CHECK (
        control_subledger_kind IS NULL OR control_subledger_kind IN (
            'SAVINGS_DEPOSITS', 'MEMBER_DEPOSITS', 'SHARE_CAPITAL', 'LOAN_PRINCIPAL',
            'ACCRUED_INTEREST_RECEIVABLE', 'ACCRUED_INTEREST_PAYABLE', 'TELLER_CASH', 'SUSPENSE',
            'LOAN_LOSS_PROVISION', 'INTEREST_IN_SUSPENSE'
        )
    );

-- ---------------------------------------------------------------------------------------------
-- 2. The permission (ADR 0070, block 48000000-..., module creditrisk)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('48000000-0000-0000-0000-000000000001', 'credit_risk.view',
     'See how good the loans are', 'creditrisk', 'See the class of each loan, what is set aside '
     'for it, what was written off, and what of these waits for a decision (ADR 0070 N1).',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23): the new code.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code = 'credit_risk.view'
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
  AND p.permission_code = 'credit_risk.view'
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    seeded BIGINT;
    required BIGINT;
    held BIGINT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded FROM public.permission
    WHERE id = '48000000-0000-0000-0000-000000000001' AND permission_code = 'credit_risk.view'
      AND module_code = 'creditrisk' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND kind = 'VIEW' AND risk_level = 'LOW';
    IF seeded <> 1 THEN
        RAISE EXCEPTION 'V149 post-condition failed: credit_risk.view is not seeded as planned';
    END IF;

    SELECT COUNT(*) INTO required
    FROM public.permission_view_requirement r
    JOIN public.permission p ON p.id = r.permission_id
    WHERE p.permission_code = 'credit_risk.view';
    IF required <> 0 THEN
        RAISE EXCEPTION 'V149 post-condition failed: credit_risk.view is a view and requires none';
    END IF;

    SELECT COUNT(*) INTO held FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code = 'credit_risk.view'
      AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    IF held <> 1 THEN
        RAISE EXCEPTION 'V149 post-condition failed: PLATFORM_SUPER_ADMIN lacks '
            'credit_risk.view';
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
             AND p.permission_code = 'credit_risk.view') <> 1;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V149 post-condition failed: % tenant administrator role(s) lack '
            'credit_risk.view', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code = 'credit_risk.view'
      AND r.id <> '50000000-0000-0000-0000-000000000001'
      AND r.system_role
      AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222')));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V149 post-condition failed: % grant(s) of credit_risk.view sit '
            'outside the administrator roles', widened;
    END IF;
END $$;
