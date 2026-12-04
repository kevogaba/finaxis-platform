-- Issue #387: the reason an operator gave for a daily-balance rebuild, and what a manual-journal
-- draft said before an amendment replaced it, each kept in an accounting table of its own and
-- never in audit_event.
--
-- Transcribed from docs/database/accounting-erd.md ("Column definitions for the issue #387
-- tables"), which is the design authority. Every column, constraint, index and comment below
-- appears there first; if this file and that document disagree, this file is wrong.
--
-- WHY. #366 took free text off audit_event (append-only, kept at least 2,555 days, read by every
-- audit.view holder whatever their accounting permissions), so a daily_balance.rebuild row keeps
-- the reason's length and a journal.amend_manual row the row version it replaced. Both facts were
-- then persisted nowhere. These two tables hold them, read through the accounting permission
-- that governs each act (reconciliation.view, journal.view), not through audit.view.
--
-- PRIVILEGES. Both tables are append-only to the application role: SELECT and INSERT, granted
-- explicitly (V42's ALTER DEFAULT PRIVILEGES binds only the role that ran V42, so a different
-- owner would otherwise grant nothing) after a REVOKE ALL that removes the UPDATE and DELETE
-- those default privileges give. Neither table is row-locked by any path, so no UPDATE is needed
-- for a locking read.
--
-- NO TRIGGER (ADR 0024 does not apply). No data. Not idempotent: CREATE TABLE without IF NOT
-- EXISTS, on purpose, so a table some other role created first under one of these names fails
-- the precondition rather than being adopted with its owner's privileges. Preconditions and
-- post-conditions are asserted in-file.

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V43: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_tables
        WHERE schemaname = 'public' AND tablename = 'manual_journal' AND tableowner = current_user
    ) OR NOT EXISTS (
        SELECT 1 FROM pg_tables
        WHERE schemaname = 'public' AND tablename = 'gl_account' AND tableowner = current_user
    ) THEN
        RAISE EXCEPTION 'V43: % does not own manual_journal and gl_account; run Flyway as the '
            'schema owner (spring.flyway.user)', current_user;
    END IF;
    IF to_regclass('public.gl_account_daily_balance_rebuild') IS NOT NULL
        OR to_regclass('public.manual_journal_revision') IS NOT NULL THEN
        RAISE EXCEPTION 'V43: gl_account_daily_balance_rebuild or manual_journal_revision '
            'already exists; it was not created by this migration';
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- gl_account_daily_balance_rebuild: one row per accepted operator rebuild
-- ---------------------------------------------------------------------------------------------

CREATE TABLE gl_account_daily_balance_rebuild (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL REFERENCES organisation (id),
    gl_account_id UUID NOT NULL,
    branch_id UUID,
    from_date DATE NOT NULL,
    reason TEXT NOT NULL,
    series_rebuilt INTEGER NOT NULL,
    built_for_business_date DATE NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID NOT NULL,
    CONSTRAINT uq_gl_account_daily_balance_rebuild_guid UNIQUE (guid),
    CONSTRAINT fk_gl_account_daily_balance_rebuild_account
        FOREIGN KEY (organisation_id, gl_account_id) REFERENCES gl_account (organisation_id, id),
    CONSTRAINT fk_gl_account_daily_balance_rebuild_branch
        FOREIGN KEY (organisation_id, branch_id) REFERENCES branch (organisation_id, id),
    CONSTRAINT chk_gl_account_daily_balance_rebuild_reason
        CHECK (char_length(reason) BETWEEN 1 AND 500 AND reason ~ '[^[:space:]]'),
    CONSTRAINT chk_gl_account_daily_balance_rebuild_series CHECK (series_rebuilt >= 0)
);

CREATE INDEX idx_gl_account_daily_balance_rebuild_account
    ON gl_account_daily_balance_rebuild (organisation_id, gl_account_id, created_at DESC, id DESC);

COMMENT ON TABLE gl_account_daily_balance_rebuild IS
    'One row per accepted operator rebuild of gl_account_daily_balance, written in the rebuild''s '
    'transaction: who ran it, why, and what it rebuilt. Append-only to the application role. The '
    'reason is free text and lives here, never in audit_event, whose daily_balance.rebuild row '
    'carries only its length (#366, #387). Read under reconciliation.view.';
COMMENT ON COLUMN gl_account_daily_balance_rebuild.branch_id IS
    'The one branch the rebuild was scoped to; NULL when it rebuilt every series of the account '
    '(not head office).';
COMMENT ON COLUMN gl_account_daily_balance_rebuild.reason IS
    'The operator''s reason, mandatory, 1-500 characters and not blank.';
COMMENT ON COLUMN gl_account_daily_balance_rebuild.built_for_business_date IS
    'The built_for_business_date the rebuild stamped on the projection rows it wrote.';

-- ---------------------------------------------------------------------------------------------
-- manual_journal_revision: each draft version an amendment replaced
-- ---------------------------------------------------------------------------------------------

CREATE TABLE manual_journal_revision (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL REFERENCES organisation (id),
    manual_journal_id UUID NOT NULL,
    revision_number INTEGER NOT NULL,
    replaced_row_version BIGINT NOT NULL,
    title TEXT NOT NULL,
    external_reference TEXT,
    narrative TEXT NOT NULL,
    branch_id UUID,
    transaction_date DATE,
    value_date DATE,
    posting_date DATE,
    line_count INTEGER NOT NULL,
    lines_jsonb JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID NOT NULL,
    CONSTRAINT uq_manual_journal_revision_guid UNIQUE (guid),
    CONSTRAINT uq_manual_journal_revision_number
        UNIQUE (organisation_id, manual_journal_id, revision_number),
    CONSTRAINT fk_manual_journal_revision_journal
        FOREIGN KEY (organisation_id, manual_journal_id)
        REFERENCES manual_journal (organisation_id, id),
    CONSTRAINT fk_manual_journal_revision_branch
        FOREIGN KEY (organisation_id, branch_id) REFERENCES branch (organisation_id, id),
    CONSTRAINT chk_manual_journal_revision_number CHECK (revision_number > 0),
    CONSTRAINT chk_manual_journal_revision_replaced_version CHECK (replaced_row_version >= 0),
    CONSTRAINT chk_manual_journal_revision_title CHECK (char_length(title) BETWEEN 1 AND 200),
    CONSTRAINT chk_manual_journal_revision_narrative
        CHECK (char_length(narrative) BETWEEN 1 AND 500),
    CONSTRAINT chk_manual_journal_revision_external_reference
        CHECK (external_reference IS NULL OR (char_length(external_reference) BETWEEN 1 AND 100
            AND external_reference ~ '[^[:space:]]')),
    CONSTRAINT chk_manual_journal_revision_lines
        CHECK (jsonb_typeof(lines_jsonb) = 'array'
            AND jsonb_array_length(lines_jsonb) = line_count)
);

COMMENT ON TABLE manual_journal_revision IS
    'Each version of a manual-journal draft that an amendment replaced, written in the '
    'amendment''s transaction before the draft is overwritten; the current version stays on '
    'manual_journal. Append-only to the application role. Free text lives here, never in '
    'audit_event, whose journal.amend_manual row names the replaced row version only (#366, #387). '
    'Read under journal.view.';
COMMENT ON COLUMN manual_journal_revision.replaced_row_version IS
    'The draft''s row_version when it was replaced: the audit row''s amendedFromRowVersion.';
COMMENT ON COLUMN manual_journal_revision.lines_jsonb IS
    'The replaced lines in line order: lineNumber, glAccountId, direction, amount (a decimal '
    'string, never a JSON number), currencyCode, narrative.';

-- ---------------------------------------------------------------------------------------------
-- The application role: SELECT and INSERT only
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE gl_account_daily_balance_rebuild, '
        'manual_journal_revision FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE gl_account_daily_balance_rebuild, '
        'manual_journal_revision TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    tbl text;
BEGIN
    FOREACH tbl IN ARRAY ARRAY['gl_account_daily_balance_rebuild', 'manual_journal_revision']
    LOOP
        IF NOT EXISTS (
            SELECT 1 FROM pg_tables
            WHERE schemaname = 'public' AND tablename = tbl AND tableowner = current_user
        ) THEN
            RAISE EXCEPTION 'V43: % is not owned by %', tbl, current_user;
        END IF;
        IF has_table_privilege(app_role, tbl, 'UPDATE')
            OR has_any_column_privilege(app_role, tbl, 'UPDATE')
            OR has_table_privilege(app_role, tbl, 'DELETE')
            OR has_table_privilege(app_role, tbl, 'TRUNCATE')
            OR has_table_privilege(app_role, tbl, 'REFERENCES')
            OR has_table_privilege(app_role, tbl, 'TRIGGER')
            OR NOT has_table_privilege(app_role, tbl, 'SELECT')
            OR NOT has_table_privilege(app_role, tbl, 'INSERT') THEN
            RAISE EXCEPTION 'V43: % must hold exactly SELECT and INSERT on %', app_role, tbl;
        END IF;
    END LOOP;
END $$;
