-- Issue #543 (E2.13, part 543a, epic #530): member documents and member_document.view.
-- Design authority: docs/database/member-erd.md and ADR 0062 (D7, P2). If this file and the ERD
-- disagree, correct this file forward.
--
-- WHAT IT ADDS.
--   1. member_document: which stored object is which document of a member. The bytes, their
--      content type and their sealed key stay in stored_object (V78). A replaced or removed file
--      keeps its row (SUPERSEDED, REMOVED); no row is deleted.
--   2. The permission section (from the marker to the end): member_document.view (id 017 of the
--      43000000-... block), which opens every document type but the photo and the signature, and
--      its grants to the administrator roles (V23). A VIEW code, so it requires no other view.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT, INSERT and a
-- column-level UPDATE of status, expires_on, payment_reference and the update stamps. No DELETE,
-- and which member, type and stored object a row names is never rewritten.
--
-- RE-RUNS. Part 1 is not re-runnable (its pre-condition refuses a second run). Part 2 is
-- idempotent (ON CONFLICT DO NOTHING) and its test re-runs it alone
-- (MemberDocumentPermissionMigrationTests). Pre- and post-conditions are asserted in-file, about
-- this migration's own rows only.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent).

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V87: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.member_document') IS NOT NULL THEN
        RAISE EXCEPTION 'V87: table member_document already exists';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id = '43000000-0000-0000-0000-000000000017'
           OR permission_code = 'member_document.view'
    ) THEN
        RAISE EXCEPTION 'V87: the member_document.view code or its id is already taken';
    END IF;
END $$;

CREATE TABLE public.member_document (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    member_id UUID NOT NULL,
    document_type TEXT NOT NULL,
    stored_object_id UUID NOT NULL,
    payment_reference TEXT,
    expires_on DATE,
    status TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_member_document_guid UNIQUE (guid),
    CONSTRAINT uq_member_document_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_member_document_stored_object UNIQUE (stored_object_id),
    CONSTRAINT fk_member_document_member
        FOREIGN KEY (organisation_id, member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT fk_member_document_stored_object
        FOREIGN KEY (organisation_id, stored_object_id)
        REFERENCES public.stored_object (organisation_id, id),
    CONSTRAINT chk_member_document_type CHECK (document_type IN
        ('PHOTO', 'SIGNATURE', 'ID_SCAN', 'PROOF_OF_PAYMENT', 'REGISTRATION_CERTIFICATE',
         'MANDATE', 'DEATH_RECORD', 'SIGNED_FORM')),
    CONSTRAINT chk_member_document_status
        CHECK (status IN ('CURRENT', 'SUPERSEDED', 'REMOVED')),
    CONSTRAINT chk_member_document_payment_reference CHECK (payment_reference IS NULL OR (
        document_type = 'PROOF_OF_PAYMENT' AND char_length(payment_reference) BETWEEN 1 AND 100)),
    CONSTRAINT chk_member_document_version CHECK (row_version >= 0)
);

CREATE INDEX idx_member_document_current
    ON public.member_document (organisation_id, member_id, document_type)
    WHERE status = 'CURRENT';

COMMENT ON TABLE public.member_document IS
    'Which stored object is which document of a member (ADR 0062 D7). A replaced or removed file '
    'keeps its row; no row is deleted.';
COMMENT ON COLUMN public.member_document.payment_reference IS
    'The reference of the payment a proof shows. Proof of payment only.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.member_document FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.member_document TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (status, expires_on, payment_reference, updated_at, updated_by, '
        'row_version) ON TABLE public.member_document TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    privilege text;
    updatable text;
BEGIN
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.member_document', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.member_document', 'INSERT')
    THEN
        RAISE EXCEPTION 'V87 post-condition failed: % must hold SELECT, INSERT', app_role;
    END IF;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
    LOOP
        IF pg_catalog.has_table_privilege(app_role, 'public.member_document', privilege) THEN
            RAISE EXCEPTION 'V87 post-condition failed: % holds % on member_document',
                app_role, privilege;
        END IF;
    END LOOP;
    SELECT pg_catalog.string_agg(a.attname::text, ',' ORDER BY a.attname::text) INTO updatable
    FROM pg_catalog.pg_attribute a
    WHERE a.attrelid = 'public.member_document'::pg_catalog.regclass
      AND a.attnum > 0 AND NOT a.attisdropped
      AND pg_catalog.has_column_privilege(app_role, a.attrelid, a.attnum, 'UPDATE');
    IF updatable IS DISTINCT FROM
        'expires_on,payment_reference,row_version,status,updated_at,updated_by' THEN
        RAISE EXCEPTION 'V87 post-condition failed: % may update %', app_role, updatable;
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- Permission section
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('43000000-0000-0000-0000-000000000017', 'member_document.view',
     'View member documents', 'member',
     'Open a member''s identity scans, proofs and other documents (ADR 0062 D7).',
     'MEDIUM', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN, every seeded tenant administrator and the bootstrap local-admin (V23's
-- rule). No other seeded bundle receives the code.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT r.organisation_id, r.id, p.id, NOW(), NOW(), NOW()
FROM role r
CROSS JOIN permission p
WHERE p.permission_code = 'member_document.view'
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
    code CONSTANT text := 'member_document.view';
    missing BIGINT;
    widened BIGINT;
BEGIN
    IF (SELECT COUNT(*) FROM public.permission
        WHERE id = '43000000-0000-0000-0000-000000000017' AND permission_code = code
          AND module_code = 'member' AND kind = 'VIEW' AND risk_level = 'MEDIUM'
          AND grant_scope = 'TENANT' AND status = 'ACTIVE') <> 1 THEN
        RAISE EXCEPTION 'V87 post-condition failed: % is not seeded as planned', code;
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
        RAISE EXCEPTION 'V87 post-condition failed: % administrator role(s) lack %',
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
        RAISE EXCEPTION 'V87 post-condition failed: % grant(s) of % sit outside the '
            'administrator roles', widened, code;
    END IF;
END $$;
