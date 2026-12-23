-- Issue #521 (ADR 0061 D6, D7, A4, B6): statements and returns group accounts in one way. A pack's
-- reporting lines are global reference data keyed to the pack, and an account is classified to a
-- line under CASH_FLOW, EQUITY_COMPONENT or RETURN_LINE. Design authority:
-- docs/database/accounting-erd.md ("reporting_line", "gl_account_classification"). If this file and
-- that disagree, correct this file forward rather than diverging.
--
-- WHAT IT ADDS.
--   * reporting_line: global, no organisation_id, keyed to regulatory_pack with effective dates
--     (not to a pack version, so a new version orphans no line). Written by migrations only.
--     ex_reporting_line_no_overlap keeps one code's windows apart within a pack and form; a parent
--     is a line of the same pack, scheme and form. Every label is a string.
--   * gl_account_classification: the current line of one account per scheme and form, tenant-scoped
--     through composite keys; the line key carries scheme and form, so a row cannot name a line of
--     another.
--
-- GRANTS (V42's rule). After a REVOKE ALL: reporting_line SELECT only; gl_account_classification
-- SELECT, INSERT, DELETE and UPDATE of reporting_line_id and the stamps only, so an account's
-- classification is never moved to another account or scheme. NarrowedTablePrivileges agrees.
--
-- No permission (classification uses gl_account.view and gl_account.update), no data, no trigger
-- (ADR 0024 does not apply). One transaction under a 5 s lock timeout; CREATE TABLE without
-- IF NOT EXISTS on purpose (V43's precedent). Pre- and post-conditions asserted in-file. Not
-- idempotent.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V72: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_extension e
        JOIN pg_catalog.pg_namespace n ON n.oid = e.extnamespace
        WHERE e.extname = 'btree_gist' AND n.nspname = 'extensions'
    ) THEN
        RAISE EXCEPTION 'V72: btree_gist is not installed in schema extensions; V6 installs it';
    END IF;
    IF pg_catalog.to_regclass('public.reporting_line') IS NOT NULL
        OR pg_catalog.to_regclass('public.gl_account_classification') IS NOT NULL THEN
        RAISE EXCEPTION 'V72: reporting_line or gl_account_classification already exists';
    END IF;
END $$;

CREATE TABLE public.reporting_line (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    pack_id UUID NOT NULL REFERENCES public.regulatory_pack (id),
    scheme TEXT NOT NULL,
    statement_code TEXT NOT NULL,
    section TEXT,
    line_code TEXT NOT NULL,
    parent_line_id UUID,
    sign SMALLINT NOT NULL,
    sort_order INTEGER NOT NULL,
    labels JSONB NOT NULL,
    effective_from DATE NOT NULL,
    effective_to DATE,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_reporting_line_guid UNIQUE (guid),
    CONSTRAINT uq_reporting_line_scheme_key UNIQUE (id, scheme, statement_code),
    CONSTRAINT uq_reporting_line_pack_key UNIQUE (id, pack_id, scheme, statement_code),
    CONSTRAINT fk_reporting_line_parent
        FOREIGN KEY (parent_line_id, pack_id, scheme, statement_code)
        REFERENCES public.reporting_line (id, pack_id, scheme, statement_code),
    CONSTRAINT chk_reporting_line_parent CHECK (parent_line_id <> id),
    CONSTRAINT chk_reporting_line_scheme CHECK (
        scheme IN ('CASH_FLOW', 'EQUITY_COMPONENT', 'RETURN_LINE')),
    CONSTRAINT chk_reporting_line_statement CHECK (
        statement_code ~ '^[A-Z][A-Z0-9_]{0,63}$'
        AND (scheme = 'RETURN_LINE' OR statement_code = scheme)),
    CONSTRAINT chk_reporting_line_section CHECK (
        (scheme = 'CASH_FLOW') = (section IS NOT NULL)
        AND (section IS NULL
             OR section IN ('CASH', 'OPERATING', 'INVESTING', 'FINANCING'))),
    CONSTRAINT chk_reporting_line_code CHECK (line_code ~ '^[A-Z0-9][A-Z0-9_.-]{0,63}$'),
    CONSTRAINT chk_reporting_line_sign CHECK (sign IN (-1, 1)),
    CONSTRAINT chk_reporting_line_labels CHECK (
        jsonb_typeof(labels) = 'object' AND labels <> '{}'::JSONB
        -- Every label is a string. Strict mode, or an array of strings would be unwrapped.
        AND NOT pg_catalog.jsonb_path_exists(labels, 'strict $.* ? (@.type() != "string")')),
    CONSTRAINT chk_reporting_line_window CHECK (
        effective_to IS NULL OR effective_to >= effective_from),
    CONSTRAINT chk_reporting_line_version CHECK (row_version >= 0),
    CONSTRAINT ex_reporting_line_no_overlap EXCLUDE USING gist (
        pack_id extensions.gist_uuid_ops WITH =,
        scheme extensions.gist_text_ops WITH =,
        statement_code extensions.gist_text_ops WITH =,
        line_code extensions.gist_text_ops WITH =,
        daterange(effective_from, effective_to, '[]') WITH &&)
);
CREATE INDEX idx_reporting_line_parent ON public.reporting_line (parent_line_id);

CREATE TABLE public.gl_account_classification (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL REFERENCES public.organisation (id),
    gl_account_id UUID NOT NULL,
    scheme TEXT NOT NULL,
    statement_code TEXT NOT NULL,
    reporting_line_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_gl_account_classification_guid UNIQUE (guid),
    CONSTRAINT uq_gl_account_classification_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_gl_account_classification_scheme
        UNIQUE (organisation_id, gl_account_id, scheme, statement_code),
    CONSTRAINT fk_gl_account_classification_account
        FOREIGN KEY (organisation_id, gl_account_id)
        REFERENCES public.gl_account (organisation_id, id),
    CONSTRAINT fk_gl_account_classification_line
        FOREIGN KEY (reporting_line_id, scheme, statement_code)
        REFERENCES public.reporting_line (id, scheme, statement_code),
    CONSTRAINT chk_gl_account_classification_version CHECK (row_version >= 0)
);
CREATE INDEX idx_gl_account_classification_line
    ON public.gl_account_classification (organisation_id, reporting_line_id);

COMMENT ON TABLE public.reporting_line IS
    'A line of a pack''s statement or return (ADR 0061 D7, A4): global reference data keyed to the '
    'pack, not the pack version, with effective dates. Written by migrations only; the application '
    'role reads it. Issue #521.';
COMMENT ON COLUMN public.reporting_line.statement_code IS
    'The return form for RETURN_LINE; the scheme name otherwise.';
COMMENT ON COLUMN public.reporting_line.labels IS
    'An object of one label per pack language.';
COMMENT ON TABLE public.gl_account_classification IS
    'The one current line of an account under a scheme and form (ADR 0061 D6, B6). No effective '
    'dates: the history is configuration_change. Issue #521.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.reporting_line FROM %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.gl_account_classification FROM %I', app_role);
    EXECUTE format('GRANT SELECT ON TABLE public.reporting_line TO %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT, DELETE ON TABLE public.gl_account_classification TO %I',
        app_role);
    EXECUTE format('GRANT UPDATE (reporting_line_id, updated_at, updated_by, row_version) '
        'ON TABLE public.gl_account_classification TO %I', app_role);
END $$;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    col text;
    con text;
BEGIN
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.reporting_line', 'SELECT')
        OR pg_catalog.has_table_privilege(app_role, 'public.reporting_line', 'INSERT')
        OR pg_catalog.has_table_privilege(app_role, 'public.reporting_line', 'UPDATE')
        OR pg_catalog.has_table_privilege(app_role, 'public.reporting_line', 'DELETE')
    THEN
        RAISE EXCEPTION 'V72 post-condition failed: % must hold SELECT only on reporting_line',
            app_role;
    END IF;
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.gl_account_classification', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.gl_account_classification',
            'INSERT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.gl_account_classification',
            'DELETE')
        OR pg_catalog.has_table_privilege(app_role, 'public.gl_account_classification',
            'TRUNCATE')
    THEN
        RAISE EXCEPTION 'V72 post-condition failed: % holds the wrong privileges on '
            'gl_account_classification', app_role;
    END IF;
    FOREACH col IN ARRAY ARRAY['organisation_id', 'gl_account_id', 'scheme', 'statement_code',
        'created_at', 'created_by', 'id', 'guid'] LOOP
        IF pg_catalog.has_column_privilege(app_role, 'public.gl_account_classification', col,
                'UPDATE') THEN
            RAISE EXCEPTION 'V72 post-condition failed: % may still update '
                'gl_account_classification.%', app_role, col;
        END IF;
    END LOOP;
    FOREACH con IN ARRAY ARRAY['ex_reporting_line_no_overlap', 'uq_reporting_line_scheme_key',
        'uq_reporting_line_pack_key', 'fk_reporting_line_parent',
        'uq_gl_account_classification_scheme',
        'fk_gl_account_classification_account', 'fk_gl_account_classification_line'] LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conname = con) THEN
            RAISE EXCEPTION 'V72 post-condition failed: missing constraint %', con;
        END IF;
    END LOOP;
END $$;
