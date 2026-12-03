-- Issue #364: the permission that permanently locks a closed fiscal period, split out of
-- fiscal_period.close.
--
-- WHAT. One permission code, reference data only, no schema:
--   fiscal_period.lock   MUTATION, TENANT scope, HIGH, module accounting. Requires
--                        fiscal_period.view. FiscalPeriodLifecycleService.lock checks it through
--                        the break-glass path (no system-actor exemption), with a mandatory reason
--                        and an actor other than the period's closer. Until this file a lock was
--                        authorised by fiscal_period.close, which the default non-admin
--                        ACCOUNTING_APPROVER holds, so the ordinary checker could freeze a tenant's
--                        books for good: nothing transitions out of LOCKED.
--
-- IDENTIFIER. 41000000-...-000000000027 is the next free id after V5's ...26 in the accounting
-- block; no later migration allocated one there.
--
-- GRANTS. PLATFORM_SUPER_ADMIN holds every ACTIVE code, so it gets it. fiscal_period.lock is a
-- TENANT-scope code, so every seeded tenant administrator (TENANT_ADMIN of every tenant, and the
-- bootstrap local-admin of FINAXIS-LOCAL) gets it, as V23 requires of any later permission
-- migration; a tenant approved after this file gets it through the TENANT_ADMIN bundle derived from
-- the catalogue. Nobody else is granted it: not ACCOUNTING_APPROVER (which keeps
-- fiscal_period.close), no other seeded bundle, no PLATFORM_SUPPORT and no direct membership
-- override, and roles a tenant composed itself (system_role = FALSE) are never touched. A tenant
-- that wants a non-administrator to lock grants the code to that role deliberately.
--
-- CATALOGUE METADATA. Both columns of V22 are NOT NULL, so kind and grant_scope are written with
-- the row, and the view requirement with them (ADR 0030).
--
-- Idempotent (ON CONFLICT DO NOTHING), with its preconditions and post-conditions asserted below.

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM permission
        WHERE permission_code = 'fiscal_period.view' AND status = 'ACTIVE' AND kind = 'VIEW'
    ) THEN
        RAISE EXCEPTION 'Expected the ACTIVE VIEW permission fiscal_period.view to exist';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'Expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
    IF EXISTS (
        SELECT 1 FROM permission
        WHERE id = '41000000-0000-0000-0000-000000000027'
          AND permission_code <> 'fiscal_period.lock'
    ) THEN
        RAISE EXCEPTION 'The accounting identifier 41000000-...-027 is taken by another code';
    END IF;
END $$;

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('41000000-0000-0000-0000-000000000027', 'fiscal_period.lock', 'Lock fiscal period',
     'accounting',
     'Permanently lock a closed fiscal period: irreversible, held by the administrator roles '
     || 'and granted to anyone else deliberately.',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT (permission_code) DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'fiscal_period.view'
WHERE mutation.permission_code = 'fiscal_period.lock'
ON CONFLICT ON CONSTRAINT uq_permission_view_requirement DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code = 'fiscal_period.lock'
ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

-- Every seeded tenant administrator holds every ACTIVE tenant-scope code (V23).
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
  AND p.permission_code = 'fiscal_period.lock'
ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

DO $$
DECLARE
    seeded  INT;
    paired  INT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded
    FROM permission
    WHERE permission_code = 'fiscal_period.lock'
      AND id = '41000000-0000-0000-0000-000000000027'
      AND module_code = 'accounting'
      AND kind = 'MUTATION' AND status = 'ACTIVE' AND grant_scope = 'TENANT'
      AND risk_level = 'HIGH';
    IF seeded <> 1 THEN
        RAISE EXCEPTION 'Expected fiscal_period.lock seeded once but found %', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM permission_view_requirement r
    JOIN permission m ON m.id = r.permission_id
    JOIN permission v ON v.id = r.required_view_permission_id
    WHERE m.permission_code = 'fiscal_period.lock' AND v.permission_code = 'fiscal_period.view';
    IF paired <> 1 THEN
        RAISE EXCEPTION
            'Expected fiscal_period.lock to require fiscal_period.view but found % pairing(s)',
            paired;
    END IF;

    SELECT COUNT(*) INTO missing
    FROM permission p
    WHERE p.permission_code = 'fiscal_period.lock'
      AND NOT EXISTS (
          SELECT 1 FROM role_permission rp
          WHERE rp.role_id = '50000000-0000-0000-0000-000000000001' AND rp.permission_id = p.id
      );
    IF missing > 0 THEN
        RAISE EXCEPTION 'PLATFORM_SUPER_ADMIN lacks fiscal_period.lock';
    END IF;

    SELECT COUNT(*) INTO missing
    FROM role r
    CROSS JOIN permission p
    WHERE r.system_role
      AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
      AND (
          r.role_code = 'TENANT_ADMIN'
          OR (r.role_code = 'local-admin'
              AND r.organisation_id = '22222222-2222-2222-2222-222222222222')
      )
      AND p.permission_code = 'fiscal_period.lock'
      AND NOT EXISTS (
          SELECT 1 FROM role_permission rp WHERE rp.role_id = r.id AND rp.permission_id = p.id
      );
    IF missing > 0 THEN
        RAISE EXCEPTION '% seeded tenant administrator(s) lack fiscal_period.lock', missing;
    END IF;

    -- The point of the code: the seeded non-admin checker never receives it from this file.
    SELECT COUNT(*) INTO widened
    FROM role_permission rp
    JOIN role r ON r.id = rp.role_id
    JOIN permission p ON p.id = rp.permission_id
    WHERE p.permission_code = 'fiscal_period.lock'
      AND r.system_role AND r.role_code = 'ACCOUNTING_APPROVER';
    IF widened > 0 THEN
        RAISE EXCEPTION '% seeded ACCOUNTING_APPROVER role(s) hold fiscal_period.lock', widened;
    END IF;
END $$;
