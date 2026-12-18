-- Issue #505 (E0.12, epic #501): per-tenant envelope-encrypted data keys.
-- Design authority: docs/database/regulatory-erd.md ("Column definitions for the #505 table",
-- "Database privileges, summary") and ADR 0060 (D11, W6, Q9). If this file and the ERD disagree,
-- correct this file forward.
--
-- WHAT IT ADDS.
--   * tenant_data_key: one data-encryption key (DEK) per tenant per version, stored ONLY wrapped by
--     the deployment key-encryption key (KEK). ACTIVE encrypts; DECRYPT_ONLY (after a DEK
--     rotation) still decrypts; DESTROYED has no material left (wrapped_key NULL) and is kept as
--     evidence that ciphertext under it is unreadable. No plaintext key is ever stored.
--
-- GRANTS (Q9, widening the epic's status-only grant): SELECT and INSERT, plus a column-level UPDATE
-- on status, wrapped_key, kek_reference, retired_at, destroyed_at, updated_at, updated_by and
-- row_version, after a REVOKE ALL. KEK re-wrap writes wrapped_key and kek_reference, DEK rotation
-- retired_at, destruction wrapped_key = NULL and destroyed_at. No DELETE, TRUNCATE, REFERENCES or
-- TRIGGER: a destroyed version is kept as evidence.
--
-- It also seeds tenant_data_key.view and tenant_data_key.rotate (ids …005 and …006), held by
-- PLATFORM_SUPER_ADMIN only.
--
-- No trigger (ADR 0024 does not apply). It seeds two permission rows (reference data, no tenant
-- data). One transaction under a 5 s lock timeout. CREATE TABLE without IF NOT EXISTS on purpose
-- (V43's precedent). Not idempotent. Pre- and post-conditions in-file.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V61: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.tenant_data_key') IS NOT NULL THEN
        RAISE EXCEPTION 'V61: table tenant_data_key already exists';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.permission
        WHERE id = '42000000-0000-0000-0000-000000000004' AND permission_code = 'config_change.view'
    ) THEN
        RAISE EXCEPTION 'V61: expected V60 (#504) to have taken 42000000-...-004';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id IN ('42000000-0000-0000-0000-000000000005',
                     '42000000-0000-0000-0000-000000000006')
           OR permission_code IN ('tenant_data_key.view', 'tenant_data_key.rotate')
    ) THEN
        RAISE EXCEPTION 'V61: 42000000-...-005/006 or a tenant_data_key code is already taken';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V61: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
END $$;

CREATE TABLE tenant_data_key (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    key_version INTEGER NOT NULL,
    wrapped_key BYTEA,
    kek_reference TEXT NOT NULL,
    algorithm TEXT NOT NULL,
    status TEXT NOT NULL,
    activated_at TIMESTAMPTZ NOT NULL,
    retired_at TIMESTAMPTZ,
    destroyed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_tenant_data_key_guid UNIQUE (guid),
    CONSTRAINT uq_tenant_data_key_version UNIQUE (organisation_id, key_version),
    CONSTRAINT fk_tenant_data_key_organisation
        FOREIGN KEY (organisation_id) REFERENCES organisation (id),
    CONSTRAINT chk_tenant_data_key_status
        CHECK (status IN ('ACTIVE', 'DECRYPT_ONLY', 'DESTROYED')),
    CONSTRAINT chk_tenant_data_key_material
        CHECK ((status = 'DESTROYED') = (wrapped_key IS NULL)),
    CONSTRAINT chk_tenant_data_key_wrapped_length
        CHECK (wrapped_key IS NULL OR octet_length(wrapped_key) BETWEEN 16 AND 4096),
    CONSTRAINT chk_tenant_data_key_dates CHECK (
        (status = 'ACTIVE' OR retired_at IS NOT NULL)
        AND (status <> 'DESTROYED' OR destroyed_at IS NOT NULL)
    ),
    CONSTRAINT chk_tenant_data_key_number CHECK (key_version > 0),
    CONSTRAINT chk_tenant_data_key_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_tenant_data_key_active
    ON tenant_data_key (organisation_id) WHERE status = 'ACTIVE';

COMMENT ON TABLE public.tenant_data_key IS
    'One data-encryption key per tenant per version, stored only wrapped by the deployment '
    'key-encryption key (ADR 0060 D11, W6, Q9). ACTIVE encrypts, DECRYPT_ONLY still decrypts, '
    'DESTROYED keeps no material. Never holds a plaintext key.';
COMMENT ON COLUMN public.tenant_data_key.wrapped_key IS
    'The DEK wrapped by the KEK named in kek_reference; NULL exactly when DESTROYED.';
COMMENT ON COLUMN public.tenant_data_key.kek_reference IS
    'Which KEK wrapped the key (config:<id>, later a KMS key name); never secret material.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.tenant_data_key FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.tenant_data_key TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (status, wrapped_key, kek_reference, retired_at, destroyed_at, updated_at, '
        || 'updated_by, row_version) ON TABLE public.tenant_data_key TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    privilege text;
    updatable text[];
BEGIN
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.tenant_data_key', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.tenant_data_key', 'INSERT') THEN
        RAISE EXCEPTION 'V61 post-condition failed: % must hold SELECT, INSERT on tenant_data_key',
            app_role;
    END IF;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER'] LOOP
        IF pg_catalog.has_table_privilege(app_role, 'public.tenant_data_key', privilege) THEN
            RAISE EXCEPTION 'V61 post-condition failed: % holds table-level % on tenant_data_key',
                app_role, privilege;
        END IF;
    END LOOP;
    SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name) INTO updatable
    FROM information_schema.columns c
    WHERE c.table_schema = 'public' AND c.table_name = 'tenant_data_key'
      AND pg_catalog.has_column_privilege(app_role, 'public.tenant_data_key', c.column_name,
          'UPDATE');
    IF updatable IS DISTINCT FROM ARRAY['destroyed_at', 'kek_reference', 'retired_at',
        'row_version', 'status', 'updated_at', 'updated_by', 'wrapped_key'] THEN
        RAISE EXCEPTION 'V61 post-condition failed: % may update % on tenant_data_key',
            app_role, updatable;
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permissions (ERD "Permissions: the 42000000-... block", ids 005 and 006; ADR 0060 Q9)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('42000000-0000-0000-0000-000000000005', 'tenant_data_key.view', 'View tenant data keys',
     'regulatory',
     'Read a tenant''s data key versions and their status, never key material: a platform read, '
     || 'held by PLATFORM_SUPER_ADMIN (ADR 0060 Q9).',
     'LOW', 'ACTIVE', 'VIEW', 'PLATFORM', NOW(), NOW()),
    ('42000000-0000-0000-0000-000000000006', 'tenant_data_key.rotate', 'Rotate tenant data keys',
     'regulatory',
     'Rotate a tenant''s data key, destroy a retired version once its data is re-keyed, and '
     || 're-wrap every data key under the current key-encryption key (ADR 0060 D11, W6, Q9).',
     'CRITICAL', 'ACTIVE', 'MUTATION', 'PLATFORM', NOW(), NOW());

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'tenant_data_key.view'
WHERE mutation.permission_code = 'tenant_data_key.rotate';

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23). Both codes are PLATFORM scope, so no
-- tenant administrator receives them, and no other seeded role does.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code IN ('tenant_data_key.view', 'tenant_data_key.rotate');

DO $$
DECLARE
    held BIGINT;
    elsewhere BIGINT;
BEGIN
    IF (SELECT COUNT(*) FROM public.permission
        WHERE (id = '42000000-0000-0000-0000-000000000005'
               AND permission_code = 'tenant_data_key.view' AND kind = 'VIEW'
               AND risk_level = 'LOW')
           OR (id = '42000000-0000-0000-0000-000000000006'
               AND permission_code = 'tenant_data_key.rotate' AND kind = 'MUTATION'
               AND risk_level = 'CRITICAL')) <> 2
       OR EXISTS (SELECT 1 FROM public.permission
                  WHERE permission_code IN ('tenant_data_key.view', 'tenant_data_key.rotate')
                    AND (module_code <> 'regulatory' OR grant_scope <> 'PLATFORM'
                         OR status <> 'ACTIVE')) THEN
        RAISE EXCEPTION 'V61 post-condition failed: the tenant_data_key codes are not seeded as '
            'planned';
    END IF;
    IF (SELECT COUNT(*) FROM public.permission_view_requirement r
        JOIN public.permission m ON m.id = r.permission_id
        JOIN public.permission v ON v.id = r.required_view_permission_id
        WHERE m.permission_code = 'tenant_data_key.rotate'
          AND v.permission_code = 'tenant_data_key.view') <> 1
       OR (SELECT COUNT(*) FROM public.permission_view_requirement r
           JOIN public.permission m ON m.id = r.permission_id
           WHERE m.permission_code IN ('tenant_data_key.view', 'tenant_data_key.rotate')) <> 1 THEN
        RAISE EXCEPTION 'V61 post-condition failed: tenant_data_key.rotate must require exactly '
            'tenant_data_key.view';
    END IF;
    SELECT COUNT(*) INTO held FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN ('tenant_data_key.view', 'tenant_data_key.rotate')
      AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    SELECT COUNT(*) INTO elsewhere FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN ('tenant_data_key.view', 'tenant_data_key.rotate')
      AND rp.role_id <> '50000000-0000-0000-0000-000000000001';
    IF held <> 2 OR elsewhere <> 0 THEN
        RAISE EXCEPTION 'V61 post-condition failed: PLATFORM_SUPER_ADMIN holds % of 2 '
            'tenant_data_key codes and % other grant(s) exist', held, elsewhere;
    END IF;
END $$;
