-- Issue #538 (E2.8, epic #530): identity verification evidence and member_identity.verify.
-- Design authority: docs/database/member-erd.md and ADR 0062 (D8, P15). If this file and the ERD
-- disagree, correct this file forward.
--
-- WHAT IT ADDS.
--   1. identity_verification: one append-only row per check of a member identifier: the source,
--      the outcome, the document an officer saw (MANUAL), an opaque provider reference and why
--      MANUAL replaced the pack's source. Never a provider's response or the identifier itself.
--   2. The permission section (from the marker to the end): member_identity.verify (id 009 of the
--      43000000-... block), its view requirement and its grants to the administrator roles (V23).
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT only.
--
-- RE-RUNS. Part 1 is not re-runnable (its pre-condition refuses a second run). Part 2 is
-- idempotent (ON CONFLICT DO NOTHING) and its test re-runs it alone
-- (MemberIdentityPermissionMigrationTests). Pre- and post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent).

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V82: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.identity_verification') IS NOT NULL THEN
        RAISE EXCEPTION 'V82: table identity_verification already exists';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id = '43000000-0000-0000-0000-000000000009'
           OR permission_code = 'member_identity.verify'
    ) THEN
        RAISE EXCEPTION 'V82: the member_identity.verify code or its id is already taken';
    END IF;
END $$;

CREATE TABLE public.identity_verification (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    member_identifier_id UUID NOT NULL,
    source TEXT NOT NULL,
    outcome TEXT NOT NULL,
    document_seen TEXT,
    external_reference TEXT,
    fallback_reason TEXT,
    verified_by UUID NOT NULL,
    verified_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    CONSTRAINT uq_identity_verification_guid UNIQUE (guid),
    CONSTRAINT uq_identity_verification_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_identity_verification_identifier
        FOREIGN KEY (organisation_id, member_identifier_id)
        REFERENCES public.member_identifier (organisation_id, id),
    CONSTRAINT chk_identity_verification_source CHECK (source IN ('MANUAL', 'NIDA', 'IPRS')),
    CONSTRAINT chk_identity_verification_outcome
        CHECK (outcome IN ('VERIFIED', 'NOT_VERIFIED')),
    CONSTRAINT chk_identity_verification_document CHECK (document_seen IN
        ('NATIONAL_ID_CARD', 'PASSPORT', 'REGISTRATION_CERTIFICATE', 'TAX_CERTIFICATE')),
    CONSTRAINT chk_identity_verification_manual_document
        CHECK (source <> 'MANUAL' OR document_seen IS NOT NULL),
    CONSTRAINT chk_identity_verification_fallback CHECK (fallback_reason IS NULL OR (
        source = 'MANUAL'
        AND fallback_reason IN ('SOURCE_NOT_CONFIGURED', 'SOURCE_UNAVAILABLE'))),
    -- An opaque provider id: no space, brace or quote, so a raw response cannot be stored.
    CONSTRAINT chk_identity_verification_reference
        CHECK (external_reference ~ '^[A-Za-z0-9._:/+=-]{1,128}$')
);

CREATE INDEX idx_identity_verification_identifier
    ON public.identity_verification (organisation_id, member_identifier_id, verified_at DESC);

COMMENT ON TABLE public.identity_verification IS
    'Append-only evidence of one check of a member identifier (ADR 0062 D8). Never a provider''s '
    'raw response or the identifier itself.';
COMMENT ON COLUMN public.identity_verification.external_reference IS
    'The provider''s opaque id of the check (ADR 0062 P15).';
COMMENT ON COLUMN public.identity_verification.fallback_reason IS
    'Why MANUAL replaced the source the pack names; null when it did not.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.identity_verification FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.identity_verification TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    privilege text;
BEGIN
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.identity_verification', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.identity_verification', 'INSERT')
    THEN
        RAISE EXCEPTION 'V82 post-condition failed: % must hold SELECT, INSERT', app_role;
    END IF;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
    LOOP
        IF pg_catalog.has_table_privilege(app_role, 'public.identity_verification', privilege)
        THEN
            RAISE EXCEPTION 'V82 post-condition failed: % holds % on identity_verification',
                app_role, privilege;
        END IF;
    END LOOP;
    IF pg_catalog.has_any_column_privilege(
        app_role, 'public.identity_verification', 'UPDATE')
    THEN
        RAISE EXCEPTION 'V82 post-condition failed: % may update a column', app_role;
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- Permission section
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('43000000-0000-0000-0000-000000000009', 'member_identity.verify',
     'Verify member identity', 'member',
     'Record the check of a member''s identity document or source (ADR 0062 D8).',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'member.view'
WHERE mutation.permission_code = 'member_identity.verify'
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN, every seeded tenant administrator and the bootstrap local-admin (V23's
-- rule). No other seeded bundle receives the code.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT r.organisation_id, r.id, p.id, NOW(), NOW(), NOW()
FROM role r
CROSS JOIN permission p
WHERE p.permission_code = 'member_identity.verify'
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
    code CONSTANT text := 'member_identity.verify';
    missing BIGINT;
    widened BIGINT;
BEGIN
    IF (SELECT COUNT(*) FROM public.permission
        WHERE id = '43000000-0000-0000-0000-000000000009' AND permission_code = code
          AND module_code = 'member' AND kind = 'MUTATION' AND risk_level = 'MEDIUM'
          AND grant_scope = 'TENANT' AND status = 'ACTIVE') <> 1 THEN
        RAISE EXCEPTION 'V82 post-condition failed: % is not seeded as planned', code;
    END IF;
    IF (SELECT pg_catalog.string_agg(v.permission_code, ',')
        FROM public.permission_view_requirement r
        JOIN public.permission m ON m.id = r.permission_id
        JOIN public.permission v ON v.id = r.required_view_permission_id
        WHERE m.permission_code = code) IS DISTINCT FROM 'member.view' THEN
        RAISE EXCEPTION 'V82 post-condition failed: % must require member.view alone', code;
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
        RAISE EXCEPTION 'V82 post-condition failed: % administrator role(s) lack %',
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
        RAISE EXCEPTION 'V82 post-condition failed: % grant(s) of % sit outside the '
            'administrator roles', widened, code;
    END IF;
END $$;
