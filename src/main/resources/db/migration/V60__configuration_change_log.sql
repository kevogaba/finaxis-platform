-- Issue #504 (E0.10, epic #501): the configuration change log and its read permission.
-- Design authority: docs/database/regulatory-erd.md ("Column definitions for the #504 table",
-- "Permissions: the 42000000-... block", "Database privileges, summary") and ADR 0060 (D9, W4,
-- Q4). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS.
--   * configuration_change: one row per changed column of a configuration write, with the old and
--     new values (SASRA App. 7), written in the transaction of the write it records. Not
--     audit_event (D9): #366's no-free-text rule for audit_event stands. A global write is recorded
--     under the PLATFORM organisation (Q4). A sensitive value is stored masked (value_masked).
--   * config_change.view, 42000000-...-004, the permission that reads the log, granted to the
--     administrator roles by V23's rule (see the last section of this file).
--
-- GRANTS (V42's rule for a new table): SELECT, INSERT only, after a REVOKE ALL. Append-only: no
-- UPDATE, DELETE, TRUNCATE, REFERENCES or TRIGGER. No retention path (ADR 0060 "Assumptions").
--
-- No trigger (ADR 0024 does not apply). It seeds one permission and its grants, and creates the
-- table with its two indexes, all in one transaction under a 5 s lock timeout. The table is not
-- idempotent: CREATE TABLE without IF NOT EXISTS on purpose (V43's precedent). The permission
-- section below is re-runnable (ON CONFLICT DO NOTHING) and its test re-runs it alone.
-- Pre- and post-conditions in-file.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V60: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.configuration_change') IS NOT NULL THEN
        RAISE EXCEPTION 'V60: table configuration_change already exists';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.organisation WHERE id = '00000000-0000-0000-0000-000000000000'
    ) THEN
        RAISE EXCEPTION 'V60: the PLATFORM organisation (V2) is missing; global writes record '
            'under it (ADR 0060 Q4)';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.permission
        WHERE id = '42000000-0000-0000-0000-000000000003'
          AND permission_code = 'regulatory_pack.approve'
    ) THEN
        RAISE EXCEPTION 'V60: expected V59 to have opened the E0 block 42000000-... (#503)';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE (id = '42000000-0000-0000-0000-000000000004'
               AND permission_code <> 'config_change.view')
           OR (permission_code = 'config_change.view'
               AND id <> '42000000-0000-0000-0000-000000000004')
    ) THEN
        RAISE EXCEPTION 'V60: 42000000-...-004 or config_change.view is taken by a conflicting '
            'row';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V60: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
END $$;

CREATE TABLE configuration_change (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    actor_type TEXT NOT NULL,
    actor_user_id UUID,
    approved_by UUID,
    branch_id UUID,
    module TEXT NOT NULL,
    entity_type TEXT NOT NULL,
    entity_id UUID NOT NULL,
    table_affected TEXT NOT NULL,
    column_affected TEXT NOT NULL,
    change_kind TEXT NOT NULL,
    old_value JSONB,
    new_value JSONB,
    value_masked BOOLEAN NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL,
    request_id TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_configuration_change_guid UNIQUE (guid),
    CONSTRAINT fk_configuration_change_organisation
        FOREIGN KEY (organisation_id) REFERENCES organisation (id),
    CONSTRAINT fk_configuration_change_branch
        FOREIGN KEY (organisation_id, branch_id) REFERENCES branch (organisation_id, id),
    CONSTRAINT chk_configuration_change_kind CHECK (change_kind IN ('ADD', 'MODIFY', 'DELETE')),
    CONSTRAINT chk_configuration_change_sides CHECK (
        (change_kind = 'ADD' AND old_value IS NULL AND new_value IS NOT NULL)
        OR (change_kind = 'MODIFY' AND old_value IS NOT NULL AND new_value IS NOT NULL)
        OR (change_kind = 'DELETE' AND old_value IS NOT NULL AND new_value IS NULL)
    ),
    CONSTRAINT chk_configuration_change_actor CHECK (
        actor_type <> 'USER' OR actor_user_id IS NOT NULL
    ),
    CONSTRAINT chk_configuration_change_actor_type CHECK (
        actor_type IN ('USER', 'SYSTEM', 'SERVICE_ACCOUNT', 'INTEGRATION', 'MIGRATION', 'SCHEDULER')
    ),
    CONSTRAINT chk_configuration_change_names CHECK (
        module ~ '^[A-Za-z][A-Za-z0-9_.]{0,127}$'
        AND entity_type ~ '^[A-Za-z][A-Za-z0-9_.]{0,127}$'
        AND table_affected ~ '^[A-Za-z][A-Za-z0-9_.]{0,127}$'
        AND column_affected ~ '^[A-Za-z][A-Za-z0-9_.]{0,127}$'
    ),
    CONSTRAINT chk_configuration_change_request_id CHECK (
        request_id IS NULL OR char_length(request_id) BETWEEN 1 AND 128
    )
);

CREATE INDEX idx_configuration_change_organisation_time
    ON configuration_change (organisation_id, occurred_at DESC);
CREATE INDEX idx_configuration_change_entity
    ON configuration_change (organisation_id, entity_type, entity_id, occurred_at DESC);

COMMENT ON TABLE public.configuration_change IS
    'Append-only log of configuration writes with old and new values per changed column (ADR '
    '0060 D9, W4; SASRA App. 7), written in the transaction of the write it records. Not '
    'audit_event. A global write is recorded under the PLATFORM organisation (Q4).';
COMMENT ON COLUMN public.configuration_change.old_value IS
    'The value before; SQL NULL means no side (ADD), JSON null means the column held NULL. '
    'The mask "***REDACTED***" when value_masked.';
COMMENT ON COLUMN public.configuration_change.column_affected IS
    'Physical column, a catalogue key for a JSON-valued row, or the name of a child collection '
    'replaced whole (posting_rule_leg: legs).';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.configuration_change FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.configuration_change TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    privilege text;
BEGIN
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.configuration_change', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.configuration_change', 'INSERT')
    THEN
        RAISE EXCEPTION 'V60 post-condition failed: % must hold SELECT, INSERT on '
            'configuration_change', app_role;
    END IF;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER'] LOOP
        IF pg_catalog.has_table_privilege(app_role, 'public.configuration_change', privilege) THEN
            RAISE EXCEPTION 'V60 post-condition failed: % holds % on configuration_change',
                app_role, privilege;
        END IF;
    END LOOP;
    IF pg_catalog.has_any_column_privilege(app_role, 'public.configuration_change', 'UPDATE') THEN
        RAISE EXCEPTION 'V60 post-condition failed: % may update a configuration_change column',
            app_role;
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permission (ERD "Permissions: the 42000000-... block", id 004). A VIEW requires no other
-- view. V23's rule: the administrators hold it; no other seeded role does (the ERD gives no E0
-- code to a non-admin bundle).
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES (
    '42000000-0000-0000-0000-000000000004', 'config_change.view', 'View configuration changes',
    'audit',
    'Read the tenant''s configuration change log, with old and new values (sensitive values '
    || 'masked): held by the administrator roles only (ADR 0060 D9).',
    'MEDIUM', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()
)
ON CONFLICT DO NOTHING;

INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code = 'config_change.view'
ON CONFLICT DO NOTHING;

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
  AND p.permission_code = 'config_change.view'
ON CONFLICT DO NOTHING;

DO $$
DECLARE
    missing BIGINT;
    widened BIGINT;
BEGIN
    IF (SELECT COUNT(*) FROM public.permission
        WHERE id = '42000000-0000-0000-0000-000000000004'
          AND permission_code = 'config_change.view' AND module_code = 'audit'
          AND kind = 'VIEW' AND grant_scope = 'TENANT' AND risk_level = 'MEDIUM'
          AND status = 'ACTIVE') <> 1 THEN
        RAISE EXCEPTION 'V60 post-condition failed: config_change.view is not seeded as planned';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.role_permission rp JOIN public.permission p ON p.id = rp.permission_id
        WHERE p.permission_code = 'config_change.view'
          AND rp.role_id = '50000000-0000-0000-0000-000000000001'
    ) THEN
        RAISE EXCEPTION 'V60 post-condition failed: PLATFORM_SUPER_ADMIN lacks config_change.view';
    END IF;
    SELECT COUNT(*) INTO missing
    FROM public.role r
    WHERE r.system_role
      AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
      AND (r.role_code = 'TENANT_ADMIN'
           OR (r.role_code = 'local-admin'
               AND r.organisation_id = '22222222-2222-2222-2222-222222222222'))
      AND NOT EXISTS (
          SELECT 1 FROM public.role_permission rp JOIN public.permission p
            ON p.id = rp.permission_id
          WHERE rp.role_id = r.id AND p.permission_code = 'config_change.view'
      );
    IF missing > 0 THEN
        RAISE EXCEPTION 'V60 post-condition failed: % tenant administrator role(s) lack '
            'config_change.view', missing;
    END IF;
    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code = 'config_change.view'
      AND r.system_role
      AND r.role_code NOT IN ('TENANT_ADMIN', 'local-admin', 'PLATFORM_SUPER_ADMIN');
    IF widened > 0 THEN
        RAISE EXCEPTION 'V60 post-condition failed: % non-administrator role(s) hold '
            'config_change.view', widened;
    END IF;
END $$;
