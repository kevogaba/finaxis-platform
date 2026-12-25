-- Epic #530, owner decision: a platform administrator edits the default message templates.
--
-- WHAT. One permission code, reference data only, no schema, no grant change on a table:
--
--   notification_default_template.manage   MUTATION, PLATFORM scope, HIGH. Rewrites a platform
--                                          (NULL tenant) row of notification_template. Requires
--                                          notification_template.view, evaluated in the platform
--                                          organisation as the mutation is.
--
-- IDENTIFIER. 43000000-...-000000000019 is the next id of the member epic's block.
--
-- GRANTS. PLATFORM_SUPER_ADMIN only. The application role already holds INSERT and a column-level
-- UPDATE of a template's text on notification_template (V80), platform rows included.
--
-- Idempotent (ON CONFLICT DO NOTHING), with its pre- and post-conditions asserted below. No
-- trigger.

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM public.role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V91: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id = '43000000-0000-0000-0000-000000000019'
          AND permission_code <> 'notification_default_template.manage'
    ) THEN
        RAISE EXCEPTION 'V91: 43000000-...-019 is already taken';
    END IF;
END $$;

INSERT INTO public.permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('43000000-0000-0000-0000-000000000019', 'notification_default_template.manage',
     'Change default message templates', 'member',
     'Change the default message text every organisation falls back to.',
     'HIGH', 'ACTIVE', 'MUTATION', 'PLATFORM', NOW(), NOW())
ON CONFLICT (permission_code) DO NOTHING;

INSERT INTO public.permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM public.permission mutation
JOIN public.permission required_view
  ON required_view.permission_code = 'notification_template.view'
WHERE mutation.permission_code = 'notification_default_template.manage'
ON CONFLICT ON CONSTRAINT uq_permission_view_requirement DO NOTHING;

INSERT INTO public.role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM public.permission p
WHERE p.permission_code = 'notification_default_template.manage'
ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

DO $$
DECLARE
    found INT;
BEGIN
    SELECT COUNT(*) INTO found
    FROM public.permission
    WHERE id = '43000000-0000-0000-0000-000000000019'
      AND permission_code = 'notification_default_template.manage'
      AND status = 'ACTIVE' AND kind = 'MUTATION' AND grant_scope = 'PLATFORM';
    IF found <> 1 THEN
        RAISE EXCEPTION 'V91 post-condition failed: the permission is not seeded as expected';
    END IF;

    SELECT COUNT(*) INTO found
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    WHERE m.permission_code = 'notification_default_template.manage';
    IF found <> 1 THEN
        RAISE EXCEPTION 'V91 post-condition failed: expected one view requirement, found %', found;
    END IF;

    SELECT COUNT(*) INTO found
    FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code = 'notification_default_template.manage';
    IF found <> 1 THEN
        RAISE EXCEPTION 'V91 post-condition failed: expected one grant, found %', found;
    END IF;
END $$;
