-- Issue #449: a suspense or clearing account that holds more than the tenant approved is an alert.
-- Design authority: docs/database/accounting-erd.md ("#449: balance watch"). If this file and that
-- disagree, correct this file forward rather than diverging.
--
-- WHAT IT ADDS.
--   * gl_account.balance_watch: a nullable tag, SUSPENSE or CLEARING, on an account whose balance
--     should stay near zero (a suspense account holds what could not be classified, a clearing
--     account what is in flight). A tag and not a designation (V48, V54): a designation names the
--     one live account per tenant that plays a role, and a tenant has several suspense and
--     clearing accounts. Only a postable, non-control ASSET or LIABILITY account carries one.
--   * balance_watch_threshold: the largest absolute functional balance the tenant accepts on a
--     tagged account of one kind. A request and an approval (ADR 0048's shape, as V53's tolerance
--     and rates): PENDING until a second person approves or rejects it or its proposer withdraws
--     it; approving a successor moves the approved row to SUPERSEDED. A tenant with no APPROVED
--     threshold for a kind is not watching that kind: the sweep skips it, so this file changes no
--     existing tenant's behaviour and no application property carries a tenant's number.
--   * two permissions (41000000-...-036 and ...-037), each mutation requiring gl_account.view.
--
-- WHAT IT ENFORCES (the database's copy of what the services apply first).
--   * A tag is only SUSPENSE or CLEARING, and only on a postable, non-control ASSET or LIABILITY
--     account.
--   * At most one APPROVED and at most one PENDING threshold per tenant and kind.
--   * A decision is recorded whole exactly when the row has left PENDING.
--   * The approver and the rejecter are never the proposer; only the proposer withdraws.
--   * A rejection, and only a rejection, carries a bounded, non-blank reason.
--
-- GRANTS (V42's rule for a new table). SELECT, INSERT and UPDATE on the decision columns only,
-- after a REVOKE ALL, so who proposed a threshold and at what value cannot be rewritten. No
-- DELETE. NarrowedTablePrivileges carries the same column set.
--
-- PERMISSIONS. balance_watch_threshold.propose and balance_watch_threshold.approve (MUTATION,
-- MEDIUM, TENANT scope, module accounting): MEDIUM because a threshold only moves an alert, never
-- a posting. V23's rule: every seeded tenant administrator holds both and PLATFORM_SUPER_ADMIN
-- holds the catalogue. NO non-admin seeded role holds either: raising a threshold silences an
-- alert, an administrator's act. Roles a tenant composed itself are not touched.
--
-- No trigger (ADR 0024 does not apply), no data. One transaction under a 5 s lock timeout (the
-- column is added without a default, so no table rewrite); CREATE TABLE without IF NOT EXISTS on
-- purpose (V43 and V47's precedent). The permission inserts are ON CONFLICT DO NOTHING. Pre- and
-- post-conditions are asserted in-file. Not idempotent.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V56: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.balance_watch_threshold') IS NOT NULL THEN
        RAISE EXCEPTION 'V56: balance_watch_threshold already exists; it was not created by this '
            'migration';
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_attribute
        WHERE attrelid = 'public.gl_account'::regclass AND attname = 'balance_watch'
          AND NOT attisdropped
    ) THEN
        RAISE EXCEPTION 'V56: gl_account.balance_watch already exists';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V56: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
    IF EXISTS (
        SELECT 1 FROM permission
        WHERE id BETWEEN '41000000-0000-0000-0000-000000000036'
                     AND '41000000-0000-0000-0000-000000000037'
          AND permission_code NOT IN ('balance_watch_threshold.propose',
              'balance_watch_threshold.approve')
    ) THEN
        RAISE EXCEPTION 'V56: an accounting identifier 41000000-...-036 or -037 is taken by '
            'another code';
    END IF;
END $$;

ALTER TABLE public.gl_account
    ADD COLUMN balance_watch TEXT,
    ADD CONSTRAINT chk_gl_account_balance_watch
        CHECK (balance_watch IS NULL OR balance_watch IN ('SUSPENSE', 'CLEARING')),
    ADD CONSTRAINT chk_gl_account_balance_watch_shape
        CHECK (balance_watch IS NULL OR (
            account_class IN ('ASSET', 'LIABILITY')
            AND account_usage = 'POSTABLE'
            AND NOT is_control_account
        ));

COMMENT ON COLUMN public.gl_account.balance_watch IS
    'SUSPENSE or CLEARING marks an account whose balance should stay near zero; the proof sweep '
    'alerts when its absolute functional balance passes the tenant''s approved '
    'balance_watch_threshold for the kind. NULL is not watched. Issue #449.';

CREATE TABLE public.balance_watch_threshold (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL REFERENCES public.organisation (id),
    watch_kind TEXT NOT NULL,
    threshold_amount NUMERIC(23, 6) NOT NULL,
    status TEXT NOT NULL,
    proposed_by UUID NOT NULL,
    proposed_at TIMESTAMPTZ NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_balance_watch_threshold_guid UNIQUE (guid),
    CONSTRAINT uq_balance_watch_threshold_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT chk_balance_watch_threshold_kind CHECK (watch_kind IN ('SUSPENSE', 'CLEARING')),
    CONSTRAINT chk_balance_watch_threshold_amount CHECK (threshold_amount >= 0),
    CONSTRAINT chk_balance_watch_threshold_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN', 'SUPERSEDED')),
    CONSTRAINT chk_balance_watch_threshold_decision
        CHECK ((status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL)
            OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    CONSTRAINT chk_balance_watch_threshold_second_actor
        CHECK (status NOT IN ('APPROVED', 'REJECTED', 'SUPERSEDED') OR decided_by <> proposed_by),
    CONSTRAINT chk_balance_watch_threshold_withdrawn_by_proposer
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    CONSTRAINT chk_balance_watch_threshold_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_balance_watch_threshold_version CHECK (row_version >= 0)
);

-- The sweep's read is a probe of this index: the one approved threshold of each kind.
CREATE UNIQUE INDEX uq_balance_watch_threshold_approved
    ON public.balance_watch_threshold (organisation_id, watch_kind)
    WHERE status = 'APPROVED';

CREATE UNIQUE INDEX uq_balance_watch_threshold_pending
    ON public.balance_watch_threshold (organisation_id, watch_kind)
    WHERE status = 'PENDING';

CREATE INDEX idx_balance_watch_threshold_organisation_proposed
    ON public.balance_watch_threshold (organisation_id, proposed_at DESC, id DESC);

COMMENT ON TABLE public.balance_watch_threshold IS
    'The largest absolute functional balance a tenant accepts on a SUSPENSE or CLEARING account, '
    'proposed by one person and approved by another. A tenant with no APPROVED row for a kind is '
    'not watching it. An approved row is never edited: a successor supersedes it. Issue #449.';
COMMENT ON COLUMN public.balance_watch_threshold.threshold_amount IS
    'In the tenant''s functional currency. A balance strictly above it is over the threshold.';
COMMENT ON COLUMN public.balance_watch_threshold.decision_reason IS
    'A rejection''s reason, required for REJECTED and absent otherwise. Never copied to '
    'audit_event (#366).';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.balance_watch_threshold FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.balance_watch_threshold TO %I',
        app_role);
    EXECUTE format('GRANT UPDATE (status, decided_by, decided_at, decision_reason, updated_at, '
        'updated_by, row_version) ON TABLE public.balance_watch_threshold TO %I', app_role);
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permissions
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('41000000-0000-0000-0000-000000000036', 'balance_watch_threshold.propose',
     'Propose a balance watch threshold', 'accounting',
     'Propose, and withdraw one''s own proposal of, the balance a suspense or clearing account '
     || 'may hold before the monitoring alerts: held by the administrator roles only.',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('41000000-0000-0000-0000-000000000037', 'balance_watch_threshold.approve',
     'Approve a balance watch threshold', 'accounting',
     'Approve or reject a balance watch threshold another person proposed: held by the '
     || 'administrator roles only.',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT (permission_code) DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'gl_account.view'
WHERE mutation.permission_code IN ('balance_watch_threshold.propose',
    'balance_watch_threshold.approve')
ON CONFLICT ON CONSTRAINT uq_permission_view_requirement DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code LIKE 'balance\_watch\_threshold.%'
ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

-- Every seeded tenant administrator holds every ACTIVE tenant-scope code (V23).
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
  AND p.permission_code LIKE 'balance\_watch\_threshold.%'
ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    col text;
    seeded BIGINT;
    paired BIGINT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.balance_watch_threshold', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.balance_watch_threshold', 'INSERT')
        OR pg_catalog.has_table_privilege(app_role, 'public.balance_watch_threshold', 'DELETE')
        OR pg_catalog.has_table_privilege(app_role, 'public.balance_watch_threshold', 'TRUNCATE')
    THEN
        RAISE EXCEPTION 'V56 post-condition failed: % must hold SELECT, INSERT and no DELETE or '
            'TRUNCATE on balance_watch_threshold', app_role;
    END IF;
    FOREACH col IN ARRAY ARRAY['organisation_id', 'watch_kind', 'threshold_amount',
        'proposed_by', 'proposed_at', 'created_at'] LOOP
        IF pg_catalog.has_column_privilege(app_role, 'public.balance_watch_threshold', col,
                'UPDATE') THEN
            RAISE EXCEPTION 'V56 post-condition failed: % may still update '
                'balance_watch_threshold.%', app_role, col;
        END IF;
    END LOOP;

    SELECT COUNT(*) INTO seeded
    FROM permission
    WHERE permission_code LIKE 'balance\_watch\_threshold.%' AND module_code = 'accounting'
      AND status = 'ACTIVE' AND grant_scope = 'TENANT' AND kind = 'MUTATION';
    IF seeded <> 2 THEN
        RAISE EXCEPTION 'Expected two balance-watch permissions but found %', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM permission_view_requirement r
    JOIN permission m ON m.id = r.permission_id
    JOIN permission v ON v.id = r.required_view_permission_id
    WHERE m.permission_code LIKE 'balance\_watch\_threshold.%'
      AND v.permission_code = 'gl_account.view';
    IF paired <> 2 THEN
        RAISE EXCEPTION 'Expected two balance-watch mutations to require gl_account.view but '
            'found % pairing(s)', paired;
    END IF;

    SELECT COUNT(*) INTO missing
    FROM permission p
    WHERE p.permission_code LIKE 'balance\_watch\_threshold.%'
      AND NOT EXISTS (
          SELECT 1 FROM role_permission rp
          WHERE rp.role_id = '50000000-0000-0000-0000-000000000001' AND rp.permission_id = p.id
      );
    IF missing > 0 THEN
        RAISE EXCEPTION 'PLATFORM_SUPER_ADMIN lacks % balance-watch permission(s)', missing;
    END IF;

    SELECT COUNT(*) INTO missing
    FROM role r
    CROSS JOIN permission p
    WHERE r.system_role
      AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
      AND (
          r.role_code = 'TENANT_ADMIN'
          OR (r.role_code = 'local-admin'
              AND r.organisation_id = '22222222-2222-2222-2222-222222222222')
      )
      AND p.permission_code LIKE 'balance\_watch\_threshold.%'
      AND NOT EXISTS (
          SELECT 1 FROM role_permission rp WHERE rp.role_id = r.id AND rp.permission_id = p.id
      );
    IF missing > 0 THEN
        RAISE EXCEPTION '% seeded tenant administrator grant(s) of a balance-watch code are '
            'missing', missing;
    END IF;

    -- The point of the codes: no seeded non-administrator role holds one.
    SELECT COUNT(*) INTO widened
    FROM role_permission rp
    JOIN role r ON r.id = rp.role_id
    JOIN permission p ON p.id = rp.permission_id
    WHERE p.permission_code LIKE 'balance\_watch\_threshold.%'
      AND r.system_role
      AND r.role_code NOT IN ('TENANT_ADMIN', 'local-admin', 'PLATFORM_SUPER_ADMIN');
    IF widened > 0 THEN
        RAISE EXCEPTION '% non-administrator role(s) hold a balance-watch code', widened;
    END IF;
END $$;
