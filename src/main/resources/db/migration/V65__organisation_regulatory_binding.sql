-- Issue #512 (E0.7, epic #501): the tenant regulatory binding and its three permissions.
-- Design authority: docs/database/regulatory-erd.md ("Column definitions for the #512 table",
-- "Permissions: the 42000000-... block", "Database privileges, summary") and ADR 0060 (D2 and D4
-- the binding is to a pack, not a version; D8 the deployment's markets; W2 the binding's lifecycle;
-- Q5 a change is a future-dated successor; Q6 no existing tenant is bound by this migration). If
-- this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS, in two parts.
--   1. The table part (from the top of this file to the start of the permission section):
--      organisation_regulatory_binding, the one regulatory pack a tenant is bound to over a window
--      of business dates. A tenant-draft binding is PENDING_APPROVAL until the tenant's approval
--      activates it (ACTIVE, from the opening business date); a pack change or an operator's
--      initial binding of an existing tenant is a PENDING_APPROVAL row that a second person
--      approves, which ends the predecessor (ENDED) on the day before the successor starts. A
--      REJECTED or WITHDRAWN row is kept as evidence. The window is inclusive at both ends
--      (ex_organisation_regulatory_binding_in_force, ERD #512 decision E), so one binding is in
--      force on any date.
--   2. The permission section (from the marker to the end): the three permissions
--      regulatory_policy.view, regulatory_binding.request and regulatory_binding.approve (ids
--      014 to 016, ERD "Permissions: the 42000000-... block"), their view requirements, and their
--      grants to the administrator roles (V23's rule; ADR 0060 Q12 for the binding codes, which
--      only the platform super administrator holds).
--
-- BINDS NO TENANT (ADR 0060 Q6). The table is created empty. The bootstrap tenant FINAXIS-LOCAL
-- stays unbound until an operator binds it through the change service (the route is #513).
--
-- GRANTS. Part 1 grants SELECT and INSERT, after a REVOKE ALL (V42's default privileges would give
-- full DML). A column-level UPDATE on the nine lifecycle and decision columns only (status,
-- effective_from, effective_to, approved_by, decided_at, decision_reason, updated_at, updated_by,
-- row_version). The organisation, the pack, the requester and the request time are never rewritten,
-- and no row is deleted: a pack change is a successor or a withdraw-and-replace (ERD #512, D).
--
-- RE-RUNS. Part 1 is not re-runnable: its pre-condition refuses a second application, so it runs
-- once. Part 2 is idempotent (ON CONFLICT DO NOTHING) and asserts its pre- and post-conditions
-- in-file. Pre- and post-conditions for part 1 are asserted in-file too.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent). The exclusion constraint needs the gist
-- operator class gist_uuid_ops in schema extensions (btree_gist, V6).

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V65: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.organisation_regulatory_binding') IS NOT NULL THEN
        RAISE EXCEPTION 'V65: table organisation_regulatory_binding already exists';
    END IF;
    IF pg_catalog.to_regclass('public.regulatory_pack') IS NULL THEN
        RAISE EXCEPTION 'V65: regulatory_pack is missing; V59 creates it';
    END IF;
    IF NOT EXISTS (
        SELECT 1
        FROM pg_catalog.pg_opclass oc
        JOIN pg_catalog.pg_namespace ns ON ns.oid = oc.opcnamespace
        JOIN pg_catalog.pg_am am ON am.oid = oc.opcmethod
        WHERE ns.nspname = 'extensions' AND am.amname = 'gist' AND oc.opcname = 'gist_uuid_ops'
    ) THEN
        RAISE EXCEPTION 'V65: gist_uuid_ops is missing from schema extensions (btree_gist, V6). '
            'The operator step: CREATE EXTENSION btree_gist SCHEMA extensions;';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.permission
        WHERE id = '42000000-0000-0000-0000-000000000013'
          AND permission_code = 'authority_limit.approve'
    ) THEN
        RAISE EXCEPTION 'V65: expected V63 (#508) to have taken 42000000-...-013';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id IN ('42000000-0000-0000-0000-000000000014',
                     '42000000-0000-0000-0000-000000000015',
                     '42000000-0000-0000-0000-000000000016')
           OR permission_code IN ('regulatory_policy.view', 'regulatory_binding.request',
                                  'regulatory_binding.approve')
    ) THEN
        RAISE EXCEPTION 'V65: 42000000-...-014 to -016 or a regulatory_binding code is taken';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.permission WHERE permission_code = 'regulatory_pack.view'
    ) THEN
        RAISE EXCEPTION 'V65: regulatory_pack.view is missing; V59 seeds it';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000'
          AND system_role
    ) THEN
        RAISE EXCEPTION 'V65: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
END $$;

CREATE TABLE public.organisation_regulatory_binding (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    pack_id UUID NOT NULL,
    effective_from DATE,
    effective_to DATE,
    status TEXT NOT NULL,
    requested_by UUID NOT NULL,
    requested_at TIMESTAMPTZ NOT NULL,
    approved_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_organisation_regulatory_binding_guid UNIQUE (guid),
    CONSTRAINT uq_organisation_regulatory_binding_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_organisation_regulatory_binding_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_organisation_regulatory_binding_pack
        FOREIGN KEY (pack_id) REFERENCES public.regulatory_pack (id),
    CONSTRAINT chk_organisation_regulatory_binding_status CHECK (status IN (
        'PENDING_APPROVAL', 'ACTIVE', 'ENDED', 'REJECTED', 'WITHDRAWN')),
    CONSTRAINT chk_organisation_regulatory_binding_dated CHECK (
        status IN ('PENDING_APPROVAL', 'REJECTED', 'WITHDRAWN') OR effective_from IS NOT NULL),
    CONSTRAINT chk_organisation_regulatory_binding_window CHECK (
        effective_to IS NULL OR (effective_from IS NOT NULL AND effective_to >= effective_from)),
    CONSTRAINT chk_organisation_regulatory_binding_ended_closed CHECK (
        status <> 'ENDED' OR effective_to IS NOT NULL),
    CONSTRAINT chk_organisation_regulatory_binding_decision CHECK (
        ((status = 'PENDING_APPROVAL') = (decided_at IS NULL))
        AND ((status IN ('ACTIVE', 'ENDED', 'REJECTED')) = (approved_by IS NOT NULL))),
    CONSTRAINT chk_organisation_regulatory_binding_second_actor CHECK (
        approved_by IS NULL OR approved_by <> requested_by),
    CONSTRAINT chk_organisation_regulatory_binding_decision_reason CHECK (
        (status = 'REJECTED') = (decision_reason IS NOT NULL)
        AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
             AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_organisation_regulatory_binding_version CHECK (row_version >= 0),
    CONSTRAINT ex_organisation_regulatory_binding_in_force EXCLUDE USING gist (
        organisation_id extensions.gist_uuid_ops WITH =,
        daterange(effective_from, effective_to, '[]') WITH &&
    ) WHERE (status IN ('ACTIVE', 'ENDED'))
);

CREATE UNIQUE INDEX uq_organisation_regulatory_binding_pending
    ON public.organisation_regulatory_binding (organisation_id)
    WHERE status = 'PENDING_APPROVAL';
CREATE INDEX idx_organisation_regulatory_binding_in_force
    ON public.organisation_regulatory_binding (organisation_id, effective_from DESC)
    WHERE status IN ('ACTIVE', 'ENDED');

COMMENT ON TABLE public.organisation_regulatory_binding IS
    'A tenant''s binding to one regulatory pack, not to a version (ADR 0060 D4, W2). One binding '
    'is in force on any business date; a change is a future-dated successor that a second person '
    'approves, and the predecessor ends the day before it starts. Never deleted: a rejected or '
    'withdrawn binding stays as evidence.';
COMMENT ON COLUMN public.organisation_regulatory_binding.effective_from IS
    'First business date the binding holds. NULL while a tenant-draft binding is pending, and for '
    'one rejected or withdrawn with its draft (ERD #512).';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.organisation_regulatory_binding FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.organisation_regulatory_binding TO %I',
        app_role);
    EXECUTE format(
        'GRANT UPDATE (status, effective_from, effective_to, approved_by, decided_at, '
        || 'decision_reason, updated_at, updated_by, row_version) '
        || 'ON TABLE public.organisation_regulatory_binding TO %I',
        app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    privilege text;
    updatable text[];
    expected text[];
BEGIN
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.organisation_regulatory_binding',
        'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.organisation_regulatory_binding',
        'INSERT')
    THEN
        RAISE EXCEPTION 'V65 post-condition failed: % must hold SELECT, INSERT on '
            'organisation_regulatory_binding', app_role;
    END IF;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER'] LOOP
        IF pg_catalog.has_table_privilege(app_role, 'public.organisation_regulatory_binding',
            privilege)
        THEN
            RAISE EXCEPTION 'V65 post-condition failed: % holds table-level % on '
                'organisation_regulatory_binding', app_role, privilege;
        END IF;
    END LOOP;
    SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name) INTO updatable
    FROM information_schema.columns c
    WHERE c.table_schema = 'public' AND c.table_name = 'organisation_regulatory_binding'
      AND pg_catalog.has_column_privilege(app_role, 'public.organisation_regulatory_binding',
          c.column_name, 'UPDATE');
    SELECT pg_catalog.array_agg(col ORDER BY col) INTO expected
    FROM unnest(ARRAY['approved_by', 'decided_at', 'decision_reason', 'effective_from',
        'effective_to', 'row_version', 'status', 'updated_at', 'updated_by']) AS col;
    IF updatable IS DISTINCT FROM expected THEN
        RAISE EXCEPTION 'V65 post-condition failed: % may update % on '
            'organisation_regulatory_binding', app_role, updatable;
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permissions (ERD "Permissions: the 42000000-... block", ids 014 to 016; ADR 0060 W2, Q5)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('42000000-0000-0000-0000-000000000014', 'regulatory_policy.view',
     'View the regulatory policy', 'regulatory',
     'Read the tenant''s regulatory profile: its bound pack and the parameters in force '
     || '(ADR 0060 W3, W7).',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('42000000-0000-0000-0000-000000000015', 'regulatory_binding.request',
     'Request a regulatory binding', 'regulatory',
     'Request a tenant''s binding to a regulatory pack, or a future-dated change of it '
     || '(ADR 0060 W2, Q5, Q6).',
     'HIGH', 'ACTIVE', 'MUTATION', 'PLATFORM', NOW(), NOW()),
    ('42000000-0000-0000-0000-000000000016', 'regulatory_binding.approve',
     'Approve a regulatory binding', 'regulatory',
     'Approve or reject a binding request another platform person made (ADR 0060 W2, Q5).',
     'HIGH', 'ACTIVE', 'MUTATION', 'PLATFORM', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'regulatory_pack.view'
WHERE mutation.permission_code IN ('regulatory_binding.request', 'regulatory_binding.approve')
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23): all three codes.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code IN ('regulatory_policy.view', 'regulatory_binding.request',
    'regulatory_binding.approve')
ON CONFLICT DO NOTHING;

-- Every seeded tenant administrator and the bootstrap local-admin hold the tenant's view of the
-- profile and no more: a binding is a platform act (its codes are PLATFORM scope), so no tenant
-- role receives a binding code (V23's rule, ADR 0060 Q12).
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
  AND p.permission_code = 'regulatory_policy.view'
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    seeded BIGINT;
    paired BIGINT;
    binding_requirements BIGINT;
    held BIGINT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded FROM public.permission
    WHERE (id = '42000000-0000-0000-0000-000000000014'
           AND permission_code = 'regulatory_policy.view' AND kind = 'VIEW'
           AND grant_scope = 'TENANT' AND risk_level = 'LOW' AND module_code = 'regulatory'
           AND status = 'ACTIVE')
       OR (id = '42000000-0000-0000-0000-000000000015'
           AND permission_code = 'regulatory_binding.request' AND kind = 'MUTATION'
           AND grant_scope = 'PLATFORM' AND risk_level = 'HIGH' AND module_code = 'regulatory'
           AND status = 'ACTIVE')
       OR (id = '42000000-0000-0000-0000-000000000016'
           AND permission_code = 'regulatory_binding.approve' AND kind = 'MUTATION'
           AND grant_scope = 'PLATFORM' AND risk_level = 'HIGH' AND module_code = 'regulatory'
           AND status = 'ACTIVE');
    IF seeded <> 3 THEN
        RAISE EXCEPTION 'V65 post-condition failed: the three regulatory binding permissions are '
            'not seeded as planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE v.permission_code = 'regulatory_pack.view'
      AND m.permission_code IN ('regulatory_binding.request', 'regulatory_binding.approve');
    SELECT COUNT(*) INTO binding_requirements
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    WHERE m.permission_code LIKE 'regulatory\_binding%';
    IF paired <> 2 OR binding_requirements <> 2 THEN
        RAISE EXCEPTION 'V65 post-condition failed: expected exactly two view requirements for the '
            'binding mutations, both to regulatory_pack.view (paired %, binding requirements %)',
            paired, binding_requirements;
    END IF;

    SELECT COUNT(*) INTO held FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN ('regulatory_policy.view', 'regulatory_binding.request',
        'regulatory_binding.approve')
      AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    IF held <> 3 THEN
        RAISE EXCEPTION 'V65 post-condition failed: PLATFORM_SUPER_ADMIN holds % of 3 regulatory '
            'binding codes', held;
    END IF;

    SELECT COUNT(*) INTO missing
    FROM public.role r
    WHERE r.system_role
      AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
      AND (r.role_code = 'TENANT_ADMIN'
           OR (r.role_code = 'local-admin'
               AND r.organisation_id = '22222222-2222-2222-2222-222222222222'))
      AND NOT EXISTS (
          SELECT 1 FROM public.role_permission rp
          JOIN public.permission p ON p.id = rp.permission_id
          WHERE rp.role_id = r.id AND p.permission_code = 'regulatory_policy.view'
      );
    IF missing > 0 THEN
        RAISE EXCEPTION 'V65 post-condition failed: % tenant administrator role(s) lack '
            'regulatory_policy.view', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN ('regulatory_policy.view', 'regulatory_binding.request',
        'regulatory_binding.approve')
      AND r.id <> '50000000-0000-0000-0000-000000000001'
      AND NOT (r.system_role
               AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222'))
               AND p.permission_code = 'regulatory_policy.view');
    IF widened > 0 THEN
        RAISE EXCEPTION 'V65 post-condition failed: % grant(s) of a regulatory binding code sit '
            'outside the administrator roles', widened;
    END IF;
END $$;
