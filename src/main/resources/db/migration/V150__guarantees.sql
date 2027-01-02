-- Members who guarantee a loan, and the money of theirs that it holds (issue #625, ADR 0070 N2).
--
-- WHAT IT DOES
--   1. guarantee: a member, the loan application or loan they stand for, and how much of it.
--   2. guarantee_lien: the hold that a guarantee has on one deposit account of the guarantor.
--   3. guarantee_movement: what a guarantee stood for and how that changed, append-only.
--   4. loan_product_version.guarantee_release_rule: how a guarantee falls as the loan is repaid.
--   5. The permission section (from the marker to the end): guarantee.view, guarantee.capture and
--      guarantee.approve (ids 002 to 004 of the 48000000-... block), their view requirements and
--      their grants to the administrator roles (V23's rule).
--
-- EXISTING TENANTS. No row a tenant already has is rewritten: the new column has a constant
-- default, PRO_RATA, which is what product versions approved before it mean.
--
-- LOCKS AND RERUNS. One transaction under a 5 s lock timeout. Not idempotent but for its
-- permission section (ON CONFLICT DO NOTHING). No trigger (ADR 0024 does not apply).

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF pg_catalog.to_regclass('public.guarantee') IS NOT NULL THEN
        RAISE EXCEPTION 'V150: guarantee already exists';
    END IF;
    IF (SELECT COUNT(*) FROM public.permission
        WHERE permission_code IN ('credit_risk.view', 'loan.view', 'member.view')) <> 3 THEN
        RAISE EXCEPTION 'V150: a view that the new codes require does not exist';
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 1. The guarantees
-- ---------------------------------------------------------------------------------------------

CREATE TABLE public.guarantee (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    guarantor_member_id UUID NOT NULL,
    borrower_member_id UUID NOT NULL,
    loan_application_id UUID,
    loan_account_id UUID,
    branch_id UUID NOT NULL,
    currency_code CHAR(3) NOT NULL,
    amount NUMERIC(23, 6) NOT NULL,
    release_rule TEXT NOT NULL,
    status TEXT NOT NULL,
    member_acknowledgement_id UUID,
    secured_principal NUMERIC(23, 6),
    exposure NUMERIC(23, 6) NOT NULL DEFAULT 0,
    shortfall NUMERIC(23, 6) NOT NULL DEFAULT 0,
    replaces_guarantee_id UUID,
    activated_on DATE,
    ended_on DATE,
    proposed_by UUID,
    proposed_at TIMESTAMPTZ,
    approved_by UUID,
    approved_at TIMESTAMPTZ,
    self_approved BOOLEAN,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_guarantee_guid UNIQUE (guid),
    CONSTRAINT uq_guarantee_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_guarantee_acknowledgement UNIQUE (organisation_id, member_acknowledgement_id),
    CONSTRAINT fk_guarantee_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_guarantee_guarantor
        FOREIGN KEY (organisation_id, guarantor_member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT fk_guarantee_borrower
        FOREIGN KEY (organisation_id, borrower_member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT fk_guarantee_application
        FOREIGN KEY (organisation_id, loan_application_id)
        REFERENCES public.loan_application (organisation_id, id),
    CONSTRAINT fk_guarantee_loan
        FOREIGN KEY (organisation_id, loan_account_id)
        REFERENCES public.loan_account (organisation_id, id),
    CONSTRAINT fk_guarantee_branch
        FOREIGN KEY (organisation_id, branch_id)
        REFERENCES public.branch (organisation_id, id),
    CONSTRAINT fk_guarantee_acknowledgement
        FOREIGN KEY (organisation_id, member_acknowledgement_id)
        REFERENCES public.member_acknowledgement (organisation_id, id),
    CONSTRAINT fk_guarantee_replaces
        FOREIGN KEY (organisation_id, replaces_guarantee_id)
        REFERENCES public.guarantee (organisation_id, id),
    CONSTRAINT chk_guarantee_not_self CHECK (guarantor_member_id <> borrower_member_id),
    CONSTRAINT chk_guarantee_subject
        CHECK (loan_application_id IS NOT NULL OR loan_account_id IS NOT NULL),
    CONSTRAINT chk_guarantee_currency CHECK (currency_code ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_guarantee_amount CHECK (amount > 0),
    CONSTRAINT chk_guarantee_release_rule CHECK (release_rule IN ('PRO_RATA', 'ON_PAYOFF')),
    CONSTRAINT chk_guarantee_status
        CHECK (status IN ('REQUESTED', 'ACTIVE', 'RELEASED', 'CANCELLED')),
    CONSTRAINT chk_guarantee_secured_principal
        CHECK ((status IN ('ACTIVE', 'RELEASED')) = (secured_principal IS NOT NULL)
            AND secured_principal > 0),
    CONSTRAINT chk_guarantee_exposure
        CHECK (exposure >= 0 AND exposure <= amount AND (status = 'ACTIVE' OR exposure = 0)),
    CONSTRAINT chk_guarantee_shortfall CHECK (shortfall >= 0 AND shortfall <= exposure),
    CONSTRAINT chk_guarantee_replaces CHECK (replaces_guarantee_id <> id),
    CONSTRAINT chk_guarantee_dates
        CHECK ((status IN ('ACTIVE', 'RELEASED')) = (activated_on IS NOT NULL)
            AND (status = 'RELEASED') = (ended_on IS NOT NULL)
            AND (ended_on IS NULL OR ended_on >= activated_on)),
    CONSTRAINT chk_guarantee_proposal
        CHECK ((proposed_by IS NULL) = (proposed_at IS NULL)),
    -- A tenant may let a proposer approve (ADR 0066); the row then has to say so.
    CONSTRAINT chk_guarantee_approval
        CHECK ((approved_by IS NULL) = (approved_at IS NULL)
            AND (approved_by IS NULL) = (self_approved IS NULL)
            AND (approved_by IS NULL OR proposed_by IS NOT NULL)
            AND (self_approved IS NULL OR self_approved = (approved_by = proposed_by))),
    CONSTRAINT chk_guarantee_row_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_guarantee_live_application
    ON public.guarantee (organisation_id, loan_application_id, guarantor_member_id)
    WHERE status IN ('REQUESTED', 'ACTIVE');
CREATE UNIQUE INDEX uq_guarantee_live_loan
    ON public.guarantee (organisation_id, loan_account_id, guarantor_member_id)
    WHERE status IN ('REQUESTED', 'ACTIVE');
CREATE UNIQUE INDEX uq_guarantee_live_replacement
    ON public.guarantee (organisation_id, replaces_guarantee_id)
    WHERE status IN ('REQUESTED', 'ACTIVE');
CREATE INDEX idx_guarantee_guarantor
    ON public.guarantee (organisation_id, guarantor_member_id);
CREATE INDEX idx_guarantee_loan_application
    ON public.guarantee (organisation_id, loan_application_id);
CREATE INDEX idx_guarantee_loan_account
    ON public.guarantee (organisation_id, loan_account_id);

COMMENT ON TABLE public.guarantee IS
    'A member who stands for a loan of another (ADR 0070 N2). Whether they agreed is what their '
    'acknowledgement says.';

COMMENT ON COLUMN public.guarantee.secured_principal IS
    'The principal that was owed when the guarantee became active: it falls in this proportion.';

-- ---------------------------------------------------------------------------------------------
-- 2. What a guarantee holds
-- ---------------------------------------------------------------------------------------------

CREATE TABLE public.guarantee_lien (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    guarantee_id UUID NOT NULL,
    deposit_account_id UUID NOT NULL,
    hold_reference TEXT NOT NULL,
    amount NUMERIC(23, 6) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_guarantee_lien_guid UNIQUE (guid),
    CONSTRAINT uq_guarantee_lien_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_guarantee_lien_account
        UNIQUE (organisation_id, guarantee_id, deposit_account_id),
    CONSTRAINT uq_guarantee_lien_reference UNIQUE (organisation_id, hold_reference),
    CONSTRAINT fk_guarantee_lien_guarantee
        FOREIGN KEY (organisation_id, guarantee_id)
        REFERENCES public.guarantee (organisation_id, id),
    CONSTRAINT fk_guarantee_lien_account
        FOREIGN KEY (organisation_id, deposit_account_id)
        REFERENCES public.deposit_account (organisation_id, id),
    CONSTRAINT chk_guarantee_lien_reference
        CHECK (hold_reference = guarantee_id::text || ':' || deposit_account_id::text),
    CONSTRAINT chk_guarantee_lien_amount CHECK (amount >= 0),
    CONSTRAINT chk_guarantee_lien_row_version CHECK (row_version >= 0)
);

COMMENT ON TABLE public.guarantee_lien IS
    'What one guarantee holds of one deposit account; the hold itself is kept by deposits.';

-- ---------------------------------------------------------------------------------------------
-- 3. How a guarantee changed
-- ---------------------------------------------------------------------------------------------

CREATE TABLE public.guarantee_movement (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    guarantee_id UUID NOT NULL,
    movement_type TEXT NOT NULL,
    amount NUMERIC(23, 6) NOT NULL,
    exposure_after NUMERIC(23, 6) NOT NULL,
    loan_movement_id UUID,
    value_date DATE NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    CONSTRAINT uq_guarantee_movement_guid UNIQUE (guid),
    CONSTRAINT uq_guarantee_movement_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_guarantee_movement_guarantee
        FOREIGN KEY (organisation_id, guarantee_id)
        REFERENCES public.guarantee (organisation_id, id),
    CONSTRAINT fk_guarantee_movement_loan_movement
        FOREIGN KEY (organisation_id, loan_movement_id)
        REFERENCES public.loan_movement (organisation_id, id),
    CONSTRAINT chk_guarantee_movement_type
        CHECK (movement_type IN ('PLACED', 'REDUCED', 'RESTORED', 'CALLED', 'RELEASED')),
    CONSTRAINT chk_guarantee_movement_amount
        CHECK ((movement_type IN ('PLACED', 'RESTORED') AND amount > 0)
            OR (movement_type IN ('REDUCED', 'CALLED', 'RELEASED') AND amount < 0)),
    CONSTRAINT chk_guarantee_movement_exposure CHECK (exposure_after >= 0)
);

CREATE INDEX idx_guarantee_movement_guarantee
    ON public.guarantee_movement (organisation_id, guarantee_id, id);

COMMENT ON TABLE public.guarantee_movement IS
    'Every change of what a guarantee stands for; its exposure is their sum.';

-- ---------------------------------------------------------------------------------------------
-- 4. How a guarantee falls
-- ---------------------------------------------------------------------------------------------

ALTER TABLE public.loan_product_version
    ADD COLUMN guarantee_release_rule TEXT NOT NULL DEFAULT 'PRO_RATA',
    ADD CONSTRAINT chk_loan_product_version_guarantee_release
        CHECK (guarantee_release_rule IN ('PRO_RATA', 'ON_PAYOFF'));

COMMENT ON COLUMN public.loan_product_version.guarantee_release_rule IS
    'Whether guarantees fall with the principal (PRO_RATA) or end with the loan (ON_PAYOFF).';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.guarantee, public.guarantee_lien, '
        || 'public.guarantee_movement FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.guarantee, public.guarantee_lien, '
        || 'public.guarantee_movement TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (loan_account_id, status, member_acknowledgement_id, secured_principal, '
        || 'exposure, shortfall, activated_on, ended_on, proposed_by, proposed_at, approved_by, '
        || 'approved_at, self_approved, updated_at, updated_by, row_version) '
        || 'ON TABLE public.guarantee TO %I',
        app_role);
    EXECUTE format('GRANT UPDATE (amount, updated_at, updated_by, row_version) '
        || 'ON TABLE public.guarantee_lien TO %I', app_role);
    IF pg_catalog.has_table_privilege(app_role, 'public.guarantee', 'DELETE')
        OR pg_catalog.has_column_privilege(app_role, 'public.guarantee', 'amount', 'UPDATE')
        OR pg_catalog.has_any_column_privilege(app_role, 'public.guarantee_movement', 'UPDATE')
    THEN
        RAISE EXCEPTION 'V150 post-condition failed: % holds too much on the guarantees',
            app_role;
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 5. The permissions (ADR 0070, block 48000000-..., module creditrisk)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('48000000-0000-0000-0000-000000000002', 'guarantee.view',
     'See who guarantees a loan', 'creditrisk', 'See the members who stand for a loan, for how '
     'much, and what of their money is held for it (ADR 0070 N2).', 'MEDIUM', 'ACTIVE', 'VIEW',
     'TENANT', NOW(), NOW()),
    ('48000000-0000-0000-0000-000000000003', 'guarantee.capture',
     'Ask members to guarantee a loan', 'creditrisk', 'Ask a member to stand for a loan, take '
     'that back, and propose one guarantor for another (ADR 0070 N2).', 'MEDIUM', 'ACTIVE',
     'MUTATION', 'TENANT', NOW(), NOW()),
    ('48000000-0000-0000-0000-000000000004', 'guarantee.approve',
     'Approve another guarantor of a loan', 'creditrisk', 'Approve that one guarantor of a '
     'running loan takes the place of another (ADR 0070 N2).', 'HIGH', 'ACTIVE', 'MUTATION',
     'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view
    ON (mutation.permission_code, required_view.permission_code) IN (
        ('guarantee.capture', 'guarantee.view'),
        ('guarantee.capture', 'loan.view'),
        ('guarantee.capture', 'member.view'),
        ('guarantee.approve', 'guarantee.view'))
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23): the new codes.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code IN ('guarantee.view', 'guarantee.capture', 'guarantee.approve')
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
  AND p.permission_code IN ('guarantee.view', 'guarantee.capture', 'guarantee.approve')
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
    WHERE module_code = 'creditrisk' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND (id, permission_code, kind, risk_level) IN (
          ('48000000-0000-0000-0000-000000000002', 'guarantee.view', 'VIEW', 'MEDIUM'),
          ('48000000-0000-0000-0000-000000000003', 'guarantee.capture', 'MUTATION', 'MEDIUM'),
          ('48000000-0000-0000-0000-000000000004', 'guarantee.approve', 'MUTATION', 'HIGH'));
    IF seeded <> 3 THEN
        RAISE EXCEPTION 'V150 post-condition failed: the guarantee codes are not seeded as planned';
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    WHERE m.permission_code IN ('guarantee.capture', 'guarantee.approve');
    IF paired <> 4 THEN
        RAISE EXCEPTION 'V150 post-condition failed: expected four view requirements, found %',
            paired;
    END IF;

    SELECT COUNT(*) INTO held FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN ('guarantee.view', 'guarantee.capture', 'guarantee.approve')
      AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    IF held <> 3 THEN
        RAISE EXCEPTION 'V150 post-condition failed: PLATFORM_SUPER_ADMIN lacks '
            'a guarantee code';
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
             AND p.permission_code
                 IN ('guarantee.view', 'guarantee.capture', 'guarantee.approve')) <> 3;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V150 post-condition failed: % tenant administrator role(s) lack '
            'a guarantee code', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN ('guarantee.view', 'guarantee.capture', 'guarantee.approve')
      AND r.id <> '50000000-0000-0000-0000-000000000001'
      AND r.system_role
      AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222')));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V150 post-condition failed: % grant(s) of a guarantee code sit '
            'outside the administrator roles', widened;
    END IF;
END $$;
