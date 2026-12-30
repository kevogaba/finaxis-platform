-- Issue #605 (E6.2, epic #603): the loan products and the versions of their terms.
-- Design authority: docs/database/lending-erd.md ("Products (#605)") and ADR 0069 (D1, D2, N1, N5,
-- N6, N8, N11). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS.
--   1. loan_product: a code, a name and a currency, none of which ever changes. It has no
--      status: a product can be used while one of its versions is in force.
--   2. loan_product_version: everything else a loan depends on, proposed whole by one person,
--      approved or rejected by another, and superseded by the next. A loan keeps its version for
--      life. The CHECKs hold the shape of the terms; what the pack, the by-laws and the accounts
--      ask is the service's, at proposal and again at approval.
--   3. loan_charge: the charges of a version.
--   4. The permission section (from the marker to the end): loan_product.view, .propose and
--      .approve, 47000000-...-018 to -020.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT on all
-- three tables, a column-level UPDATE of a product's stamps (its row lock) and of a version's
-- decision columns and end. Approved terms are never rewritten. No DELETE anywhere.
--
-- RE-RUNS. The tables are not re-runnable (the pre-condition refuses a second run). The permission
-- section is idempotent (ON CONFLICT DO NOTHING) and its test re-runs it alone
-- (LoanProductPermissionMigrationTests). Pre- and post-conditions are asserted in-file. No tenant's
-- row changes, and no trigger (ADR 0024 does not apply). CREATE TABLE without IF NOT EXISTS on
-- purpose (V43's precedent).

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    existing text[];
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V139: the application role % does not exist; V42 creates it', app_role;
    END IF;
    SELECT pg_catalog.array_agg(t ORDER BY t) INTO existing
    FROM unnest(ARRAY[
        'loan_product', 'loan_product_version', 'loan_charge'
    ]) AS t
    WHERE pg_catalog.to_regclass('public.' || t) IS NOT NULL;
    IF existing IS NOT NULL THEN
        RAISE EXCEPTION 'V139: tables % already exist', array_to_string(existing, ', ');
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE permission_code IN (
            'loan_product.view', 'loan_product.propose', 'loan_product.approve'
        ) OR id IN (
            '47000000-0000-0000-0000-000000000018'::UUID,
            '47000000-0000-0000-0000-000000000019'::UUID,
            '47000000-0000-0000-0000-000000000020'::UUID
        )
    ) THEN
        RAISE EXCEPTION 'V139: a permission code or id of this file is already taken';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V139: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
    IF NOT EXISTS (
        SELECT 1
        FROM pg_catalog.pg_opclass oc
        JOIN pg_catalog.pg_namespace ns ON ns.oid = oc.opcnamespace
        JOIN pg_catalog.pg_am am ON am.oid = oc.opcmethod
        WHERE ns.nspname = 'extensions' AND am.amname = 'gist' AND oc.opcname = 'gist_uuid_ops'
    ) THEN
        RAISE EXCEPTION 'V139: the gist operator class gist_uuid_ops is missing from schema '
            'extensions (btree_gist, V6). The operator step: CREATE EXTENSION btree_gist SCHEMA '
            'extensions; or ALTER EXTENSION btree_gist SET SCHEMA extensions;';
    END IF;
END $$;

CREATE TABLE public.loan_product (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    code TEXT NOT NULL,
    name TEXT NOT NULL,
    currency_code CHAR(3) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_loan_product_guid UNIQUE (guid),
    CONSTRAINT uq_loan_product_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_loan_product_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT chk_loan_product_row_version CHECK (row_version >= 0),
    CONSTRAINT uq_loan_product_code UNIQUE (organisation_id, code),
    CONSTRAINT chk_loan_product_code CHECK (code ~ '^[A-Z][A-Z0-9_]{0,19}$'),
    CONSTRAINT chk_loan_product_name
        CHECK (char_length(name) BETWEEN 1 AND 200 AND name ~ '[^[:space:]]'),
    CONSTRAINT chk_loan_product_currency CHECK (currency_code ~ '^[A-Z]{3}$')
);

COMMENT ON TABLE public.loan_product IS
    'A loan product (ADR 0069 N1). Its code, name and currency never change; its terms are the '
    'versions.';

CREATE TABLE public.loan_product_version (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    loan_product_id UUID NOT NULL,
    version_number INTEGER NOT NULL,
    status TEXT NOT NULL,
    interest_method TEXT NOT NULL,
    annual_rate NUMERIC(9, 6) NOT NULL,
    late_interest TEXT NOT NULL,
    day_count TEXT NOT NULL,
    frequency TEXT NOT NULL,
    instalments_min SMALLINT NOT NULL,
    instalments_max SMALLINT NOT NULL,
    amount_min NUMERIC(23, 6) NOT NULL,
    amount_max NUMERIC(23, 6) NOT NULL,
    principal_grace SMALLINT NOT NULL,
    interest_grace SMALLINT NOT NULL,
    due_day SMALLINT,
    first_instalment_days SMALLINT NOT NULL,
    rounding_step NUMERIC(23, 6) NOT NULL,
    route TEXT[] NOT NULL,
    appraisal_rules JSONB NOT NULL,
    security JSONB NOT NULL,
    allocation_order TEXT[] NOT NULL,
    penalty_rule JSONB,
    prepayment_mode TEXT NOT NULL,
    acceptance_methods TEXT[] NOT NULL,
    offer_days SMALLINT NOT NULL,
    top_up_allowed BOOLEAN NOT NULL,
    tranches_allowed BOOLEAN NOT NULL,
    new_member_months SMALLINT,
    authority_approval_reference TEXT,
    mapping_set_id UUID NOT NULL,
    approval_policy_id UUID NOT NULL,
    effective_from DATE NOT NULL,
    effective_to DATE,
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
    CONSTRAINT uq_loan_product_version_guid UNIQUE (guid),
    CONSTRAINT uq_loan_product_version_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_loan_product_version_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT chk_loan_product_version_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN', 'SUPERSEDED')),
    CONSTRAINT chk_loan_product_version_decision
        CHECK ((status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL)
            OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    CONSTRAINT chk_loan_product_version_second_actor
        CHECK (status <> 'REJECTED' OR decided_by <> proposed_by),
    -- A tenant may let a proposer approve (ADR 0066); the row then has to say so.
    CONSTRAINT chk_loan_product_version_self_approved
        CHECK (self_approved = (status IN ('APPROVED', 'SUPERSEDED') AND decided_by = proposed_by)),
    CONSTRAINT chk_loan_product_version_withdrawn
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    CONSTRAINT chk_loan_product_version_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_loan_product_version_row_version CHECK (row_version >= 0),
    CONSTRAINT uq_loan_product_version_number
        UNIQUE (organisation_id, loan_product_id, version_number),
    CONSTRAINT fk_loan_product_version_product
        FOREIGN KEY (organisation_id, loan_product_id)
        REFERENCES public.loan_product (organisation_id, id),
    CONSTRAINT fk_loan_product_version_mapping_set
        FOREIGN KEY (organisation_id, mapping_set_id)
        REFERENCES public.gl_account_mapping_set (organisation_id, id),
    CONSTRAINT fk_loan_product_version_approval_policy
        FOREIGN KEY (organisation_id, approval_policy_id)
        REFERENCES public.approval_policy (organisation_id, id),
    CONSTRAINT chk_loan_product_version_number CHECK (version_number > 0),
    CONSTRAINT chk_loan_product_version_interest_method
        CHECK (interest_method IN (
            'FLAT', 'REDUCING_ANNUITY', 'REDUCING_EQUAL_PRINCIPAL', 'BULLET'
        )),
    CONSTRAINT chk_loan_product_version_annual_rate CHECK (annual_rate BETWEEN 0 AND 200),
    CONSTRAINT chk_loan_product_version_late_interest
        CHECK (late_interest IN ('ACTUAL_BALANCE', 'AS_SCHEDULED')
            AND (interest_method <> 'FLAT' OR late_interest = 'AS_SCHEDULED')),
    CONSTRAINT chk_loan_product_version_day_count
        CHECK (day_count IN ('ACTUAL_365', 'ACTUAL_360', 'ACTUAL_ACTUAL', 'THIRTY_360')),
    CONSTRAINT chk_loan_product_version_frequency
        CHECK (frequency IN ('WEEKLY', 'FORTNIGHTLY', 'MONTHLY', 'QUARTERLY')),
    CONSTRAINT chk_loan_product_version_instalments
        CHECK (instalments_min >= 1 AND instalments_max BETWEEN instalments_min AND 520),
    CONSTRAINT chk_loan_product_version_amounts CHECK (amount_min > 0 AND amount_max >= amount_min),
    CONSTRAINT chk_loan_product_version_grace
        CHECK (interest_grace BETWEEN 0 AND principal_grace
            AND principal_grace < instalments_min
            AND (interest_method <> 'BULLET' OR principal_grace = 0)),
    CONSTRAINT chk_loan_product_version_due_day
        CHECK (due_day IS NULL
            OR (due_day BETWEEN 1 AND 31 AND frequency IN ('MONTHLY', 'QUARTERLY'))),
    CONSTRAINT chk_loan_product_version_first_instalment
        CHECK (first_instalment_days BETWEEN 0 AND 92),
    CONSTRAINT chk_loan_product_version_rounding_step CHECK (rounding_step > 0),
    CONSTRAINT chk_loan_product_version_route
        CHECK (route @> ARRAY['APPRAISAL']
            AND route <@ ARRAY['APPRAISAL', 'EMPLOYER_CONFIRMATION', 'SECURITY_CONFIRMATION']
            AND cardinality(route) <= 3),
    CONSTRAINT chk_loan_product_version_rules
        CHECK (jsonb_typeof(appraisal_rules) = 'array' AND jsonb_typeof(security) = 'array'
            AND (penalty_rule IS NULL OR jsonb_typeof(penalty_rule) = 'object')),
    -- Four different ones out of four are each of them once.
    CONSTRAINT chk_loan_product_version_allocation_order
        CHECK (allocation_order @> ARRAY['PENALTY', 'FEE', 'INTEREST', 'PRINCIPAL']
            AND cardinality(allocation_order) = 4),
    CONSTRAINT chk_loan_product_version_prepayment_mode
        CHECK (prepayment_mode IN ('REDUCE_TERM', 'REDUCE_INSTALMENT')),
    CONSTRAINT chk_loan_product_version_acceptance_methods
        CHECK (cardinality(acceptance_methods) >= 1
            AND acceptance_methods <@ ARRAY['SIGNED_AGREEMENT']),
    CONSTRAINT chk_loan_product_version_offer_days CHECK (offer_days BETWEEN 1 AND 365),
    CONSTRAINT chk_loan_product_version_new_member_months
        CHECK (new_member_months BETWEEN 1 AND 120),
    CONSTRAINT chk_loan_product_version_authority_reference
        CHECK (char_length(authority_approval_reference) BETWEEN 1 AND 200
            AND authority_approval_reference ~ '[^[:space:]]'),
    CONSTRAINT chk_loan_product_version_window
        CHECK (effective_to IS NULL OR effective_to >= effective_from),
    CONSTRAINT chk_loan_product_version_superseded_closed
        CHECK (status <> 'SUPERSEDED' OR effective_to IS NOT NULL),
    CONSTRAINT ex_loan_product_version_no_overlap EXCLUDE USING gist (
        loan_product_id extensions.gist_uuid_ops WITH =,
        daterange(effective_from, effective_to, '[]') WITH &&
    ) WHERE (status IN ('APPROVED', 'SUPERSEDED'))
);

CREATE UNIQUE INDEX uq_loan_product_version_pending
    ON public.loan_product_version (organisation_id, loan_product_id)
    WHERE status = 'PENDING';

COMMENT ON TABLE public.loan_product_version IS
    'One version of the terms of a loan product (ADR 0069 N1). Proposed whole, approved or '
    'rejected by a second person or withdrawn by its proposer, superseded by the next; never '
    'rewritten or deleted.';
COMMENT ON COLUMN public.loan_product_version.approval_policy_id IS
    'Any version of the policy meant: an application takes the version of that policy in force '
    'on the day it is submitted.';
COMMENT ON COLUMN public.loan_product_version.acceptance_methods IS
    'How a member may accept an offer. A later way is added here with its own checks.';
COMMENT ON COLUMN public.loan_product_version.appraisal_rules IS
    '[{type, limit}], each type once; a limit is a decimal string (ADR 0069 N5).';
COMMENT ON COLUMN public.loan_product_version.security IS
    '[{kind, cover_percent}], each kind once; a cover is a decimal string (ADR 0069 N11).';
COMMENT ON COLUMN public.loan_product_version.penalty_rule IS
    '{basis, value, base, grace_days, monthly, maximum}; amounts are decimal strings (ADR 0069 '
    'N8).';

CREATE TABLE public.loan_charge (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    loan_product_version_id UUID NOT NULL,
    code TEXT NOT NULL,
    name TEXT NOT NULL,
    basis TEXT NOT NULL,
    value NUMERIC(23, 6) NOT NULL,
    minimum NUMERIC(23, 6),
    maximum NUMERIC(23, 6),
    timing TEXT NOT NULL,
    role TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    CONSTRAINT uq_loan_charge_guid UNIQUE (guid),
    CONSTRAINT uq_loan_charge_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_loan_charge_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT uq_loan_charge_code UNIQUE (organisation_id, loan_product_version_id, code),
    CONSTRAINT fk_loan_charge_version
        FOREIGN KEY (organisation_id, loan_product_version_id)
        REFERENCES public.loan_product_version (organisation_id, id),
    CONSTRAINT chk_loan_charge_code CHECK (code ~ '^[A-Z][A-Z0-9_]{0,19}$'),
    CONSTRAINT chk_loan_charge_name
        CHECK (char_length(name) BETWEEN 1 AND 200 AND name ~ '[^[:space:]]'),
    CONSTRAINT chk_loan_charge_basis CHECK (basis IN ('FLAT', 'PERCENT')),
    CONSTRAINT chk_loan_charge_value CHECK (value > 0 AND (basis <> 'PERCENT' OR value <= 100)),
    CONSTRAINT chk_loan_charge_bounds
        CHECK (((minimum IS NULL AND maximum IS NULL) OR basis = 'PERCENT')
            AND (minimum IS NULL OR minimum > 0) AND (maximum IS NULL OR maximum > 0)
            AND (minimum IS NULL OR maximum IS NULL OR maximum >= minimum)),
    CONSTRAINT chk_loan_charge_timing
        CHECK (timing IN ('DEDUCTED', 'CAPITALISED', 'PERIODIC', 'AT_PAYOFF')),
    CONSTRAINT chk_loan_charge_role
        CHECK (role = 'FEES' OR (role = 'INSURANCE_PAYABLE' AND timing <> 'AT_PAYOFF'))
);

COMMENT ON TABLE public.loan_charge IS
    'A charge of one version of a loan product (ADR 0069 N8), written with it and never '
    'changed.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.loan_product FROM %I', app_role);
    EXECUTE format(
        'GRANT SELECT, INSERT ON TABLE public.loan_product TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (updated_at, updated_by, row_version) '
        || 'ON TABLE public.loan_product TO %I',
        app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.loan_product_version FROM %I', app_role);
    EXECUTE format(
        'GRANT SELECT, INSERT ON TABLE public.loan_product_version TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (status, effective_to, decided_by, decided_at, decision_reason, '
        || 'self_approved, updated_at, updated_by, row_version) '
        || 'ON TABLE public.loan_product_version TO %I',
        app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.loan_charge FROM %I', app_role);
    EXECUTE format(
        'GRANT SELECT, INSERT ON TABLE public.loan_charge TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    checked record;
    privilege text;
    updatable text[];
BEGIN
    FOR checked IN
        SELECT 'loan_product' AS name,
            ARRAY['SELECT', 'INSERT'] AS held,
            ARRAY['row_version', 'updated_at', 'updated_by']::text[] AS columns
        UNION ALL
        SELECT 'loan_product_version',
            ARRAY['SELECT', 'INSERT'],
            ARRAY['decided_at', 'decided_by', 'decision_reason', 'effective_to',
            'row_version', 'self_approved', 'status', 'updated_at', 'updated_by']::text[]
        UNION ALL
        SELECT 'loan_charge',
            ARRAY['SELECT', 'INSERT'],
            ARRAY[]::text[]
    LOOP
        FOREACH privilege IN ARRAY ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'TRUNCATE',
            'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, privilege)
                IS DISTINCT FROM (privilege = ANY (checked.held))
            THEN
                RAISE EXCEPTION 'V139 post-condition failed: % has the wrong table-level % on %',
                    app_role, privilege, checked.name;
            END IF;
        END LOOP;
        CONTINUE WHEN checked.columns IS NULL;
        SELECT COALESCE(
            pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name::text COLLATE "C"),
            ARRAY[]::text[])
        INTO updatable
        FROM information_schema.columns c
        WHERE c.table_schema = 'public' AND c.table_name = checked.name
          AND pg_catalog.has_column_privilege(app_role, 'public.' || checked.name,
              c.column_name, 'UPDATE');
        IF updatable IS DISTINCT FROM checked.columns THEN
            RAISE EXCEPTION 'V139 post-condition failed: % may update % on %',
                app_role, updatable, checked.name;
        END IF;
    END LOOP;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The permissions (ADR 0069, block 47000000-..., module lending)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('47000000-0000-0000-0000-000000000018', 'loan_product.view',
     'View loan products', 'lending',
     'Read the loan products and every version of their terms (ADR 0069 N1).',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('47000000-0000-0000-0000-000000000019', 'loan_product.propose',
     'Propose loan products', 'lending',
     'Create a loan product, propose its terms and withdraw your own proposal (ADR 0069 N1).',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('47000000-0000-0000-0000-000000000020', 'loan_product.approve',
     'Approve loan products', 'lending',
     'Approve or reject the terms of a loan product another person proposed (ADR 0069 N1).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM (VALUES
    ('loan_product.propose', 'loan_product.view'),
    ('loan_product.approve', 'loan_product.view')
) AS pair (mutation_code, view_code)
JOIN permission mutation ON mutation.permission_code = pair.mutation_code
JOIN permission required_view ON required_view.permission_code = pair.view_code
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue, and every seeded tenant administrator and the
-- bootstrap local-admin hold every tenant code (V23's rule). No other seeded bundle receives one.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT r.organisation_id, r.id, p.id, NOW(), NOW(), NOW()
FROM role r
CROSS JOIN permission p
WHERE r.system_role
  AND (r.id = '50000000-0000-0000-0000-000000000001'
       OR (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
           AND (r.role_code = 'TENANT_ADMIN'
                OR (r.role_code = 'local-admin'
                    AND r.organisation_id = '22222222-2222-2222-2222-222222222222'))))
  AND p.permission_code IN (
      'loan_product.view', 'loan_product.propose', 'loan_product.approve'
  )
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    seeded BIGINT;
    paired BIGINT;
    missing BIGINT;
    widened BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded
    FROM public.permission p
    JOIN (VALUES
        ('47000000-0000-0000-0000-000000000018'::UUID, 'loan_product.view',
         'VIEW', 'LOW'),
        ('47000000-0000-0000-0000-000000000019'::UUID, 'loan_product.propose',
         'MUTATION', 'MEDIUM'),
        ('47000000-0000-0000-0000-000000000020'::UUID, 'loan_product.approve',
         'MUTATION', 'HIGH')
    ) AS planned (id, code, kind, risk)
      ON planned.id = p.id AND planned.code = p.permission_code AND planned.kind = p.kind
     AND planned.risk = p.risk_level
    WHERE p.module_code = 'lending' AND p.grant_scope = 'TENANT' AND p.status = 'ACTIVE';
    IF seeded <> 3 THEN
        RAISE EXCEPTION 'V139 post-condition failed: the loan product permissions are not seeded '
            'as planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    WHERE m.permission_code IN (
          'loan_product.view', 'loan_product.propose', 'loan_product.approve'
      );
    IF paired <> 2 THEN
        RAISE EXCEPTION 'V139 post-condition failed: expected 2 view requirements, found %',
            paired;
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
           WHERE rp.role_id = r.id
             AND p.permission_code IN (
          'loan_product.view', 'loan_product.propose', 'loan_product.approve'
      )) <> 3;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V139 post-condition failed: % administrator role(s) lack a code of this '
            'file', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN (
          'loan_product.view', 'loan_product.propose', 'loan_product.approve'
      )
      AND r.system_role
      AND NOT (r.id = '50000000-0000-0000-0000-000000000001'
           OR (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222'))));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V139 post-condition failed: % grant(s) of a code of this file sit outside '
            'the administrator roles', widened;
    END IF;
END $$;
