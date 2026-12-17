-- Issue #503 (E0.2, epic #501): the regulatory pack schema and its permissions.
-- Design authority: docs/database/regulatory-erd.md ("Column definitions for the #503 tables",
-- "Permissions: the 42000000-... block", "Database privileges, summary") and ADR 0060 (D1, D2 as
-- amended by Q10, D3, D13, Q1). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS.
--   * regulatory_pack: a market + regulator + licence class (D2). Global platform reference data,
--     no organisation_id (D1). Rows are seeded by migration only (#511); none here.
--   * regulatory_pack_version: an effective-dated version of a pack (D3, W1's six states). Approved
--     and superseded versions of one pack never govern the same date
--     (ex_regulatory_pack_version_no_overlap); at most one version per pack is in preparation.
--   * regulatory_parameter: the cited values of a version, per parameter_revision (Q1).
--   * regulatory_pack_version_transition_log: the version's FSM log, gl_account_transition_log's
--     shape without the tenant (the shared transition executor writes it, #509).
--   * three permissions in the new E0 block 42000000-...-001 to -003 (below).
--
-- GRANTS (V42's rule for a new table; ERD "Database privileges, summary"), each after a REVOKE ALL
-- so the grant holds whichever owner runs it: the pack SELECT and UPDATE of its status columns
-- (no INSERT: packs are migration-seeded); the version SELECT, INSERT and UPDATE of its lifecycle
-- columns only; parameters and the log SELECT, INSERT. No DELETE, TRUNCATE, REFERENCES or TRIGGER.
-- The grants do not make approved content immutable (Q1): #510's content check detects a change.
--
-- No trigger (ADR 0024 does not apply), no data. One transaction under a 5 s lock timeout.
-- CREATE TABLE without IF NOT EXISTS on purpose (V43's precedent). Not idempotent. Pre- and
-- post-conditions are asserted in-file.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V59: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.regulatory_pack') IS NOT NULL
        OR pg_catalog.to_regclass('public.regulatory_pack_version') IS NOT NULL
        OR pg_catalog.to_regclass('public.regulatory_parameter') IS NOT NULL
        OR pg_catalog.to_regclass('public.regulatory_pack_version_transition_log') IS NOT NULL
    THEN
        RAISE EXCEPTION 'V59: a regulatory pack table already exists; it was not created by this '
            'migration';
    END IF;
    -- ERD: "btree_gist is V6's, in schema extensions".
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_extension e
        JOIN pg_catalog.pg_namespace n ON n.oid = e.extnamespace
        WHERE e.extname = 'btree_gist' AND n.nspname = 'extensions'
    ) THEN
        RAISE EXCEPTION 'V59: btree_gist is not installed in schema extensions; V6 installs it';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V59: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM permission WHERE permission_code = 'tenant.view') THEN
        RAISE EXCEPTION 'V59: the permission catalogue is not seeded (V2)';
    END IF;
    -- ERD: "each migration asserts in-file that the ids it takes are free". #503 opens the block.
    IF EXISTS (
        SELECT 1 FROM permission
        WHERE id::text LIKE '42000000-%' OR permission_code LIKE 'regulatory\_pack.%'
    ) THEN
        RAISE EXCEPTION 'V59: the E0 permission block 42000000-... or a regulatory_pack code is '
            'already taken';
    END IF;
END $$;

-- ERD "regulatory_pack": columns and the constraint table, in order.
CREATE TABLE public.regulatory_pack (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    pack_code TEXT NOT NULL,
    market_code CHAR(2) NOT NULL,
    regulator TEXT NOT NULL,
    licence_class TEXT NOT NULL,
    name TEXT NOT NULL,
    status TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_regulatory_pack_guid UNIQUE (guid),
    CONSTRAINT uq_regulatory_pack_code UNIQUE (pack_code),
    CONSTRAINT uq_regulatory_pack_identity UNIQUE (market_code, regulator, licence_class),
    CONSTRAINT chk_regulatory_pack_code
        CHECK (pack_code = market_code || '-' || regulator || '-' || licence_class),
    CONSTRAINT chk_regulatory_pack_market CHECK (market_code ~ '^[A-Z]{2}$'),
    CONSTRAINT chk_regulatory_pack_regulator CHECK (regulator ~ '^[A-Z][A-Z0-9]{1,15}$'),
    CONSTRAINT chk_regulatory_pack_licence_class
        CHECK (licence_class ~ '^[A-Z][A-Z0-9]{1,15}$'),
    CONSTRAINT chk_regulatory_pack_name
        CHECK (char_length(name) BETWEEN 1 AND 200 AND name ~ '[^[:space:]]'),
    CONSTRAINT chk_regulatory_pack_status CHECK (status IN ('ACTIVE', 'RETIRED')),
    CONSTRAINT chk_regulatory_pack_version CHECK (row_version >= 0)
);

COMMENT ON TABLE public.regulatory_pack IS
    'A market, regulator and licence class whose rules the platform holds as versioned, cited '
    'parameters (ADR 0060 D2). Global platform reference data with no tenant (D1), seeded only '
    'by migration. Issue #503.';

-- ERD "regulatory_pack_version": columns, the constraint table and the index table, in order.
CREATE TABLE public.regulatory_pack_version (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    pack_id UUID NOT NULL,
    version_number INTEGER NOT NULL,
    status TEXT NOT NULL,
    status_reason TEXT,
    effective_from DATE NOT NULL,
    effective_to DATE,
    change_summary TEXT NOT NULL,
    parameter_revision INTEGER NOT NULL,
    content_digest CHAR(64),
    proposed_by UUID NOT NULL,
    submitted_by UUID,
    submitted_at TIMESTAMPTZ,
    approved_by UUID,
    approved_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_regulatory_pack_version_guid UNIQUE (guid),
    CONSTRAINT uq_regulatory_pack_version_number UNIQUE (pack_id, version_number),
    CONSTRAINT fk_regulatory_pack_version_pack
        FOREIGN KEY (pack_id) REFERENCES public.regulatory_pack (id),
    CONSTRAINT chk_regulatory_pack_version_number CHECK (version_number > 0),
    CONSTRAINT chk_regulatory_pack_version_status CHECK (status IN ('DRAFT', 'PENDING_APPROVAL',
        'APPROVED', 'REJECTED', 'CANCELLED', 'SUPERSEDED')),
    CONSTRAINT chk_regulatory_pack_version_window
        CHECK (effective_to IS NULL OR effective_to >= effective_from),
    CONSTRAINT chk_regulatory_pack_version_closed_when_superseded
        CHECK (status <> 'SUPERSEDED' OR effective_to IS NOT NULL),
    CONSTRAINT chk_regulatory_pack_version_approval
        CHECK ((status IN ('APPROVED', 'SUPERSEDED'))
            = (approved_by IS NOT NULL AND approved_at IS NOT NULL)),
    CONSTRAINT chk_regulatory_pack_version_second_actor
        CHECK (approved_by IS NULL OR (approved_by <> proposed_by
            AND approved_by IS DISTINCT FROM submitted_by)),
    CONSTRAINT chk_regulatory_pack_version_submission
        CHECK (status NOT IN ('PENDING_APPROVAL', 'APPROVED', 'SUPERSEDED', 'REJECTED')
            OR (submitted_by IS NOT NULL AND submitted_at IS NOT NULL
                AND content_digest IS NOT NULL)),
    CONSTRAINT chk_regulatory_pack_version_digest
        CHECK (content_digest IS NULL OR content_digest ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_regulatory_pack_version_reason
        CHECK (((status IN ('REJECTED', 'CANCELLED')) <= (status_reason IS NOT NULL))
            AND (status_reason IS NULL OR (char_length(status_reason) BETWEEN 1 AND 500
                AND status_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_regulatory_pack_version_summary
        CHECK (char_length(change_summary) BETWEEN 1 AND 2000
            AND change_summary ~ '[^[:space:]]'),
    CONSTRAINT chk_regulatory_pack_version_revision CHECK (parameter_revision > 0),
    CONSTRAINT chk_regulatory_pack_version_version CHECK (row_version >= 0),
    CONSTRAINT ex_regulatory_pack_version_no_overlap EXCLUDE USING gist (
        pack_id extensions.gist_uuid_ops WITH =,
        daterange(effective_from, effective_to, '[]') WITH &&
    ) WHERE (status IN ('APPROVED', 'SUPERSEDED'))
);

CREATE UNIQUE INDEX uq_regulatory_pack_version_open
    ON public.regulatory_pack_version (pack_id)
    WHERE status IN ('DRAFT', 'PENDING_APPROVAL');

CREATE INDEX idx_regulatory_pack_version_in_force
    ON public.regulatory_pack_version (pack_id, effective_from DESC)
    WHERE status IN ('APPROVED', 'SUPERSEDED');

COMMENT ON TABLE public.regulatory_pack_version IS
    'An effective-dated version of a regulatory pack, proposed by one platform person and '
    'approved by another (ADR 0060 D3, W1). A correction is a new version. Issue #503.';
COMMENT ON COLUMN public.regulatory_pack_version.content_digest IS
    'Lower-case hex SHA-256 of the canonical content, set at submission; compared on first load '
    'and daily with the APPROVE transition-log row (ADR 0060 Q1, #510).';
COMMENT ON CONSTRAINT ex_regulatory_pack_version_no_overlap ON public.regulatory_pack_version IS
    'Approved and superseded versions of one pack never govern the same date (ADR 0060 D3).';

-- ERD "regulatory_parameter".
CREATE TABLE public.regulatory_parameter (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    pack_version_id UUID NOT NULL,
    parameter_revision INTEGER NOT NULL,
    parameter_key TEXT NOT NULL,
    value_type TEXT NOT NULL,
    value JSONB NOT NULL,
    source_citation TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    CONSTRAINT uq_regulatory_parameter_guid UNIQUE (guid),
    CONSTRAINT uq_regulatory_parameter_key
        UNIQUE (pack_version_id, parameter_revision, parameter_key),
    CONSTRAINT fk_regulatory_parameter_version
        FOREIGN KEY (pack_version_id) REFERENCES public.regulatory_pack_version (id),
    CONSTRAINT chk_regulatory_parameter_key CHECK (parameter_key ~ '^[a-z][a-z0-9_]{1,63}$'),
    CONSTRAINT chk_regulatory_parameter_value_type CHECK (value_type IN ('BOOLEAN', 'INTEGER',
        'DECIMAL', 'PERCENT', 'MONEY', 'MONTH_DAY', 'LANGUAGE', 'LANGUAGE_LIST', 'CURRENCY',
        'TIMEZONE', 'ENUM')),
    CONSTRAINT chk_regulatory_parameter_citation
        CHECK (char_length(source_citation) BETWEEN 1 AND 500
            AND source_citation ~ '[^[:space:]]'),
    CONSTRAINT chk_regulatory_parameter_revision CHECK (parameter_revision > 0)
);

COMMENT ON TABLE public.regulatory_parameter IS
    'One cited value of a pack version''s parameter_revision (ADR 0060 D5, Q1). Insert-only: a '
    'correction is a new revision or a new version. Issue #503.';

-- ERD "regulatory_pack_version_transition_log": gl_account_transition_log (V6) without the tenant.
CREATE TABLE public.regulatory_pack_version_transition_log (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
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
    CONSTRAINT uq_regulatory_pack_version_transition_log_guid UNIQUE (guid),
    CONSTRAINT fk_regulatory_pack_version_transition_log_version
        FOREIGN KEY (entity_id) REFERENCES public.regulatory_pack_version (id),
    CONSTRAINT chk_regulatory_pack_version_transition_log_version CHECK (row_version >= 0)
);

CREATE INDEX idx_regulatory_pack_version_transition_log_entity
    ON public.regulatory_pack_version_transition_log (entity_id, created_at DESC);

COMMENT ON TABLE public.regulatory_pack_version_transition_log IS
    'Append-only history of pack-version transitions, written by the common transition '
    'executor. The APPROVE row''s metadata carries the approved digest and parameter_revision '
    '(ADR 0060 Q1). Issue #503.';

-- ERD "Database privileges, summary".
DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.regulatory_pack, public.regulatory_pack_version, '
        'public.regulatory_parameter, public.regulatory_pack_version_transition_log FROM %I',
        app_role);
    EXECUTE format('GRANT SELECT ON TABLE public.regulatory_pack TO %I', app_role);
    EXECUTE format('GRANT UPDATE (status, updated_at, updated_by, row_version) '
        'ON TABLE public.regulatory_pack TO %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.regulatory_pack_version TO %I',
        app_role);
    EXECUTE format('GRANT UPDATE (status, status_reason, effective_to, parameter_revision, '
        'content_digest, submitted_by, submitted_at, approved_by, approved_at, updated_at, '
        'updated_by, row_version) ON TABLE public.regulatory_pack_version TO %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.regulatory_parameter TO %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.regulatory_pack_version_transition_log '
        'TO %I', app_role);
END $$;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions: the schema and the grants
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    tbl text;
    col text;
    con text;
BEGIN
    FOREACH tbl IN ARRAY ARRAY['regulatory_pack', 'regulatory_pack_version',
        'regulatory_parameter', 'regulatory_pack_version_transition_log'] LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || tbl, 'SELECT')
            OR pg_catalog.has_table_privilege(app_role, 'public.' || tbl, 'UPDATE')
            OR pg_catalog.has_table_privilege(app_role, 'public.' || tbl, 'DELETE')
            OR pg_catalog.has_table_privilege(app_role, 'public.' || tbl, 'TRUNCATE')
            OR pg_catalog.has_table_privilege(app_role, 'public.' || tbl, 'REFERENCES')
            OR pg_catalog.has_table_privilege(app_role, 'public.' || tbl, 'TRIGGER')
            OR pg_catalog.has_table_privilege(app_role, 'public.' || tbl, 'INSERT')
                <> (tbl <> 'regulatory_pack')
        THEN
            RAISE EXCEPTION 'V59 post-condition failed: % holds the wrong table privileges on %',
                app_role, tbl;
        END IF;
    END LOOP;

    FOR tbl, col IN
        SELECT c.relname::text, a.attname::text
        FROM pg_catalog.pg_attribute a
        JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
        JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public' AND a.attnum > 0 AND NOT a.attisdropped
          AND c.relname IN ('regulatory_pack', 'regulatory_pack_version',
              'regulatory_parameter', 'regulatory_pack_version_transition_log')
    LOOP
        IF pg_catalog.has_column_privilege(app_role, 'public.' || tbl, col, 'UPDATE') <> (
            (tbl = 'regulatory_pack'
                AND col IN ('status', 'updated_at', 'updated_by', 'row_version'))
            OR (tbl = 'regulatory_pack_version'
                AND col IN ('status', 'status_reason', 'effective_to', 'parameter_revision',
                    'content_digest', 'submitted_by', 'submitted_at', 'approved_by',
                    'approved_at', 'updated_at', 'updated_by', 'row_version'))
        ) THEN
            RAISE EXCEPTION 'V59 post-condition failed: % UPDATE on %.% is not the documented '
                'grant', app_role, tbl, col;
        END IF;
    END LOOP;

    FOREACH con IN ARRAY ARRAY['uq_regulatory_pack_guid', 'uq_regulatory_pack_code',
        'uq_regulatory_pack_identity', 'chk_regulatory_pack_code', 'chk_regulatory_pack_market',
        'chk_regulatory_pack_regulator', 'chk_regulatory_pack_licence_class',
        'chk_regulatory_pack_name', 'chk_regulatory_pack_status', 'chk_regulatory_pack_version']
    LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
            WHERE conname = con AND conrelid = 'public.regulatory_pack'::regclass) THEN
            RAISE EXCEPTION 'V59 post-condition failed: regulatory_pack lacks %', con;
        END IF;
    END LOOP;
    FOREACH con IN ARRAY ARRAY['uq_regulatory_pack_version_guid',
        'uq_regulatory_pack_version_number', 'fk_regulatory_pack_version_pack',
        'chk_regulatory_pack_version_number', 'chk_regulatory_pack_version_status',
        'chk_regulatory_pack_version_window', 'chk_regulatory_pack_version_closed_when_superseded',
        'chk_regulatory_pack_version_approval', 'chk_regulatory_pack_version_second_actor',
        'chk_regulatory_pack_version_submission', 'chk_regulatory_pack_version_digest',
        'chk_regulatory_pack_version_reason', 'chk_regulatory_pack_version_summary',
        'chk_regulatory_pack_version_revision', 'chk_regulatory_pack_version_version',
        'ex_regulatory_pack_version_no_overlap']
    LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
            WHERE conname = con AND conrelid = 'public.regulatory_pack_version'::regclass) THEN
            RAISE EXCEPTION 'V59 post-condition failed: regulatory_pack_version lacks %', con;
        END IF;
    END LOOP;
    FOREACH con IN ARRAY ARRAY['uq_regulatory_parameter_guid', 'uq_regulatory_parameter_key',
        'fk_regulatory_parameter_version', 'chk_regulatory_parameter_key',
        'chk_regulatory_parameter_value_type', 'chk_regulatory_parameter_citation',
        'chk_regulatory_parameter_revision']
    LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
            WHERE conname = con AND conrelid = 'public.regulatory_parameter'::regclass) THEN
            RAISE EXCEPTION 'V59 post-condition failed: regulatory_parameter lacks %', con;
        END IF;
    END LOOP;
    FOREACH con IN ARRAY ARRAY['uq_regulatory_pack_version_transition_log_guid',
        'fk_regulatory_pack_version_transition_log_version',
        'chk_regulatory_pack_version_transition_log_version']
    LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conname = con
            AND conrelid = 'public.regulatory_pack_version_transition_log'::regclass) THEN
            RAISE EXCEPTION 'V59 post-condition failed: the transition log lacks %', con;
        END IF;
    END LOOP;
    IF pg_catalog.to_regclass('public.uq_regulatory_pack_version_open') IS NULL
        OR pg_catalog.to_regclass('public.idx_regulatory_pack_version_in_force') IS NULL
        OR pg_catalog.to_regclass('public.idx_regulatory_pack_version_transition_log_entity')
            IS NULL
    THEN
        RAISE EXCEPTION 'V59 post-condition failed: a regulatory pack index is missing';
    END IF;
    IF (SELECT contype FROM pg_catalog.pg_constraint
        WHERE conname = 'ex_regulatory_pack_version_no_overlap') <> 'x' THEN
        RAISE EXCEPTION 'V59 post-condition failed: ex_regulatory_pack_version_no_overlap is not '
            'an exclusion constraint';
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permissions (ERD "Permissions: the 42000000-... block", ids 001-003)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('42000000-0000-0000-0000-000000000001', 'regulatory_pack.view', 'View regulatory packs',
     'regulatory',
     'Read the regulatory packs, their versions, parameters and transition history: a platform '
     || 'read, held by PLATFORM_SUPER_ADMIN.',
     'LOW', 'ACTIVE', 'VIEW', 'PLATFORM', NOW(), NOW()),
    ('42000000-0000-0000-0000-000000000002', 'regulatory_pack.propose',
     'Propose a regulatory pack version', 'regulatory',
     'Propose, amend, submit and withdraw a version of a regulatory pack: the platform maker '
     || '(ADR 0060 W1).',
     'HIGH', 'ACTIVE', 'MUTATION', 'PLATFORM', NOW(), NOW()),
    ('42000000-0000-0000-0000-000000000003', 'regulatory_pack.approve',
     'Approve a regulatory pack version', 'regulatory',
     'Approve, return or reject a regulatory pack version that another platform person proposed '
     || 'and submitted: the platform checker (ADR 0060 W1).',
     'HIGH', 'ACTIVE', 'MUTATION', 'PLATFORM', NOW(), NOW());

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'regulatory_pack.view'
WHERE mutation.permission_code IN ('regulatory_pack.propose', 'regulatory_pack.approve');

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23). The three are PLATFORM scope, so no
-- tenant administrator receives them, and no other seeded role does (ERD: "No non-admin seeded
-- bundle gets any E0 code").
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.module_code = 'regulatory';

DO $$
DECLARE
    seeded BIGINT;
    paired BIGINT;
    held BIGINT;
    elsewhere BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded FROM permission
    WHERE module_code = 'regulatory' AND status = 'ACTIVE' AND grant_scope = 'PLATFORM'
      AND ((id = '42000000-0000-0000-0000-000000000001' AND permission_code = 'regulatory_pack.view'
              AND kind = 'VIEW' AND risk_level = 'LOW')
        OR (id = '42000000-0000-0000-0000-000000000002'
              AND permission_code = 'regulatory_pack.propose'
              AND kind = 'MUTATION' AND risk_level = 'HIGH')
        OR (id = '42000000-0000-0000-0000-000000000003'
              AND permission_code = 'regulatory_pack.approve'
              AND kind = 'MUTATION' AND risk_level = 'HIGH'));
    IF seeded <> 3 THEN
        RAISE EXCEPTION 'V59 post-condition failed: expected three regulatory_pack permissions '
            'but found % matching', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM permission_view_requirement r
    JOIN permission m ON m.id = r.permission_id
    JOIN permission v ON v.id = r.required_view_permission_id
    WHERE m.module_code = 'regulatory';
    IF paired <> 2 OR EXISTS (
        SELECT 1 FROM permission_view_requirement r
        JOIN permission m ON m.id = r.permission_id
        JOIN permission v ON v.id = r.required_view_permission_id
        WHERE m.module_code = 'regulatory' AND v.permission_code <> 'regulatory_pack.view'
    ) THEN
        RAISE EXCEPTION 'V59 post-condition failed: each regulatory_pack mutation must require '
            'exactly regulatory_pack.view';
    END IF;

    SELECT COUNT(*) INTO held FROM role_permission rp JOIN permission p ON p.id = rp.permission_id
    WHERE p.module_code = 'regulatory' AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    SELECT COUNT(*) INTO elsewhere FROM role_permission rp
    JOIN permission p ON p.id = rp.permission_id
    WHERE p.module_code = 'regulatory' AND rp.role_id <> '50000000-0000-0000-0000-000000000001';
    IF held <> 3 OR elsewhere <> 0 THEN
        RAISE EXCEPTION 'V59 post-condition failed: PLATFORM_SUPER_ADMIN holds % of 3 '
            'regulatory_pack codes and % other grant(s) exist', held, elsewhere;
    END IF;
END $$;
