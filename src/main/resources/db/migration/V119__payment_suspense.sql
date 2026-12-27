-- Issue #577 (E4.11, epic #566): money whose owner nobody knows, and what became of it.
-- Design authority: docs/database/payments-erd.md ("Suspense (#577)") and ADR 0067 (M7, M8).
-- If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS, in two parts.
--   1. suspense_item (the money of one receipt while nobody is known to own it) and
--      suspense_resolution (a request to say whose it is, or that it was sent back, and its
--      decision).
--   2. The permission section (from the marker to the end): two codes (ids 024 and 025 of the
--      45000000-... block), their view requirement and their grants to the administrator roles
--      (V23's rule). receipt.view (V117) reads both tables.
--
-- THE SECOND PERSON of a resolution is the service's rule, behind the tenant's switch (ADR 0066):
-- a row approved by who asked for it has to say so.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT on both,
-- and a column-level UPDATE of what a later act decides. Whose money it was said to be, and how
-- much it is, are never rewritten. No DELETE.
--
-- RE-RUNS. Part 1 is not re-runnable (the pre-condition refuses a second run). Part 2 is
-- idempotent (ON CONFLICT DO NOTHING) and SuspensePermissionMigrationTests re-runs it alone.
-- Pre- and post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent). It changes no existing table, so it is safe
-- on tenants in use.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    existing text[];
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V119: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.receipt') IS NULL THEN
        RAISE EXCEPTION 'V119 expects receipt (V117)';
    END IF;
    SELECT pg_catalog.array_agg(t ORDER BY t) INTO existing
    FROM unnest(ARRAY['suspense_item', 'suspense_resolution']) AS t
    WHERE pg_catalog.to_regclass('public.' || t) IS NOT NULL;
    IF existing IS NOT NULL THEN
        RAISE EXCEPTION 'V119: tables % already exist', array_to_string(existing, ', ');
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id BETWEEN '45000000-0000-0000-0000-000000000024'
                     AND '45000000-0000-0000-0000-000000000025'
           OR permission_code IN ('suspense.resolve', 'suspense.approve')
    ) THEN
        RAISE EXCEPTION 'V119: 45000000-...-024 to -025 or one of its codes is already taken';
    END IF;
END $$;

CREATE TABLE public.suspense_item (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    receipt_id UUID NOT NULL,
    branch_id UUID NOT NULL,
    former_member_id UUID,
    amount NUMERIC(23, 6) NOT NULL,
    currency_code CHAR(3) NOT NULL,
    status TEXT NOT NULL,
    opened_on DATE NOT NULL,
    resolve_by DATE,
    escalate_on DATE,
    escalated_on DATE,
    closed_on DATE,
    opening_journal_id UUID NOT NULL,
    release_journal_id UUID,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_suspense_item_guid UNIQUE (guid),
    CONSTRAINT uq_suspense_item_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_suspense_item_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_suspense_item_receipt
        FOREIGN KEY (organisation_id, receipt_id)
        REFERENCES public.receipt (organisation_id, id),
    CONSTRAINT fk_suspense_item_branch
        FOREIGN KEY (organisation_id, branch_id)
        REFERENCES public.branch (organisation_id, id),
    CONSTRAINT fk_suspense_item_former_member
        FOREIGN KEY (organisation_id, former_member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT fk_suspense_item_opening_journal
        FOREIGN KEY (organisation_id, opening_journal_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT fk_suspense_item_release_journal
        FOREIGN KEY (organisation_id, release_journal_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT chk_suspense_item_amount CHECK (amount > 0),
    CONSTRAINT chk_suspense_item_currency CHECK (currency_code ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_suspense_item_status CHECK (status IN (
        'OPEN', 'IDENTIFIED', 'REFUNDED', 'REVERSED')),
    CONSTRAINT chk_suspense_item_closed
        CHECK ((status = 'OPEN') = (closed_on IS NULL)
            AND (status = 'OPEN') = (release_journal_id IS NULL)),
    -- A pack that gives one number of days may leave the other out.
    CONSTRAINT chk_suspense_item_dates
        CHECK ((resolve_by IS NULL OR resolve_by >= opened_on)
            AND (escalate_on IS NULL OR escalate_on >= COALESCE(resolve_by, opened_on))
            AND (closed_on IS NULL OR closed_on >= opened_on)),
    CONSTRAINT chk_suspense_item_escalated
        CHECK (escalated_on IS NULL OR (escalate_on IS NOT NULL AND escalated_on > escalate_on)),
    CONSTRAINT chk_suspense_item_row_version CHECK (row_version >= 0)
);

-- The money of a receipt waits once at a time; identified wrongly, it may wait again (M7).
CREATE UNIQUE INDEX uq_suspense_item_open
    ON public.suspense_item (organisation_id, receipt_id)
    WHERE status = 'OPEN';

CREATE INDEX idx_suspense_item_receipt
    ON public.suspense_item (organisation_id, receipt_id);

-- An access export and an erasure look for what a person was taken for.
CREATE INDEX idx_suspense_item_former_member
    ON public.suspense_item (organisation_id, former_member_id)
    WHERE former_member_id IS NOT NULL;

CREATE INDEX idx_suspense_item_opened
    ON public.suspense_item (organisation_id, opened_on, id);

CREATE INDEX idx_suspense_item_to_escalate
    ON public.suspense_item (organisation_id, escalate_on)
    WHERE status = 'OPEN' AND escalated_on IS NULL;

CREATE TABLE public.suspense_resolution (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    suspense_item_id UUID NOT NULL,
    kind TEXT NOT NULL,
    member_id UUID,
    split JSONB,
    refund_reference TEXT,
    request_reason TEXT NOT NULL,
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
    CONSTRAINT uq_suspense_resolution_guid UNIQUE (guid),
    CONSTRAINT uq_suspense_resolution_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_suspense_resolution_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_suspense_resolution_item
        FOREIGN KEY (organisation_id, suspense_item_id)
        REFERENCES public.suspense_item (organisation_id, id),
    CONSTRAINT fk_suspense_resolution_member
        FOREIGN KEY (organisation_id, member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT chk_suspense_resolution_kind CHECK (kind IN ('IDENTIFY', 'REFUND')),
    CONSTRAINT chk_suspense_resolution_facts
        CHECK ((kind = 'IDENTIFY') = (member_id IS NOT NULL)
            AND (kind = 'REFUND') = (refund_reference IS NOT NULL)
            AND (split IS NULL OR kind = 'IDENTIFY')),
    CONSTRAINT chk_suspense_resolution_split
        CHECK (split IS NULL OR CASE
            WHEN jsonb_typeof(split) = 'array' THEN jsonb_array_length(split) <= 50
            ELSE FALSE
        END),
    CONSTRAINT chk_suspense_resolution_refund_reference
        CHECK (refund_reference IS NULL OR (char_length(refund_reference) BETWEEN 1 AND 100
            AND refund_reference ~ '[^[:space:]]')),
    CONSTRAINT chk_suspense_resolution_request_reason
        CHECK (char_length(request_reason) BETWEEN 1 AND 500
            AND request_reason ~ '[^[:space:]]'),
    CONSTRAINT chk_suspense_resolution_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN')),
    CONSTRAINT chk_suspense_resolution_decision
        CHECK ((status = 'PENDING') = (decided_by IS NULL)
            AND (status = 'PENDING') = (decided_at IS NULL)),
    CONSTRAINT chk_suspense_resolution_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_suspense_resolution_second_actor
        CHECK (status <> 'REJECTED' OR decided_by <> proposed_by),
    CONSTRAINT chk_suspense_resolution_withdrawn
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    -- A tenant may let the person who asked approve (ADR 0066); the row then has to say so.
    CONSTRAINT chk_suspense_resolution_self_approved
        CHECK (self_approved = (status = 'APPROVED'
            AND decided_by IS NOT NULL AND decided_by = proposed_by)),
    CONSTRAINT chk_suspense_resolution_row_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_suspense_resolution_pending
    ON public.suspense_resolution (organisation_id, suspense_item_id)
    WHERE status = 'PENDING';

CREATE INDEX idx_suspense_resolution_item
    ON public.suspense_resolution (organisation_id, suspense_item_id);

CREATE INDEX idx_suspense_resolution_status
    ON public.suspense_resolution (organisation_id, status, proposed_at DESC);

CREATE INDEX idx_suspense_resolution_member
    ON public.suspense_resolution (organisation_id, member_id)
    WHERE member_id IS NOT NULL;

COMMENT ON TABLE public.suspense_item IS
    'The money of a receipt while nobody is known to own it (ADR 0067 M8).';
COMMENT ON COLUMN public.suspense_item.former_member_id IS
    'Whom the receipt named until its money was moved here, or null when it named nobody.';
COMMENT ON COLUMN public.suspense_item.resolve_by IS
    'The last day to settle it in time, from the pack''s days when it opened.';
COMMENT ON COLUMN public.suspense_item.escalated_on IS
    'The first business date on which it was found past escalate_on. The item stays open.';
COMMENT ON TABLE public.suspense_resolution IS
    'A request to say whose money it is, or that it was sent back, and its decision (M8).';
COMMENT ON COLUMN public.suspense_resolution.split IS
    'What the money pays, when a person states it: type, reference and amount of each part.';
COMMENT ON COLUMN public.suspense_resolution.refund_reference IS
    'How the bank or provider sent the money back.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.suspense_item FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.suspense_item TO %I', app_role);
    EXECUTE format('GRANT UPDATE (closed_on, escalated_on, release_journal_id, '
        || 'row_version, status, updated_at, updated_by)'
        || ' ON TABLE public.suspense_item TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.suspense_resolution FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.suspense_resolution TO %I', app_role);
    EXECUTE format('GRANT UPDATE (decided_at, decided_by, decision_reason, request_reason, '
        || 'row_version, self_approved, status, updated_at, updated_by)'
        || ' ON TABLE public.suspense_resolution TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    checked record;
    privilege text;
    updatable text[];
BEGIN
    FOR checked IN
        SELECT 'suspense_item' AS name,
            ARRAY['closed_on', 'escalated_on', 'release_journal_id', 'row_version',
                'status', 'updated_at', 'updated_by']::text[] AS columns
        UNION ALL
        SELECT 'suspense_resolution',
            ARRAY['decided_at', 'decided_by', 'decision_reason', 'request_reason', 'row_version',
                'self_approved', 'status', 'updated_at', 'updated_by']::text[]
    LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, 'INSERT')
        THEN
            RAISE EXCEPTION 'V119 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, checked.name;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, privilege) THEN
                RAISE EXCEPTION 'V119 post-condition failed: % holds table-level % on %',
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
            RAISE EXCEPTION 'V119 post-condition failed: % may update % on %',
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
    ('45000000-0000-0000-0000-000000000024', 'suspense.resolve',
     'Settle unidentified money', 'payments',
     'Ask for unidentified money to be given to a member or recorded as sent back.',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('45000000-0000-0000-0000-000000000025', 'suspense.approve',
     'Approve what unidentified money is', 'payments',
     'Approve or reject whose unidentified money it is, or that it was sent back.',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view
    ON required_view.permission_code = 'receipt.view'
WHERE mutation.permission_code IN ('suspense.resolve', 'suspense.approve')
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
  AND p.permission_code IN ('suspense.resolve', 'suspense.approve')
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    codes CONSTANT text[] := ARRAY['suspense.resolve', 'suspense.approve'];
    seeded BIGINT;
    paired BIGINT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded FROM public.permission
    WHERE module_code = 'payments' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND kind = 'MUTATION'
      AND ((id = '45000000-0000-0000-0000-000000000024'
            AND permission_code = 'suspense.resolve' AND risk_level = 'MEDIUM')
        OR (id = '45000000-0000-0000-0000-000000000025'
            AND permission_code = 'suspense.approve' AND risk_level = 'HIGH'));
    IF seeded <> 2 THEN
        RAISE EXCEPTION 'V119 post-condition failed: the two permissions are not seeded as '
            'planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE m.permission_code = ANY (codes)
      AND v.permission_code = 'receipt.view';
    IF paired <> 2 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code = ANY (codes)) <> 2 THEN
        RAISE EXCEPTION 'V119 post-condition failed: expected exactly two view requirements, '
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
        RAISE EXCEPTION 'V119 post-condition failed: % administrator role(s) lack a code', missing;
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
        RAISE EXCEPTION 'V119 post-condition failed: % grant(s) sit outside the administrator '
            'roles', widened;
    END IF;
END $$;
