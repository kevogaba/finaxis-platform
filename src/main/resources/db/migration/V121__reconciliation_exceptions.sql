-- Issue #579 (E4.13, epic #566): what the statements and the books do not agree on.
-- Design authority: docs/database/payments-erd.md ("Exceptions (#579)") and ADR 0067 (M8, M9, M13).
-- If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS, in three parts.
--   1. reconciliation_exception: one line, receipt, payout, transfer or statement that is not
--      explained, since when, by when it has to be, and how it was settled.
--   2. settlement_account.reconciled_from: the day from which the statements of an account are
--      matched. What was booked before it is in the opening balance.
--      statement_line.payout_batch_id: a bank may take the money of a payment file as one amount.
--   3. The permission section (from the marker to the end): one code (id 027 of the
--      45000000-... block), its view requirement and its grants to the administrator roles
--      (V23's rule). statement.view (V115) reads the table.
--
-- INDEPENDENCE of who settles an exception is the service's rule, behind the tenant's switch
-- (ADR 0066): a row settled by somebody who was involved has to say so.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT, and a
-- column-level UPDATE of the settlement. What the exception is about is never rewritten. No DELETE.
--
-- RE-RUNS. Parts 1 and 2 are not re-runnable (the pre-condition refuses a second run). Part 3 is
-- idempotent (ON CONFLICT DO NOTHING) and ReconciliationPermissionMigrationTests re-runs it alone.
-- Pre- and post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent). Both existing tables gain a nullable column,
-- which rewrites nothing, and accounts in use get the business date of their approval, so it is safe on
-- tenants in use.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V121: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.suspense_item') IS NULL THEN
        RAISE EXCEPTION 'V121 expects suspense_item (V119)';
    END IF;
    IF pg_catalog.to_regclass('public.reconciliation_exception') IS NOT NULL THEN
        RAISE EXCEPTION 'V121: reconciliation_exception already exists';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id = '45000000-0000-0000-0000-000000000027'
           OR permission_code = 'reconciliation_exception.resolve'
    ) THEN
        RAISE EXCEPTION 'V121: 45000000-...-027 or its code is already taken';
    END IF;
END $$;

ALTER TABLE public.settlement_account ADD COLUMN reconciled_from DATE;

-- The business date on which it was approved, which the clock may be ahead of: the last date
-- recorded by then, or what the first later change moved from, or the date that never moved.
UPDATE public.settlement_account sa
SET reconciled_from = COALESCE(
    (SELECT h.to_business_date
     FROM public.business_date_history h
     WHERE h.organisation_id = sa.organisation_id AND h.occurred_at <= sa.decided_at
     ORDER BY h.occurred_at DESC, h.id DESC
     LIMIT 1),
    (SELECT h.from_business_date
     FROM public.business_date_history h
     WHERE h.organisation_id = sa.organisation_id AND h.occurred_at > sa.decided_at
     ORDER BY h.occurred_at, h.id
     LIMIT 1),
    (SELECT bd.current_business_date
     FROM public.business_date bd
     WHERE bd.organisation_id = sa.organisation_id),
    sa.decided_at::date)
WHERE sa.status IN ('APPROVED', 'CLOSED');

ALTER TABLE public.settlement_account
    ADD CONSTRAINT chk_settlement_account_reconciled_from
        CHECK (reconciled_from IS NULL OR status IN ('APPROVED', 'CLOSED'));

ALTER TABLE public.statement_line
    ADD COLUMN payout_batch_id UUID,
    ADD CONSTRAINT fk_statement_line_payout_batch
        FOREIGN KEY (organisation_id, payout_batch_id)
        REFERENCES public.payout_batch (organisation_id, id),
    DROP CONSTRAINT chk_statement_line_match,
    ADD CONSTRAINT chk_statement_line_match CHECK (
        num_nonnulls(receipt_id, payout_instruction_id, cash_transfer_id, payout_batch_id)
            = CASE WHEN match_status IN ('MATCHED', 'CREATED_RECEIPT') THEN 1 ELSE 0 END
        AND (match_status <> 'CREATED_RECEIPT' OR receipt_id IS NOT NULL)
        AND (payout_batch_id IS NULL OR direction = 'OUT')
        AND (matched_at IS NULL) = (match_status = 'UNMATCHED'));

-- One line each way proves one thing: its money moved, or came back.
CREATE UNIQUE INDEX uq_statement_line_receipt
    ON public.statement_line (organisation_id, receipt_id, direction)
    WHERE receipt_id IS NOT NULL;
CREATE UNIQUE INDEX uq_statement_line_payout_instruction
    ON public.statement_line (organisation_id, payout_instruction_id, direction)
    WHERE payout_instruction_id IS NOT NULL;
CREATE UNIQUE INDEX uq_statement_line_cash_transfer
    ON public.statement_line (organisation_id, cash_transfer_id, direction)
    WHERE cash_transfer_id IS NOT NULL;
CREATE UNIQUE INDEX uq_statement_line_payout_batch
    ON public.statement_line (organisation_id, payout_batch_id)
    WHERE payout_batch_id IS NOT NULL;

CREATE TABLE public.reconciliation_exception (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    reason TEXT NOT NULL,
    settlement_account_id UUID NOT NULL,
    statement_line_id UUID,
    receipt_id UUID,
    payout_instruction_id UUID,
    cash_transfer_id UUID,
    statement_import_id UUID,
    status TEXT NOT NULL,
    opened_on DATE NOT NULL,
    resolve_by DATE,
    escalate_on DATE,
    escalated_on DATE,
    resolved_by UUID,
    resolved_at TIMESTAMPTZ,
    resolution TEXT,
    resolution_journal_id UUID,
    resolution_note TEXT,
    independence_waived BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_reconciliation_exception_guid UNIQUE (guid),
    CONSTRAINT uq_reconciliation_exception_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_reconciliation_exception_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_reconciliation_exception_account
        FOREIGN KEY (organisation_id, settlement_account_id)
        REFERENCES public.settlement_account (organisation_id, id),
    CONSTRAINT fk_reconciliation_exception_line
        FOREIGN KEY (organisation_id, statement_line_id)
        REFERENCES public.statement_line (organisation_id, id),
    CONSTRAINT fk_reconciliation_exception_receipt
        FOREIGN KEY (organisation_id, receipt_id)
        REFERENCES public.receipt (organisation_id, id),
    CONSTRAINT fk_reconciliation_exception_payout
        FOREIGN KEY (organisation_id, payout_instruction_id)
        REFERENCES public.payout_instruction (organisation_id, id),
    CONSTRAINT fk_reconciliation_exception_transfer
        FOREIGN KEY (organisation_id, cash_transfer_id)
        REFERENCES public.cash_transfer (organisation_id, id),
    CONSTRAINT fk_reconciliation_exception_import
        FOREIGN KEY (organisation_id, settlement_account_id, statement_import_id)
        REFERENCES public.statement_import (organisation_id, settlement_account_id, id),
    CONSTRAINT fk_reconciliation_exception_journal
        FOREIGN KEY (organisation_id, resolution_journal_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT chk_reconciliation_exception_subject CHECK (CASE reason
        WHEN 'UNEXPLAINED_IN' THEN statement_line_id IS NOT NULL
            AND num_nonnulls(receipt_id, payout_instruction_id, cash_transfer_id,
                statement_import_id) = 0
        WHEN 'UNEXPLAINED_OUT' THEN statement_line_id IS NOT NULL
            AND num_nonnulls(receipt_id, payout_instruction_id, cash_transfer_id,
                statement_import_id) = 0
        WHEN 'AMOUNT_DIFFERS' THEN statement_line_id IS NOT NULL
            AND num_nonnulls(receipt_id, payout_instruction_id) = 1
            AND num_nonnulls(cash_transfer_id, statement_import_id) = 0
        WHEN 'NOT_ON_STATEMENT' THEN
            num_nonnulls(receipt_id, payout_instruction_id, cash_transfer_id) = 1
            AND num_nonnulls(statement_line_id, statement_import_id) = 0
        WHEN 'TRANSFER_OVERDUE' THEN cash_transfer_id IS NOT NULL
            AND num_nonnulls(statement_line_id, receipt_id, payout_instruction_id,
                statement_import_id) = 0
        WHEN 'BALANCE_DIFFERS' THEN statement_import_id IS NOT NULL
            AND num_nonnulls(statement_line_id, receipt_id, payout_instruction_id,
                cash_transfer_id) = 0
        ELSE FALSE
    END),
    CONSTRAINT chk_reconciliation_exception_status CHECK (status IN ('OPEN', 'RESOLVED')),
    -- A pack that gives one number of days may leave the other out.
    CONSTRAINT chk_reconciliation_exception_dates
        CHECK ((resolve_by IS NULL OR resolve_by >= opened_on)
            AND (escalate_on IS NULL OR escalate_on >= COALESCE(resolve_by, opened_on))),
    CONSTRAINT chk_reconciliation_exception_escalated
        CHECK (escalated_on IS NULL OR (escalate_on IS NOT NULL AND escalated_on > escalate_on)),
    -- What settled itself, because a line, an arrival or an undoing came after all, names nobody.
    CONSTRAINT chk_reconciliation_exception_resolved
        CHECK ((status = 'RESOLVED') = (resolved_at IS NOT NULL)
            AND (status = 'RESOLVED') = (resolution IS NOT NULL)
            AND (resolved_by IS NULL OR status = 'RESOLVED')
            AND (resolution_note IS NOT NULL) = (resolved_by IS NOT NULL)),
    CONSTRAINT chk_reconciliation_exception_resolution
        CHECK (resolution IS NULL OR resolution IN (
            'MATCHED', 'JOURNAL_POSTED', 'REVERSED', 'PROVIDER_CORRECTED', 'ACCEPTED')),
    CONSTRAINT chk_reconciliation_exception_journal
        CHECK ((resolution IS NOT DISTINCT FROM 'JOURNAL_POSTED')
            = (resolution_journal_id IS NOT NULL)),
    CONSTRAINT chk_reconciliation_exception_note
        CHECK (resolution_note IS NULL OR (char_length(resolution_note) BETWEEN 1 AND 500
            AND resolution_note ~ '[^[:space:]]')),
    CONSTRAINT chk_reconciliation_exception_waived
        CHECK (NOT independence_waived OR resolved_by IS NOT NULL),
    CONSTRAINT chk_reconciliation_exception_row_version CHECK (row_version >= 0)
);

-- One open exception for each thing. An account that does not balance has one, however many
-- statements say so, so its age is not lost.
CREATE UNIQUE INDEX uq_reconciliation_exception_open_line
    ON public.reconciliation_exception (organisation_id, statement_line_id)
    WHERE status = 'OPEN' AND statement_line_id IS NOT NULL;
CREATE UNIQUE INDEX uq_reconciliation_exception_open_subject
    ON public.reconciliation_exception
        (organisation_id, reason, receipt_id, payout_instruction_id, cash_transfer_id)
    NULLS NOT DISTINCT
    WHERE status = 'OPEN' AND reason IN ('NOT_ON_STATEMENT', 'TRANSFER_OVERDUE');
CREATE UNIQUE INDEX uq_reconciliation_exception_open_balance
    ON public.reconciliation_exception (organisation_id, settlement_account_id)
    WHERE status = 'OPEN' AND reason = 'BALANCE_DIFFERS';

-- One journal explains one line.
CREATE UNIQUE INDEX uq_reconciliation_exception_journal
    ON public.reconciliation_exception (organisation_id, resolution_journal_id)
    WHERE resolution_journal_id IS NOT NULL;

CREATE INDEX idx_reconciliation_exception_opened
    ON public.reconciliation_exception (organisation_id, status, opened_on);

COMMENT ON TABLE public.reconciliation_exception IS
    'What the statements of a settlement account and the books do not agree on (ADR 0067 M13).';
COMMENT ON COLUMN public.reconciliation_exception.resolved_by IS
    'Who settled it; null when what was missing came after all.';
COMMENT ON COLUMN public.reconciliation_exception.independence_waived IS
    'Whoever settled it was involved, and the tenant had switched that check off.';
COMMENT ON COLUMN public.settlement_account.reconciled_from IS
    'The business date the account came into use; earlier lines are in the opening balance.';
COMMENT ON COLUMN public.statement_line.payout_batch_id IS
    'The payment file whose money the bank took as one amount.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.reconciliation_exception FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.reconciliation_exception TO %I',
        app_role);
    EXECUTE format('GRANT UPDATE (escalated_on, independence_waived, resolution, '
        || 'resolution_journal_id, resolution_note, resolved_at, resolved_by, row_version, '
        || 'status, updated_at, updated_by)'
        || ' ON TABLE public.reconciliation_exception TO %I', app_role);
    EXECUTE format('GRANT UPDATE (payout_batch_id) ON TABLE public.statement_line TO %I',
        app_role);
    EXECUTE format('GRANT UPDATE (reconciled_from) ON TABLE public.settlement_account TO %I',
        app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    checked CONSTANT text := 'public.reconciliation_exception';
    privilege text;
    updatable text[];
BEGIN
    IF NOT pg_catalog.has_table_privilege(app_role, checked, 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, checked, 'INSERT')
    THEN
        RAISE EXCEPTION 'V121 post-condition failed: % must hold SELECT, INSERT on %',
            app_role, checked;
    END IF;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
    LOOP
        IF pg_catalog.has_table_privilege(app_role, checked, privilege) THEN
            RAISE EXCEPTION 'V121 post-condition failed: % holds table-level % on %',
                app_role, privilege, checked;
        END IF;
    END LOOP;
    SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name::text COLLATE "C")
    INTO updatable
    FROM information_schema.columns c
    WHERE c.table_schema = 'public' AND c.table_name = 'reconciliation_exception'
      AND pg_catalog.has_column_privilege(app_role, checked, c.column_name, 'UPDATE');
    IF updatable IS DISTINCT FROM ARRAY['escalated_on', 'independence_waived', 'resolution',
        'resolution_journal_id', 'resolution_note', 'resolved_at', 'resolved_by', 'row_version',
        'status', 'updated_at', 'updated_by']::text[]
    THEN
        RAISE EXCEPTION 'V121 post-condition failed: % may update % on %',
            app_role, updatable, checked;
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permission (ADR 0067, block 45000000-..., module payments)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('45000000-0000-0000-0000-000000000027', 'reconciliation_exception.resolve',
     'Settle reconciliation exceptions', 'payments',
     'Settle what the statements and the books do not agree on.',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view
    ON required_view.permission_code = 'statement.view'
WHERE mutation.permission_code = 'reconciliation_exception.resolve'
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue, and every seeded tenant administrator and the
-- bootstrap local-admin hold it (V23's rule). No other seeded bundle receives it.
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
  AND p.permission_code = 'reconciliation_exception.resolve'
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    codes CONSTANT text[] := ARRAY['reconciliation_exception.resolve'];
    seeded BIGINT;
    paired BIGINT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded FROM public.permission
    WHERE module_code = 'payments' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND kind = 'MUTATION'
      AND id = '45000000-0000-0000-0000-000000000027'
      AND permission_code = 'reconciliation_exception.resolve' AND risk_level = 'HIGH';
    IF seeded <> 1 THEN
        RAISE EXCEPTION 'V121 post-condition failed: the permission is not seeded as '
            'planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE m.permission_code = ANY (codes)
      AND v.permission_code = 'statement.view';
    IF paired <> 1 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code = ANY (codes)) <> 1 THEN
        RAISE EXCEPTION 'V121 post-condition failed: expected exactly one view requirement, '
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
           WHERE rp.role_id = r.id AND p.permission_code = ANY (codes)) <> 1;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V121 post-condition failed: % administrator role(s) lack it', missing;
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
        RAISE EXCEPTION 'V121 post-condition failed: % grant(s) sit outside the administrator '
            'roles', widened;
    END IF;
END $$;
