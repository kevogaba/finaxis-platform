-- Issue #571 (E4.5, epic #566): statement imports and their lines.
-- Design authority: docs/database/payments-erd.md ("Statements (#571)") and ADR 0067 (M9).
-- If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS, in two parts.
--   1. statement_import (one uploaded file of a settlement account and what became of it) and
--      statement_line (its transactions, each kept once however many files repeat it).
--   2. The permission section (from the marker to the end): two codes (ids 011 and 012 of the
--      45000000-... block), their view requirement and their grants to the administrator roles
--      (V23's rule).
--
-- FOR LATER. The match columns of a line are written by #573 and #579. receipt_id and
-- payout_instruction_id get their foreign keys with the tables they name.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT on both,
-- and a column-level UPDATE of an import's outcome, and of a line's match, envelope and payer index
-- (key rotation and erasure). What the provider stated is never rewritten. No DELETE.
--
-- RE-RUNS. Part 1 is not re-runnable (the pre-condition refuses a second run). Part 2 is
-- idempotent (ON CONFLICT DO NOTHING) and its test re-runs it alone
-- (StatementPermissionMigrationTests). Pre- and post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent). It adds tables only, so it is safe on tenants
-- in use.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    existing text[];
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V115: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.cash_transfer') IS NULL THEN
        RAISE EXCEPTION 'V115 expects cash_transfer (V114)';
    END IF;
    SELECT pg_catalog.array_agg(t ORDER BY t) INTO existing
    FROM unnest(ARRAY['statement_import', 'statement_line']) AS t
    WHERE pg_catalog.to_regclass('public.' || t) IS NOT NULL;
    IF existing IS NOT NULL THEN
        RAISE EXCEPTION 'V115: tables % already exist', array_to_string(existing, ', ');
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id IN ('45000000-0000-0000-0000-000000000011',
                     '45000000-0000-0000-0000-000000000012')
           OR permission_code IN ('statement.view', 'statement.import')
    ) THEN
        RAISE EXCEPTION 'V115: 45000000-...-011, -012 or one of its codes is already taken';
    END IF;
END $$;

CREATE TABLE public.statement_import (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    settlement_account_id UUID NOT NULL,
    file_profile_id UUID NOT NULL,
    stored_object_id UUID NOT NULL,
    content_digest BYTEA NOT NULL,
    period_from DATE NOT NULL,
    period_to DATE NOT NULL,
    status TEXT NOT NULL,
    closing_balance NUMERIC(23, 6),
    line_count INTEGER,
    new_line_count INTEGER,
    findings JSONB,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_statement_import_guid UNIQUE (guid),
    CONSTRAINT uq_statement_import_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_statement_import_account UNIQUE (organisation_id, settlement_account_id, id),
    CONSTRAINT uq_statement_import_stored_object UNIQUE (organisation_id, stored_object_id),
    CONSTRAINT fk_statement_import_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_statement_import_account
        FOREIGN KEY (organisation_id, settlement_account_id)
        REFERENCES public.settlement_account (organisation_id, id),
    CONSTRAINT fk_statement_import_profile
        FOREIGN KEY (organisation_id, file_profile_id)
        REFERENCES public.file_profile (organisation_id, id),
    CONSTRAINT fk_statement_import_stored_object
        FOREIGN KEY (organisation_id, stored_object_id)
        REFERENCES public.stored_object (organisation_id, id),
    CONSTRAINT chk_statement_import_digest CHECK (octet_length(content_digest) = 32),
    CONSTRAINT chk_statement_import_period CHECK (period_from <= period_to),
    CONSTRAINT chk_statement_import_status
        CHECK (status IN ('UPLOADED', 'PARSED', 'REFUSED', 'MATCHED')),
    CONSTRAINT chk_statement_import_counts CHECK (
        CASE
            WHEN status IN ('PARSED', 'MATCHED') THEN
                line_count IS NOT NULL AND new_line_count IS NOT NULL
                AND new_line_count BETWEEN 0 AND line_count
            ELSE num_nonnulls(line_count, new_line_count, closing_balance) = 0
        END),
    CONSTRAINT chk_statement_import_findings CHECK (
        CASE
            WHEN status <> 'REFUSED' THEN findings IS NULL
            WHEN jsonb_typeof(findings) = 'array' THEN
                jsonb_array_length(findings) BETWEEN 1 AND 100
            ELSE FALSE
        END),
    CONSTRAINT chk_statement_import_row_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_statement_import_digest
    ON public.statement_import (organisation_id, settlement_account_id, content_digest)
    WHERE status <> 'REFUSED';

CREATE INDEX idx_statement_import_period
    ON public.statement_import (organisation_id, settlement_account_id, period_to DESC);

CREATE TABLE public.statement_line (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    settlement_account_id UUID NOT NULL,
    statement_import_id UUID NOT NULL,
    line_number INTEGER NOT NULL,
    booked_on DATE NOT NULL,
    value_date DATE NOT NULL,
    direction TEXT NOT NULL,
    amount NUMERIC(23, 6) NOT NULL,
    reference TEXT,
    occurrence INTEGER NOT NULL,
    details_enc TEXT,
    payer_index BYTEA,
    match_status TEXT NOT NULL,
    receipt_id UUID,
    payout_instruction_id UUID,
    cash_transfer_id UUID,
    matched_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    CONSTRAINT uq_statement_line_guid UNIQUE (guid),
    CONSTRAINT uq_statement_line_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_statement_line_number
        UNIQUE (organisation_id, statement_import_id, line_number),
    CONSTRAINT uq_statement_line_identity
        UNIQUE NULLS NOT DISTINCT (organisation_id, settlement_account_id, booked_on, direction,
            amount, reference, occurrence),
    CONSTRAINT fk_statement_line_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_statement_line_import
        FOREIGN KEY (organisation_id, settlement_account_id, statement_import_id)
        REFERENCES public.statement_import (organisation_id, settlement_account_id, id),
    CONSTRAINT fk_statement_line_cash_transfer
        FOREIGN KEY (organisation_id, cash_transfer_id)
        REFERENCES public.cash_transfer (organisation_id, id),
    CONSTRAINT chk_statement_line_number CHECK (line_number > 0),
    CONSTRAINT chk_statement_line_direction CHECK (direction IN ('IN', 'OUT')),
    CONSTRAINT chk_statement_line_amount CHECK (amount > 0),
    CONSTRAINT chk_statement_line_reference
        CHECK (char_length(reference) BETWEEN 1 AND 100 AND reference ~ '[^[:space:]]'),
    CONSTRAINT chk_statement_line_occurrence CHECK (occurrence >= 1),
    CONSTRAINT chk_statement_line_details_enc CHECK (char_length(details_enc) > 0),
    CONSTRAINT chk_statement_line_payer_index CHECK (octet_length(payer_index) = 32),
    CONSTRAINT chk_statement_line_match_status
        CHECK (match_status IN
            ('UNMATCHED', 'MATCHED', 'CREATED_RECEIPT', 'EXPLAINED', 'IGNORED')),
    CONSTRAINT chk_statement_line_match CHECK (
        num_nonnulls(receipt_id, payout_instruction_id, cash_transfer_id)
            = CASE WHEN match_status IN ('MATCHED', 'CREATED_RECEIPT') THEN 1 ELSE 0 END
        AND (match_status <> 'CREATED_RECEIPT' OR receipt_id IS NOT NULL)
        AND (matched_at IS NULL) = (match_status = 'UNMATCHED'))
);

CREATE INDEX idx_statement_line_unmatched
    ON public.statement_line (organisation_id, settlement_account_id, booked_on)
    WHERE match_status = 'UNMATCHED';

COMMENT ON TABLE public.statement_import IS
    'One statement file of a settlement account (ADR 0067 M9). It is read whole or refused.';
COMMENT ON TABLE public.statement_line IS
    'One transaction as the provider states it, kept once however many files repeat it (M9).';
COMMENT ON COLUMN public.statement_line.details_enc IS
    'Narrative, other party and member number, sealed by the tenant data key.';
COMMENT ON COLUMN public.statement_line.occurrence IS
    'Which of the equal lines of its file this is, so two equal payments are both kept.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.statement_import FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.statement_import TO %I', app_role);
    EXECUTE format('GRANT UPDATE (status, closing_balance, line_count, new_line_count, findings, '
        || 'updated_at, updated_by, row_version)'
        || ' ON TABLE public.statement_import TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.statement_line FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.statement_line TO %I', app_role);
    EXECUTE format('GRANT UPDATE (match_status, receipt_id, payout_instruction_id, '
        || 'cash_transfer_id, matched_at, details_enc, payer_index)'
        || ' ON TABLE public.statement_line TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    checked record;
    privilege text;
    updatable text[];
BEGIN
    FOR checked IN
        SELECT 'statement_import' AS name,
            ARRAY['closing_balance', 'findings', 'line_count', 'new_line_count', 'row_version',
            'status', 'updated_at', 'updated_by']::text[] AS columns
        UNION ALL
        SELECT 'statement_line',
            ARRAY['cash_transfer_id', 'details_enc', 'match_status', 'matched_at',
            'payer_index', 'payout_instruction_id', 'receipt_id']::text[]
    LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, 'INSERT')
        THEN
            RAISE EXCEPTION 'V115 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, checked.name;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, privilege) THEN
                RAISE EXCEPTION 'V115 post-condition failed: % holds table-level % on %',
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
            RAISE EXCEPTION 'V115 post-condition failed: % may update % on %',
                app_role, updatable, checked.name;
        END IF;
    END LOOP;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permissions (ADR 0067, block 45000000-..., module payments)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('45000000-0000-0000-0000-000000000011', 'statement.view',
     'View statements', 'payments',
     'Read imported bank and mobile-money statements and their lines, which may name the people '
     'who paid (ADR 0067 M9).',
     'MEDIUM', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('45000000-0000-0000-0000-000000000012', 'statement.import',
     'Import statements', 'payments',
     'Upload the statement file of a settlement account (ADR 0067 M9).',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'statement.view'
WHERE mutation.permission_code = 'statement.import'
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue, and every seeded tenant administrator and the
-- bootstrap local-admin hold both codes (V23's rule). No other seeded bundle receives one.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT r.organisation_id, r.id, p.id, NOW(), NOW(), NOW()
FROM role r
CROSS JOIN permission p
WHERE r.system_role
  AND (
      r.id = '50000000-0000-0000-0000-000000000001'
      OR (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
          AND (r.role_code = 'TENANT_ADMIN'
               OR (r.role_code = 'local-admin'
                   AND r.organisation_id = '22222222-2222-2222-2222-222222222222')))
  )
  AND p.permission_code IN ('statement.view', 'statement.import')
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    codes CONSTANT text[] := ARRAY['statement.view', 'statement.import'];
    seeded BIGINT;
    paired BIGINT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded FROM public.permission
    WHERE module_code = 'payments' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND ((id = '45000000-0000-0000-0000-000000000011'
            AND permission_code = 'statement.view'
            AND kind = 'VIEW' AND risk_level = 'MEDIUM')
        OR (id = '45000000-0000-0000-0000-000000000012'
            AND permission_code = 'statement.import'
            AND kind = 'MUTATION' AND risk_level = 'MEDIUM'));
    IF seeded <> 2 THEN
        RAISE EXCEPTION 'V115 post-condition failed: both permissions are not seeded as '
            'planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE v.permission_code = 'statement.view' AND m.permission_code = ANY (codes);
    IF paired <> 1 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code = ANY (codes)) <> 1 THEN
        RAISE EXCEPTION 'V115 post-condition failed: expected exactly one view requirement, '
            'found %', paired;
    END IF;

    SELECT COUNT(*) INTO missing
    FROM public.role r
    WHERE r.system_role
      AND (r.id = '50000000-0000-0000-0000-000000000001'
           OR (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222'))))
      AND (SELECT COUNT(*) FROM public.role_permission rp
           JOIN public.permission p ON p.id = rp.permission_id
           WHERE rp.role_id = r.id AND p.permission_code = ANY (codes)) <> 2;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V115 post-condition failed: % administrator role(s) lack a code', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code = ANY (codes)
      AND r.system_role
      AND r.id <> '50000000-0000-0000-0000-000000000001'
      AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222')));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V115 post-condition failed: % grant(s) sit outside the administrator '
            'roles', widened;
    END IF;
END $$;
