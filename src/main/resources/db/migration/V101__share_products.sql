-- Issue #553 (E3.2, epic #551): share products and their versioned terms.
-- Design authority: docs/database/shares-erd.md ("Products (#553)") and ADR 0064 (D3, S3, S4, S10,
-- S11). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS, in two parts.
--   1. share_product (what never changes about a product: code, name, class and currency; no
--      status, since a product is usable while a version is in force) and share_product_version
--      (its terms: proposed whole by one person, approved or rejected by another or withdrawn by
--      the proposer, and superseded by the next; V77's shape, no transition log).
--   2. The permission section (from the marker to the end): share_product.view,
--      share_product.propose and share_product.approve (ids 001 to 003 of the 44000000-... block),
--      their view requirements and their grants to the administrator roles (V23's rule).
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT on both
-- tables. On the product, a column-level UPDATE on the bookkeeping columns, which its row lock
-- needs; on the version, on the decision and supersession columns only, so approved terms are
-- never rewritten. No DELETE anywhere.
--
-- RE-RUNS. Part 1 is not re-runnable (its pre-condition refuses a second run). Part 2 is idempotent
-- (ON CONFLICT DO NOTHING) and its test re-runs it alone (ShareProductPermissionMigrationTests).
-- Pre- and post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent).

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    existing text[];
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V101: the application role % does not exist; V42 creates it', app_role;
    END IF;
    SELECT pg_catalog.array_agg(t ORDER BY t) INTO existing
    FROM unnest(ARRAY['share_product', 'share_product_version']) AS t
    WHERE pg_catalog.to_regclass('public.' || t) IS NOT NULL;
    IF existing IS NOT NULL THEN
        RAISE EXCEPTION 'V101: tables % already exist', array_to_string(existing, ', ');
    END IF;
    IF NOT EXISTS (
        SELECT 1
        FROM pg_catalog.pg_opclass oc
        JOIN pg_catalog.pg_namespace ns ON ns.oid = oc.opcnamespace
        JOIN pg_catalog.pg_am am ON am.oid = oc.opcmethod
        WHERE ns.nspname = 'extensions' AND am.amname = 'gist' AND oc.opcname = 'gist_uuid_ops'
    ) THEN
        RAISE EXCEPTION 'V101: the gist operator class gist_uuid_ops is missing from schema '
            'extensions (btree_gist, V6). The operator step: CREATE EXTENSION btree_gist SCHEMA '
            'extensions; or ALTER EXTENSION btree_gist SET SCHEMA extensions;';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id IN ('44000000-0000-0000-0000-000000000001',
                     '44000000-0000-0000-0000-000000000002',
                     '44000000-0000-0000-0000-000000000003')
           OR permission_code IN ('share_product.view', 'share_product.propose',
                                   'share_product.approve')
    ) THEN
        RAISE EXCEPTION 'V101: 44000000-...-001 to -003 or a share_product code is already taken';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V101: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
END $$;

CREATE TABLE public.share_product (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    code TEXT NOT NULL,
    name TEXT NOT NULL,
    share_class TEXT NOT NULL,
    currency_code CHAR(3) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_share_product_guid UNIQUE (guid),
    CONSTRAINT uq_share_product_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_share_product_code UNIQUE (organisation_id, code),
    CONSTRAINT fk_share_product_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT chk_share_product_code CHECK (code ~ '^[A-Z][A-Z0-9_]{0,19}$'),
    CONSTRAINT chk_share_product_name
        CHECK (char_length(name) BETWEEN 1 AND 200 AND name ~ '[^[:space:]]'),
    CONSTRAINT chk_share_product_class CHECK (share_class IN ('COMPULSORY', 'VOLUNTARY')),
    CONSTRAINT chk_share_product_currency CHECK (currency_code ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_share_product_row_version CHECK (row_version >= 0)
);

CREATE TABLE public.share_product_version (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    share_product_id UUID NOT NULL,
    version_number INTEGER NOT NULL,
    status TEXT NOT NULL,
    par_value NUMERIC(23, 6) NOT NULL,
    minimum_paid NUMERIC(23, 6) NOT NULL,
    transferable BOOLEAN NOT NULL,
    refund_rule TEXT NOT NULL,
    seizable_on_default BOOLEAN NOT NULL,
    mapping_set_id UUID NOT NULL,
    regulator_approval_reference TEXT,
    effective_from DATE NOT NULL,
    effective_to DATE,
    proposed_by UUID NOT NULL,
    proposed_at TIMESTAMPTZ NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    self_approved BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_share_product_version_guid UNIQUE (guid),
    CONSTRAINT uq_share_product_version_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_share_product_version_number
        UNIQUE (organisation_id, share_product_id, version_number),
    CONSTRAINT fk_share_product_version_product
        FOREIGN KEY (organisation_id, share_product_id)
        REFERENCES public.share_product (organisation_id, id),
    CONSTRAINT fk_share_product_version_mapping_set
        FOREIGN KEY (organisation_id, mapping_set_id)
        REFERENCES public.gl_account_mapping_set (organisation_id, id),
    CONSTRAINT chk_share_product_version_number CHECK (version_number > 0),
    CONSTRAINT chk_share_product_version_par_value CHECK (par_value > 0),
    CONSTRAINT chk_share_product_version_minimum_paid CHECK (minimum_paid >= 0),
    CONSTRAINT chk_share_product_version_refund_rule
        CHECK (refund_rule IN ('AT_EXIT', 'NEVER')),
    CONSTRAINT chk_share_product_version_approval_reference
        CHECK (regulator_approval_reference IS NULL
            OR (char_length(regulator_approval_reference) BETWEEN 1 AND 200
                AND regulator_approval_reference ~ '[^[:space:]]')),
    CONSTRAINT chk_share_product_version_window
        CHECK (effective_to IS NULL OR effective_to >= effective_from),
    CONSTRAINT chk_share_product_version_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN', 'SUPERSEDED')),
    CONSTRAINT chk_share_product_version_superseded_closed
        CHECK (status <> 'SUPERSEDED' OR effective_to IS NOT NULL),
    CONSTRAINT chk_share_product_version_decision
        CHECK ((status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL)
            OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    CONSTRAINT chk_share_product_version_second_actor
        CHECK (status <> 'REJECTED' OR decided_by <> proposed_by),
    -- A tenant may let a proposer approve (ADR 0064 S19); the row then has to say so.
    CONSTRAINT chk_share_product_version_self_approved
        CHECK (self_approved =
            (status IN ('APPROVED', 'SUPERSEDED') AND decided_by = proposed_by)),
    CONSTRAINT chk_share_product_version_withdrawn
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    CONSTRAINT chk_share_product_version_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_share_product_version_row_version CHECK (row_version >= 0),
    CONSTRAINT ex_share_product_version_no_overlap EXCLUDE USING gist (
        share_product_id extensions.gist_uuid_ops WITH =,
        daterange(effective_from, effective_to, '[]') WITH &&
    ) WHERE (status IN ('APPROVED', 'SUPERSEDED'))
);

CREATE UNIQUE INDEX uq_share_product_version_pending
    ON public.share_product_version (organisation_id, share_product_id)
    WHERE status = 'PENDING';

COMMENT ON TABLE public.share_product IS
    'A share product of a tenant (ADR 0064 S11): what never changes about it. It has no status; it '
    'can be used while one of its versions is in force.';
COMMENT ON TABLE public.share_product_version IS
    'A share product''s terms from a date (ADR 0064 D3, S11): proposed whole, approved or rejected '
    'by a second person or withdrawn by its proposer, superseded by the next; never rewritten or '
    'deleted.';
COMMENT ON COLUMN public.share_product_version.regulator_approval_reference IS
    'The regulator''s approval of a raised par value or minimum, where the pack requires one (S3).';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.share_product FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.share_product TO %I', app_role);
    EXECUTE format('GRANT UPDATE (updated_at, updated_by, row_version) '
        || 'ON TABLE public.share_product TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.share_product_version FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.share_product_version TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (status, effective_to, decided_by, decided_at, decision_reason, '
        || 'self_approved, updated_at, updated_by, row_version) ON TABLE public.share_product_version TO %I',
        app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    checked record;
    privilege text;
    updatable text[];
BEGIN
    FOR checked IN
        SELECT 'share_product' AS name, ARRAY['row_version', 'updated_at', 'updated_by'] AS columns
        UNION ALL
        SELECT 'share_product_version', ARRAY['decided_at', 'decided_by', 'decision_reason',
            'effective_to', 'row_version', 'self_approved', 'status', 'updated_at', 'updated_by']
    LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, 'INSERT')
        THEN
            RAISE EXCEPTION 'V101 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, checked.name;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, privilege) THEN
                RAISE EXCEPTION 'V101 post-condition failed: % holds table-level % on %',
                    app_role, privilege, checked.name;
            END IF;
        END LOOP;
        SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name::text COLLATE "C")
        INTO updatable
        FROM information_schema.columns c
        WHERE c.table_schema = 'public' AND c.table_name = checked.name
          AND pg_catalog.has_column_privilege(app_role, 'public.' || checked.name,
              c.column_name, 'UPDATE');
        IF updatable IS DISTINCT FROM checked.columns THEN
            RAISE EXCEPTION 'V101 post-condition failed: % may update % on %',
                app_role, updatable, checked.name;
        END IF;
    END LOOP;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permissions (ADR 0064, block 44000000-..., module shares)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('44000000-0000-0000-0000-000000000001', 'share_product.view', 'View share products',
     'shares', 'Read the share products of the tenant and every version of their terms (ADR 0064).',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('44000000-0000-0000-0000-000000000002', 'share_product.propose', 'Propose share products',
     'shares', 'Create a share product, propose its terms and withdraw your own proposal '
     '(ADR 0064 S11).', 'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('44000000-0000-0000-0000-000000000003', 'share_product.approve', 'Approve share products',
     'shares', 'Approve or reject share terms another person proposed (ADR 0064 S11).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'share_product.view'
WHERE mutation.permission_code IN ('share_product.propose', 'share_product.approve')
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23): all three codes.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code IN ('share_product.view', 'share_product.propose', 'share_product.approve')
ON CONFLICT DO NOTHING;

-- Every seeded tenant administrator and the bootstrap local-admin hold the three codes (V23's
-- rule). No other seeded bundle receives one.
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
  AND p.permission_code IN ('share_product.view', 'share_product.propose', 'share_product.approve')
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    seeded BIGINT;
    paired BIGINT;
    held BIGINT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded FROM public.permission
    WHERE module_code = 'shares' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND ((id = '44000000-0000-0000-0000-000000000001' AND permission_code = 'share_product.view'
            AND kind = 'VIEW' AND risk_level = 'LOW')
        OR (id = '44000000-0000-0000-0000-000000000002'
            AND permission_code = 'share_product.propose'
            AND kind = 'MUTATION' AND risk_level = 'MEDIUM')
        OR (id = '44000000-0000-0000-0000-000000000003'
            AND permission_code = 'share_product.approve'
            AND kind = 'MUTATION' AND risk_level = 'HIGH'));
    IF seeded <> 3 THEN
        RAISE EXCEPTION 'V101 post-condition failed: the three share-product permissions '
            'are not seeded as planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE v.permission_code = 'share_product.view'
      AND m.permission_code IN ('share_product.propose', 'share_product.approve');
    IF paired <> 2 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code LIKE 'share_product.%') <> 2 THEN
        RAISE EXCEPTION 'V101 post-condition failed: expected exactly two view requirements for '
            'the share-product mutations, found %', paired;
    END IF;

    SELECT COUNT(*) INTO held FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN
        ('share_product.view', 'share_product.propose', 'share_product.approve')
      AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    IF held <> 3 THEN
        RAISE EXCEPTION 'V101 post-condition failed: PLATFORM_SUPER_ADMIN holds % of 3 '
            'share-product codes', held;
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
           WHERE rp.role_id = r.id
             AND p.permission_code IN
                 ('share_product.view', 'share_product.propose', 'share_product.approve')) <> 3;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V101 post-condition failed: % tenant administrator role(s) lack a '
            'share-product code', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN
        ('share_product.view', 'share_product.propose', 'share_product.approve')
      AND r.id <> '50000000-0000-0000-0000-000000000001'
      AND r.system_role
      AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222')));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V101 post-condition failed: % grant(s) of a share-product code sit outside '
            'the administrator roles', widened;
    END IF;
END $$;
