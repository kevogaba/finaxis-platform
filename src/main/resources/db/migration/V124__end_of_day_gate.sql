-- Issue #582 (E4.16, epic #566): the end of the business day waits until payments are settled.
-- Design authority: docs/database/payments-erd.md ("The end of the day (#582)") and ADR 0067 M14,
-- which amends ADR 0038. If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS, in two parts.
--   1. day_end_carry_forward (why a statement, unidentified money or an exception stays open for
--      one business day), business_date_override (one person asks to end a day whose checks fail,
--      another authorises it) and business_date_history.business_date_override_id, which names the
--      override a day ended under.
--   2. The permission section (from the marker to the end): day_end.carry_forward (029 of the
--      45000000-... block) and business_date.override (073 of the foundation block), their view
--      requirements and their grants to the administrator roles (V23's rule).
--
-- THE SECOND PERSON of an override is the service's rule, behind the tenant's switch (ADR 0066):
-- a row authorised by who asked for it has to say so.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT on both,
-- and a column-level UPDATE of what is decided later on the override. What failed, and why it was
-- asked, are never rewritten; a carry-forward is never changed. No DELETE.
--
-- RE-RUNS. Part 1 is not re-runnable (the pre-condition refuses a second run). Part 2 is
-- idempotent (ON CONFLICT DO NOTHING) and DayEndPermissionMigrationTests re-runs it alone.
-- Pre- and post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent). The new column is nullable and has no
-- default, so no row is rewritten and it is safe on tenants in use.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    existing text[];
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V124: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.reconciliation_exception') IS NULL THEN
        RAISE EXCEPTION 'V124 expects reconciliation_exception (V121)';
    END IF;
    SELECT pg_catalog.array_agg(t ORDER BY t) INTO existing
    FROM unnest(ARRAY['day_end_carry_forward', 'business_date_override']) AS t
    WHERE pg_catalog.to_regclass('public.' || t) IS NOT NULL;
    IF existing IS NOT NULL THEN
        RAISE EXCEPTION 'V124: tables % already exist', array_to_string(existing, ', ');
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id IN ('45000000-0000-0000-0000-000000000029',
                     '40000000-0000-0000-0000-000000000073')
           OR permission_code IN ('day_end.carry_forward', 'business_date.override')
    ) THEN
        RAISE EXCEPTION 'V124: one of its two permission ids or codes is already taken';
    END IF;
END $$;

CREATE TABLE public.day_end_carry_forward (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    business_date DATE NOT NULL,
    settlement_account_id UUID,
    suspense_item_id UUID,
    reconciliation_exception_id UUID,
    reason TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID NOT NULL,
    CONSTRAINT uq_day_end_carry_forward_guid UNIQUE (guid),
    CONSTRAINT uq_day_end_carry_forward_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_day_end_carry_forward_subject
        UNIQUE NULLS NOT DISTINCT (organisation_id, business_date, settlement_account_id,
            suspense_item_id, reconciliation_exception_id),
    CONSTRAINT fk_day_end_carry_forward_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_day_end_carry_forward_settlement_account
        FOREIGN KEY (organisation_id, settlement_account_id)
        REFERENCES public.settlement_account (organisation_id, id),
    CONSTRAINT fk_day_end_carry_forward_suspense_item
        FOREIGN KEY (organisation_id, suspense_item_id)
        REFERENCES public.suspense_item (organisation_id, id),
    CONSTRAINT fk_day_end_carry_forward_reconciliation_exception
        FOREIGN KEY (organisation_id, reconciliation_exception_id)
        REFERENCES public.reconciliation_exception (organisation_id, id),
    CONSTRAINT chk_day_end_carry_forward_subject
        CHECK (num_nonnulls(settlement_account_id, suspense_item_id,
            reconciliation_exception_id) = 1),
    CONSTRAINT chk_day_end_carry_forward_reason
        CHECK (char_length(reason) BETWEEN 1 AND 500 AND reason ~ '[^[:space:]]')
);

CREATE TABLE public.business_date_override (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    business_date DATE NOT NULL,
    failed_checks JSONB NOT NULL,
    request_reason TEXT NOT NULL,
    status TEXT NOT NULL,
    proposed_by UUID NOT NULL,
    proposed_at TIMESTAMPTZ NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    self_approved BOOLEAN NOT NULL DEFAULT FALSE,
    used_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_business_date_override_guid UNIQUE (guid),
    CONSTRAINT uq_business_date_override_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_business_date_override_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT chk_business_date_override_failed_checks
        CHECK (CASE
            WHEN jsonb_typeof(failed_checks) = 'array'
                THEN jsonb_array_length(failed_checks) BETWEEN 1 AND 50
            ELSE FALSE
        END),
    CONSTRAINT chk_business_date_override_request_reason
        CHECK (char_length(request_reason) BETWEEN 1 AND 500
            AND request_reason ~ '[^[:space:]]'),
    CONSTRAINT chk_business_date_override_status
        CHECK (status IN ('PENDING', 'APPROVED', 'USED', 'REJECTED', 'WITHDRAWN')),
    CONSTRAINT chk_business_date_override_decision
        CHECK ((status = 'PENDING') = (decided_by IS NULL)
            AND (status = 'PENDING') = (decided_at IS NULL)),
    CONSTRAINT chk_business_date_override_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_business_date_override_second_actor
        CHECK (status <> 'REJECTED' OR decided_by <> proposed_by),
    CONSTRAINT chk_business_date_override_withdrawn
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    -- A tenant may let the person who asked authorise (ADR 0066); the row then has to say so.
    CONSTRAINT chk_business_date_override_self_approved
        CHECK (self_approved = (status IN ('APPROVED', 'USED')
            AND decided_by IS NOT NULL AND decided_by = proposed_by)),
    CONSTRAINT chk_business_date_override_used
        CHECK ((status = 'USED') = (used_at IS NOT NULL)),
    CONSTRAINT chk_business_date_override_row_version CHECK (row_version >= 0)
);

-- One request waits for a day. A second one follows only for a check that failed later.
CREATE UNIQUE INDEX uq_business_date_override_pending
    ON public.business_date_override (organisation_id, business_date)
    WHERE status = 'PENDING';

CREATE INDEX idx_business_date_override_day
    ON public.business_date_override (organisation_id, business_date DESC, id DESC);

ALTER TABLE public.business_date_history
    ADD COLUMN business_date_override_id UUID,
    ADD CONSTRAINT fk_business_date_history_override
        FOREIGN KEY (organisation_id, business_date_override_id)
        REFERENCES public.business_date_override (organisation_id, id);

COMMENT ON TABLE public.day_end_carry_forward IS
    'Why something stays open when one business day ends (ADR 0067 M14). It holds for that day '
    'only, so what is still open the next day is explained again.';
COMMENT ON TABLE public.business_date_override IS
    'A request to end a business day whose checks fail, and its decision (ADR 0067 M14).';
COMMENT ON COLUMN public.business_date_override.failed_checks IS
    'The codes of the checks that failed when it was asked. A check that fails later is not '
    'covered.';
COMMENT ON COLUMN public.business_date_override.used_at IS
    'When the day first ended under it. It covers the same day again after a reopening.';
COMMENT ON COLUMN public.business_date_history.business_date_override_id IS
    'The override this step was taken under, when a check failed (V124).';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.day_end_carry_forward FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.day_end_carry_forward TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.business_date_override FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.business_date_override TO %I', app_role);
    EXECUTE format('GRANT UPDATE (decided_at, decided_by, decision_reason, row_version, '
        || 'self_approved, status, updated_at, updated_by, used_at)'
        || ' ON TABLE public.business_date_override TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    checked record;
    privilege text;
    updatable text[];
BEGIN
    FOR checked IN
        SELECT 'day_end_carry_forward' AS name, NULL::text[] AS columns
        UNION ALL
        SELECT 'business_date_override',
            ARRAY['decided_at', 'decided_by', 'decision_reason', 'row_version', 'self_approved',
                'status', 'updated_at', 'updated_by', 'used_at']::text[]
    LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, 'INSERT')
        THEN
            RAISE EXCEPTION 'V124 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, checked.name;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, privilege) THEN
                RAISE EXCEPTION 'V124 post-condition failed: % holds table-level % on %',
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
            RAISE EXCEPTION 'V124 post-condition failed: % may update % on %',
                app_role, updatable, checked.name;
        END IF;
    END LOOP;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permissions (ADR 0067: 45000000-... for payments, 40000000-... for the business date)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('45000000-0000-0000-0000-000000000029', 'day_end.carry_forward',
     'Carry open items over the end of the day', 'payments',
     'Say why a statement, unidentified money or an exception stays open when the day ends.',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('40000000-0000-0000-0000-000000000073', 'business_date.override',
     'Authorise the end of an unsettled day', 'settings',
     'Authorise or refuse that a business day ends although one of its checks fails.',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view
    ON (mutation.permission_code, required_view.permission_code) IN (
        ('day_end.carry_forward', 'statement.view'),
        ('business_date.override', 'business_date.view'))
WHERE mutation.permission_code IN ('day_end.carry_forward', 'business_date.override')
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
  AND p.permission_code IN ('day_end.carry_forward', 'business_date.override')
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    codes CONSTANT text[] := ARRAY['day_end.carry_forward', 'business_date.override'];
    seeded BIGINT;
    paired BIGINT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded FROM public.permission
    WHERE grant_scope = 'TENANT' AND status = 'ACTIVE' AND kind = 'MUTATION'
      AND ((id = '45000000-0000-0000-0000-000000000029' AND module_code = 'payments'
            AND permission_code = 'day_end.carry_forward' AND risk_level = 'MEDIUM')
        OR (id = '40000000-0000-0000-0000-000000000073' AND module_code = 'settings'
            AND permission_code = 'business_date.override' AND risk_level = 'HIGH'));
    IF seeded <> 2 THEN
        RAISE EXCEPTION 'V124 post-condition failed: the two permissions are not seeded as '
            'planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE (m.permission_code, v.permission_code) IN (
        ('day_end.carry_forward', 'statement.view'),
        ('business_date.override', 'business_date.view'));
    IF paired <> 2 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code = ANY (codes)) <> 2 THEN
        RAISE EXCEPTION 'V124 post-condition failed: expected exactly two view requirements, '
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
        RAISE EXCEPTION 'V124 post-condition failed: % administrator role(s) lack a code', missing;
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
        RAISE EXCEPTION 'V124 post-condition failed: % grant(s) sit outside the administrator '
            'roles', widened;
    END IF;
END $$;
