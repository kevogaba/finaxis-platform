-- Issue #545 (E2.16, part 545b, epic #530): changes to admitted members.
-- Design authority: docs/database/member-erd.md ("member_revision") and ADR 0062 ("As built
-- (#545b)"). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS.
--   1. member_revision: one proposed change to an admitted member, over one or more sections,
--      decided by a second person. The old and new values are in payload_enc, sealed under the
--      tenant data key; no row is deleted.
--   2. member_document: the status PROPOSED (a file attached to a pending change) and
--      member_revision_id, which names the change it belongs to and is never rewritten.
--   3. The platform default templates of member.contact.changed (SMS only, en and sw). The send
--      path is a later pull request.
--   4. The permission section (from the marker to the end): member_change.approve (id 018 of the
--      43000000-... block), requiring member.view, for the administrator roles (V23).
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT, INSERT and a
-- column-level UPDATE of a change's decision columns, payload_enc (re-keyed and erased) and update
-- stamps. No DELETE. Who proposed, for whom and over which sections is never rewritten.
--
-- RE-RUNS. Parts 1 to 3 are not re-runnable (the pre-condition refuses a second run). Part 4 is
-- idempotent and its test re-runs it alone (MemberChangePermissionMigrationTests). Pre- and
-- post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V88: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.member_revision') IS NOT NULL THEN
        RAISE EXCEPTION 'V88: table member_revision already exists';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id = '43000000-0000-0000-0000-000000000018'
           OR permission_code = 'member_change.approve'
    ) THEN
        RAISE EXCEPTION 'V88: the member_change.approve code or its id is already taken';
    END IF;
END $$;

CREATE TABLE public.member_revision (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    member_id UUID NOT NULL,
    sections TEXT[] NOT NULL,
    payload_enc TEXT NOT NULL,
    base_row_version BIGINT NOT NULL,
    status TEXT NOT NULL,
    proposed_by UUID NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_member_revision_guid UNIQUE (guid),
    CONSTRAINT uq_member_revision_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_member_revision_member UNIQUE (organisation_id, id, member_id),
    CONSTRAINT fk_member_revision_member
        FOREIGN KEY (organisation_id, member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT chk_member_revision_sections CHECK (
        pg_catalog.cardinality(sections) >= 1
        AND pg_catalog.array_position(sections, NULL) IS NULL
        AND sections <@ ARRAY['HOME_BRANCH', 'IDENTITY', 'ADDRESSES', 'LANGUAGE', 'IDENTIFIERS',
            'RELATED_PARTIES', 'EMPLOYMENT', 'SIGNATORIES', 'DOCUMENTS']),
    CONSTRAINT chk_member_revision_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN')),
    CONSTRAINT chk_member_revision_decision CHECK (
        (decided_by IS NULL) = (decided_at IS NULL)
        AND (decided_at IS NULL) = (status = 'PENDING')),
    CONSTRAINT chk_member_revision_second_person CHECK (
        status NOT IN ('APPROVED', 'REJECTED') OR decided_by <> proposed_by),
    CONSTRAINT chk_member_revision_withdrawal CHECK (
        status <> 'WITHDRAWN' OR decided_by = proposed_by),
    CONSTRAINT chk_member_revision_reason CHECK (
        (decision_reason IS NOT NULL) = (status = 'REJECTED')
        AND (decision_reason IS NULL OR (
            char_length(decision_reason) BETWEEN 1 AND 500
            AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_member_revision_base_version CHECK (base_row_version >= 0),
    CONSTRAINT chk_member_revision_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_member_revision_pending
    ON public.member_revision (organisation_id, member_id)
    WHERE status = 'PENDING';
CREATE INDEX idx_member_revision_pending
    ON public.member_revision (organisation_id, created_at, id)
    WHERE status = 'PENDING';
CREATE INDEX idx_member_revision_member
    ON public.member_revision (organisation_id, member_id, id DESC);

COMMENT ON TABLE public.member_revision IS
    'A proposed change to an admitted member, decided by a second person (ADR 0062 P12). No row '
    'is deleted.';
COMMENT ON COLUMN public.member_revision.payload_enc IS
    'The old and new values of each section, as a tenant data-key envelope. Never logged.';
COMMENT ON COLUMN public.member_revision.base_row_version IS
    'The member''s version at proposal, for information; approval compares the stored old values.';
COMMENT ON COLUMN public.member_revision.decision_reason IS
    'Why a change was rejected. Free text: never logged or audited.';

ALTER TABLE public.member_document ADD COLUMN member_revision_id UUID;
ALTER TABLE public.member_document
    ADD CONSTRAINT fk_member_document_revision
        FOREIGN KEY (organisation_id, member_revision_id, member_id)
        REFERENCES public.member_revision (organisation_id, id, member_id);
ALTER TABLE public.member_document DROP CONSTRAINT chk_member_document_status;
ALTER TABLE public.member_document
    ADD CONSTRAINT chk_member_document_status
        CHECK (status IN ('PROPOSED', 'CURRENT', 'SUPERSEDED', 'REMOVED')),
    ADD CONSTRAINT chk_member_document_proposed
        CHECK (status <> 'PROPOSED' OR member_revision_id IS NOT NULL);

CREATE INDEX idx_member_document_revision
    ON public.member_document (organisation_id, member_revision_id)
    WHERE member_revision_id IS NOT NULL;

COMMENT ON COLUMN public.member_document.member_revision_id IS
    'The change a file was attached to; null for a file of the application.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.member_revision FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.member_revision TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (status, decided_by, decided_at, decision_reason, payload_enc, updated_at, '
        'updated_by, row_version) ON TABLE public.member_revision TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    privilege text;
    updatable text;
BEGIN
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.member_revision', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.member_revision', 'INSERT')
    THEN
        RAISE EXCEPTION 'V88 post-condition failed: % must hold SELECT, INSERT', app_role;
    END IF;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
    LOOP
        IF pg_catalog.has_table_privilege(app_role, 'public.member_revision', privilege) THEN
            RAISE EXCEPTION 'V88 post-condition failed: % holds % on member_revision',
                app_role, privilege;
        END IF;
    END LOOP;
    SELECT pg_catalog.string_agg(a.attname::text, ',' ORDER BY a.attname::text) INTO updatable
    FROM pg_catalog.pg_attribute a
    WHERE a.attrelid = 'public.member_revision'::pg_catalog.regclass
      AND a.attnum > 0 AND NOT a.attisdropped
      AND pg_catalog.has_column_privilege(app_role, a.attrelid, a.attnum, 'UPDATE');
    IF updatable IS DISTINCT FROM 'decided_at,decided_by,decision_reason,payload_enc,'
        'row_version,status,updated_at,updated_by' THEN
        RAISE EXCEPTION 'V88 post-condition failed: % may update %', app_role, updatable;
    END IF;
    IF pg_catalog.has_column_privilege(
        app_role, 'public.member_document', 'member_revision_id', 'UPDATE')
    THEN
        RAISE EXCEPTION 'V88 post-condition failed: % may move a document to another change',
            app_role;
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The default templates of member.contact.changed (SMS only; V80's wording form)
--
-- The Kiswahili wording needs a fluent reader, as V80's does.
-- ---------------------------------------------------------------------------------------------

INSERT INTO public.notification_template (
    event_code, channel, language, subject, body, active, created_at, updated_at
) VALUES
    ('member.contact.changed', 'SMS', 'en', NULL,
     '{society_name}: Dear {member_name}. The contact details of your membership '
         '({member_number}) have been changed. If you did not ask for this, contact our office.',
     TRUE, NOW(), NOW()),
    ('member.contact.changed', 'SMS', 'sw', NULL,
     '{society_name}: Ndugu {member_name}. Mawasiliano ya uanachama wako ({member_number}) '
         'yamebadilishwa. Kama hukuomba mabadiliko haya, wasiliana na ofisi yetu.',
     TRUE, NOW(), NOW());

-- ---------------------------------------------------------------------------------------------
-- Permission section
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('43000000-0000-0000-0000-000000000018', 'member_change.approve',
     'Decide member changes', 'member',
     'Approve or reject, as a second person, a change to an admitted member (ADR 0062 P12).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'member.view'
WHERE mutation.permission_code = 'member_change.approve'
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN, every seeded tenant administrator and the bootstrap local-admin (V23's
-- rule). No other seeded bundle receives the code.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT r.organisation_id, r.id, p.id, NOW(), NOW(), NOW()
FROM role r
CROSS JOIN permission p
WHERE p.permission_code = 'member_change.approve'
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
    code CONSTANT text := 'member_change.approve';
    missing BIGINT;
    widened BIGINT;
BEGIN
    IF (SELECT COUNT(*) FROM public.permission
        WHERE id = '43000000-0000-0000-0000-000000000018' AND permission_code = code
          AND module_code = 'member' AND kind = 'MUTATION' AND risk_level = 'HIGH'
          AND grant_scope = 'TENANT' AND status = 'ACTIVE') <> 1 THEN
        RAISE EXCEPTION 'V88 post-condition failed: % is not seeded as planned', code;
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.permission_view_requirement v
        JOIN public.permission m ON m.id = v.permission_id
        JOIN public.permission r ON r.id = v.required_view_permission_id
        WHERE m.permission_code = code AND r.permission_code = 'member.view'
    ) THEN
        RAISE EXCEPTION 'V88 post-condition failed: % must require member.view', code;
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
        RAISE EXCEPTION 'V88 post-condition failed: % administrator role(s) lack %',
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
        RAISE EXCEPTION 'V88 post-condition failed: % grant(s) of % sit outside the '
            'administrator roles', widened, code;
    END IF;
END $$;
