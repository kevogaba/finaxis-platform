-- Issue #549 (E2.20, part 549a, epic #530): the legacy member import, staging and dry run.
-- Design authority: docs/database/member-erd.md ("member_import_batch") and ADR 0062
-- ("As built (#549a)"). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS.
--   1. member_import_batch: one uploaded file, its dry run's findings and its decision. It holds
--      no member data: the file is an encrypted stored_object, destroyed when the batch leaves its
--      open states, and the findings are line numbers, column names and closed codes. A society has
--      at most one open batch.
--   2. member.import_batch_id: which batch brought a member in (written by #549b).
--   3. The permission section: member.import (id 023) and member.import_approve (024) of the
--      43000000-... block, to the administrator roles (V23).
--
-- SECOND PERSON. The decision has its own tenant switch (ADR 0065), so no CHECK compares the
-- decider with the uploader: the service does.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT, INSERT and a
-- column-level UPDATE of the outcome and decision columns. No DELETE. Whose batch it is, its file
-- and who uploaded it are never rewritten.
--
-- RE-RUNS. Parts 1 and 2 are not re-runnable. Part 3 is idempotent (ON CONFLICT DO NOTHING) and
-- its test re-runs it alone (MemberImportPermissionMigrationTests).
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent).

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V96: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.member_import_batch') IS NOT NULL THEN
        RAISE EXCEPTION 'V96: table member_import_batch already exists';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id IN ('43000000-0000-0000-0000-000000000023',
           '43000000-0000-0000-0000-000000000024')
           OR permission_code IN ('member.import', 'member.import_approve')
    ) THEN
        RAISE EXCEPTION 'V96: a permission code or id of this migration is already taken';
    END IF;
END $$;

CREATE TABLE public.member_import_batch (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    stored_object_id UUID NOT NULL,
    status TEXT NOT NULL,
    row_count INTEGER NOT NULL DEFAULT 0,
    member_count INTEGER NOT NULL DEFAULT 0,
    error_count INTEGER NOT NULL DEFAULT 0,
    warning_count INTEGER NOT NULL DEFAULT 0,
    flagged_count INTEGER NOT NULL DEFAULT 0,
    highest_legacy_number BIGINT,
    report JSONB NOT NULL DEFAULT '[]'::jsonb,
    proposed_by UUID NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    applied_at TIMESTAMPTZ,
    failure_code TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_member_import_batch_guid UNIQUE (guid),
    CONSTRAINT uq_member_import_batch_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_member_import_batch_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_member_import_batch_file
        FOREIGN KEY (organisation_id, stored_object_id)
        REFERENCES public.stored_object (organisation_id, id),
    CONSTRAINT chk_member_import_batch_status CHECK (status IN (
        'VALIDATING', 'INVALID', 'PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN', 'APPLIED',
        'FAILED')),
    CONSTRAINT chk_member_import_batch_counts CHECK (
        row_count >= 0 AND member_count >= 0 AND error_count >= 0 AND warning_count >= 0
        AND flagged_count >= 0),
    CONSTRAINT chk_member_import_batch_report
        CHECK (pg_catalog.jsonb_typeof(report) = 'array'),
    CONSTRAINT chk_member_import_batch_decision CHECK (
        (decided_by IS NULL) = (decided_at IS NULL)
        AND (status NOT IN ('VALIDATING', 'INVALID', 'PENDING') OR decided_at IS NULL)
        AND (status NOT IN ('APPROVED', 'REJECTED', 'WITHDRAWN', 'APPLIED')
             OR decided_at IS NOT NULL)),
    CONSTRAINT chk_member_import_batch_withdrawal CHECK (
        status <> 'WITHDRAWN' OR decided_by = proposed_by),
    CONSTRAINT chk_member_import_batch_decision_reason CHECK (
        (decision_reason IS NOT NULL) = (status = 'REJECTED')
        AND (decision_reason IS NULL OR (
            char_length(decision_reason) BETWEEN 1 AND 500
            AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_member_import_batch_applied
        CHECK ((applied_at IS NOT NULL) = (status = 'APPLIED')),
    CONSTRAINT chk_member_import_batch_failure CHECK (
        (failure_code IS NOT NULL) = (status = 'FAILED')
        AND (failure_code IS NULL OR failure_code ~ '^[a-z_]{1,50}$')),
    CONSTRAINT chk_member_import_batch_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_member_import_batch_open
    ON public.member_import_batch (organisation_id)
    WHERE status IN ('VALIDATING', 'PENDING', 'APPROVED');
CREATE INDEX idx_member_import_batch_listing
    ON public.member_import_batch (organisation_id, id DESC);

COMMENT ON TABLE public.member_import_batch IS
    'One uploaded legacy member file, its dry run and its decision (ADR 0062). Holds no member '
    'data. No row is deleted.';
COMMENT ON COLUMN public.member_import_batch.report IS
    'Line numbers, column names and closed codes only, never a value of the file.';
COMMENT ON COLUMN public.member_import_batch.decision_reason IS
    'Why it was rejected. Free text: never logged or audited.';

-- Which batch brought a member in: set once, when #549b applies it.
ALTER TABLE public.member
    ADD COLUMN import_batch_id UUID,
    ADD CONSTRAINT fk_member_import_batch
        FOREIGN KEY (organisation_id, import_batch_id)
        REFERENCES public.member_import_batch (organisation_id, id);
CREATE INDEX idx_member_import_batch_member
    ON public.member (organisation_id, import_batch_id)
    WHERE import_batch_id IS NOT NULL;
COMMENT ON COLUMN public.member.import_batch_id IS
    'The import that brought the member in; null for one who applied.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.member_import_batch FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.member_import_batch TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (status, row_count, member_count, error_count, warning_count, '
        'flagged_count, highest_legacy_number, report, decided_by, decided_at, decision_reason, '
        'applied_at, failure_code, updated_at, updated_by, row_version) '
        'ON TABLE public.member_import_batch TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    subject text;
    expected text;
    privilege text;
    updatable text;
BEGIN
    FOR subject, expected IN VALUES
        ('public.member_import_batch',
         'applied_at,decided_at,decided_by,decision_reason,error_count,failure_code,'
         'flagged_count,highest_legacy_number,member_count,report,row_count,row_version,status,'
         'updated_at,updated_by,warning_count')
    LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, subject, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, subject, 'INSERT')
        THEN
            RAISE EXCEPTION 'V96 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, subject;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, subject, privilege) THEN
                RAISE EXCEPTION 'V96 post-condition failed: % holds % on %',
                    app_role, privilege, subject;
            END IF;
        END LOOP;
        SELECT pg_catalog.string_agg(a.attname::text, ',' ORDER BY a.attname::text) INTO updatable
        FROM pg_catalog.pg_attribute a
        WHERE a.attrelid = subject::pg_catalog.regclass
          AND a.attnum > 0 AND NOT a.attisdropped
          AND pg_catalog.has_column_privilege(app_role, a.attrelid, a.attnum, 'UPDATE');
        IF updatable IS DISTINCT FROM expected THEN
            RAISE EXCEPTION 'V96 post-condition failed: % may update % of %',
                app_role, updatable, subject;
        END IF;
    END LOOP;
END $$;

-- ---------------------------------------------------------------------------------------------
-- Permission section
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('43000000-0000-0000-0000-000000000023', 'member.import',
     'Import legacy members', 'member',
     'Upload a legacy member file, and withdraw it.',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('43000000-0000-0000-0000-000000000024', 'member.import_approve',
     'Decide member imports', 'member',
     'Approve or reject, as a second person, a legacy member import.',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'member.view'
WHERE mutation.permission_code IN (
        'member.import', 'member.import_approve')
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN, every seeded tenant administrator and the bootstrap local-admin (V23's
-- rule). No other seeded bundle receives a code.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT r.organisation_id, r.id, p.id, NOW(), NOW(), NOW()
FROM role r
CROSS JOIN permission p
WHERE p.permission_code IN (
        'member.import', 'member.import_approve')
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
    FOR code, risk IN VALUES
        ('member.import', 'HIGH'),
        ('member.import_approve', 'HIGH')
    LOOP
        IF (SELECT COUNT(*) FROM public.permission
            WHERE permission_code = code AND module_code = 'member' AND kind = 'MUTATION'
              AND risk_level = risk AND grant_scope = 'TENANT' AND status = 'ACTIVE') <> 1 THEN
            RAISE EXCEPTION 'V96 post-condition failed: % is not seeded as planned', code;
        END IF;
        IF NOT EXISTS (
            SELECT 1 FROM public.permission_view_requirement v
            JOIN public.permission m ON m.id = v.permission_id
            JOIN public.permission r ON r.id = v.required_view_permission_id
            WHERE m.permission_code = code AND r.permission_code = 'member.view'
        ) THEN
            RAISE EXCEPTION 'V96 post-condition failed: % must require member.view', code;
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
            RAISE EXCEPTION 'V96 post-condition failed: % administrator role(s) lack %',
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
            RAISE EXCEPTION 'V96 post-condition failed: % grant(s) of % sit outside the '
                'administrator roles', widened, code;
        END IF;
    END LOOP;
END $$;
