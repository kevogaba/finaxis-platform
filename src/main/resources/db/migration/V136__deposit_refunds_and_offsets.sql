-- Issue #600 (E5.15, epic #585): a member leaves with their deposits, and deposits pay a loan.
-- Design authority: docs/database/deposits-erd.md ("Leaving and offsets (#600)") and ADR 0068 (N3,
-- N11, W8). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS.
--   1. deposit_refund: what one person was sent when a leaving member's account closed: the member,
--      or each nominee of a member who died. It is owed again when the money did not arrive.
--   2. deposit_offset: a lending module's request to pay a loan with a member's deposits, and its
--      decision. The movements it makes are deposit_movement rows (V127), whose types already admit
--      them.
--   3. payout_instruction.member_related_party_id: the nominee a payout is for, when it is not the
--      member. Payments keeps no account of a nominee, so such a payout is cash or a cheque.
--   4. The permission section (from the marker to the end): bosa_deposit.offset and savings.offset
--      (ids 019 and 020 of the 46000000-... block), their view requirement and their grants to the
--      administrator roles (V23's rule).
--
-- EXISTING TENANTS. No row a tenant already has is changed: the new column is empty for every
-- payout made so far.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT, and a
-- column-level UPDATE of what an act sets and of the reason of an offset, which erasure overwrites.
-- Nobody rewrites whom a refund is for or its amount, nor the debt, amount or notice of an offset.
-- No DELETE. The nominee of a payout is written once, with it.
--
-- RE-RUNS. The tables are not re-runnable (the pre-condition refuses a second run). Part 4 is
-- idempotent (ON CONFLICT DO NOTHING) and its test re-runs it alone
-- (DepositOffsetPermissionMigrationTests). Pre- and post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout.

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = '${app-role}') THEN
        RAISE EXCEPTION 'V136: the application role ${app-role} does not exist; V42 creates it';
    END IF;
    IF pg_catalog.to_regclass('public.deposit_refund') IS NOT NULL
        OR pg_catalog.to_regclass('public.deposit_offset') IS NOT NULL THEN
        RAISE EXCEPTION 'V136: table deposit_refund or deposit_offset already exists';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id IN ('46000000-0000-0000-0000-000000000019',
                     '46000000-0000-0000-0000-000000000020')
           OR permission_code IN ('bosa_deposit.offset', 'savings.offset')
    ) THEN
        RAISE EXCEPTION 'V136: 46000000-...-019 or -020 or an offset code is already taken';
    END IF;
    IF (SELECT COUNT(*) FROM public.permission
        WHERE permission_code IN ('bosa_deposit.view', 'savings.view')
          AND kind = 'VIEW' AND status = 'ACTIVE') <> 2
    THEN
        RAISE EXCEPTION 'V136: expected the active views bosa_deposit.view and savings.view (V127)';
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 1. The refunds of a leaving member
-- ---------------------------------------------------------------------------------------------

CREATE TABLE public.deposit_refund (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    deposit_account_id UUID NOT NULL,
    member_exit_id UUID NOT NULL,
    member_related_party_id UUID,
    movement_id UUID NOT NULL,
    amount NUMERIC(23, 6) NOT NULL,
    status TEXT NOT NULL,
    attempt INTEGER NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_deposit_refund_guid UNIQUE (guid),
    CONSTRAINT uq_deposit_refund_organisation_id UNIQUE (organisation_id, id),
    -- An account is refunded once, to the member or once to each nominee.
    CONSTRAINT uq_deposit_refund_recipient
        UNIQUE NULLS NOT DISTINCT (organisation_id, deposit_account_id, member_related_party_id),
    CONSTRAINT fk_deposit_refund_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_deposit_refund_account
        FOREIGN KEY (organisation_id, deposit_account_id)
        REFERENCES public.deposit_account (organisation_id, id),
    CONSTRAINT fk_deposit_refund_exit
        FOREIGN KEY (organisation_id, member_exit_id)
        REFERENCES public.member_exit (organisation_id, id),
    CONSTRAINT fk_deposit_refund_related_party
        FOREIGN KEY (organisation_id, member_related_party_id)
        REFERENCES public.member_related_party (organisation_id, id),
    CONSTRAINT fk_deposit_refund_movement
        FOREIGN KEY (organisation_id, deposit_account_id, movement_id)
        REFERENCES public.deposit_movement (organisation_id, deposit_account_id, id),
    CONSTRAINT chk_deposit_refund_amount CHECK (amount > 0),
    CONSTRAINT chk_deposit_refund_status CHECK (status IN ('SENT', 'OWED')),
    CONSTRAINT chk_deposit_refund_attempt CHECK (attempt >= 1),
    CONSTRAINT chk_deposit_refund_row_version CHECK (row_version >= 0)
);

CREATE INDEX idx_deposit_refund_exit
    ON public.deposit_refund (organisation_id, member_exit_id);
CREATE INDEX idx_deposit_refund_status
    ON public.deposit_refund (organisation_id, status, id DESC);

COMMENT ON TABLE public.deposit_refund IS
    'What one person was sent when the account of a leaving member closed (ADR 0068 N11).';
COMMENT ON COLUMN public.deposit_refund.member_related_party_id IS
    'The nominee of a member who died; NULL when the member gets it.';
COMMENT ON COLUMN public.deposit_refund.status IS
    'SENT: payments has it, and tells how far it is. OWED: it came back, and is a payable of the '
    'member until it is sent again.';
COMMENT ON COLUMN public.deposit_refund.attempt IS
    'How often it was sent; it is part of the payout''s source reference.';

-- ---------------------------------------------------------------------------------------------
-- 2. The offsets against a loan
-- ---------------------------------------------------------------------------------------------

CREATE TABLE public.deposit_offset (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    deposit_account_id UUID NOT NULL,
    obligation_reference TEXT NOT NULL,
    requested_amount NUMERIC(23, 6) NOT NULL,
    principal_amount NUMERIC(23, 6),
    interest_amount NUMERIC(23, 6),
    fees_amount NUMERIC(23, 6),
    notice_given_on DATE NOT NULL,
    status TEXT NOT NULL,
    request_reason TEXT NOT NULL,
    requested_by UUID NOT NULL,
    requested_at TIMESTAMPTZ NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    self_approved BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_deposit_offset_guid UNIQUE (guid),
    CONSTRAINT uq_deposit_offset_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_deposit_offset_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_deposit_offset_account
        FOREIGN KEY (organisation_id, deposit_account_id)
        REFERENCES public.deposit_account (organisation_id, id),
    CONSTRAINT chk_deposit_offset_obligation_reference
        CHECK (char_length(obligation_reference) BETWEEN 1 AND 200
            AND obligation_reference ~ '[^[:space:]]'),
    CONSTRAINT chk_deposit_offset_requested_amount CHECK (requested_amount > 0),
    CONSTRAINT chk_deposit_offset_parts
        CHECK (CASE WHEN status = 'APPROVED'
            THEN num_nonnulls(principal_amount, interest_amount, fees_amount) = 3
                AND principal_amount >= 0 AND interest_amount >= 0 AND fees_amount >= 0
                AND principal_amount + interest_amount + fees_amount = requested_amount
            ELSE num_nonnulls(principal_amount, interest_amount, fees_amount) = 0 END),
    CONSTRAINT chk_deposit_offset_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN')),
    CONSTRAINT chk_deposit_offset_decision
        CHECK ((status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL)
            OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    CONSTRAINT chk_deposit_offset_second_actor
        CHECK (status <> 'REJECTED' OR decided_by <> requested_by),
    -- A tenant may let the person who asked approve (ADR 0066); the row then has to say so.
    CONSTRAINT chk_deposit_offset_self_approved
        CHECK (self_approved = (status = 'APPROVED' AND decided_by = requested_by)),
    CONSTRAINT chk_deposit_offset_withdrawn
        CHECK (status <> 'WITHDRAWN' OR decided_by = requested_by),
    CONSTRAINT chk_deposit_offset_request_reason
        CHECK (char_length(request_reason) BETWEEN 1 AND 500 AND request_reason ~ '[^[:space:]]'),
    CONSTRAINT chk_deposit_offset_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_deposit_offset_row_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_deposit_offset_pending
    ON public.deposit_offset (organisation_id, deposit_account_id, obligation_reference)
    WHERE status = 'PENDING';
CREATE INDEX idx_deposit_offset_account
    ON public.deposit_offset (organisation_id, deposit_account_id, status);
CREATE INDEX idx_deposit_offset_requested
    ON public.deposit_offset (organisation_id, requested_at DESC, id DESC);

COMMENT ON TABLE public.deposit_offset IS
    'A request to pay a member''s loan with their deposits (ADR 0068 N11). The approval makes one '
    'movement for each part of the loan it pays. The officers who decided (SASRA circular 2.d) '
    'are requested_by and decided_by.';
COMMENT ON COLUMN public.deposit_offset.obligation_reference IS
    'The lending module''s opaque id of the loan; never a person''s name.';
COMMENT ON COLUMN public.deposit_offset.request_reason IS
    'Typed text, so personal data: erasure of the member overwrites it (ADR 0068 N16).';

-- ---------------------------------------------------------------------------------------------
-- 3. The nominee a payout is for
-- ---------------------------------------------------------------------------------------------

ALTER TABLE public.payout_instruction
    ADD COLUMN member_related_party_id UUID,
    ADD CONSTRAINT fk_payout_instruction_related_party
        FOREIGN KEY (organisation_id, member_related_party_id)
        REFERENCES public.member_related_party (organisation_id, id),
    ADD CONSTRAINT chk_payout_instruction_related_party
        CHECK (member_related_party_id IS NULL OR channel IN ('CASH', 'CHEQUE'));

COMMENT ON COLUMN public.payout_instruction.member_related_party_id IS
    'The nominee of a member who died, when the payout is for them; NULL when it is the member''s.';

-- One list drives the grants and their proof: the columns the application may update.
CREATE TEMPORARY TABLE v136_updatable ON COMMIT DROP AS
SELECT * FROM (VALUES
    ('deposit_refund', ARRAY['attempt', 'row_version', 'status', 'updated_at', 'updated_by']),
    ('deposit_offset', ARRAY['decided_at', 'decided_by', 'decision_reason', 'fees_amount',
        'interest_amount', 'principal_amount', 'request_reason', 'row_version', 'self_approved',
        'status', 'updated_at', 'updated_by'])
) AS planned (name, columns);

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    granted record;
    privilege text;
    updatable text[];
BEGIN
    FOR granted IN SELECT * FROM v136_updatable LOOP
        EXECUTE format('REVOKE ALL ON TABLE public.%I FROM %I', granted.name, app_role);
        EXECUTE format('GRANT SELECT, INSERT ON TABLE public.%I TO %I', granted.name, app_role);
        IF cardinality(granted.columns) > 0 THEN
            EXECUTE format('GRANT UPDATE (%s) ON TABLE public.%I TO %I',
                array_to_string(granted.columns, ', '), granted.name, app_role);
        END IF;

        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, 'INSERT')
        THEN
            RAISE EXCEPTION 'V136 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, granted.name;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, privilege) THEN
                RAISE EXCEPTION 'V136 post-condition failed: % holds table-level % on %',
                    app_role, privilege, granted.name;
            END IF;
        END LOOP;
        SELECT COALESCE(pg_catalog.array_agg(
            c.column_name::text ORDER BY c.column_name::text COLLATE "C"), ARRAY[]::text[])
        INTO updatable
        FROM information_schema.columns c
        WHERE c.table_schema = 'public' AND c.table_name = granted.name
          AND pg_catalog.has_column_privilege(app_role, 'public.' || granted.name,
              c.column_name, 'UPDATE');
        IF updatable IS DISTINCT FROM granted.columns THEN
            RAISE EXCEPTION 'V136 post-condition failed: % may update % on %',
                app_role, updatable, granted.name;
        END IF;
    END LOOP;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 4. The permissions (ADR 0068, block 46000000-..., module deposits)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('46000000-0000-0000-0000-000000000019', 'bosa_deposit.offset',
     'Set member deposits off against a loan', 'deposits', 'Ask to set a member''s BOSA deposits '
     'off against their loan, approve or reject what another person asked, and withdraw one''s own '
     'request (ADR 0068 N11).', 'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('46000000-0000-0000-0000-000000000020', 'savings.offset', 'Set savings off against a loan',
     'deposits', 'Ask to set a member''s savings off against their loan, approve or reject what '
     'another person asked, and withdraw one''s own request (ADR 0068 N11).', 'HIGH', 'ACTIVE',
     'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view
    ON (mutation.permission_code, required_view.permission_code) IN (
        ('bosa_deposit.offset', 'bosa_deposit.view'), ('savings.offset', 'savings.view'))
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23): the new codes.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code IN ('bosa_deposit.offset', 'savings.offset')
ON CONFLICT DO NOTHING;

-- Every seeded tenant administrator and the bootstrap local-admin hold them (V23's rule). No
-- other seeded bundle does.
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
  AND p.permission_code IN ('bosa_deposit.offset', 'savings.offset')
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    seeded BIGINT;
    paired BIGINT;
    held BIGINT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded FROM public.permission
    WHERE module_code = 'deposits' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND kind = 'MUTATION'
      AND (id, permission_code, risk_level) IN (
          ('46000000-0000-0000-0000-000000000019', 'bosa_deposit.offset', 'HIGH'),
          ('46000000-0000-0000-0000-000000000020', 'savings.offset', 'HIGH'));
    IF seeded <> 2 THEN
        RAISE EXCEPTION 'V136 post-condition failed: the offset codes are not seeded '
            'as planned';
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE (m.permission_code, v.permission_code) IN (
        ('bosa_deposit.offset', 'bosa_deposit.view'), ('savings.offset', 'savings.view'));
    IF paired <> 2 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code IN ('bosa_deposit.offset', 'savings.offset')) <> 2 THEN
        RAISE EXCEPTION 'V136 post-condition failed: expected one view requirement of each '
            'offset code, found %', paired;
    END IF;

    SELECT COUNT(*) INTO held FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN ('bosa_deposit.offset', 'savings.offset')
      AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    IF held <> 2 THEN
        RAISE EXCEPTION 'V136 post-condition failed: PLATFORM_SUPER_ADMIN lacks '
            'the offset codes';
    END IF;

    SELECT COUNT(*) INTO missing
    FROM public.role r
    WHERE r.system_role
      AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
      AND (r.role_code = 'TENANT_ADMIN'
           OR (r.role_code = 'local-admin'
               AND r.organisation_id = '22222222-2222-2222-2222-222222222222'))
      AND (SELECT COUNT(*) FROM public.role_permission rp
           JOIN public.permission p ON p.id = rp.permission_id
           WHERE rp.role_id = r.id
             AND p.permission_code IN ('bosa_deposit.offset', 'savings.offset')) <> 2;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V136 post-condition failed: % tenant administrator role(s) lack '
            'the offset codes', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN ('bosa_deposit.offset', 'savings.offset')
      AND r.id <> '50000000-0000-0000-0000-000000000001'
      AND r.system_role
      AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222')));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V136 post-condition failed: % grant(s) of the offset codes sit '
            'outside the administrator roles', widened;
    END IF;
END $$;
