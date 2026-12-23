-- ADR 0063, decision 13: the permissions to see failed background jobs and to run them again.
--
-- WHAT. Two permission codes, reference data only, no schema:
--
--   background_job.view   VIEW, PLATFORM scope, LOW. Lists the jobs whose retries have ended
--                         (GET /api/v1/platform/failed-jobs). The list spans every tenant and
--                         carries no job data.
--   background_job.rerun  MUTATION, PLATFORM scope, HIGH. Runs them again. Requires
--                         background_job.view.
--
-- IDENTIFIERS. 40000000-...-000000000070 and ...71 are the next free ids after V39's ...69 in the
-- foundation block.
--
-- GRANTS. PLATFORM_SUPER_ADMIN holds every ACTIVE code, so it gets both. Both are PLATFORM scope,
-- so no tenant role gets either.
--
-- Idempotent (ON CONFLICT DO NOTHING), with its pre- and post-conditions asserted below. No
-- trigger.

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'Expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
END $$;

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('40000000-0000-0000-0000-000000000070', 'background_job.view', 'View failed jobs',
     'lifecycle', 'List the background jobs whose retries have ended, across organisations.',
     'LOW', 'ACTIVE', 'VIEW', 'PLATFORM', NOW(), NOW()),
    ('40000000-0000-0000-0000-000000000071', 'background_job.rerun', 'Run failed jobs again',
     'lifecycle', 'Run failed background jobs again, across organisations.',
     'HIGH', 'ACTIVE', 'MUTATION', 'PLATFORM', NOW(), NOW())
ON CONFLICT (permission_code) DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'background_job.view'
WHERE mutation.permission_code = 'background_job.rerun'
ON CONFLICT ON CONSTRAINT uq_permission_view_requirement DO NOTHING;

INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code IN ('background_job.view', 'background_job.rerun')
ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

DO $$
DECLARE
    found INT;
BEGIN
    SELECT COUNT(*) INTO found
    FROM permission
    WHERE status = 'ACTIVE' AND grant_scope = 'PLATFORM'
      AND (permission_code, kind, id) IN (
          ('background_job.view', 'VIEW', '40000000-0000-0000-0000-000000000070'),
          ('background_job.rerun', 'MUTATION', '40000000-0000-0000-0000-000000000071')
      );
    IF found <> 2 THEN
        RAISE EXCEPTION 'Expected both background_job permissions seeded but found %', found;
    END IF;

    SELECT COUNT(*) INTO found
    FROM permission_view_requirement r
    JOIN permission m ON m.id = r.permission_id
    WHERE m.permission_code = 'background_job.rerun';
    IF found <> 1 THEN
        RAISE EXCEPTION 'Expected background_job.rerun to require one view but found %', found;
    END IF;

    SELECT COUNT(*) INTO found
    FROM role_permission rp
    JOIN permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN ('background_job.view', 'background_job.rerun');
    IF found <> 2 THEN
        RAISE EXCEPTION 'Expected only PLATFORM_SUPER_ADMIN to hold the two but found % grants',
            found;
    END IF;
END $$;
