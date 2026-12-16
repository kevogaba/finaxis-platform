-- Issue #444, ADR 0054: reference exchange rates and an approved tolerance on declared rates.
-- Design authority: docs/adr/0054-reference-exchange-rates-and-tolerance.md and
-- docs/database/accounting-erd.md ("Proposed for issues #444-#447"). If this file and those
-- disagree, correct this file forward rather than diverging.
--
-- WHAT IT ADDS.
--   * exchange_rate: a dated reference rate, one unit of currency_code worth
--     functional_per_unit_rate units of the tenant's functional currency (ADR 0050's direction),
--     of type DAILY or CLOSING. A request and an approval (ADR 0048's shape): PENDING until a
--     second person approves or rejects it, or its proposer withdraws it; an approved row is never
--     edited, and approving a correction moves the earlier approved row to SUPERSEDED.
--   * exchange_rate_tolerance: a band in basis points around the reference, the tenant default
--     (currency_code NULL) or one currency's override, with the maximum age of the reference. The
--     same lifecycle plus RETIRED, an approved row the tenant stopped using. A tenant with no
--     approved default tolerance is not enforcing (ADR 0054 decision 4), so this file changes no
--     existing tenant's behaviour.
--   * five permissions (41000000-...-029 to ...-033), each mutation requiring exchange_rate.view.
--
-- WHAT IT ENFORCES (the database's copy of what the services apply first).
--   * At most one APPROVED and at most one PENDING row per key.
--   * A decision is recorded whole exactly when the row has left PENDING.
--   * The approver and the rejecter are never the proposer; only the proposer withdraws; a
--     retirement is by someone other than the approver.
--   * A rejection, and only a rejection, carries a bounded, non-blank reason.
--
-- GRANTS (V42's rule for a new table). SELECT, INSERT and UPDATE on the decision columns only,
-- after a REVOKE ALL, so who proposed a rate, for which day and at what value cannot be rewritten.
-- No DELETE. NarrowedTablePrivileges carries the same column sets.
--
-- PERMISSIONS. exchange_rate.view (VIEW, LOW), exchange_rate.propose (MEDIUM),
-- exchange_rate.approve (HIGH), exchange_rate_tolerance.propose (HIGH) and
-- exchange_rate_tolerance.approve (HIGH), all TENANT scope, module accounting. V23's rule: every
-- seeded tenant administrator holds all five and PLATFORM_SUPER_ADMIN holds the catalogue. The
-- seeded ACCOUNTING_OPERATOR (the maker) gains view and propose, and ACCOUNTING_APPROVER view and
-- approve, for rates only. NO non-admin seeded role holds a tolerance code: loosening the band is
-- an administrator's act. Roles a tenant composed itself (system_role = FALSE) are not touched.
--
-- No trigger (ADR 0024 does not apply), no data. One transaction; CREATE TABLE without IF NOT
-- EXISTS on purpose (V43 and V47's precedent), so a table of either name this file did not create
-- fails the precondition. The permission inserts are ON CONFLICT DO NOTHING. Pre- and
-- post-conditions are asserted in-file.

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V53: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.exchange_rate') IS NOT NULL
        OR pg_catalog.to_regclass('public.exchange_rate_tolerance') IS NOT NULL THEN
        RAISE EXCEPTION 'V53: exchange_rate or exchange_rate_tolerance already exists; it was not '
            'created by this migration';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V53: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
    IF EXISTS (
        SELECT 1 FROM permission
        WHERE id BETWEEN '41000000-0000-0000-0000-000000000029'
                     AND '41000000-0000-0000-0000-000000000033'
          AND permission_code NOT IN ('exchange_rate.view', 'exchange_rate.propose',
              'exchange_rate.approve', 'exchange_rate_tolerance.propose',
              'exchange_rate_tolerance.approve')
    ) THEN
        RAISE EXCEPTION 'V53: an accounting identifier 41000000-...-029 to -033 is taken by '
            'another code';
    END IF;
END $$;

CREATE TABLE public.exchange_rate (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL REFERENCES public.organisation (id),
    currency_code CHAR(3) NOT NULL,
    functional_currency_code CHAR(3) NOT NULL,
    rate_type TEXT NOT NULL,
    rate_date DATE NOT NULL,
    functional_per_unit_rate NUMERIC(20, 10) NOT NULL,
    source TEXT NOT NULL DEFAULT 'MANUAL',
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
    CONSTRAINT uq_exchange_rate_guid UNIQUE (guid),
    CONSTRAINT uq_exchange_rate_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT chk_exchange_rate_currency CHECK (currency_code ~ '^[A-Z]{3}$'
        AND functional_currency_code ~ '^[A-Z]{3}$'
        AND currency_code <> functional_currency_code),
    CONSTRAINT chk_exchange_rate_type CHECK (rate_type IN ('DAILY', 'CLOSING')),
    CONSTRAINT chk_exchange_rate_positive CHECK (functional_per_unit_rate > 0),
    CONSTRAINT chk_exchange_rate_source CHECK (char_length(source) BETWEEN 1 AND 40),
    CONSTRAINT chk_exchange_rate_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN', 'SUPERSEDED')),
    CONSTRAINT chk_exchange_rate_decision
        CHECK ((status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL)
            OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    CONSTRAINT chk_exchange_rate_second_actor
        CHECK (status NOT IN ('APPROVED', 'REJECTED', 'SUPERSEDED') OR decided_by <> proposed_by),
    CONSTRAINT chk_exchange_rate_withdrawn_by_proposer
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    CONSTRAINT chk_exchange_rate_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_exchange_rate_version CHECK (row_version >= 0)
);

-- The lookup the posting check reads (ADR 0054 decision 1) is a probe of this index: the approved
-- row with the greatest rate_date at or before the posting date.
CREATE UNIQUE INDEX uq_exchange_rate_approved
    ON public.exchange_rate (organisation_id, currency_code, rate_type, rate_date)
    WHERE status = 'APPROVED';

CREATE UNIQUE INDEX uq_exchange_rate_pending
    ON public.exchange_rate (organisation_id, currency_code, rate_type, rate_date)
    WHERE status = 'PENDING';

CREATE INDEX idx_exchange_rate_organisation_proposed
    ON public.exchange_rate (organisation_id, proposed_at DESC, id DESC);

CREATE TABLE public.exchange_rate_tolerance (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL REFERENCES public.organisation (id),
    currency_code CHAR(3),
    tolerance_bps INTEGER NOT NULL,
    max_rate_age_days INTEGER NOT NULL DEFAULT 0,
    status TEXT NOT NULL,
    proposed_by UUID NOT NULL,
    proposed_at TIMESTAMPTZ NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    retired_by UUID,
    retired_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_exchange_rate_tolerance_guid UNIQUE (guid),
    CONSTRAINT uq_exchange_rate_tolerance_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT chk_exchange_rate_tolerance_currency
        CHECK (currency_code IS NULL OR currency_code ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_exchange_rate_tolerance_bps CHECK (tolerance_bps BETWEEN 0 AND 10000),
    CONSTRAINT chk_exchange_rate_tolerance_age CHECK (max_rate_age_days BETWEEN 0 AND 31),
    CONSTRAINT chk_exchange_rate_tolerance_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN', 'RETIRED')),
    CONSTRAINT chk_exchange_rate_tolerance_decision
        CHECK ((status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL)
            OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    CONSTRAINT chk_exchange_rate_tolerance_second_actor
        CHECK (status NOT IN ('APPROVED', 'REJECTED', 'RETIRED') OR decided_by <> proposed_by),
    CONSTRAINT chk_exchange_rate_tolerance_withdrawn_by_proposer
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    CONSTRAINT chk_exchange_rate_tolerance_retirement
        CHECK ((status = 'RETIRED') = (retired_by IS NOT NULL AND retired_at IS NOT NULL)
            AND (retired_by IS NULL OR retired_by <> decided_by)),
    CONSTRAINT chk_exchange_rate_tolerance_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_exchange_rate_tolerance_version CHECK (row_version >= 0)
);

-- One approved band and one pending proposal per tenant default (NULL currency) or per currency.
CREATE UNIQUE INDEX uq_exchange_rate_tolerance_approved
    ON public.exchange_rate_tolerance (organisation_id, COALESCE(currency_code, '***'))
    WHERE status = 'APPROVED';

CREATE UNIQUE INDEX uq_exchange_rate_tolerance_pending
    ON public.exchange_rate_tolerance (organisation_id, COALESCE(currency_code, '***'))
    WHERE status = 'PENDING';

CREATE INDEX idx_exchange_rate_tolerance_organisation_proposed
    ON public.exchange_rate_tolerance (organisation_id, proposed_at DESC, id DESC);

COMMENT ON TABLE public.exchange_rate IS
    'A dated reference rate, proposed by one person and approved by another (ADR 0054). One unit '
    'of currency_code is worth functional_per_unit_rate units of the functional currency (ADR '
    '0050 direction). An approved row is never edited: a correction supersedes it. Issue #444.';
COMMENT ON COLUMN public.exchange_rate.functional_per_unit_rate IS
    'Functional units per one unit of currency_code. Never the inverse.';
COMMENT ON COLUMN public.exchange_rate.decision_reason IS
    'A rejection''s reason, required for REJECTED and absent otherwise. Never copied to '
    'audit_event (#366).';
COMMENT ON TABLE public.exchange_rate_tolerance IS
    'The approved band, in basis points, around the reference rate, and the oldest reference '
    'admitted (ADR 0054). currency_code NULL is the tenant default; a tenant with an APPROVED '
    'default is enforcing, and one without is not. Issue #444.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.exchange_rate FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.exchange_rate TO %I', app_role);
    EXECUTE format('GRANT UPDATE (status, decided_by, decided_at, decision_reason, updated_at, '
        'updated_by, row_version) ON TABLE public.exchange_rate TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.exchange_rate_tolerance FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.exchange_rate_tolerance TO %I', app_role);
    EXECUTE format('GRANT UPDATE (status, decided_by, decided_at, decision_reason, retired_by, '
        'retired_at, updated_at, updated_by, row_version) '
        'ON TABLE public.exchange_rate_tolerance TO %I', app_role);
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permissions
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('41000000-0000-0000-0000-000000000029', 'exchange_rate.view', 'View exchange rates',
     'accounting', 'View reference exchange rates and the rate tolerance.',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('41000000-0000-0000-0000-000000000030', 'exchange_rate.propose',
     'Propose reference exchange rates', 'accounting',
     'Propose, and withdraw one''s own proposal of, a reference exchange rate.',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('41000000-0000-0000-0000-000000000031', 'exchange_rate.approve',
     'Approve reference exchange rates', 'accounting',
     'Approve or reject a reference exchange rate another person proposed.',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('41000000-0000-0000-0000-000000000032', 'exchange_rate_tolerance.propose',
     'Propose the exchange rate tolerance', 'accounting',
     'Propose, withdraw or propose retiring the band a declared rate may differ from the '
     || 'reference by: held by the administrator roles only.',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('41000000-0000-0000-0000-000000000033', 'exchange_rate_tolerance.approve',
     'Approve the exchange rate tolerance', 'accounting',
     'Approve, reject or retire the band a declared rate may differ from the reference by: '
     || 'held by the administrator roles only.',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT (permission_code) DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'exchange_rate.view'
WHERE mutation.permission_code IN ('exchange_rate.propose', 'exchange_rate.approve',
    'exchange_rate_tolerance.propose', 'exchange_rate_tolerance.approve')
ON CONFLICT ON CONSTRAINT uq_permission_view_requirement DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code LIKE 'exchange\_rate%'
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
  AND p.permission_code LIKE 'exchange\_rate%'
ON CONFLICT ON CONSTRAINT uq_role_permission DO NOTHING;

-- The seeded maker proposes rates, the seeded checker approves them; neither holds a tolerance
-- code (ADR 0054 decision 8).
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT r.organisation_id, r.id, p.id, NOW(), NOW(), NOW()
FROM role r
JOIN permission p ON (
    (r.role_code = 'ACCOUNTING_OPERATOR'
        AND p.permission_code IN ('exchange_rate.view', 'exchange_rate.propose'))
    OR (r.role_code = 'ACCOUNTING_APPROVER'
        AND p.permission_code IN ('exchange_rate.view', 'exchange_rate.approve'))
)
WHERE r.system_role
  AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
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
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.exchange_rate', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.exchange_rate', 'INSERT')
        OR pg_catalog.has_table_privilege(app_role, 'public.exchange_rate', 'DELETE')
        OR pg_catalog.has_table_privilege(app_role, 'public.exchange_rate', 'TRUNCATE')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.exchange_rate_tolerance', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.exchange_rate_tolerance', 'INSERT')
        OR pg_catalog.has_table_privilege(app_role, 'public.exchange_rate_tolerance', 'DELETE')
        OR pg_catalog.has_table_privilege(app_role, 'public.exchange_rate_tolerance', 'TRUNCATE')
    THEN
        RAISE EXCEPTION 'V53 post-condition failed: % must hold SELECT, INSERT and no DELETE or '
            'TRUNCATE on the two exchange-rate tables', app_role;
    END IF;
    FOREACH col IN ARRAY ARRAY['organisation_id', 'currency_code', 'rate_type', 'rate_date',
        'functional_per_unit_rate', 'proposed_by', 'proposed_at', 'created_at'] LOOP
        IF pg_catalog.has_column_privilege(app_role, 'public.exchange_rate', col, 'UPDATE') THEN
            RAISE EXCEPTION 'V53 post-condition failed: % may still update exchange_rate.%',
                app_role, col;
        END IF;
    END LOOP;
    FOREACH col IN ARRAY ARRAY['organisation_id', 'currency_code', 'tolerance_bps',
        'max_rate_age_days', 'proposed_by', 'proposed_at', 'created_at'] LOOP
        IF pg_catalog.has_column_privilege(app_role, 'public.exchange_rate_tolerance', col,
                'UPDATE') THEN
            RAISE EXCEPTION 'V53 post-condition failed: % may still update '
                'exchange_rate_tolerance.%', app_role, col;
        END IF;
    END LOOP;

    SELECT COUNT(*) INTO seeded
    FROM permission
    WHERE permission_code LIKE 'exchange\_rate%' AND module_code = 'accounting'
      AND status = 'ACTIVE' AND grant_scope = 'TENANT';
    IF seeded <> 5 THEN
        RAISE EXCEPTION 'Expected five exchange-rate permissions but found %', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM permission_view_requirement r
    JOIN permission m ON m.id = r.permission_id
    JOIN permission v ON v.id = r.required_view_permission_id
    WHERE m.permission_code LIKE 'exchange\_rate%' AND v.permission_code = 'exchange_rate.view';
    IF paired <> 4 THEN
        RAISE EXCEPTION 'Expected four exchange-rate mutations to require exchange_rate.view but '
            'found % pairing(s)', paired;
    END IF;

    SELECT COUNT(*) INTO missing
    FROM permission p
    WHERE p.permission_code LIKE 'exchange\_rate%'
      AND NOT EXISTS (
          SELECT 1 FROM role_permission rp
          WHERE rp.role_id = '50000000-0000-0000-0000-000000000001' AND rp.permission_id = p.id
      );
    IF missing > 0 THEN
        RAISE EXCEPTION 'PLATFORM_SUPER_ADMIN lacks % exchange-rate permission(s)', missing;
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
      AND p.permission_code LIKE 'exchange\_rate%'
      AND NOT EXISTS (
          SELECT 1 FROM role_permission rp WHERE rp.role_id = r.id AND rp.permission_id = p.id
      );
    IF missing > 0 THEN
        RAISE EXCEPTION '% seeded tenant administrator grant(s) of an exchange-rate code are '
            'missing', missing;
    END IF;

    -- The point of the tolerance codes: no seeded non-administrator role holds one.
    SELECT COUNT(*) INTO widened
    FROM role_permission rp
    JOIN role r ON r.id = rp.role_id
    JOIN permission p ON p.id = rp.permission_id
    WHERE p.permission_code LIKE 'exchange\_rate\_tolerance%'
      AND r.system_role
      AND r.role_code NOT IN ('TENANT_ADMIN', 'local-admin', 'PLATFORM_SUPER_ADMIN');
    IF widened > 0 THEN
        RAISE EXCEPTION '% non-administrator role(s) hold an exchange-rate tolerance code', widened;
    END IF;
END $$;
