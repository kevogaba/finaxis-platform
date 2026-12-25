-- Issue #556 (E3.5, epic #551): the transfer of shares from one member to another.
-- Design authority: docs/database/shares-erd.md ("Transfers (#556)") and ADR 0064 (D8, S12, S16,
-- S17, S19, S20). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS, in two parts.
--   1. share_transfer: a request to move part of an account to another member and its decision.
--      The two movements it makes are share_movement rows (V102), whose types already admit them.
--   2. The permission section (from the marker to the end): share_transfer.request and
--      share_transfer.approve (ids 007 and 008 of the 44000000-... block), their view requirement
--      and their grants to the administrator roles (V23's rule).
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT, and a
-- column-level UPDATE of the decision and of the reason, which erasure overwrites (S18). Who gives
-- how much to whom is never rewritten. No DELETE.
--
-- RE-RUNS. Part 1 is not re-runnable (its pre-condition refuses a second run). Part 2 is idempotent
-- (ON CONFLICT DO NOTHING) and its test re-runs it alone (ShareTransferPermissionMigrationTests).
-- Pre- and post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent).

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = '${app-role}') THEN
        RAISE EXCEPTION 'V103: the application role does not exist; V42 creates it';
    END IF;
    IF pg_catalog.to_regclass('public.share_transfer') IS NOT NULL THEN
        RAISE EXCEPTION 'V103: table share_transfer already exists';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id IN ('44000000-0000-0000-0000-000000000007',
                     '44000000-0000-0000-0000-000000000008')
           OR permission_code IN ('share_transfer.request', 'share_transfer.approve')
    ) THEN
        RAISE EXCEPTION 'V103: 44000000-...-007, -008 or a share_transfer code is already taken';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V103: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
END $$;

CREATE TABLE public.share_transfer (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    from_account_id UUID NOT NULL,
    to_member_id UUID NOT NULL,
    to_account_id UUID,
    amount NUMERIC(23, 6) NOT NULL,
    status TEXT NOT NULL,
    request_reason TEXT NOT NULL,
    committee_minute_reference TEXT,
    committee_met_on DATE,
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
    CONSTRAINT uq_share_transfer_guid UNIQUE (guid),
    CONSTRAINT uq_share_transfer_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_share_transfer_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_share_transfer_from_account
        FOREIGN KEY (organisation_id, from_account_id)
        REFERENCES public.share_account (organisation_id, id),
    CONSTRAINT fk_share_transfer_to_member
        FOREIGN KEY (organisation_id, to_member_id) REFERENCES public.member (organisation_id, id),
    CONSTRAINT fk_share_transfer_to_account
        FOREIGN KEY (organisation_id, to_account_id)
        REFERENCES public.share_account (organisation_id, id),
    CONSTRAINT chk_share_transfer_accounts CHECK (to_account_id <> from_account_id),
    CONSTRAINT chk_share_transfer_amount CHECK (amount > 0),
    CONSTRAINT chk_share_transfer_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN')),
    CONSTRAINT chk_share_transfer_decision
        CHECK ((status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL)
            OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    -- An approval names the account the shares reached and the committee's minute (S20).
    CONSTRAINT chk_share_transfer_approval
        CHECK ((status = 'APPROVED') = (to_account_id IS NOT NULL)
            AND (status = 'APPROVED') = (committee_minute_reference IS NOT NULL)
            AND (status = 'APPROVED') = (committee_met_on IS NOT NULL)),
    CONSTRAINT chk_share_transfer_committee_minute
        CHECK (char_length(committee_minute_reference) BETWEEN 1 AND 200
            AND committee_minute_reference ~ '[^[:space:]]'),
    CONSTRAINT chk_share_transfer_second_actor
        CHECK (status <> 'REJECTED' OR decided_by <> proposed_by),
    -- A tenant may let the person who asked approve (ADR 0064 S19); the row then has to say so.
    CONSTRAINT chk_share_transfer_self_approved
        CHECK (self_approved = (status = 'APPROVED' AND decided_by = proposed_by)),
    CONSTRAINT chk_share_transfer_withdrawn
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    CONSTRAINT chk_share_transfer_request_reason
        CHECK (char_length(request_reason) BETWEEN 1 AND 500 AND request_reason ~ '[^[:space:]]'),
    CONSTRAINT chk_share_transfer_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_share_transfer_row_version CHECK (row_version >= 0)
);

CREATE INDEX idx_share_transfer_from_account
    ON public.share_transfer (organisation_id, from_account_id, status);
CREATE INDEX idx_share_transfer_to_member
    ON public.share_transfer (organisation_id, to_member_id, status);
CREATE INDEX idx_share_transfer_proposed
    ON public.share_transfer (organisation_id, proposed_at DESC, id DESC);

COMMENT ON TABLE public.share_transfer IS
    'A request to move shares to another member, approved with the committee''s minute '
    '(ADR 0064 S20). The approval makes the two movements, whose source_reference names this row.';
COMMENT ON COLUMN public.share_transfer.to_member_id IS
    'Who is to receive the shares. An applicant may be named, and is admitted before the approval '
    '(ADR 0064 S16).';
COMMENT ON COLUMN public.share_transfer.request_reason IS
    'Typed text, so personal data: erasure of either person overwrites it (ADR 0064 S18).';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    planned CONSTANT text[] := ARRAY['committee_met_on', 'committee_minute_reference',
        'decided_at', 'decided_by', 'decision_reason', 'request_reason', 'row_version',
        'self_approved', 'status', 'to_account_id', 'updated_at', 'updated_by'];
    privilege text;
    updatable text[];
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.share_transfer FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.share_transfer TO %I', app_role);
    EXECUTE format('GRANT UPDATE (%s) ON TABLE public.share_transfer TO %I',
        array_to_string(planned, ', '), app_role);

    IF NOT pg_catalog.has_table_privilege(app_role, 'public.share_transfer', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.share_transfer', 'INSERT')
    THEN
        RAISE EXCEPTION 'V103 post-condition failed: % must hold SELECT, INSERT', app_role;
    END IF;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
    LOOP
        IF pg_catalog.has_table_privilege(app_role, 'public.share_transfer', privilege) THEN
            RAISE EXCEPTION 'V103 post-condition failed: % holds table-level %',
                app_role, privilege;
        END IF;
    END LOOP;
    SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name::text COLLATE "C")
    INTO updatable
    FROM information_schema.columns c
    WHERE c.table_schema = 'public' AND c.table_name = 'share_transfer'
      AND pg_catalog.has_column_privilege(app_role, 'public.share_transfer',
          c.column_name, 'UPDATE');
    IF updatable IS DISTINCT FROM planned THEN
        RAISE EXCEPTION 'V103 post-condition failed: % may update %', app_role, updatable;
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permissions (ADR 0064, block 44000000-..., module shares)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('44000000-0000-0000-0000-000000000007', 'share_transfer.request', 'Request share transfers',
     'shares', 'Ask to transfer a member''s shares to another member, and withdraw one''s own '
     'request (ADR 0064 S20).', 'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('44000000-0000-0000-0000-000000000008', 'share_transfer.approve', 'Approve share transfers',
     'shares', 'Approve a share transfer with the committee''s minute, which moves the shares, or '
     'reject it (ADR 0064 S20).', 'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'share_account.view'
WHERE mutation.permission_code IN ('share_transfer.request', 'share_transfer.approve')
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23): both codes.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code IN ('share_transfer.request', 'share_transfer.approve')
ON CONFLICT DO NOTHING;

-- Every seeded tenant administrator and the bootstrap local-admin hold both codes (V23's rule).
-- No other seeded bundle receives one.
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
  AND p.permission_code IN ('share_transfer.request', 'share_transfer.approve')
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
      AND kind = 'MUTATION'
      AND ((id = '44000000-0000-0000-0000-000000000007'
            AND permission_code = 'share_transfer.request' AND risk_level = 'MEDIUM')
        OR (id = '44000000-0000-0000-0000-000000000008'
            AND permission_code = 'share_transfer.approve' AND risk_level = 'HIGH'));
    IF seeded <> 2 THEN
        RAISE EXCEPTION 'V103 post-condition failed: the two share-transfer permissions '
            'are not seeded as planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE v.permission_code = 'share_account.view'
      AND m.permission_code IN ('share_transfer.request', 'share_transfer.approve');
    IF paired <> 2 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code LIKE 'share_transfer.%') <> 2 THEN
        RAISE EXCEPTION 'V103 post-condition failed: expected exactly two view requirements for '
            'the share-transfer mutations, found %', paired;
    END IF;

    SELECT COUNT(*) INTO held FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN
        ('share_transfer.request', 'share_transfer.approve')
      AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    IF held <> 2 THEN
        RAISE EXCEPTION 'V103 post-condition failed: PLATFORM_SUPER_ADMIN holds % of 2 '
            'share-transfer codes', held;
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
                 ('share_transfer.request', 'share_transfer.approve')) <> 2;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V103 post-condition failed: % tenant administrator role(s) lack a '
            'share-transfer code', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN
        ('share_transfer.request', 'share_transfer.approve')
      AND r.id <> '50000000-0000-0000-0000-000000000001'
      AND r.system_role
      AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222')));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V103 post-condition failed: % grant(s) of a share-transfer code sit '
            'outside the administrator roles', widened;
    END IF;
END $$;
