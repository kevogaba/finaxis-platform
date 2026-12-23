-- Issue #523 (ADR 0061 D8, B8): a tenant starts from its pack's chart of accounts in one
-- approval. A chart template is global reference data keyed to a regulatory pack; one person
-- requests its adoption and another approves it, and the approval creates, classifies, submits
-- and approves every account in one transaction. Design authority:
-- docs/database/accounting-erd.md ("chart_template", "chart_template_adoption"). If this file and
-- that disagree, correct this file forward rather than diverging.
--
-- WHAT IT ADDS.
--   * chart_template and chart_template_account: global, no organisation_id, written by
--     migrations only (none is seeded here; #525 seeds them).
--   * chart_template_adoption: a tenant's request, decided by a second person; at most one open
--     (pending or approved) per tenant. submitted_by and submitted_at are set on insert.
--   * chart_template_adoption_transition_log: the log the transition executor writes.
--   * chart_template.adopt and chart_template.approve.
--
-- GRANTS (V42's rule). After a REVOKE ALL: the two template tables SELECT; the adoption SELECT,
-- INSERT and UPDATE of its decision columns only; the log SELECT, INSERT. No DELETE anywhere.
-- NarrowedTablePrivileges agrees.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout; CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent). Pre- and post-conditions asserted in-file.
-- Not idempotent, except the permission section (ON CONFLICT DO NOTHING).

SET LOCAL lock_timeout = '5s';

-- ---------------------------------------------------------------------------------------------
-- 1. Pre-conditions.
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V73: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.reporting_line') IS NULL
        OR pg_catalog.to_regclass('public.gl_account_classification') IS NULL THEN
        RAISE EXCEPTION 'V73: the reporting lines of V72 are missing';
    END IF;
    IF pg_catalog.to_regclass('public.chart_template') IS NOT NULL
        OR pg_catalog.to_regclass('public.chart_template_account') IS NOT NULL
        OR pg_catalog.to_regclass('public.chart_template_adoption') IS NOT NULL
        OR pg_catalog.to_regclass('public.chart_template_adoption_transition_log') IS NOT NULL
    THEN
        RAISE EXCEPTION 'V73: a chart-template table already exists';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id IN ('41000000-0000-0000-0000-000000000046',
                     '41000000-0000-0000-0000-000000000047')
           OR permission_code IN ('chart_template.adopt', 'chart_template.approve')
    ) THEN
        RAISE EXCEPTION 'V73: a chart_template permission or identifier is already taken';
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 2. Tables, grants and comments.
-- ---------------------------------------------------------------------------------------------

CREATE TABLE public.chart_template (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    pack_id UUID NOT NULL REFERENCES public.regulatory_pack (id),
    code TEXT NOT NULL,
    version_number INTEGER NOT NULL,
    name TEXT NOT NULL,
    status TEXT NOT NULL,
    effective_from DATE NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_chart_template_guid UNIQUE (guid),
    CONSTRAINT uq_chart_template_version UNIQUE (pack_id, code, version_number),
    CONSTRAINT chk_chart_template_code CHECK (code ~ '^[A-Z0-9][A-Z0-9_.-]{0,63}$'),
    CONSTRAINT chk_chart_template_version_number CHECK (version_number > 0),
    CONSTRAINT chk_chart_template_name CHECK (
        char_length(name) BETWEEN 1 AND 200 AND name ~ '[^[:space:]]'),
    CONSTRAINT chk_chart_template_status CHECK (status IN ('ACTIVE', 'RETIRED')),
    CONSTRAINT chk_chart_template_row_version CHECK (row_version >= 0)
);
CREATE UNIQUE INDEX uq_chart_template_active
    ON public.chart_template (pack_id, code) WHERE status = 'ACTIVE';

CREATE TABLE public.chart_template_account (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    chart_template_id UUID NOT NULL REFERENCES public.chart_template (id),
    account_code TEXT NOT NULL,
    parent_code TEXT,
    account_class TEXT NOT NULL,
    account_usage TEXT NOT NULL,
    is_contra_account BOOLEAN NOT NULL,
    manual_posting_allowed BOOLEAN NOT NULL,
    is_monetary BOOLEAN NOT NULL,
    control_subledger_kind TEXT,
    designation TEXT,
    balance_watch TEXT,
    names JSONB NOT NULL,
    classifications JSONB NOT NULL DEFAULT '{}'::JSONB,
    sort_order INTEGER NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_chart_template_account_guid UNIQUE (guid),
    CONSTRAINT uq_chart_template_account_code UNIQUE (chart_template_id, account_code),
    CONSTRAINT fk_chart_template_account_parent
        FOREIGN KEY (chart_template_id, parent_code)
        REFERENCES public.chart_template_account (chart_template_id, account_code),
    CONSTRAINT chk_chart_template_account_parent CHECK (parent_code <> account_code),
    CONSTRAINT chk_chart_template_account_code CHECK (account_code ~ '^[A-Za-z0-9._-]{1,32}$'),
    CONSTRAINT chk_chart_template_account_class CHECK (
        account_class IN ('ASSET', 'LIABILITY', 'EQUITY', 'INCOME', 'EXPENSE')),
    CONSTRAINT chk_chart_template_account_usage CHECK (account_usage IN ('HEADER', 'POSTABLE')),
    CONSTRAINT chk_chart_template_account_watch CHECK (
        balance_watch IS NULL OR balance_watch IN ('SUSPENSE', 'CLEARING')),
    CONSTRAINT chk_chart_template_account_names CHECK (
        jsonb_typeof(names) = 'object' AND names <> '{}'::JSONB),
    CONSTRAINT chk_chart_template_account_classifications CHECK (
        jsonb_typeof(classifications) = 'object'),
    CONSTRAINT chk_chart_template_account_row_version CHECK (row_version >= 0)
);

CREATE TABLE public.chart_template_adoption (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL REFERENCES public.organisation (id),
    chart_template_id UUID NOT NULL REFERENCES public.chart_template (id),
    language_code TEXT NOT NULL,
    account_count INTEGER,
    status TEXT NOT NULL,
    status_reason TEXT,
    submitted_by UUID NOT NULL,
    submitted_at TIMESTAMPTZ NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_chart_template_adoption_guid UNIQUE (guid),
    CONSTRAINT uq_chart_template_adoption_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT chk_chart_template_adoption_language CHECK (language_code ~ '^[a-z]{2}$'),
    CONSTRAINT chk_chart_template_adoption_status CHECK (
        status IN ('PENDING_APPROVAL', 'APPROVED', 'REJECTED', 'WITHDRAWN')),
    CONSTRAINT chk_chart_template_adoption_count CHECK (
        (status = 'APPROVED') = (account_count IS NOT NULL)
        AND (account_count IS NULL OR account_count BETWEEN 1 AND 500)),
    CONSTRAINT chk_chart_template_adoption_decision CHECK (
        (decided_by IS NULL) = (decided_at IS NULL)
        AND (status = 'PENDING_APPROVAL') = (decided_by IS NULL)),
    CONSTRAINT chk_chart_template_adoption_second_actor CHECK (
        status NOT IN ('APPROVED', 'REJECTED')
        OR (decided_by <> created_by AND decided_by <> submitted_by)),
    CONSTRAINT chk_chart_template_adoption_withdrawal CHECK (
        status <> 'WITHDRAWN' OR decided_by = created_by),
    CONSTRAINT chk_chart_template_adoption_reason CHECK (
        (status <> 'REJECTED' OR status_reason IS NOT NULL)
        AND (status_reason IS NULL
             OR (char_length(status_reason) BETWEEN 1 AND 500
                 AND status_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_chart_template_adoption_row_version CHECK (row_version >= 0)
);
CREATE UNIQUE INDEX uq_chart_template_adoption_open
    ON public.chart_template_adoption (organisation_id)
    WHERE status IN ('PENDING_APPROVAL', 'APPROVED');
CREATE INDEX idx_chart_template_adoption_organisation_created
    ON public.chart_template_adoption (organisation_id, created_at DESC, id DESC);

CREATE TABLE public.chart_template_adoption_transition_log (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    entity_id UUID NOT NULL,
    transition_name TEXT NOT NULL,
    status_from TEXT NOT NULL,
    status_to TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    metadata_jsonb JSONB NOT NULL DEFAULT '{}'::JSONB,
    reason TEXT,
    CONSTRAINT uq_chart_template_adoption_log_guid UNIQUE (guid),
    CONSTRAINT fk_chart_template_adoption_log_adoption
        FOREIGN KEY (organisation_id, entity_id)
        REFERENCES public.chart_template_adoption (organisation_id, id),
    CONSTRAINT chk_chart_template_adoption_log_version CHECK (row_version >= 0)
);
CREATE INDEX idx_chart_template_adoption_log_entity
    ON public.chart_template_adoption_transition_log (organisation_id, entity_id, created_at DESC);

COMMENT ON TABLE public.chart_template IS
    'A chart of accounts a pack offers a new tenant (ADR 0061 D8): global reference data keyed to '
    'the pack, with effective dates. Written by migrations only. Issue #523.';
COMMENT ON TABLE public.chart_template_account IS
    'One account of a template; parent_code names the parent within the same template.';
COMMENT ON COLUMN public.chart_template_account.names IS
    'An object of one account name per language code.';
COMMENT ON COLUMN public.chart_template_account.classifications IS
    'An object of scheme to statement code to line code, e.g. {"RETURN_LINE":{"FORM_A":"1.2"}}.';
COMMENT ON TABLE public.chart_template_adoption IS
    'A tenant''s request to adopt a template, decided by a second person (ADR 0061 B8). At most '
    'one open (pending or approved) per tenant. submitted_by and submitted_at are set on insert.';
COMMENT ON TABLE public.chart_template_adoption_transition_log IS
    'Append-only history of an adoption''s transitions, written by the common transition '
    'executor.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.chart_template FROM %I', app_role);
    EXECUTE format('GRANT SELECT ON TABLE public.chart_template TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.chart_template_account FROM %I', app_role);
    EXECUTE format('GRANT SELECT ON TABLE public.chart_template_account TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.chart_template_adoption FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.chart_template_adoption TO %I',
        app_role);
    EXECUTE format('GRANT UPDATE (status, status_reason, decided_by, decided_at, account_count, '
        'updated_at, updated_by, row_version) ON TABLE public.chart_template_adoption TO %I',
        app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.chart_template_adoption_transition_log FROM %I',
        app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE '
        'public.chart_template_adoption_transition_log TO %I', app_role);
END $$;

-- ---------------------------------------------------------------------------------------------
-- 3. Permissions: kind, grant scope and the view requirements in the same file (ADR 0030).
-- ---------------------------------------------------------------------------------------------

INSERT INTO public.permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('41000000-0000-0000-0000-000000000046', 'chart_template.adopt',
     'Request a chart template', 'accounting',
     'Request or withdraw the adoption of the pack''s chart of accounts.',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('41000000-0000-0000-0000-000000000047', 'chart_template.approve',
     'Approve a chart template', 'accounting',
     'Approve or reject another person''s adoption; the approval creates and approves every '
     || 'account of the template.',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT (permission_code) DO NOTHING;

INSERT INTO public.permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM public.permission mutation
JOIN public.permission required_view ON required_view.permission_code = 'gl_account.view'
WHERE mutation.permission_code IN ('chart_template.adopt', 'chart_template.approve')
ON CONFLICT ON CONSTRAINT uq_permission_view_requirement DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue.
INSERT INTO public.role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM public.permission p
WHERE p.permission_code LIKE 'chart\_template.%'
ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

-- Every seeded tenant administrator and the bootstrap local-admin hold both (V23's rule).
INSERT INTO public.role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT r.organisation_id, r.id, p.id, NOW(), NOW(), NOW()
FROM public.role r
CROSS JOIN public.permission p
WHERE r.system_role
  AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
  AND (
      r.role_code = 'TENANT_ADMIN'
      OR (r.role_code = 'local-admin'
          AND r.organisation_id = '22222222-2222-2222-2222-222222222222')
  )
  AND p.permission_code LIKE 'chart\_template.%'
ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

-- The seeded maker requests; the seeded checker approves (V53's pattern).
INSERT INTO public.role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT r.organisation_id, r.id, p.id, NOW(), NOW(), NOW()
FROM public.role r
JOIN public.permission p ON (
    (r.role_code = 'ACCOUNTING_OPERATOR' AND p.permission_code = 'chart_template.adopt')
    OR (r.role_code = 'ACCOUNTING_APPROVER' AND p.permission_code = 'chart_template.approve')
)
WHERE r.system_role
  AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- 4. Post-conditions.
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    template_table text;
    col text;
    paired BIGINT;
    missing BIGINT;
BEGIN
    FOREACH template_table IN ARRAY ARRAY['chart_template', 'chart_template_account'] LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || template_table, 'SELECT')
            OR pg_catalog.has_table_privilege(app_role, 'public.' || template_table, 'INSERT')
            OR pg_catalog.has_table_privilege(app_role, 'public.' || template_table, 'UPDATE')
            OR pg_catalog.has_table_privilege(app_role, 'public.' || template_table, 'DELETE')
        THEN
            RAISE EXCEPTION 'V73 post-condition failed: % must only read %',
                app_role, template_table;
        END IF;
    END LOOP;
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.chart_template_adoption', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(
            app_role, 'public.chart_template_adoption', 'INSERT')
        OR pg_catalog.has_table_privilege(app_role, 'public.chart_template_adoption', 'UPDATE')
        OR pg_catalog.has_table_privilege(app_role, 'public.chart_template_adoption', 'DELETE')
    THEN
        RAISE EXCEPTION 'V73 post-condition failed: wrong grants of % on chart_template_adoption',
            app_role;
    END IF;
    FOREACH col IN ARRAY ARRAY['status', 'status_reason', 'decided_by', 'decided_at',
            'account_count', 'updated_at', 'updated_by', 'row_version'] LOOP
        IF NOT pg_catalog.has_column_privilege(app_role, 'public.chart_template_adoption', col,
                'UPDATE') THEN
            RAISE EXCEPTION 'V73 post-condition failed: % may not update chart_template_adoption.%',
                app_role, col;
        END IF;
    END LOOP;
    FOREACH col IN ARRAY ARRAY['organisation_id', 'chart_template_id', 'created_by',
            'submitted_by', 'language_code'] LOOP
        IF pg_catalog.has_column_privilege(app_role, 'public.chart_template_adoption', col,
                'UPDATE') THEN
            RAISE EXCEPTION 'V73 post-condition failed: % may update chart_template_adoption.%',
                app_role, col;
        END IF;
    END LOOP;
    IF NOT pg_catalog.has_table_privilege(
            app_role, 'public.chart_template_adoption_transition_log', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(
            app_role, 'public.chart_template_adoption_transition_log', 'INSERT')
        OR pg_catalog.has_any_column_privilege(
            app_role, 'public.chart_template_adoption_transition_log', 'UPDATE')
        OR pg_catalog.has_table_privilege(
            app_role, 'public.chart_template_adoption_transition_log', 'DELETE')
    THEN
        RAISE EXCEPTION 'V73 post-condition failed: wrong grants of % on the adoption log',
            app_role;
    END IF;

    SELECT count(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    WHERE m.permission_code IN ('chart_template.adopt', 'chart_template.approve');
    IF paired <> 2 THEN
        RAISE EXCEPTION 'V73 post-condition failed: expected 2 view requirements, found %', paired;
    END IF;

    SELECT 2 - count(*) INTO missing
    FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE rp.role_id = '50000000-0000-0000-0000-000000000001'
      AND p.permission_code IN ('chart_template.adopt', 'chart_template.approve');
    IF missing <> 0 THEN
        RAISE EXCEPTION 'V73 post-condition failed: PLATFORM_SUPER_ADMIN lacks % code(s)', missing;
    END IF;

    SELECT count(*) INTO missing
    FROM public.role r
    CROSS JOIN public.permission p
    WHERE r.system_role
      AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
      AND (
          r.role_code = 'TENANT_ADMIN'
          OR (r.role_code = 'local-admin'
              AND r.organisation_id = '22222222-2222-2222-2222-222222222222')
      )
      AND p.permission_code IN ('chart_template.adopt', 'chart_template.approve')
      AND NOT EXISTS (
          SELECT 1 FROM public.role_permission rp
          WHERE rp.role_id = r.id AND rp.permission_id = p.id
      );
    IF missing > 0 THEN
        RAISE EXCEPTION 'V73 post-condition failed: % administrator grant(s) are missing', missing;
    END IF;
END $$;
