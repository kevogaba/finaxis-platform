-- Issue #554 (E3.3, epic #551): share accounts, balances, movements and their reversal requests.
-- Design authority: docs/database/shares-erd.md ("Accounts and movements (#554)") and ADR 0064
-- (D1, D2, D4, D5, S2, S15 to S19, S22). If this file and the ERD disagree, correct this file
-- forward.
--
-- WHAT IT ADDS, in two parts.
--   1. share_account (one per member and product, in the branch it opened in), share_movement (the
--      append-only sub-ledger, one row per posting and account), share_balance (what the movements
--      sum to), share_capital_total (the tenant's paid-up total per currency, the lock of the
--      ownership cap) and share_reversal (a request to reverse a movement, used while the tenant
--      wants a second person).
--   2. The permission section (from the marker to the end): share_account.view,
--      share_movement.post and share_movement.reverse (ids 004 to 006 of the 44000000-... block),
--      their view requirements and their grants to the administrator roles (V23's rule).
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT on every
-- table and a column-level UPDATE. On a movement only its reason, which erasure overwrites (S18):
-- an amount is never rewritten. No DELETE anywhere.
--
-- RE-RUNS. Part 1 is not re-runnable (its pre-condition refuses a second run). Part 2 is idempotent
-- (ON CONFLICT DO NOTHING) and its test re-runs it alone (ShareAccountPermissionMigrationTests).
-- Pre- and post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply): that a balance equals its movements is the reconciliation
-- proof's to show (#557). One transaction under a 5 s lock timeout. CREATE TABLE without IF NOT
-- EXISTS on purpose (V43's precedent).

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    existing text[];
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V102: the application role % does not exist; V42 creates it', app_role;
    END IF;
    SELECT pg_catalog.array_agg(t ORDER BY t) INTO existing
    FROM unnest(ARRAY['share_account', 'share_balance', 'share_capital_total', 'share_movement',
                      'share_reversal']) AS t
    WHERE pg_catalog.to_regclass('public.' || t) IS NOT NULL;
    IF existing IS NOT NULL THEN
        RAISE EXCEPTION 'V102: tables % already exist', array_to_string(existing, ', ');
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id IN ('44000000-0000-0000-0000-000000000004',
                     '44000000-0000-0000-0000-000000000005',
                     '44000000-0000-0000-0000-000000000006')
           OR permission_code IN ('share_account.view', 'share_movement.post',
                                  'share_movement.reverse')
    ) THEN
        RAISE EXCEPTION 'V102: 44000000-...-004 to -006 or a share account code is already taken';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V102: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
END $$;

CREATE TABLE public.share_account (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    member_id UUID NOT NULL,
    share_product_id UUID NOT NULL,
    branch_id UUID NOT NULL,
    account_number TEXT NOT NULL,
    status TEXT NOT NULL,
    opened_on DATE NOT NULL,
    closed_on DATE,
    buildup_starts_on DATE,
    dividend_payout_route TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_share_account_guid UNIQUE (guid),
    CONSTRAINT uq_share_account_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_share_account_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT uq_share_account_member_product
        UNIQUE (organisation_id, member_id, share_product_id),
    CONSTRAINT uq_share_account_number UNIQUE (organisation_id, account_number),
    CONSTRAINT fk_share_account_member
        FOREIGN KEY (organisation_id, member_id) REFERENCES public.member (organisation_id, id),
    CONSTRAINT fk_share_account_share_product
        FOREIGN KEY (organisation_id, share_product_id)
        REFERENCES public.share_product (organisation_id, id),
    CONSTRAINT fk_share_account_branch
        FOREIGN KEY (organisation_id, branch_id) REFERENCES public.branch (organisation_id, id),
    CONSTRAINT chk_share_account_number
        CHECK (char_length(account_number) BETWEEN 1 AND 61
            AND account_number ~ '[^[:space:]]'),
    CONSTRAINT chk_share_account_status CHECK (status IN ('OPEN', 'CLOSED')),
    CONSTRAINT chk_share_account_closed
        CHECK ((status = 'CLOSED') = (closed_on IS NOT NULL)
            AND (closed_on IS NULL OR closed_on >= opened_on)),
    CONSTRAINT chk_share_account_payout_route
        CHECK (dividend_payout_route IN ('SAVINGS', 'CASH', 'REINVEST', 'PAYABLE')),
    CONSTRAINT chk_share_account_row_version CHECK (row_version >= 0)
);

CREATE INDEX idx_share_account_branch
    ON public.share_account (organisation_id, branch_id, account_number);

CREATE TABLE public.share_movement (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    share_account_id UUID NOT NULL,
    movement_type TEXT NOT NULL,
    amount NUMERIC(23, 6) NOT NULL,
    value_date DATE NOT NULL,
    source_reference TEXT NOT NULL,
    journal_entry_id UUID NOT NULL,
    reverses_movement_id UUID,
    reason TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    CONSTRAINT uq_share_movement_guid UNIQUE (guid),
    CONSTRAINT uq_share_movement_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_share_movement_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT uq_share_movement_source
        UNIQUE (organisation_id, source_reference, share_account_id),
    -- The reversed movement is the account's own: the key carries the account.
    CONSTRAINT uq_share_movement_account_id UNIQUE (organisation_id, share_account_id, id),
    CONSTRAINT uq_share_movement_reverses UNIQUE (reverses_movement_id),
    CONSTRAINT fk_share_movement_share_account
        FOREIGN KEY (organisation_id, share_account_id)
        REFERENCES public.share_account (organisation_id, id),
    CONSTRAINT fk_share_movement_journal_entry
        FOREIGN KEY (organisation_id, journal_entry_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT fk_share_movement_reverses
        FOREIGN KEY (organisation_id, share_account_id, reverses_movement_id)
        REFERENCES public.share_movement (organisation_id, share_account_id, id),
    CONSTRAINT chk_share_movement_type
        CHECK (movement_type IN ('CONTRIBUTION', 'TRANSFER_IN', 'TRANSFER_OUT', 'REFUND', 'OFFSET',
            'SEIZURE', 'REINVESTMENT', 'OPENING', 'REVERSAL')),
    CONSTRAINT chk_share_movement_amount
        CHECK (CASE
            WHEN movement_type IN ('CONTRIBUTION', 'TRANSFER_IN', 'REINVESTMENT', 'OPENING')
                THEN amount > 0
            WHEN movement_type = 'REVERSAL' THEN amount <> 0
            ELSE amount < 0
        END),
    CONSTRAINT chk_share_movement_source_reference
        CHECK (char_length(source_reference) BETWEEN 1 AND 200
            AND source_reference ~ '[^[:space:]]'),
    CONSTRAINT chk_share_movement_reversal
        CHECK ((movement_type = 'REVERSAL') = (reverses_movement_id IS NOT NULL)
            AND (movement_type <> 'REVERSAL' OR reason IS NOT NULL)),
    CONSTRAINT chk_share_movement_reason
        CHECK (reason IS NULL OR (char_length(reason) BETWEEN 1 AND 500
            AND reason ~ '[^[:space:]]'))
);

CREATE INDEX idx_share_movement_account_date
    ON public.share_movement (organisation_id, share_account_id, value_date, id);

CREATE TABLE public.share_balance (
    share_account_id UUID PRIMARY KEY,
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    paid_amount NUMERIC(23, 6) NOT NULL,
    last_movement_on DATE,
    last_movement_id UUID,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_share_balance_guid UNIQUE (guid),
    CONSTRAINT fk_share_balance_share_account
        FOREIGN KEY (organisation_id, share_account_id)
        REFERENCES public.share_account (organisation_id, id),
    CONSTRAINT fk_share_balance_movement
        FOREIGN KEY (organisation_id, share_account_id, last_movement_id)
        REFERENCES public.share_movement (organisation_id, share_account_id, id),
    CONSTRAINT chk_share_balance_paid_amount CHECK (paid_amount >= 0),
    CONSTRAINT chk_share_balance_last_movement
        CHECK ((last_movement_on IS NULL) = (last_movement_id IS NULL)),
    CONSTRAINT chk_share_balance_row_version CHECK (row_version >= 0)
);

CREATE TABLE public.share_capital_total (
    organisation_id UUID NOT NULL,
    currency_code CHAR(3) NOT NULL,
    guid UUID NOT NULL DEFAULT uuidv7(),
    paid_amount NUMERIC(23, 6) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT pk_share_capital_total PRIMARY KEY (organisation_id, currency_code),
    CONSTRAINT uq_share_capital_total_guid UNIQUE (guid),
    CONSTRAINT fk_share_capital_total_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT chk_share_capital_total_currency CHECK (currency_code ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_share_capital_total_paid_amount CHECK (paid_amount >= 0),
    CONSTRAINT chk_share_capital_total_row_version CHECK (row_version >= 0)
);

CREATE TABLE public.share_reversal (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    share_movement_id UUID NOT NULL,
    status TEXT NOT NULL,
    request_reason TEXT NOT NULL,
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
    CONSTRAINT uq_share_reversal_guid UNIQUE (guid),
    CONSTRAINT uq_share_reversal_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_share_reversal_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_share_reversal_movement
        FOREIGN KEY (organisation_id, share_movement_id)
        REFERENCES public.share_movement (organisation_id, id),
    CONSTRAINT chk_share_reversal_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN')),
    CONSTRAINT chk_share_reversal_decision
        CHECK ((status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL)
            OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    CONSTRAINT chk_share_reversal_second_actor
        CHECK (status <> 'REJECTED' OR decided_by <> proposed_by),
    -- A tenant may let the person who asked approve (ADR 0064 S19); the row then has to say so.
    CONSTRAINT chk_share_reversal_self_approved
        CHECK (self_approved = (status = 'APPROVED' AND decided_by = proposed_by)),
    CONSTRAINT chk_share_reversal_withdrawn
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    CONSTRAINT chk_share_reversal_request_reason
        CHECK (request_reason IS NULL OR (char_length(request_reason) BETWEEN 1 AND 500
            AND request_reason ~ '[^[:space:]]')),
    CONSTRAINT chk_share_reversal_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_share_reversal_row_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_share_reversal_pending
    ON public.share_reversal (organisation_id, share_movement_id)
    WHERE status = 'PENDING';

COMMENT ON TABLE public.share_account IS
    'A member''s holding of one share product (ADR 0064 S17, S22), in the branch it opened '
    'in. It is the sub-ledger position the SHARE_CAPITAL lines name by account_number.';
COMMENT ON TABLE public.share_movement IS
    'The share sub-ledger (ADR 0064 D4): one signed amount per posting and account, written '
    'with its journal. Never rewritten or deleted; a mistake is reversed by another movement.';
COMMENT ON COLUMN public.share_movement.reason IS
    'Typed text, so personal data: erasure overwrites it with a fixed text (ADR 0064 S18).';
COMMENT ON TABLE public.share_balance IS
    'What an account''s movements sum to, written only with a movement and rebuildable from them.';
COMMENT ON TABLE public.share_capital_total IS
    'A tenant''s paid-up share capital per currency, locked first by every movement, so that the '
    'ownership cap is judged against a total no other movement is changing (ADR 0064 S2).';
COMMENT ON TABLE public.share_reversal IS
    'A request to reverse a movement, decided by a second person while the tenant wants one '
    '(ADR 0064 S19); a reversal made in one step has no row here.';

-- One list drives the grants and their proof: the columns the application may update.
CREATE TEMPORARY TABLE v93_updatable ON COMMIT DROP AS
SELECT name, columns FROM (
        SELECT 'share_account' AS name,
            ARRAY['buildup_starts_on', 'closed_on', 'dividend_payout_route', 'row_version',
                'status', 'updated_at', 'updated_by'] AS columns
        UNION ALL
        SELECT 'share_balance',
            ARRAY['last_movement_id', 'last_movement_on', 'paid_amount', 'row_version',
                'updated_at', 'updated_by']
        UNION ALL
        SELECT 'share_capital_total',
            ARRAY['paid_amount', 'row_version', 'updated_at', 'updated_by']
        UNION ALL
        SELECT 'share_movement',
            ARRAY['reason']
        UNION ALL
        SELECT 'share_reversal',
            ARRAY['decided_at', 'decided_by', 'decision_reason', 'request_reason',
                'row_version', 'self_approved', 'status', 'updated_at', 'updated_by']
) AS updatable;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    granted record;
    privilege text;
    updatable text[];
BEGIN
    FOR granted IN SELECT * FROM v93_updatable LOOP
        EXECUTE format('REVOKE ALL ON TABLE public.%I FROM %I', granted.name, app_role);
        EXECUTE format('GRANT SELECT, INSERT ON TABLE public.%I TO %I', granted.name, app_role);
        EXECUTE format('GRANT UPDATE (%s) ON TABLE public.%I TO %I',
            array_to_string(granted.columns, ', '), granted.name, app_role);

        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, 'INSERT')
        THEN
            RAISE EXCEPTION 'V102 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, granted.name;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, privilege) THEN
                RAISE EXCEPTION 'V102 post-condition failed: % holds table-level % on %',
                    app_role, privilege, granted.name;
            END IF;
        END LOOP;
        SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name::text COLLATE "C")
        INTO updatable
        FROM information_schema.columns c
        WHERE c.table_schema = 'public' AND c.table_name = granted.name
          AND pg_catalog.has_column_privilege(app_role, 'public.' || granted.name,
              c.column_name, 'UPDATE');
        IF updatable IS DISTINCT FROM granted.columns THEN
            RAISE EXCEPTION 'V102 post-condition failed: % may update % on %',
                app_role, updatable, granted.name;
        END IF;
    END LOOP;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permissions (ADR 0064, block 44000000-..., module shares)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('44000000-0000-0000-0000-000000000004', 'share_account.view', 'View share accounts',
     'shares', 'Read the members'' share accounts, their balances, movements and reversal '
     'requests (ADR 0064).', 'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('44000000-0000-0000-0000-000000000005', 'share_movement.post', 'Post share movements',
     'shares', 'Record a member''s share contribution, which posts to the ledger (ADR 0064 D4).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('44000000-0000-0000-0000-000000000006', 'share_movement.reverse', 'Reverse share movements',
     'shares', 'Ask for, approve, reject or make the reversal of a share movement (ADR 0064 S19).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'share_account.view'
WHERE mutation.permission_code IN ('share_movement.post', 'share_movement.reverse')
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23): all three codes.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code IN ('share_account.view', 'share_movement.post', 'share_movement.reverse')
ON CONFLICT DO NOTHING;

-- Every seeded tenant administrator and the bootstrap local-admin hold the three codes (V23's
-- rule). No other seeded bundle receives one.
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
  AND p.permission_code IN ('share_account.view', 'share_movement.post', 'share_movement.reverse')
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
    WHERE module_code = 'shares' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND ((id = '44000000-0000-0000-0000-000000000004' AND permission_code = 'share_account.view'
            AND kind = 'VIEW' AND risk_level = 'LOW')
        OR (id = '44000000-0000-0000-0000-000000000005'
            AND permission_code = 'share_movement.post'
            AND kind = 'MUTATION' AND risk_level = 'HIGH')
        OR (id = '44000000-0000-0000-0000-000000000006'
            AND permission_code = 'share_movement.reverse'
            AND kind = 'MUTATION' AND risk_level = 'HIGH'));
    IF seeded <> 3 THEN
        RAISE EXCEPTION 'V102 post-condition failed: the three share-account permissions '
            'are not seeded as planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE v.permission_code = 'share_account.view'
      AND m.permission_code IN ('share_movement.post', 'share_movement.reverse');
    IF paired <> 2 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code LIKE 'share_movement.%') <> 2 THEN
        RAISE EXCEPTION 'V102 post-condition failed: expected exactly two view requirements for '
            'the share-movement mutations, found %', paired;
    END IF;

    SELECT COUNT(*) INTO held FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN
        ('share_account.view', 'share_movement.post', 'share_movement.reverse')
      AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    IF held <> 3 THEN
        RAISE EXCEPTION 'V102 post-condition failed: PLATFORM_SUPER_ADMIN holds % of 3 '
            'share-account codes', held;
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
             AND p.permission_code IN
                 ('share_account.view', 'share_movement.post', 'share_movement.reverse')) <> 3;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V102 post-condition failed: % tenant administrator role(s) lack a '
            'share-account code', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN
        ('share_account.view', 'share_movement.post', 'share_movement.reverse')
      AND r.id <> '50000000-0000-0000-0000-000000000001'
      AND r.system_role
      AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222')));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V102 post-condition failed: % grant(s) of a share-account code sit outside '
            'the administrator roles', widened;
    END IF;
END $$;
