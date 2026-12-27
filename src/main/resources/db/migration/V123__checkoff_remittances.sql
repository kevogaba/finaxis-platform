-- Issue #581 (E4.15, epic #566): what an employer says it deducted, and its payment.
-- Design authority: docs/database/payments-erd.md ("Check-off (#575, #581)") and ADR 0067 (M15).
-- If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS, in three parts.
--   1. checkoff_remittance (one file of an employer for one month, the payment it explains and the
--      decision when that payment is short) and checkoff_remittance_line (one person in it, how
--      it differs from the schedule, and the receipt that credited them).
--   2. An employer's money. suspense_resolution may say that unidentified money is an employer's
--      (kind EMPLOYER, employer_id), and the application role may then write receipt.employer_id,
--      which V117 kept from it.
--   3. The permission section (from the marker to the end): checkoff.approve (id 028 of the
--      45000000-... block), its view requirement and its grants to the administrator roles (V23's
--      rule).
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT on both
-- tables, a column-level UPDATE of a remittance's outcome and decision, and of a line's variance,
-- unpaid part, receipt and payroll number (erasure and key rotation). What the file says is never
-- rewritten. No DELETE.
--
-- RE-RUNS. Parts 1 and 2 are not re-runnable (the pre-condition refuses a second run). Part 3 is
-- idempotent (ON CONFLICT DO NOTHING) and its test re-runs it alone
-- (CheckoffApprovalPermissionMigrationTests). Pre- and post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent). The checks on suspense_resolution are only
-- loosened, so every row of a tenant in use passes them.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    existing text[];
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V123: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.checkoff_cycle') IS NULL
        OR pg_catalog.to_regclass('public.suspense_resolution') IS NULL
    THEN
        RAISE EXCEPTION 'V123 expects checkoff_cycle (V118) and suspense_resolution (V119)';
    END IF;
    SELECT pg_catalog.array_agg(t ORDER BY t) INTO existing
    FROM unnest(ARRAY['checkoff_remittance', 'checkoff_remittance_line']) AS t
    WHERE pg_catalog.to_regclass('public.' || t) IS NOT NULL;
    IF existing IS NOT NULL THEN
        RAISE EXCEPTION 'V123: tables % already exist', array_to_string(existing, ', ');
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id = '45000000-0000-0000-0000-000000000028' OR permission_code = 'checkoff.approve'
    ) THEN
        RAISE EXCEPTION 'V123: 45000000-...-028 or checkoff.approve is already taken';
    END IF;
END $$;

CREATE TABLE public.checkoff_remittance (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    checkoff_cycle_id UUID NOT NULL,
    file_profile_id UUID NOT NULL,
    stored_object_id UUID NOT NULL,
    content_digest BYTEA NOT NULL,
    status TEXT NOT NULL,
    findings JSONB,
    line_count INTEGER,
    file_amount NUMERIC(23, 6),
    unpaid_count INTEGER,
    unpaid_amount NUMERIC(23, 6),
    receipt_id UUID,
    proposed_by UUID,
    proposed_at TIMESTAMPTZ,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    self_approved BOOLEAN NOT NULL DEFAULT FALSE,
    credited_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_checkoff_remittance_guid UNIQUE (guid),
    CONSTRAINT uq_checkoff_remittance_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_checkoff_remittance_stored_object UNIQUE (organisation_id, stored_object_id),
    CONSTRAINT fk_checkoff_remittance_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_checkoff_remittance_cycle
        FOREIGN KEY (organisation_id, checkoff_cycle_id)
        REFERENCES public.checkoff_cycle (organisation_id, id),
    CONSTRAINT fk_checkoff_remittance_profile
        FOREIGN KEY (organisation_id, file_profile_id)
        REFERENCES public.file_profile (organisation_id, id),
    CONSTRAINT fk_checkoff_remittance_stored_object
        FOREIGN KEY (organisation_id, stored_object_id)
        REFERENCES public.stored_object (organisation_id, id),
    CONSTRAINT fk_checkoff_remittance_receipt
        FOREIGN KEY (organisation_id, receipt_id)
        REFERENCES public.receipt (organisation_id, id),
    CONSTRAINT chk_checkoff_remittance_digest CHECK (octet_length(content_digest) = 32),
    CONSTRAINT chk_checkoff_remittance_status CHECK (status IN (
        'UPLOADED', 'REFUSED', 'READ', 'PENDING', 'APPROVED', 'CREDITED', 'REJECTED',
        'WITHDRAWN')),
    CONSTRAINT chk_checkoff_remittance_findings
        CHECK ((status = 'REFUSED') = (findings IS NOT NULL)
            AND (findings IS NULL OR CASE
                WHEN jsonb_typeof(findings) = 'array'
                    THEN jsonb_array_length(findings) BETWEEN 1 AND 100
                ELSE FALSE
            END)),
    -- What the file says is there once it was read.
    CONSTRAINT chk_checkoff_remittance_content
        CHECK (num_nonnulls(line_count, file_amount)
                = CASE WHEN status IN ('UPLOADED', 'REFUSED') THEN 0 ELSE 2 END
            AND line_count > 0 AND file_amount > 0),
    -- The payment it explains, and who that leaves unpaid.
    CONSTRAINT chk_checkoff_remittance_payment
        CHECK (CASE
                WHEN status IN ('UPLOADED', 'REFUSED', 'READ') THEN
                    num_nonnulls(receipt_id, unpaid_count, unpaid_amount) = 0
                WHEN status = 'WITHDRAWN' THEN
                    num_nonnulls(receipt_id, unpaid_count, unpaid_amount) IN (0, 3)
                ELSE num_nonnulls(receipt_id, unpaid_count, unpaid_amount) = 3
            END
            AND unpaid_count >= 0 AND unpaid_amount >= 0
            AND (unpaid_count > 0) = (unpaid_amount > 0)
            AND unpaid_amount < file_amount),
    -- Only a payment that is short is a request, which another person decides on.
    CONSTRAINT chk_checkoff_remittance_proposal
        CHECK (num_nonnulls(proposed_by, proposed_at) IN (0, 2)
            AND CASE
                WHEN status IN ('UPLOADED', 'REFUSED', 'READ') THEN proposed_by IS NULL
                WHEN status IN ('PENDING', 'REJECTED') THEN proposed_by IS NOT NULL
                WHEN status = 'WITHDRAWN' THEN (proposed_by IS NULL) = (receipt_id IS NULL)
                ELSE (proposed_by IS NOT NULL) = (unpaid_count > 0)
            END),
    CONSTRAINT chk_checkoff_remittance_decision
        CHECK (num_nonnulls(decided_by, decided_at) IN (0, 2)
            AND CASE
                WHEN status IN ('REJECTED', 'WITHDRAWN') THEN decided_by IS NOT NULL
                WHEN status IN ('APPROVED', 'CREDITED') THEN
                    (decided_by IS NOT NULL) = (unpaid_count > 0)
                ELSE decided_by IS NULL
            END),
    CONSTRAINT chk_checkoff_remittance_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_checkoff_remittance_second_actor
        CHECK (status <> 'REJECTED' OR decided_by <> proposed_by),
    CONSTRAINT chk_checkoff_remittance_withdrawn
        CHECK (status <> 'WITHDRAWN' OR proposed_by IS NULL OR decided_by = proposed_by),
    -- A tenant may let the person who asked approve (ADR 0066); the row then has to say so.
    CONSTRAINT chk_checkoff_remittance_self_approved
        CHECK (self_approved = (status IN ('APPROVED', 'CREDITED')
            AND decided_by IS NOT NULL AND decided_by = proposed_by)),
    CONSTRAINT chk_checkoff_remittance_credited
        CHECK ((status = 'CREDITED') = (credited_at IS NOT NULL)),
    CONSTRAINT chk_checkoff_remittance_row_version CHECK (row_version >= 0)
);

-- One file at a time is worked on in a cycle, the same file counts once, and one payment is
-- explained once.
CREATE UNIQUE INDEX uq_checkoff_remittance_undecided
    ON public.checkoff_remittance (organisation_id, checkoff_cycle_id)
    WHERE status IN ('UPLOADED', 'READ', 'PENDING', 'APPROVED');

CREATE UNIQUE INDEX uq_checkoff_remittance_content
    ON public.checkoff_remittance (organisation_id, checkoff_cycle_id, content_digest)
    WHERE status NOT IN ('REFUSED', 'REJECTED', 'WITHDRAWN');

CREATE UNIQUE INDEX uq_checkoff_remittance_receipt
    ON public.checkoff_remittance (organisation_id, receipt_id)
    WHERE receipt_id IS NOT NULL AND status NOT IN ('REJECTED', 'WITHDRAWN');

CREATE INDEX idx_checkoff_remittance_cycle
    ON public.checkoff_remittance (organisation_id, checkoff_cycle_id, id DESC);

CREATE TABLE public.checkoff_remittance_line (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    checkoff_remittance_id UUID NOT NULL,
    line_number INTEGER,
    member_id UUID,
    payroll_number_enc TEXT,
    amount NUMERIC(23, 6) NOT NULL,
    expected_amount NUMERIC(23, 6) NOT NULL,
    unpaid_amount NUMERIC(23, 6) NOT NULL DEFAULT 0,
    variance_kind TEXT NOT NULL,
    receipt_id UUID,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    CONSTRAINT uq_checkoff_remittance_line_guid UNIQUE (guid),
    CONSTRAINT uq_checkoff_remittance_line_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_checkoff_remittance_line_number
        UNIQUE (organisation_id, checkoff_remittance_id, line_number),
    CONSTRAINT uq_checkoff_remittance_line_member
        UNIQUE (organisation_id, checkoff_remittance_id, member_id),
    CONSTRAINT uq_checkoff_remittance_line_receipt UNIQUE (organisation_id, receipt_id),
    CONSTRAINT fk_checkoff_remittance_line_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_checkoff_remittance_line_remittance
        FOREIGN KEY (organisation_id, checkoff_remittance_id)
        REFERENCES public.checkoff_remittance (organisation_id, id),
    CONSTRAINT fk_checkoff_remittance_line_member
        FOREIGN KEY (organisation_id, member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT fk_checkoff_remittance_line_receipt
        FOREIGN KEY (organisation_id, receipt_id)
        REFERENCES public.receipt (organisation_id, id),
    CONSTRAINT chk_checkoff_remittance_line_number CHECK (line_number > 0),
    CONSTRAINT chk_checkoff_remittance_line_payroll_number_enc
        CHECK (payroll_number_enc IS NULL
            OR (member_id IS NULL AND char_length(payroll_number_enc) > 0)),
    CONSTRAINT chk_checkoff_remittance_line_amounts
        CHECK (amount >= 0 AND expected_amount >= 0 AND unpaid_amount BETWEEN 0 AND amount),
    CONSTRAINT chk_checkoff_remittance_line_variance_kind CHECK (variance_kind IN (
        'NONE', 'SHORT', 'EXCESS', 'STOPPED', 'LEFT_EMPLOYMENT', 'UNKNOWN')),
    -- Nobody has the payroll number of an unknown line; whoever is missing has no line number.
    CONSTRAINT chk_checkoff_remittance_line_person
        CHECK ((variance_kind = 'UNKNOWN') = (member_id IS NULL)
            AND (line_number IS NOT NULL OR (member_id IS NOT NULL AND amount = 0))
            AND (member_id IS NOT NULL OR expected_amount = 0)),
    CONSTRAINT chk_checkoff_remittance_line_receipt
        CHECK (receipt_id IS NULL OR amount > unpaid_amount)
);

CREATE INDEX idx_checkoff_remittance_line_credit
    ON public.checkoff_remittance_line (organisation_id, checkoff_remittance_id, id)
    WHERE receipt_id IS NULL;

CREATE INDEX idx_checkoff_remittance_line_member
    ON public.checkoff_remittance_line (organisation_id, member_id)
    WHERE member_id IS NOT NULL;

-- An employer's bank transfer often comes with no name that says whose it is.
ALTER TABLE public.suspense_resolution
    ADD COLUMN employer_id UUID,
    ADD CONSTRAINT fk_suspense_resolution_employer
        FOREIGN KEY (organisation_id, employer_id)
        REFERENCES public.employer (organisation_id, id),
    DROP CONSTRAINT chk_suspense_resolution_kind,
    ADD CONSTRAINT chk_suspense_resolution_kind
        CHECK (kind IN ('IDENTIFY', 'EMPLOYER', 'REFUND')),
    DROP CONSTRAINT chk_suspense_resolution_facts,
    ADD CONSTRAINT chk_suspense_resolution_facts
        CHECK ((kind = 'IDENTIFY') = (member_id IS NOT NULL)
            AND (kind = 'EMPLOYER') = (employer_id IS NOT NULL)
            AND (kind = 'REFUND') = (refund_reference IS NOT NULL)
            AND (split IS NULL OR kind = 'IDENTIFY'));

COMMENT ON TABLE public.checkoff_remittance IS
    'What one employer says it deducted in one month, and the payment that brings it (M15).';
COMMENT ON COLUMN public.checkoff_remittance.receipt_id IS
    'The employer''s payment. What the file says less what is unpaid equals it.';
COMMENT ON COLUMN public.checkoff_remittance.created_by IS
    'Who uploaded the file, and in whose name an exact match is credited.';
COMMENT ON TABLE public.checkoff_remittance_line IS
    'What an employer deducted from one person, or why it did not (M15).';
COMMENT ON COLUMN public.checkoff_remittance_line.line_number IS
    'Where the person is in the file; null for somebody the schedule expects and the file omits.';
COMMENT ON COLUMN public.checkoff_remittance_line.payroll_number_enc IS
    'The number nobody has, as an envelope, to ask the employer about; erasure removes it.';
COMMENT ON COLUMN public.checkoff_remittance_line.expected_amount IS
    'The person''s total on the schedule, less what earlier files of the month credited.';
COMMENT ON COLUMN public.checkoff_remittance_line.unpaid_amount IS
    'The part of the amount that the employer''s payment does not cover, as staff marked it.';
COMMENT ON COLUMN public.suspense_resolution.employer_id IS
    'Whose payment it is; exactly for EMPLOYER.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.checkoff_remittance FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.checkoff_remittance TO %I', app_role);
    EXECUTE format('GRANT UPDATE (status, findings, line_count, file_amount, unpaid_count, '
        || 'unpaid_amount, receipt_id, proposed_by, proposed_at, decided_by, decided_at, '
        || 'decision_reason, self_approved, credited_at, updated_at, updated_by, row_version)'
        || ' ON TABLE public.checkoff_remittance TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.checkoff_remittance_line FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.checkoff_remittance_line TO %I',
        app_role);
    EXECUTE format('GRANT UPDATE (payroll_number_enc, receipt_id, unpaid_amount, variance_kind)'
        || ' ON TABLE public.checkoff_remittance_line TO %I', app_role);
    EXECUTE format('GRANT UPDATE (employer_id) ON TABLE public.receipt TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    checked record;
    privilege text;
    updatable text[];
BEGIN
    FOR checked IN
        SELECT 'checkoff_remittance' AS name,
            ARRAY['credited_at', 'decided_at', 'decided_by', 'decision_reason', 'file_amount',
            'findings', 'line_count', 'proposed_at', 'proposed_by', 'receipt_id', 'row_version',
            'self_approved', 'status', 'unpaid_amount', 'unpaid_count', 'updated_at',
            'updated_by']::text[] AS columns
        UNION ALL
        SELECT 'checkoff_remittance_line',
            ARRAY['payroll_number_enc', 'receipt_id', 'unpaid_amount', 'variance_kind']::text[]
        UNION ALL
        SELECT 'receipt',
            ARRAY['employer_id', 'member_id', 'payer_reference_enc', 'reversed_at',
            'row_version', 'settlement_account_id', 'split_by', 'status', 'updated_at',
            'updated_by', 'value_date']::text[]
    LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, 'INSERT')
        THEN
            RAISE EXCEPTION 'V123 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, checked.name;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, privilege) THEN
                RAISE EXCEPTION 'V123 post-condition failed: % holds table-level % on %',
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
            RAISE EXCEPTION 'V123 post-condition failed: % may update % on %',
                app_role, updatable, checked.name;
        END IF;
    END LOOP;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permission (ADR 0067, block 45000000-..., module payments)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('45000000-0000-0000-0000-000000000028', 'checkoff.approve',
     'Approve check-off', 'payments',
     'Approve or reject who stays unpaid when an employer pays less than its file says; '
     'everybody else is then credited (ADR 0067 M15).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'checkoff.view'
WHERE mutation.permission_code = 'checkoff.approve'
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue, and every seeded tenant administrator and the
-- bootstrap local-admin hold the code (V23's rule). No other seeded bundle receives it.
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
  AND p.permission_code = 'checkoff.approve'
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    codes CONSTANT text[] := ARRAY['checkoff.approve'];
    seeded BIGINT;
    paired BIGINT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded FROM public.permission
    WHERE module_code = 'payments' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND kind = 'MUTATION'
      AND id = '45000000-0000-0000-0000-000000000028'
      AND permission_code = 'checkoff.approve' AND risk_level = 'HIGH';
    IF seeded <> 1 THEN
        RAISE EXCEPTION 'V123 post-condition failed: the permission is not seeded as '
            'planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE m.permission_code = ANY (codes)
      AND v.permission_code = 'checkoff.view';
    IF paired <> 1 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code = ANY (codes)) <> 1 THEN
        RAISE EXCEPTION 'V123 post-condition failed: expected exactly one view requirement, '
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
        RAISE EXCEPTION 'V123 post-condition failed: % administrator role(s) lack it', missing;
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
        RAISE EXCEPTION 'V123 post-condition failed: % grant(s) sit outside the administrator '
            'roles', widened;
    END IF;
END $$;
