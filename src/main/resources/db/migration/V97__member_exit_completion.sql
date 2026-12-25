-- Issue #547 (E2.18, part 547c, epic #530): exit clearance and completion.
-- Design authority: docs/database/member-erd.md ("member_exit") and ADR 0062 ("As built (#547c)").
-- V95 (#547b) and V97 (#549) precede it.
--
-- WHAT IT ADDS.
--   1. member_exit.resolution_recorded_by: who stated the resolution reference, who therefore may
--      not complete the exit while the tenant's second person is on. For an open exit whose
--      resolution was stated before this migration it is backfilled from the latest successful
--      member.exit_resolution audit event of that exit; one stated with the request has no such
--      event, and its author is the requester, already on the row.
--   2. The wording of the default member.exit.requested templates, which said a request had been
--      received; an expelled member made none. A default the platform has rewritten (V91) is left
--      alone, its subject or its body, as is every tenant's own.
--   3. The permission member_exit.approve (id 022 of the 43000000-... block), to the administrator
--      roles (V23).
--
-- RE-RUNS. The new column is not re-runnable. The backfill and parts 2 and 3 are idempotent; tests
-- re-run each alone.
--
-- GRANTS. The application role gains UPDATE on the one new column.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout.

SET LOCAL lock_timeout = '5s';

ALTER TABLE public.member_exit ADD COLUMN resolution_recorded_by UUID;

COMMENT ON COLUMN public.member_exit.resolution_recorded_by IS
    'Who stated the resolution reference after the request.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format(
        'GRANT UPDATE (resolution_recorded_by) ON TABLE public.member_exit TO %I', app_role);
    IF NOT pg_catalog.has_column_privilege(
        app_role, 'public.member_exit', 'resolution_recorded_by', 'UPDATE') THEN
        RAISE EXCEPTION 'V97 post-condition failed: % cannot write resolution_recorded_by',
            app_role;
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- Backfill: who stated the resolution of an exit still open.
-- ---------------------------------------------------------------------------------------------

UPDATE public.member_exit e
SET resolution_recorded_by = (
    SELECT a.actor_user_id
    FROM public.audit_event a
    WHERE a.organisation_id = e.organisation_id
      AND a.entity_id = e.member_id
      AND a.action = 'member.exit_resolution'
      AND a.outcome = 'SUCCESS'
      AND a.metadata_jsonb ->> 'requestId' = e.id::text
    ORDER BY a.event_time DESC, a.id DESC
    LIMIT 1
)
WHERE e.status = 'REQUESTED'
  AND e.resolution_reference IS NOT NULL
  AND e.resolution_recorded_by IS NULL;

-- ---------------------------------------------------------------------------------------------
-- member.exit.requested, worded for a voluntary exit and an expulsion alike.
-- ---------------------------------------------------------------------------------------------

UPDATE public.notification_template t
SET subject = CASE WHEN t.channel = 'EMAIL' THEN w.new_subject ELSE t.subject END,
    body = pg_catalog.replace(t.body, w.old_sentence, w.new_sentence),
    updated_at = NOW(),
    row_version = t.row_version + 1
FROM (VALUES
    ('en', 'Dear', 'Request to end membership received',
     'A request to end membership {member_number} has been received. If you have '
         'questions, please contact our office.',
     'Ending of membership',
     'The process of ending membership {member_number} has started. If you have '
         'questions, please contact our office.'),
    ('sw', 'Ndugu', 'Ombi la kusitisha uanachama limepokelewa',
     'Ombi la kusitisha uanachama namba {member_number} limepokelewa. Ukiwa na swali, '
         'tafadhali wasiliana na ofisi yetu.',
     'Kusitishwa kwa uanachama',
     'Mchakato wa kusitisha uanachama namba {member_number} umeanza. Ukiwa na swali, '
         'tafadhali wasiliana na ofisi yetu.')
) AS w (language, greeting, old_subject, old_sentence, new_subject, new_sentence)
WHERE t.organisation_id IS NULL
  AND t.event_code = 'member.exit.requested'
  AND t.language = w.language
  -- An email's subject as V80 seeded it: a rewritten subject is left alone too.
  AND (t.channel <> 'EMAIL' OR t.subject = w.old_subject)
  -- The whole body as V80 wrapped the sentence for its channel.
  AND t.body = CASE t.channel
      WHEN 'SMS' THEN '{society_name}: ' || w.greeting || ' {member_name}. ' || w.old_sentence
      ELSE w.greeting || ' {member_name},' || E'\n\n' || w.old_sentence || E'\n\n'
          || '{society_name}'
  END;

-- ---------------------------------------------------------------------------------------------
-- Permission section
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('43000000-0000-0000-0000-000000000022', 'member_exit.approve',
     'Complete member exits', 'member',
     'Complete a member''s exit, or decide the cancellation of one that has taken effect.',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'member.view'
WHERE mutation.permission_code = 'member_exit.approve'
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN, every seeded tenant administrator and the bootstrap local-admin (V23's
-- rule). No other seeded bundle receives a code.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT r.organisation_id, r.id, p.id, NOW(), NOW(), NOW()
FROM role r
CROSS JOIN permission p
WHERE p.permission_code = 'member_exit.approve'
  AND (
      r.id = '50000000-0000-0000-0000-000000000001'
      OR (r.system_role
          AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
          AND (r.role_code = 'TENANT_ADMIN'
               OR (r.role_code = 'local-admin'
                   AND r.organisation_id = '22222222-2222-2222-2222-222222222222')))
  )
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    code text;
    risk text;
    missing BIGINT;
    widened BIGINT;
BEGIN
    FOR code, risk IN VALUES ('member_exit.approve', 'HIGH')
    LOOP
        IF (SELECT COUNT(*) FROM public.permission
            WHERE permission_code = code AND module_code = 'member' AND kind = 'MUTATION'
              AND risk_level = risk AND grant_scope = 'TENANT' AND status = 'ACTIVE') <> 1 THEN
            RAISE EXCEPTION 'V97 post-condition failed: % is not seeded as planned', code;
        END IF;
        IF NOT EXISTS (
            SELECT 1 FROM public.permission_view_requirement v
            JOIN public.permission m ON m.id = v.permission_id
            JOIN public.permission r ON r.id = v.required_view_permission_id
            WHERE m.permission_code = code AND r.permission_code = 'member.view'
        ) THEN
            RAISE EXCEPTION 'V97 post-condition failed: % must require member.view', code;
        END IF;
        SELECT COUNT(*) INTO missing
        FROM public.role r
        WHERE (r.id = '50000000-0000-0000-0000-000000000001'
               OR (r.system_role
                   AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
                   AND (r.role_code = 'TENANT_ADMIN'
                        OR (r.role_code = 'local-admin'
                            AND r.organisation_id = '22222222-2222-2222-2222-222222222222'))))
          AND NOT EXISTS (
              SELECT 1 FROM public.role_permission rp
              JOIN public.permission p ON p.id = rp.permission_id
              WHERE rp.role_id = r.id AND p.permission_code = code);
        IF missing > 0 THEN
            RAISE EXCEPTION 'V97 post-condition failed: % administrator role(s) lack %',
                missing, code;
        END IF;
        SELECT COUNT(*) INTO widened
        FROM public.role_permission rp
        JOIN public.role r ON r.id = rp.role_id
        JOIN public.permission p ON p.id = rp.permission_id
        WHERE p.permission_code = code
          AND r.system_role
          AND r.id <> '50000000-0000-0000-0000-000000000001'
          AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
                   AND (r.role_code = 'TENANT_ADMIN'
                        OR (r.role_code = 'local-admin'
                            AND r.organisation_id = '22222222-2222-2222-2222-222222222222')));
        IF widened > 0 THEN
            RAISE EXCEPTION 'V97 post-condition failed: % grant(s) of % sit outside the '
                'administrator roles', widened, code;
        END IF;
    END LOOP;
END $$;
