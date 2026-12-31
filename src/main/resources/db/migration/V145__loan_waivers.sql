-- What a loan costs for being late, and what a member need not pay after all (issue #614, ADR 0069
-- N8, N10, N14).
--
-- WHAT IT DOES
--   1. loan_balance.penalised_to: the day up to which the penalties of a loan are worked out; empty
--      for a loan that was never looked at.
--   2. loan_adjustment: what somebody asks to waive of a loan, the decision, and the movement that
--      took it off.
--   3. A waiver that leaves nothing owed closes the loan, as a repayment does:
--      chk_loan_movement_clears is widened.
--   4. The permission section (from the marker to the end): loan_waiver.request and
--      loan_waiver.approve (ids 023 and 024 of the 47000000-... block), their view requirements and
--      their grants to the administrator roles (V23's rule).
--
-- EXISTING TENANTS. No row a tenant already has is changed.
--
-- LOCKS AND RERUNS. One transaction under a 5 s lock timeout. The column is nullable with no
-- default, so nothing is rewritten; the widened CHECK reads a table that is new. Not idempotent but
-- for its permission section (ON CONFLICT DO NOTHING). No trigger (ADR 0024 does not apply).

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF pg_catalog.to_regclass('public.loan_accrual_run') IS NULL THEN
        RAISE EXCEPTION 'V145: loan_accrual_run does not exist; V144 creates it';
    END IF;
    IF pg_catalog.to_regclass('public.loan_adjustment') IS NOT NULL THEN
        RAISE EXCEPTION 'V145: loan_adjustment already exists';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.permission WHERE permission_code = 'loan.view') THEN
        RAISE EXCEPTION 'V145: loan.view does not exist; V138 seeds it';
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 1. How far penalties are
-- ---------------------------------------------------------------------------------------------

ALTER TABLE public.loan_balance ADD COLUMN penalised_to DATE;

COMMENT ON COLUMN public.loan_balance.penalised_to IS
    'The day up to which the penalties of the loan are worked out; empty before the first.';

-- ---------------------------------------------------------------------------------------------
-- 2. The waivers
-- ---------------------------------------------------------------------------------------------

CREATE TABLE public.loan_adjustment (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    loan_account_id UUID NOT NULL,
    kind TEXT NOT NULL,
    amount NUMERIC(23, 6) NOT NULL,
    request_reason TEXT NOT NULL,
    status TEXT NOT NULL,
    proposed_by UUID NOT NULL,
    proposed_at TIMESTAMPTZ NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    self_approved BOOLEAN NOT NULL DEFAULT FALSE,
    loan_movement_id UUID,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_loan_adjustment_guid UNIQUE (guid),
    CONSTRAINT uq_loan_adjustment_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_loan_adjustment_movement UNIQUE (organisation_id, loan_movement_id),
    CONSTRAINT fk_loan_adjustment_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_loan_adjustment_account
        FOREIGN KEY (organisation_id, loan_account_id)
        REFERENCES public.loan_account (organisation_id, id),
    CONSTRAINT fk_loan_adjustment_movement
        FOREIGN KEY (organisation_id, loan_movement_id, loan_account_id)
        REFERENCES public.loan_movement (organisation_id, id, loan_account_id),
    CONSTRAINT chk_loan_adjustment_kind
        CHECK (kind IN ('PENALTY_WAIVER', 'FEE_WAIVER', 'INTEREST_WAIVER')),
    CONSTRAINT chk_loan_adjustment_amount CHECK (amount > 0),
    CONSTRAINT chk_loan_adjustment_request_reason
        CHECK (char_length(request_reason) BETWEEN 1 AND 500
            AND request_reason ~ '[^[:space:]]'),
    CONSTRAINT chk_loan_adjustment_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN')),
    CONSTRAINT chk_loan_adjustment_decision
        CHECK ((status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL)
            OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    CONSTRAINT chk_loan_adjustment_second_actor
        CHECK (status <> 'REJECTED' OR decided_by <> proposed_by),
    -- A tenant may let a proposer approve (ADR 0066); the row then has to say so.
    CONSTRAINT chk_loan_adjustment_self_approved
        CHECK (self_approved = (status = 'APPROVED' AND decided_by = proposed_by)),
    CONSTRAINT chk_loan_adjustment_withdrawn
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    CONSTRAINT chk_loan_adjustment_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_loan_adjustment_approved
        CHECK ((status = 'APPROVED') = (loan_movement_id IS NOT NULL)),
    CONSTRAINT chk_loan_adjustment_row_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_loan_adjustment_pending
    ON public.loan_adjustment (organisation_id, loan_account_id, kind)
    WHERE status = 'PENDING';
CREATE INDEX idx_loan_adjustment_status
    ON public.loan_adjustment (organisation_id, status, id);
CREATE INDEX idx_loan_adjustment_account
    ON public.loan_adjustment (organisation_id, loan_account_id, id);

COMMENT ON TABLE public.loan_adjustment IS
    'What somebody asks to waive of a loan (ADR 0069 N10), and the decision of another person. '
    'Nothing changes before it is approved.';

-- ---------------------------------------------------------------------------------------------
-- 3. A waiver may clear a loan
-- ---------------------------------------------------------------------------------------------

ALTER TABLE public.loan_movement
    DROP CONSTRAINT chk_loan_movement_clears,
    ADD CONSTRAINT chk_loan_movement_clears
        CHECK (NOT clears_loan OR movement_type IN ('REPAYMENT', 'WAIVER'));

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.loan_adjustment FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.loan_adjustment TO %I', app_role);
    -- The reason only so that erasure can overwrite it.
    EXECUTE format(
        'GRANT UPDATE (status, request_reason, decided_by, decided_at, decision_reason, '
        || 'self_approved, loan_movement_id, updated_at, updated_by, row_version) '
        || 'ON TABLE public.loan_adjustment TO %I',
        app_role);
    IF pg_catalog.has_table_privilege(app_role, 'public.loan_adjustment', 'DELETE')
        OR pg_catalog.has_column_privilege(app_role, 'public.loan_adjustment', 'amount', 'UPDATE')
    THEN
        RAISE EXCEPTION 'V145 post-condition failed: % holds too much on loan_adjustment',
            app_role;
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 4. The permissions (ADR 0069, block 47000000-..., module lending)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('47000000-0000-0000-0000-000000000023', 'loan_waiver.request',
     'Ask to waive part of a loan', 'lending', 'Ask that a member need not pay a penalty, a '
     'charge or earned interest of a loan, and take one''s own request back (ADR 0069 N10).',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('47000000-0000-0000-0000-000000000024', 'loan_waiver.approve',
     'Decide on a waiver of part of a loan', 'lending', 'Approve what another person asked to '
     'waive, up to one''s own limit, or reject it (ADR 0069 N10).', 'HIGH', 'ACTIVE',
     'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view
    ON (mutation.permission_code, required_view.permission_code) IN (
        ('loan_waiver.request', 'loan.view'),
        ('loan_waiver.approve', 'loan.view'))
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23): the new codes.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code IN ('loan_waiver.request', 'loan_waiver.approve')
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
  AND p.permission_code IN ('loan_waiver.request', 'loan_waiver.approve')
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
    WHERE module_code = 'lending' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND kind = 'MUTATION'
      AND (id, permission_code, risk_level) IN (
          ('47000000-0000-0000-0000-000000000023', 'loan_waiver.request', 'MEDIUM'),
          ('47000000-0000-0000-0000-000000000024', 'loan_waiver.approve', 'HIGH'));
    IF seeded <> 2 THEN
        RAISE EXCEPTION 'V145 post-condition failed: the waiver codes are not seeded as '
            'planned';
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE (m.permission_code, v.permission_code) IN (
        ('loan_waiver.request', 'loan.view'), ('loan_waiver.approve', 'loan.view'));
    IF paired <> 2 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code IN ('loan_waiver.request', 'loan_waiver.approve')) <> 2 THEN
        RAISE EXCEPTION 'V145 post-condition failed: expected one view requirement of each '
            'waiver code, found %', paired;
    END IF;

    SELECT COUNT(*) INTO held FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN ('loan_waiver.request', 'loan_waiver.approve')
      AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    IF held <> 2 THEN
        RAISE EXCEPTION 'V145 post-condition failed: PLATFORM_SUPER_ADMIN lacks '
            'a waiver code';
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
             AND p.permission_code IN ('loan_waiver.request', 'loan_waiver.approve')) <> 2;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V145 post-condition failed: % tenant administrator role(s) lack '
            'a waiver code', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN ('loan_waiver.request', 'loan_waiver.approve')
      AND r.id <> '50000000-0000-0000-0000-000000000001'
      AND r.system_role
      AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222')));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V145 post-condition failed: % grant(s) of a waiver code sit '
            'outside the administrator roles', widened;
    END IF;
END $$;
