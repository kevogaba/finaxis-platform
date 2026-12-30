-- What a repayment makes of a loan's schedule, and who may pay a loan from the member's own money
-- (issue #611, ADR 0069 N10, N12).
--
-- WHAT IT DOES
--   1. loan_movement.made_schedule_version: the schedule that an early repayment gave the loan.
--      Undoing that repayment goes back to the schedule that ran before it, which the movement
--      already names in schedule_version.
--   2. The permission section (from the marker to the end): loan.offset (id 022 of the
--      47000000-... block), its view requirement and its grants to the administrator roles (V23's
--      rule).
--
-- EXISTING TENANTS. No row a tenant already has is changed: the new column is empty for every
-- movement there is. No grant changes: loan_movement stays append-only, and INSERT on it covers
-- the column.
--
-- LOCKS AND RERUNS. One transaction under a 5 s lock timeout. The column is nullable with no
-- default, so nothing is rewritten; the CHECK reads a table that is new. Not idempotent but for its
-- permission section (ON CONFLICT DO NOTHING). No trigger (ADR 0024 does not apply).

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF pg_catalog.to_regclass('public.loan_movement') IS NULL THEN
        RAISE EXCEPTION 'V143: loan_movement does not exist; V141 creates it';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.permission WHERE permission_code = 'loan.view') THEN
        RAISE EXCEPTION 'V143: loan.view does not exist; V138 seeds it';
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 1. The schedule a repayment made
-- ---------------------------------------------------------------------------------------------

ALTER TABLE public.loan_movement
    ADD COLUMN made_schedule_version INTEGER,
    ADD CONSTRAINT chk_loan_movement_made_schedule
        CHECK (made_schedule_version IS NULL
            OR (movement_type = 'REPAYMENT' AND NOT clears_loan
                AND made_schedule_version > schedule_version));

COMMENT ON COLUMN public.loan_movement.made_schedule_version IS
    'The schedule an early repayment gave the loan; schedule_version is the one that ran before.';

DO $$
BEGIN
    IF pg_catalog.has_column_privilege(
        '${app-role}', 'public.loan_movement', 'made_schedule_version', 'UPDATE')
    THEN
        RAISE EXCEPTION 'V143 post-condition failed: % may update loan_movement', '${app-role}';
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 2. The permission (ADR 0069, block 47000000-..., module lending)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('47000000-0000-0000-0000-000000000022', 'loan.offset',
     'Pay a loan from the member''s deposits or shares', 'lending', 'Ask to pay a member''s loan '
     'from their own deposits, savings or shares, and approve what another person asked. The code '
     'of the account that pays is needed too (ADR 0069 N12).', 'HIGH', 'ACTIVE', 'MUTATION',
     'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view
    ON (mutation.permission_code, required_view.permission_code) IN (
        ('loan.offset', 'loan.view'))
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23): the new code.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code = 'loan.offset'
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
  AND p.permission_code = 'loan.offset'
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
    WHERE module_code = 'lending' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND kind = 'MUTATION'
      AND (id, permission_code, risk_level) IN (
          ('47000000-0000-0000-0000-000000000022', 'loan.offset', 'HIGH'));
    IF seeded <> 1 THEN
        RAISE EXCEPTION 'V143 post-condition failed: loan.offset is not seeded as '
            'planned';
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE (m.permission_code, v.permission_code) IN (
        ('loan.offset', 'loan.view'));
    IF paired <> 1 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code = 'loan.offset') <> 1 THEN
        RAISE EXCEPTION 'V143 post-condition failed: expected one view requirement of '
            'loan.offset, found %', paired;
    END IF;

    SELECT COUNT(*) INTO held FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code = 'loan.offset'
      AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    IF held <> 1 THEN
        RAISE EXCEPTION 'V143 post-condition failed: PLATFORM_SUPER_ADMIN lacks '
            'loan.offset';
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
             AND p.permission_code = 'loan.offset') <> 1;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V143 post-condition failed: % tenant administrator role(s) lack '
            'loan.offset', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code = 'loan.offset'
      AND r.id <> '50000000-0000-0000-0000-000000000001'
      AND r.system_role
      AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222')));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V143 post-condition failed: % grant(s) of loan.offset sit '
            'outside the administrator roles', widened;
    END IF;
END $$;
