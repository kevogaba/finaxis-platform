-- Issue #518, ADR 0061 (D2, W1, A6, B3): account roles and mapping sets.
-- Design authority: docs/adr/0061-core-accounting-completion.md and docs/database/accounting-erd.md
-- ("E1 (ADR 0061)"). If this file and those disagree, correct this file forward rather than
-- diverging.
--
-- WHAT IT ADDS.
--   * gl_account_mapping_set: a named, versioned-by-replacement set of account roles, one per
--     tenant and code, proposed by one person and approved by another (the shape of V56's
--     threshold and V53's rates). An approved set is immutable; a retired set resolves nothing new.
--   * gl_account_mapping: one row per (set, role) naming the GL account that role resolves to.
--     Rows are replaced only while the set is a DRAFT, so an approved set's mapping is fixed.
--   * gl_account_mapping_set_transition_log: the FSM log the shared executor writes.
--   * posting_rule_leg.account_role: a leg may name an account ROLE instead of a fixed account. A
--     ROLE leg carries no gl_account_id; a FIXED_ACCOUNT leg carries no role. A rounding leg is
--     always FIXED (the tenant's FX_ROUNDING account).
--   * posting_request.gl_account_mapping_set_id: the set a posting resolved its roles through, a
--     foreign key to a set of the same tenant. Null for a posting with no role leg.
--   * three permissions (41000000-...-038, ...-039, ...-040): account_mapping.view,
--     account_mapping.propose and account_mapping.approve.
--
-- WHAT IT ENFORCES (the database's copy of what the services apply first).
--   * A set's code is unique among its live (not CANCELLED) sets of one tenant.
--   * A role is mapped once per set; the role is a pattern, never a closed list, so a product
--     epic adds a role without a migration (the closed set is AccountRole, in the application).
--   * A submission, a decision and a retirement are each recorded whole, and the approver is
--     never the creator or the submitter. (The service also refuses the approver as retirer.)
--   * A ROLE leg names a role and no account; a FIXED_ACCOUNT leg names an account and no role;
--     a rounding leg is never a ROLE leg.
--
-- GRANTS (V42's rule for a new table). The set: SELECT, INSERT and UPDATE on its name,
-- description and lifecycle columns only, so who created a set and what it was for cannot be
-- rewritten. The log: SELECT, INSERT. The mapping: SELECT, INSERT and DELETE (a draft's rows are
-- replaced, never updated).
-- NarrowedTablePrivileges carries the same column set.
--
-- PERMISSIONS. account_mapping.view (VIEW, LOW), account_mapping.propose (MUTATION, MEDIUM) and
-- account_mapping.approve (MUTATION, HIGH), TENANT scope, module accounting; both mutations
-- require account_mapping.view and gl_account.view. V23's rule: every seeded tenant administrator
-- and PLATFORM_SUPER_ADMIN hold all three. ACCOUNTING_OPERATOR proposes and views;
-- ACCOUNTING_APPROVER approves and views. No other seeded role holds one.
--
-- No trigger (ADR 0024 does not apply), no data. One transaction under a 5 s lock timeout.
-- CREATE TABLE without IF NOT EXISTS on purpose (V43 and V47's precedent). The permission inserts
-- are ON CONFLICT DO NOTHING. Pre- and post-conditions are asserted in-file. Not idempotent.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V69: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.gl_account_mapping_set') IS NOT NULL
        OR pg_catalog.to_regclass('public.gl_account_mapping_set_transition_log') IS NOT NULL
        OR pg_catalog.to_regclass('public.gl_account_mapping') IS NOT NULL
    THEN
        RAISE EXCEPTION 'V69: an account-mapping table already exists; it was not created by this '
            'migration';
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_attribute
        WHERE attrelid = 'public.posting_rule_leg'::regclass AND attname = 'account_role'
          AND NOT attisdropped
    ) THEN
        RAISE EXCEPTION 'V69: posting_rule_leg.account_role already exists';
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_attribute
        WHERE attrelid = 'public.posting_request'::regclass
          AND attname = 'gl_account_mapping_set_id' AND NOT attisdropped
    ) THEN
        RAISE EXCEPTION 'V69: posting_request.gl_account_mapping_set_id already exists';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V69: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
    IF EXISTS (
        SELECT 1 FROM permission
        WHERE id BETWEEN '41000000-0000-0000-0000-000000000038'
                     AND '41000000-0000-0000-0000-000000000040'
          AND permission_code NOT IN ('account_mapping.view', 'account_mapping.propose',
              'account_mapping.approve')
    ) THEN
        RAISE EXCEPTION 'V69: an accounting identifier 41000000-...-038 to -040 is taken by '
            'another code';
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The mapping set
-- ---------------------------------------------------------------------------------------------

CREATE TABLE public.gl_account_mapping_set (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL REFERENCES public.organisation (id),
    code TEXT NOT NULL,
    name TEXT NOT NULL,
    description TEXT,
    status TEXT NOT NULL,
    status_reason TEXT,
    submitted_by UUID,
    submitted_at TIMESTAMPTZ,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    retired_by UUID,
    retired_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_gl_account_mapping_set_guid UNIQUE (guid),
    CONSTRAINT uq_gl_account_mapping_set_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT chk_gl_account_mapping_set_code
        CHECK (code ~ '^[A-Z0-9][A-Z0-9_.-]{0,63}$'),
    CONSTRAINT chk_gl_account_mapping_set_name
        CHECK (char_length(name) BETWEEN 1 AND 200 AND name ~ '[^[:space:]]'),
    CONSTRAINT chk_gl_account_mapping_set_description
        CHECK (description IS NULL OR char_length(description) <= 1000),
    CONSTRAINT chk_gl_account_mapping_set_status
        CHECK (status IN ('DRAFT', 'PENDING_APPROVAL', 'APPROVED', 'RETIRED', 'CANCELLED')),
    CONSTRAINT chk_gl_account_mapping_set_submission CHECK (
        (submitted_by IS NULL) = (submitted_at IS NULL)
        AND (status IN ('PENDING_APPROVAL', 'APPROVED', 'RETIRED')) = (submitted_by IS NOT NULL)),
    CONSTRAINT chk_gl_account_mapping_set_decision CHECK (
        (decided_by IS NULL) = (decided_at IS NULL)
        AND (status IN ('APPROVED', 'RETIRED')) = (decided_by IS NOT NULL)),
    CONSTRAINT chk_gl_account_mapping_set_second_actor CHECK (
        decided_by IS NULL OR (decided_by <> created_by AND decided_by <> submitted_by)),
    CONSTRAINT chk_gl_account_mapping_set_retirement CHECK (
        (retired_by IS NULL) = (retired_at IS NULL)
        AND (status = 'RETIRED') = (retired_by IS NOT NULL)),
    CONSTRAINT chk_gl_account_mapping_set_reason CHECK (
        status_reason IS NULL OR (char_length(status_reason) BETWEEN 1 AND 500
            AND status_reason ~ '[^[:space:]]')),
    CONSTRAINT chk_gl_account_mapping_set_version CHECK (row_version >= 0)
);

-- A CANCELLED set frees its code, as a cancelled GL account frees its code (V45).
CREATE UNIQUE INDEX uq_gl_account_mapping_set_code
    ON public.gl_account_mapping_set (organisation_id, code) WHERE status <> 'CANCELLED';

-- ---------------------------------------------------------------------------------------------
-- The mapping rows: one account per role of a set
-- ---------------------------------------------------------------------------------------------

CREATE TABLE public.gl_account_mapping (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL REFERENCES public.organisation (id),
    mapping_set_id UUID NOT NULL,
    account_role TEXT NOT NULL,
    gl_account_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID NOT NULL,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_gl_account_mapping_guid UNIQUE (guid),
    CONSTRAINT uq_gl_account_mapping_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_gl_account_mapping_set_role UNIQUE (mapping_set_id, account_role),
    CONSTRAINT fk_gl_account_mapping_set FOREIGN KEY (organisation_id, mapping_set_id)
        REFERENCES public.gl_account_mapping_set (organisation_id, id),
    CONSTRAINT fk_gl_account_mapping_account FOREIGN KEY (organisation_id, gl_account_id)
        REFERENCES public.gl_account (organisation_id, id),
    CONSTRAINT chk_gl_account_mapping_role CHECK (account_role ~ '^[A-Z][A-Z0-9_]{1,63}$'),
    CONSTRAINT chk_gl_account_mapping_version CHECK (row_version >= 0)
);

CREATE INDEX idx_gl_account_mapping_set
    ON public.gl_account_mapping (organisation_id, mapping_set_id);
CREATE INDEX idx_gl_account_mapping_account
    ON public.gl_account_mapping (organisation_id, gl_account_id);

-- ---------------------------------------------------------------------------------------------
-- Transition log
-- ---------------------------------------------------------------------------------------------

CREATE TABLE public.gl_account_mapping_set_transition_log (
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
    CONSTRAINT uq_gl_account_mapping_set_transition_log_guid UNIQUE (guid),
    CONSTRAINT fk_gl_account_mapping_set_transition_log_set
        FOREIGN KEY (organisation_id, entity_id)
        REFERENCES public.gl_account_mapping_set (organisation_id, id),
    CONSTRAINT chk_gl_account_mapping_set_transition_log_version CHECK (row_version >= 0)
);

CREATE INDEX idx_gl_account_mapping_set_log_entity
    ON public.gl_account_mapping_set_transition_log (organisation_id, entity_id, created_at DESC);

-- ---------------------------------------------------------------------------------------------
-- A posting-rule leg may name a role; a posting names the set it resolved through
-- ---------------------------------------------------------------------------------------------

ALTER TABLE public.posting_rule_leg
    ADD COLUMN account_role TEXT,
    ALTER COLUMN gl_account_id DROP NOT NULL,
    DROP CONSTRAINT chk_posting_rule_leg_resolution,
    ADD CONSTRAINT chk_posting_rule_leg_resolution CHECK (
        (account_resolution = 'FIXED_ACCOUNT' AND gl_account_id IS NOT NULL
            AND account_role IS NULL)
        OR (account_resolution = 'ROLE' AND gl_account_id IS NULL
            AND account_role IS NOT NULL AND NOT is_rounding)),
    ADD CONSTRAINT chk_posting_rule_leg_role CHECK (
        account_role IS NULL OR account_role ~ '^[A-Z][A-Z0-9_]{1,63}$');

ALTER TABLE public.posting_request
    ADD COLUMN gl_account_mapping_set_id UUID,
    ADD CONSTRAINT fk_posting_request_mapping_set
        FOREIGN KEY (organisation_id, gl_account_mapping_set_id)
        REFERENCES public.gl_account_mapping_set (organisation_id, id) NOT VALID;
ALTER TABLE public.posting_request VALIDATE CONSTRAINT fk_posting_request_mapping_set;

CREATE INDEX idx_posting_request_mapping_set
    ON public.posting_request (organisation_id, gl_account_mapping_set_id)
    WHERE gl_account_mapping_set_id IS NOT NULL;

COMMENT ON TABLE public.gl_account_mapping_set IS
    'A named set of account roles for one tenant. A posting whose rule has role legs resolves each '
    'role through the APPROVED set it names. An approved set is never edited; a retired set '
    'resolves nothing new. Issue #518.';
COMMENT ON COLUMN public.gl_account_mapping_set.code IS
    'Unique among the tenant''s live sets (not CANCELLED): an upper-case identifier such as '
    'SACCO_STANDARD.';
COMMENT ON COLUMN public.gl_account_mapping_set.status IS
    'DRAFT, PENDING_APPROVAL, APPROVED, RETIRED or CANCELLED (a draft withdrawn by its author or '
    'an approver). Only a DRAFT may change its mapping rows.';
COMMENT ON COLUMN public.gl_account_mapping_set.status_reason IS
    'A return''s, retirement''s or cancellation''s reason, 1-500 characters. Never copied to '
    'audit_event '
    '(#366).';
COMMENT ON TABLE public.gl_account_mapping IS
    'The account a role resolves to within one mapping set. Rows are replaced only while the set '
    'is a DRAFT. Issue #518.';
COMMENT ON COLUMN public.gl_account_mapping.account_role IS
    'A role of the closed AccountRole catalogue (ERD "Account-role catalogue v1"), checked by the '
    'application; the database holds the pattern only, so a role is added without a migration.';
COMMENT ON TABLE public.gl_account_mapping_set_transition_log IS
    'Append-only history of mapping-set submit, approve, return, cancel and retire, written by '
    'the common transition executor. created_by is what makes the approver-is-not-the-creator '
    'control answerable from data. Issue #518.';
COMMENT ON COLUMN public.posting_rule_leg.account_role IS
    'For a ROLE leg, the account role the posting resolves through the mapping set it names. Null '
    'for a FIXED_ACCOUNT leg. Issue #518.';
COMMENT ON COLUMN public.posting_rule_leg.account_resolution IS
    'How the account is found. FIXED_ACCOUNT names gl_account_id directly. ROLE names an account '
    'role (account_role) that an approved mapping set resolves to an account at posting (ADR 0061 '
    'D2). A rounding leg is always FIXED_ACCOUNT.';
COMMENT ON COLUMN public.posting_request.gl_account_mapping_set_id IS
    'The approved mapping set a posting resolved its ROLE legs through, of the same tenant. Null '
    'for a posting whose rule has no role leg, a reversal and an accounting-owned posting. Issue '
    '#518.';

-- ---------------------------------------------------------------------------------------------
-- Grants (V42's rule for a new table, as V56)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.gl_account_mapping_set FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.gl_account_mapping_set TO %I', app_role);
    EXECUTE format('GRANT UPDATE (name, description, status, status_reason, submitted_by, '
        'submitted_at, decided_by, decided_at, retired_by, retired_at, updated_at, updated_by, '
        'row_version) ON TABLE public.gl_account_mapping_set TO %I', app_role);

    EXECUTE format('REVOKE ALL ON TABLE public.gl_account_mapping_set_transition_log FROM %I',
        app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.gl_account_mapping_set_transition_log '
        'TO %I', app_role);

    EXECUTE format('REVOKE ALL ON TABLE public.gl_account_mapping FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT, DELETE ON TABLE public.gl_account_mapping TO %I',
        app_role);
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permissions
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('41000000-0000-0000-0000-000000000038', 'account_mapping.view',
     'View account mapping sets', 'accounting',
     'Read the account-role mapping sets a posting rule resolves its roles through.',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('41000000-0000-0000-0000-000000000039', 'account_mapping.propose',
     'Propose an account mapping set', 'accounting',
     'Create, edit, submit, withdraw and cancel an account mapping set one proposes.',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('41000000-0000-0000-0000-000000000040', 'account_mapping.approve',
     'Approve an account mapping set', 'accounting',
     'Approve, return or retire an account mapping set another person proposed.',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT (permission_code) DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code IN ('account_mapping.view',
    'gl_account.view')
WHERE mutation.permission_code IN ('account_mapping.propose', 'account_mapping.approve')
ON CONFLICT ON CONSTRAINT uq_permission_view_requirement DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code LIKE 'account\_mapping.%'
ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

-- Every seeded tenant administrator holds every ACTIVE tenant-scope code (V23).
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
  AND p.permission_code LIKE 'account\_mapping.%'
ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

-- The seeded maker proposes and views; the seeded checker approves and views.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT r.organisation_id, r.id, p.id, NOW(), NOW(), NOW()
FROM role r
JOIN permission p ON (
    (r.role_code = 'ACCOUNTING_OPERATOR'
        AND p.permission_code IN ('account_mapping.view', 'account_mapping.propose'))
    OR (r.role_code = 'ACCOUNTING_APPROVER'
        AND p.permission_code IN ('account_mapping.view', 'account_mapping.approve'))
)
WHERE r.system_role
  AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    col text;
    seeded BIGINT;
    paired BIGINT;
    missing BIGINT;
    widened BIGINT;
    unvalidated BIGINT;
BEGIN
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.gl_account_mapping_set', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.gl_account_mapping_set', 'INSERT')
        OR pg_catalog.has_table_privilege(app_role, 'public.gl_account_mapping_set', 'DELETE')
        OR pg_catalog.has_table_privilege(app_role, 'public.gl_account_mapping_set', 'TRUNCATE')
        OR NOT pg_catalog.has_table_privilege(app_role,
            'public.gl_account_mapping_set_transition_log', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role,
            'public.gl_account_mapping_set_transition_log', 'INSERT')
        OR pg_catalog.has_table_privilege(app_role,
            'public.gl_account_mapping_set_transition_log', 'UPDATE')
        OR pg_catalog.has_table_privilege(app_role,
            'public.gl_account_mapping_set_transition_log', 'DELETE')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.gl_account_mapping', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.gl_account_mapping', 'INSERT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.gl_account_mapping', 'DELETE')
        OR pg_catalog.has_table_privilege(app_role, 'public.gl_account_mapping', 'UPDATE')
        OR pg_catalog.has_table_privilege(app_role, 'public.gl_account_mapping', 'TRUNCATE')
    THEN
        RAISE EXCEPTION 'V69 post-condition failed: % holds the wrong table privileges on the '
            'account-mapping tables', app_role;
    END IF;
    FOREACH col IN ARRAY ARRAY['organisation_id', 'code', 'created_by', 'created_at'] LOOP
        IF pg_catalog.has_column_privilege(app_role, 'public.gl_account_mapping_set', col,
                'UPDATE') THEN
            RAISE EXCEPTION 'V69 post-condition failed: % may still update '
                'gl_account_mapping_set.%', app_role, col;
        END IF;
    END LOOP;
    IF pg_catalog.has_column_privilege(app_role, 'public.posting_request',
            'gl_account_mapping_set_id', 'UPDATE') THEN
        RAISE EXCEPTION 'V69 post-condition failed: % may update '
            'posting_request.gl_account_mapping_set_id', app_role;
    END IF;

    SELECT COUNT(*) INTO unvalidated
    FROM pg_catalog.pg_constraint
    WHERE conname IN ('fk_posting_request_mapping_set', 'chk_posting_rule_leg_resolution',
                      'chk_posting_rule_leg_role')
      AND NOT convalidated;
    IF unvalidated > 0 THEN
        RAISE EXCEPTION 'V69 post-condition failed: % constraint(s) are not validated',
            unvalidated;
    END IF;

    SELECT COUNT(*) INTO seeded
    FROM permission
    WHERE permission_code LIKE 'account\_mapping.%' AND module_code = 'accounting'
      AND status = 'ACTIVE' AND grant_scope = 'TENANT';
    IF seeded <> 3 THEN
        RAISE EXCEPTION 'Expected three account-mapping permissions but found %', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM permission_view_requirement r
    JOIN permission m ON m.id = r.permission_id
    JOIN permission v ON v.id = r.required_view_permission_id
    WHERE m.permission_code LIKE 'account\_mapping.%'
      AND v.permission_code IN ('account_mapping.view', 'gl_account.view');
    IF paired <> 4 THEN
        RAISE EXCEPTION 'Expected four account-mapping requirement pairs but found %', paired;
    END IF;

    SELECT COUNT(*) INTO missing
    FROM permission p
    WHERE p.permission_code LIKE 'account\_mapping.%'
      AND NOT EXISTS (
          SELECT 1 FROM role_permission rp
          WHERE rp.role_id = '50000000-0000-0000-0000-000000000001' AND rp.permission_id = p.id
      );
    IF missing > 0 THEN
        RAISE EXCEPTION 'PLATFORM_SUPER_ADMIN lacks % account-mapping permission(s)', missing;
    END IF;

    SELECT COUNT(*) INTO missing
    FROM role r
    CROSS JOIN permission p
    WHERE r.system_role
      AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
      AND (
          r.role_code = 'TENANT_ADMIN'
          OR (r.role_code = 'local-admin'
              AND r.organisation_id = '22222222-2222-2222-2222-222222222222')
      )
      AND p.permission_code LIKE 'account\_mapping.%'
      AND NOT EXISTS (
          SELECT 1 FROM role_permission rp WHERE rp.role_id = r.id AND rp.permission_id = p.id
      );
    IF missing > 0 THEN
        RAISE EXCEPTION '% seeded tenant administrator grant(s) of an account-mapping code are '
            'missing', missing;
    END IF;

    -- The point of the codes: the operator proposes and the approver approves, and neither
    -- crosses over.
    SELECT COUNT(*) INTO widened
    FROM role_permission rp
    JOIN role r ON r.id = rp.role_id
    JOIN permission p ON p.id = rp.permission_id
    WHERE p.permission_code LIKE 'account\_mapping.%'
      AND r.system_role
      AND r.role_code NOT IN ('TENANT_ADMIN', 'local-admin', 'PLATFORM_SUPER_ADMIN',
          'ACCOUNTING_OPERATOR', 'ACCOUNTING_APPROVER');
    IF widened > 0 THEN
        RAISE EXCEPTION '% non-administrator role(s) hold an account-mapping code', widened;
    END IF;
    SELECT COUNT(*) INTO widened
    FROM role_permission rp
    JOIN role r ON r.id = rp.role_id
    JOIN permission p ON p.id = rp.permission_id
    WHERE p.permission_code LIKE 'account\_mapping.%'
      AND r.system_role
      AND ((r.role_code = 'ACCOUNTING_OPERATOR' AND p.permission_code = 'account_mapping.approve')
        OR (r.role_code = 'ACCOUNTING_APPROVER' AND p.permission_code = 'account_mapping.propose'));
    IF widened > 0 THEN
        RAISE EXCEPTION '% accounting role(s) hold the other side''s account-mapping code', widened;
    END IF;
END $$;
