-- Issue #578 (E4.12, epic #566): the approvals of cash above a teller's own limit.
-- Design authority: docs/database/payments-erd.md ("Teller approvals (#578)") and ADR 0067 (M11).
-- If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS, in two parts.
--   1. teller_approval: what a teller asks to take or pay at their open session above their own
--      limit, who allowed it, and the receipt or payout it was used for.
--   2. The permission section (from the marker to the end): one code (id 026 of the
--      45000000-... block), its view requirement and its grants to the administrator roles
--      (V23's rule). till.view (V114) reads the table.
--
-- THE SECOND PERSON of an approval is the service's rule, behind the tenant's switch (ADR 0066):
-- a row approved by who asked for it has to say so.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT, and a
-- column-level UPDATE of what a later act decides. What was asked is never rewritten. No DELETE.
--
-- RE-RUNS. Part 1 is not re-runnable (the pre-condition refuses a second run). Part 2 is
-- idempotent (ON CONFLICT DO NOTHING) and TellerPermissionMigrationTests re-runs it alone.
-- Pre- and post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent). It changes no existing table, so it is safe
-- on tenants in use.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    missing text[];
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V120: the application role % does not exist; V42 creates it', app_role;
    END IF;
    SELECT pg_catalog.array_agg(t ORDER BY t) INTO missing
    FROM unnest(ARRAY['member', 'payout_instruction', 'receipt', 'till_session']) AS t
    WHERE pg_catalog.to_regclass('public.' || t) IS NULL;
    IF missing IS NOT NULL THEN
        RAISE EXCEPTION 'V120: tables % do not exist', array_to_string(missing, ', ');
    END IF;
    IF pg_catalog.to_regclass('public.teller_approval') IS NOT NULL THEN
        RAISE EXCEPTION 'V120: teller_approval already exists';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id = '45000000-0000-0000-0000-000000000026'
           OR permission_code = 'teller_transaction.approve'
    ) THEN
        RAISE EXCEPTION 'V120: 45000000-...-026 or its code is already taken';
    END IF;
END $$;

CREATE TABLE public.teller_approval (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    till_session_id UUID NOT NULL,
    operation TEXT NOT NULL,
    member_id UUID NOT NULL,
    payout_instruction_id UUID,
    amount NUMERIC(23, 6) NOT NULL,
    currency_code CHAR(3) NOT NULL,
    receipt_id UUID,
    status TEXT NOT NULL,
    proposed_by UUID NOT NULL,
    proposed_at TIMESTAMPTZ NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    self_approved BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_teller_approval_guid UNIQUE (guid),
    CONSTRAINT uq_teller_approval_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_teller_approval_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_teller_approval_session
        FOREIGN KEY (organisation_id, till_session_id)
        REFERENCES public.till_session (organisation_id, id),
    CONSTRAINT fk_teller_approval_member
        FOREIGN KEY (organisation_id, member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT fk_teller_approval_payout
        FOREIGN KEY (organisation_id, payout_instruction_id)
        REFERENCES public.payout_instruction (organisation_id, id),
    CONSTRAINT fk_teller_approval_receipt
        FOREIGN KEY (organisation_id, receipt_id)
        REFERENCES public.receipt (organisation_id, id),
    CONSTRAINT chk_teller_approval_operation CHECK (operation IN ('RECEIPT', 'PAYOUT')),
    CONSTRAINT chk_teller_approval_subject
        CHECK ((operation = 'PAYOUT') = (payout_instruction_id IS NOT NULL)
            AND (operation = 'RECEIPT' AND status = 'USED') = (receipt_id IS NOT NULL)),
    CONSTRAINT chk_teller_approval_amount CHECK (amount > 0),
    CONSTRAINT chk_teller_approval_currency CHECK (currency_code ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_teller_approval_status CHECK (status IN (
        'PENDING', 'APPROVED', 'USED', 'REJECTED', 'WITHDRAWN', 'EXPIRED')),
    -- One that expired undecided has no decision; one that expired later keeps its own.
    CONSTRAINT chk_teller_approval_decision
        CHECK ((decided_by IS NULL) = (decided_at IS NULL)
            AND CASE status
                WHEN 'PENDING' THEN decided_by IS NULL
                WHEN 'EXPIRED' THEN TRUE
                ELSE decided_by IS NOT NULL
            END),
    CONSTRAINT chk_teller_approval_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_teller_approval_second_actor
        CHECK (status <> 'REJECTED' OR decided_by <> proposed_by),
    CONSTRAINT chk_teller_approval_withdrawn
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    -- A tenant may let the person who asked approve (ADR 0066); the row then has to say so.
    CONSTRAINT chk_teller_approval_self_approved
        CHECK (self_approved = (status IN ('APPROVED', 'USED', 'EXPIRED')
            AND decided_by IS NOT NULL AND decided_by = proposed_by)),
    CONSTRAINT chk_teller_approval_row_version CHECK (row_version >= 0)
);

-- One payout is asked for once at a time.
CREATE UNIQUE INDEX uq_teller_approval_live_payout
    ON public.teller_approval (organisation_id, payout_instruction_id)
    WHERE status IN ('PENDING', 'APPROVED') AND payout_instruction_id IS NOT NULL;

CREATE UNIQUE INDEX uq_teller_approval_receipt
    ON public.teller_approval (organisation_id, receipt_id)
    WHERE receipt_id IS NOT NULL;

CREATE INDEX idx_teller_approval_session
    ON public.teller_approval (organisation_id, till_session_id);

CREATE INDEX idx_teller_approval_status
    ON public.teller_approval (organisation_id, status, proposed_at DESC);

CREATE INDEX idx_teller_approval_member
    ON public.teller_approval (organisation_id, member_id);

COMMENT ON TABLE public.teller_approval IS
    'What a teller asks to take or pay above their own limit, and the decision (ADR 0067 M11).';
COMMENT ON COLUMN public.teller_approval.receipt_id IS
    'The receipt an approval to take cash was used for; a payout is named from the start.';
COMMENT ON COLUMN public.teller_approval.status IS
    'APPROVED is good for one act in the same session; USED was; EXPIRED ended with the session.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.teller_approval FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.teller_approval TO %I', app_role);
    EXECUTE format('GRANT UPDATE (decided_at, decided_by, decision_reason, receipt_id, '
        || 'row_version, self_approved, status, updated_at, updated_by)'
        || ' ON TABLE public.teller_approval TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    granted CONSTANT text[] := ARRAY['decided_at', 'decided_by', 'decision_reason', 'receipt_id',
        'row_version', 'self_approved', 'status', 'updated_at', 'updated_by'];
    privilege text;
    updatable text[];
BEGIN
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.teller_approval', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.teller_approval', 'INSERT')
    THEN
        RAISE EXCEPTION 'V120 post-condition failed: % must hold SELECT, INSERT', app_role;
    END IF;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
    LOOP
        IF pg_catalog.has_table_privilege(app_role, 'public.teller_approval', privilege) THEN
            RAISE EXCEPTION 'V120 post-condition failed: % holds table-level %',
                app_role, privilege;
        END IF;
    END LOOP;
    SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name::text COLLATE "C")
    INTO updatable
    FROM information_schema.columns c
    WHERE c.table_schema = 'public' AND c.table_name = 'teller_approval'
      AND pg_catalog.has_column_privilege(app_role, 'public.teller_approval',
          c.column_name, 'UPDATE');
    IF updatable IS DISTINCT FROM granted THEN
        RAISE EXCEPTION 'V120 post-condition failed: % may update %', app_role, updatable;
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permission (ADR 0067, block 45000000-..., module payments)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('45000000-0000-0000-0000-000000000026', 'teller_transaction.approve',
     'Approve cash above a teller''s limit', 'payments',
     'Approve or reject what a teller asks to take or pay above their own limit.',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view
    ON required_view.permission_code = 'till.view'
WHERE mutation.permission_code = 'teller_transaction.approve'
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
  AND p.permission_code = 'teller_transaction.approve'
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    codes CONSTANT text[] := ARRAY['teller_transaction.approve'];
    seeded BIGINT;
    paired BIGINT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded FROM public.permission
    WHERE module_code = 'payments' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND kind = 'MUTATION'
      AND id = '45000000-0000-0000-0000-000000000026'
      AND permission_code = 'teller_transaction.approve' AND risk_level = 'HIGH';
    IF seeded <> 1 THEN
        RAISE EXCEPTION 'V120 post-condition failed: the permission is not seeded as '
            'planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE m.permission_code = ANY (codes)
      AND v.permission_code = 'till.view';
    IF paired <> 1 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code = ANY (codes)) <> 1 THEN
        RAISE EXCEPTION 'V120 post-condition failed: expected exactly one view requirement, '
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
        RAISE EXCEPTION 'V120 post-condition failed: % administrator role(s) lack it', missing;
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
        RAISE EXCEPTION 'V120 post-condition failed: % grant(s) sit outside the administrator '
            'roles', widened;
    END IF;
END $$;
