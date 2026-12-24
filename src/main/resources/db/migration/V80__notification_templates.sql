-- Issue #536 (E2.6, epic #530), first pull request: member message templates.
-- Design authority: docs/database/member-erd.md ("notification_template", "notification_dispatch")
-- and ADR 0062 (P6, W7 and the decisions recorded for #536).
--
-- WHAT IT ADDS, in three parts.
--   1. notification_template (platform defaults, organisation_id NULL, and tenant overrides) and
--      notification_dispatch (one message to one recipient; written by the send path, which is the
--      next pull request). No message text, address or code is ever stored on a dispatch.
--   2. The platform default templates of the member events, in English and Kiswahili: SMS and
--      email, except the acknowledgement code, which goes by SMS only.
--   3. The permission section (from the marker to the end): notification_template.view and .manage
--      (ids 007 and 008 of the 43000000-... block), the view requirement and the grants to the
--      administrator roles (V23's rule).
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT on both
-- tables, and a column-level UPDATE of a template's text and flag and of a dispatch's outcome. No
-- DELETE anywhere.
--
-- RE-RUNS. Parts 1 and 2 are not re-runnable (the pre-condition refuses a second run). Part 3 is
-- idempotent and its test re-runs it alone (NotificationTemplatePermissionMigrationTests). Pre- and
-- post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    existing text[];
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V80: the application role % does not exist; V42 creates it', app_role;
    END IF;
    SELECT pg_catalog.array_agg(t ORDER BY t) INTO existing
    FROM unnest(ARRAY['notification_template', 'notification_dispatch']) AS t
    WHERE pg_catalog.to_regclass('public.' || t) IS NOT NULL;
    IF existing IS NOT NULL THEN
        RAISE EXCEPTION 'V80: tables % already exist', array_to_string(existing, ', ');
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.permission
        WHERE id = '43000000-0000-0000-0000-000000000006' AND permission_code = 'bylaw.approve'
    ) THEN
        RAISE EXCEPTION 'V80: expected V77 (#534) to have taken 43000000-...-006';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id IN ('43000000-0000-0000-0000-000000000007',
                     '43000000-0000-0000-0000-000000000008')
           OR permission_code IN ('notification_template.view', 'notification_template.manage')
    ) THEN
        RAISE EXCEPTION 'V80: 43000000-...-007, -008 or a template code is already taken';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V80: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
END $$;

CREATE TABLE public.notification_template (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID,
    organisation_key UUID NOT NULL GENERATED ALWAYS AS
        (COALESCE(organisation_id, '00000000-0000-0000-0000-000000000000'::uuid)) STORED,
    event_code TEXT NOT NULL,
    channel TEXT NOT NULL,
    language TEXT NOT NULL,
    subject TEXT,
    body TEXT NOT NULL,
    active BOOLEAN NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_notification_template_guid UNIQUE (guid),
    CONSTRAINT uq_notification_template_key
        UNIQUE (organisation_key, event_code, channel, language),
    CONSTRAINT fk_notification_template_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT chk_notification_template_organisation
        CHECK (organisation_id <> '00000000-0000-0000-0000-000000000000'),
    CONSTRAINT chk_notification_template_event
        CHECK (event_code ~ '^[a-z][a-z0-9_.]{0,63}$'),
    CONSTRAINT chk_notification_template_channel CHECK (channel IN ('SMS', 'EMAIL')),
    CONSTRAINT chk_notification_template_language CHECK (language ~ '^[a-z]{2}$'),
    CONSTRAINT chk_notification_template_subject
        CHECK ((channel = 'EMAIL') = (subject IS NOT NULL)
            AND (subject IS NULL OR (char_length(subject) BETWEEN 1 AND 200
                AND subject !~ '[[:cntrl:]]' AND subject ~ '[^[:space:]]'))),
    CONSTRAINT chk_notification_template_body
        CHECK (char_length(body) BETWEEN 1 AND (CASE channel WHEN 'SMS' THEN 480 ELSE 4000 END)
            AND body ~ '[^[:space:]]'),
    CONSTRAINT chk_notification_template_row_version CHECK (row_version >= 0)
);

CREATE TABLE public.notification_dispatch (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    recipient_kind TEXT NOT NULL,
    recipient_id UUID NOT NULL,
    subject_id UUID,
    template_id UUID,
    event_code TEXT NOT NULL,
    channel TEXT NOT NULL,
    language TEXT,
    dedupe_key TEXT NOT NULL,
    status TEXT NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0,
    provider_reference TEXT,
    failure_code TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_notification_dispatch_guid UNIQUE (guid),
    CONSTRAINT uq_notification_dispatch_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_notification_dispatch_dedupe UNIQUE (organisation_id, dedupe_key),
    CONSTRAINT fk_notification_dispatch_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_notification_dispatch_template
        FOREIGN KEY (template_id) REFERENCES public.notification_template (id),
    CONSTRAINT chk_notification_dispatch_recipient_kind
        CHECK (recipient_kind IN ('MEMBER', 'RELATED_PARTY')),
    CONSTRAINT chk_notification_dispatch_event
        CHECK (event_code ~ '^[a-z][a-z0-9_.]{0,63}$'),
    CONSTRAINT chk_notification_dispatch_channel CHECK (channel IN ('SMS', 'EMAIL')),
    CONSTRAINT chk_notification_dispatch_language CHECK (language ~ '^[a-z]{2}$'),
    CONSTRAINT chk_notification_dispatch_dedupe
        CHECK (char_length(dedupe_key) BETWEEN 1 AND 200),
    CONSTRAINT chk_notification_dispatch_status
        CHECK (status IN ('PENDING', 'SENT', 'FAILED', 'SKIPPED')),
    CONSTRAINT chk_notification_dispatch_sent
        CHECK (status <> 'SENT' OR (template_id IS NOT NULL AND language IS NOT NULL)),
    CONSTRAINT chk_notification_dispatch_attempts CHECK (attempts >= 0),
    CONSTRAINT chk_notification_dispatch_reference
        CHECK (char_length(provider_reference) BETWEEN 1 AND 200),
    CONSTRAINT chk_notification_dispatch_failure_code
        CHECK (failure_code ~ '^[A-Z][A-Z0-9_]{0,63}$'),
    CONSTRAINT chk_notification_dispatch_row_version CHECK (row_version >= 0)
);

CREATE INDEX idx_notification_dispatch_recipient
    ON public.notification_dispatch (organisation_id, recipient_kind, recipient_id,
        created_at DESC);
CREATE INDEX idx_notification_dispatch_pending
    ON public.notification_dispatch (updated_at)
    WHERE status = 'PENDING';

COMMENT ON TABLE public.notification_template IS
    'Message templates by event, channel and language (ADR 0062 D13, W7): platform defaults '
    '(organisation_id NULL, seeded by migration) and tenant overrides; placeholders only.';
COMMENT ON TABLE public.notification_dispatch IS
    'One message to one recipient and its outcome (ADR 0062 P6); never a body, address, phone '
    'number or code.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.notification_template FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.notification_template TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (subject, body, active, updated_at, updated_by, row_version) '
        || 'ON TABLE public.notification_template TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.notification_dispatch FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.notification_dispatch TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (template_id, language, status, attempts, provider_reference, '
        || 'failure_code, updated_at, updated_by, row_version) '
        || 'ON TABLE public.notification_dispatch TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    checked record;
    privilege text;
    updatable text[];
    expected text[];
BEGIN
    FOR checked IN
        SELECT * FROM (VALUES
            ('notification_template',
             ARRAY['active', 'body', 'row_version', 'subject', 'updated_at', 'updated_by']),
            ('notification_dispatch',
             ARRAY['attempts', 'failure_code', 'language', 'provider_reference', 'row_version',
                 'status', 'template_id', 'updated_at', 'updated_by'])
        ) AS t (name, columns)
    LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, 'INSERT')
        THEN
            RAISE EXCEPTION 'V80 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, checked.name;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, privilege) THEN
                RAISE EXCEPTION 'V80 post-condition failed: % holds table-level % on %',
                    app_role, privilege, checked.name;
            END IF;
        END LOOP;
        SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name) INTO updatable
        FROM information_schema.columns c
        WHERE c.table_schema = 'public' AND c.table_name = checked.name
          AND pg_catalog.has_column_privilege(app_role, 'public.' || checked.name,
              c.column_name, 'UPDATE');
        SELECT pg_catalog.array_agg(col ORDER BY col) INTO expected
        FROM unnest(checked.columns) AS col;
        IF updatable IS DISTINCT FROM expected THEN
            RAISE EXCEPTION 'V80 post-condition failed: % may update % on %',
                app_role, updatable, checked.name;
        END IF;
    END LOOP;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The platform default templates
--
-- One sentence per event and language. The SMS text is "{society_name}: <greeting> {member_name}.
-- <sentence>"; the email body greets, says the sentence and signs with the society's name. A
-- rejection or return gives no reason. The acknowledgement code has no email.
-- ---------------------------------------------------------------------------------------------

WITH wording (event_code, language, subject, sentence) AS (
    VALUES
        ('member.application.submitted', 'en',
         'Membership application received',
         'We have received your membership application.'),
        ('member.application.submitted', 'sw',
         'Maombi ya uanachama yamepokelewa',
         'Tumepokea maombi yako ya uanachama.'),
        ('member.application.returned', 'en',
         'Membership application returned',
         'Your membership application has been returned for correction. Please contact our '
             'office.'),
        ('member.application.returned', 'sw',
         'Maombi ya uanachama yamerudishwa',
         'Maombi yako ya uanachama yamerudishwa kwa marekebisho. Tafadhali wasiliana na ofisi '
             'yetu.'),
        ('member.application.rejected', 'en',
         'Your membership application',
         'Your membership application was not accepted. Please contact our office.'),
        ('member.application.rejected', 'sw',
         'Maombi yako ya uanachama',
         'Maombi yako ya uanachama hayakukubaliwa. Tafadhali wasiliana na ofisi yetu.'),
        ('member.application.approved', 'en',
         'Membership application approved',
         'Your membership application has been approved. We will let you know when your '
             'admission is complete.'),
        ('member.application.approved', 'sw',
         'Maombi ya uanachama yameidhinishwa',
         'Maombi yako ya uanachama yameidhinishwa. Tutakujulisha usajili wako ukikamilika.'),
        ('member.admitted', 'en',
         'Welcome, you are now a member',
         'Welcome. You are now a member. Your member number is {member_number}.'),
        ('member.admitted', 'sw',
         'Karibu, sasa wewe ni mwanachama',
         'Karibu. Sasa wewe ni mwanachama. Namba yako ya uanachama ni {member_number}.'),
        ('member.kyc.due', 'en',
         'Please update your membership records',
         'Please update your membership records by {due_date}. Visit or contact our office. '
             'Member number: {member_number}.'),
        ('member.kyc.due', 'sw',
         'Tafadhali sasisha taarifa zako za uanachama',
         'Tafadhali sasisha taarifa zako za uanachama kufikia tarehe {due_date}. Fika au '
             'wasiliana na ofisi yetu. Namba ya uanachama: {member_number}.'),
        ('member.kyc.expired', 'en',
         'Your membership records are out of date',
         'Your membership records are out of date. Please contact our office to update them. '
             'Member number: {member_number}.'),
        ('member.kyc.expired', 'sw',
         'Taarifa zako za uanachama zimepitwa na wakati',
         'Taarifa zako za uanachama zimepitwa na wakati. Tafadhali wasiliana na ofisi yetu ili'
             ' kuzisasisha. Namba ya uanachama: {member_number}.'),
        ('member.suspended', 'en',
         'Your membership has been suspended',
         'Your membership ({member_number}) has been suspended. Please contact our office.'),
        ('member.suspended', 'sw',
         'Uanachama wako umesimamishwa',
         'Uanachama wako ({member_number}) umesimamishwa. Tafadhali wasiliana na ofisi yetu.'),
        ('member.dormant', 'en',
         'Your membership is dormant',
         'Your membership ({member_number}) is now dormant. Please contact our office to '
             'reactivate it.'),
        ('member.dormant', 'sw',
         'Uanachama wako umekuwa tuli',
         'Uanachama wako ({member_number}) umekuwa tuli. Tafadhali wasiliana na ofisi yetu ili'
             ' kuuhuisha.'),
        ('member.exit.requested', 'en',
         'Request to end membership received',
         'A request to end membership {member_number} has been received. If you have '
             'questions, please contact our office.'),
        ('member.exit.requested', 'sw',
         'Ombi la kusitisha uanachama limepokelewa',
         'Ombi la kusitisha uanachama namba {member_number} limepokelewa. Ukiwa na swali, '
             'tafadhali wasiliana na ofisi yetu.'),
        ('member.exited', 'en',
         'Membership ended',
         'Membership {member_number} has ended. If you have questions, please contact our office.'),
        ('member.exited', 'sw',
         'Uanachama umekoma',
         'Uanachama namba {member_number} umekoma. Ukiwa na swali, tafadhali wasiliana na '
             'ofisi yetu.'),
        ('member.acknowledgement.requested', 'en',
         NULL,
         'Your confirmation code is {code}. Give it to our officer only if you agree to the '
             'request.'),
        ('member.acknowledgement.requested', 'sw',
         NULL,
         'Namba yako ya uthibitisho ni {code}. Mpe afisa wetu tu ikiwa unakubali ombi hilo.')
),
greeting (language, word) AS (
    VALUES ('en', 'Dear'), ('sw', 'Ndugu')
)
INSERT INTO public.notification_template (
    event_code, channel, language, subject, body, active, created_at, updated_at
)
SELECT w.event_code, 'SMS', w.language, NULL,
       '{society_name}: ' || g.word || ' {member_name}. ' || w.sentence, TRUE, NOW(), NOW()
FROM wording w
JOIN greeting g ON g.language = w.language
UNION ALL
SELECT w.event_code, 'EMAIL', w.language, w.subject,
       g.word || ' {member_name},' || E'\n\n' || w.sentence || E'\n\n' || '{society_name}',
       TRUE, NOW(), NOW()
FROM wording w
JOIN greeting g ON g.language = w.language
WHERE w.subject IS NOT NULL;

DO $$
DECLARE
    sms BIGINT;
    email BIGINT;
BEGIN
    SELECT COUNT(*) FILTER (WHERE channel = 'SMS'), COUNT(*) FILTER (WHERE channel = 'EMAIL')
    INTO sms, email
    FROM public.notification_template
    WHERE organisation_id IS NULL AND active;
    IF sms <> 24 OR email <> 22 THEN
        RAISE EXCEPTION 'V80 post-condition failed: expected 24 SMS and 22 email defaults, found '
            '% and %', sms, email;
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permissions (ADR 0062 "Permissions", block 43000000-..., module member)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('43000000-0000-0000-0000-000000000007', 'notification_template.view',
     'View message templates', 'member',
     'Read the platform default and the tenant''s own message templates (ADR 0062 W7).',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('43000000-0000-0000-0000-000000000008', 'notification_template.manage',
     'Manage message templates', 'member',
     'Create, change or deactivate the tenant''s own message templates (ADR 0062 W7).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'notification_template.view'
WHERE mutation.permission_code = 'notification_template.manage'
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23): both codes.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code IN ('notification_template.view', 'notification_template.manage')
ON CONFLICT DO NOTHING;

-- Every seeded tenant administrator and the bootstrap local-admin hold both codes (V23's rule).
-- No other seeded bundle receives one.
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
  AND p.permission_code IN ('notification_template.view', 'notification_template.manage')
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    codes CONSTANT text[] :=
        ARRAY['notification_template.view', 'notification_template.manage'];
    seeded BIGINT;
    paired BIGINT;
    held BIGINT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded FROM public.permission
    WHERE module_code = 'member' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND ((id = '43000000-0000-0000-0000-000000000007'
            AND permission_code = 'notification_template.view'
            AND kind = 'VIEW' AND risk_level = 'LOW')
        OR (id = '43000000-0000-0000-0000-000000000008'
            AND permission_code = 'notification_template.manage'
            AND kind = 'MUTATION' AND risk_level = 'HIGH'));
    IF seeded <> 2 THEN
        RAISE EXCEPTION 'V80 post-condition failed: the two template permissions are not seeded '
            'as planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE m.permission_code = 'notification_template.manage'
      AND v.permission_code = 'notification_template.view';
    IF paired <> 1 THEN
        RAISE EXCEPTION 'V80 post-condition failed: notification_template.manage must require the '
            'view';
    END IF;

    SELECT COUNT(*) INTO held FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code = ANY (codes)
      AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    IF held <> 2 THEN
        RAISE EXCEPTION 'V80 post-condition failed: PLATFORM_SUPER_ADMIN holds % of 2 template '
            'codes', held;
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
           WHERE rp.role_id = r.id AND p.permission_code = ANY (codes)) <> 2;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V80 post-condition failed: % tenant administrator role(s) lack a '
            'template code', missing;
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
        RAISE EXCEPTION 'V80 post-condition failed: % grant(s) of a template code sit outside the '
            'administrator roles', widened;
    END IF;
END $$;
