-- ADR 0065: turning a per-tenant maker-checker switch off needs a second person.
--
-- WHAT IT ADDS.
--   1. maker_checker_switch_request: a request to turn one switch off, PENDING until another
--      holder approves or rejects it, or its requester withdraws it. An approval stores the
--      setting's literal false; the settings routes refuse to.
--   2. The permission section (from the marker to the end): maker_checker_switch.disable
--      (40000000-...-072, the next free id of the foundation block), MUTATION, TENANT, HIGH,
--      requiring settings.view, held by the administrators (V23's rule).
--
-- GRANTS. After a REVOKE ALL: SELECT, INSERT and a column-level UPDATE of the decision columns,
-- so who asked, for which switch and why cannot be rewritten. No DELETE.
--
-- No switch is declared here: each flow declares its own in code (MakerCheckerSwitch). No data,
-- no trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent). Part 2 is idempotent and its test re-runs it.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V92: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.maker_checker_switch_request') IS NOT NULL THEN
        RAISE EXCEPTION 'V92: table maker_checker_switch_request already exists';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id = '40000000-0000-0000-0000-000000000072'
           OR permission_code = 'maker_checker_switch.disable'
    ) THEN
        RAISE EXCEPTION 'V92: maker_checker_switch.disable or its id is already taken';
    END IF;
END $$;

CREATE TABLE public.maker_checker_switch_request (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL REFERENCES public.organisation (id),
    setting_key TEXT NOT NULL,
    status TEXT NOT NULL,
    request_reason TEXT NOT NULL,
    requested_by UUID NOT NULL,
    requested_at TIMESTAMPTZ NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_maker_checker_switch_request_guid UNIQUE (guid),
    CONSTRAINT uq_maker_checker_switch_request_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT chk_maker_checker_switch_request_key
        CHECK (setting_key ~ '^require_maker_checker_for_[a-z0-9_]{1,60}$'),
    CONSTRAINT chk_maker_checker_switch_request_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN')),
    CONSTRAINT chk_maker_checker_switch_request_decision
        CHECK ((status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL)
            OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    CONSTRAINT chk_maker_checker_switch_request_second_actor
        CHECK (status NOT IN ('APPROVED', 'REJECTED') OR decided_by <> requested_by),
    CONSTRAINT chk_maker_checker_switch_request_withdrawn_by_requester
        CHECK (status <> 'WITHDRAWN' OR decided_by = requested_by),
    CONSTRAINT chk_maker_checker_switch_request_reason
        CHECK (char_length(request_reason) BETWEEN 1 AND 500
            AND request_reason ~ '[^[:space:]]'),
    CONSTRAINT chk_maker_checker_switch_request_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_maker_checker_switch_request_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_maker_checker_switch_request_pending
    ON public.maker_checker_switch_request (organisation_id, setting_key)
    WHERE status = 'PENDING';

CREATE INDEX idx_maker_checker_switch_request_time
    ON public.maker_checker_switch_request (organisation_id, requested_at DESC, id DESC);

COMMENT ON TABLE public.maker_checker_switch_request IS
    'A request to turn one maker-checker switch off, decided by a person other than its requester '
    '(withdrawn only by the requester). At most one is PENDING per switch. ADR 0065.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.maker_checker_switch_request FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.maker_checker_switch_request TO %I',
        app_role);
    EXECUTE format('GRANT UPDATE (status, decided_by, decided_at, decision_reason, updated_at, '
        'updated_by, row_version) ON TABLE public.maker_checker_switch_request TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    updatable text[];
BEGIN
    SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name::text) INTO updatable
    FROM information_schema.columns c
    WHERE c.table_schema = 'public' AND c.table_name = 'maker_checker_switch_request'
      AND pg_catalog.has_column_privilege(app_role, 'public.maker_checker_switch_request',
          c.column_name::text, 'UPDATE');
    IF updatable IS DISTINCT FROM ARRAY['decided_at', 'decided_by', 'decision_reason',
            'row_version', 'status', 'updated_at', 'updated_by']
        OR pg_catalog.has_table_privilege(app_role, 'public.maker_checker_switch_request',
            'DELETE')
        OR pg_catalog.has_table_privilege(app_role, 'public.maker_checker_switch_request',
            'TRUNCATE') THEN
        RAISE EXCEPTION 'V92 post-condition failed: % holds % on maker_checker_switch_request',
            app_role, updatable;
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permission
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('40000000-0000-0000-0000-000000000072', 'maker_checker_switch.disable',
     'Turn maker-checker off', 'lifecycle',
     'Ask for, and as the second person approve or reject, turning a maker-checker switch off '
     '(ADR 0065).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'settings.view'
WHERE mutation.permission_code = 'maker_checker_switch.disable'
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23).
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code = 'maker_checker_switch.disable'
ON CONFLICT DO NOTHING;

-- Every seeded tenant administrator and the bootstrap local-admin (V23's rule); no other bundle.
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
  AND p.permission_code = 'maker_checker_switch.disable'
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    missing BIGINT;
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM public.permission m
        JOIN public.permission_view_requirement r ON r.permission_id = m.id
        JOIN public.permission v ON v.id = r.required_view_permission_id
        WHERE m.id = '40000000-0000-0000-0000-000000000072'
          AND m.permission_code = 'maker_checker_switch.disable' AND m.status = 'ACTIVE'
          AND m.kind = 'MUTATION' AND m.grant_scope = 'TENANT'
          AND v.permission_code = 'settings.view'
    ) THEN
        RAISE EXCEPTION 'V92 post-condition failed: maker_checker_switch.disable is not seeded '
            'as planned';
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
          WHERE rp.role_id = r.id
            AND rp.permission_id = '40000000-0000-0000-0000-000000000072');
    IF missing > 0 THEN
        RAISE EXCEPTION 'V92 post-condition failed: % administrator role(s) lack the code',
            missing;
    END IF;
END $$;
