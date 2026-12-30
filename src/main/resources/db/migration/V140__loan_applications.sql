-- Issue #608 (E6.5, epic #603): the applications for a loan, their route, decisions and files.
-- Design authority: docs/database/lending-erd.md ("Applications (#608)") and ADR 0069 (N3, N4,
-- N5). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS.
--   1. loan_application: what was asked, for whom, how far it is, and the offer. What the
--      applicant earns and owes, and the figures the appraisal used, are envelopes.
--   2. loan_application_stage: the route of each round, one row for each stage.
--   3. loan_decision: what each person decided at a stage, once for each person and stage.
--   4. loan_document: the files of an application, each a stored_object.
--   5. loan_application_transition_log: the history of the state machine.
--   6. The permission section (from the marker to the end): loan_application.capture,
--      47000000-...-021.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT on all
-- five tables; a column-level UPDATE of an application's own answers, progress and offer, never of
-- its number, origin, kind, member, branch or who captured it; of a stage's progress; of a
-- decision's reason, which only erasure overwrites; and of a document's status. No DELETE
-- anywhere, and nothing but SELECT and INSERT on the transition log.
--
-- THE NUMBER comes from the counter LOAN_APPLICATION in reference_sequence, which its first use
-- creates (V117's precedent), so no organisation's row is written here.
--
-- RE-RUNS. The tables are not re-runnable (the pre-condition refuses a second run). The permission
-- section is idempotent (ON CONFLICT DO NOTHING) and its test re-runs it alone
-- (LoanApplicationPermissionMigrationTests). Pre- and post-conditions are asserted in-file. No
-- tenant's row changes, and no trigger (ADR 0024 does not apply). CREATE TABLE without IF NOT
-- EXISTS on purpose (V43's precedent).

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    existing text[];
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V140: the application role % does not exist; V42 creates it', app_role;
    END IF;
    SELECT pg_catalog.array_agg(t ORDER BY t) INTO existing
    FROM unnest(ARRAY[
        'loan_application', 'loan_application_stage', 'loan_decision', 'loan_document',
        'loan_application_transition_log'
    ]) AS t
    WHERE pg_catalog.to_regclass('public.' || t) IS NOT NULL;
    IF existing IS NOT NULL THEN
        RAISE EXCEPTION 'V140: tables % already exist', array_to_string(existing, ', ');
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE permission_code IN (
            'loan_application.capture'
        ) OR id IN (
            '47000000-0000-0000-0000-000000000021'::UUID
        )
    ) THEN
        RAISE EXCEPTION 'V140: a permission code or id of this file is already taken';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V140: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
END $$;

CREATE TABLE public.loan_application (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    application_number BIGINT NOT NULL,
    origin TEXT NOT NULL,
    kind TEXT NOT NULL,
    member_id UUID NOT NULL,
    branch_id UUID NOT NULL,
    captured_by UUID,
    loan_product_version_id UUID NOT NULL,
    approval_policy_id UUID,
    requested_amount NUMERIC(23, 6) NOT NULL,
    approved_amount NUMERIC(23, 6),
    instalments SMALLINT NOT NULL,
    purpose TEXT,
    economic_sector TEXT,
    insider_declared BOOLEAN,
    credit_consent BOOLEAN,
    finances_enc TEXT,
    flags TEXT[] NOT NULL DEFAULT ARRAY[]::TEXT[],
    appraisal JSONB,
    appraisal_facts_enc TEXT,
    round SMALLINT NOT NULL DEFAULT 0,
    status TEXT NOT NULL,
    submitted_by UUID,
    appraised_by UUID,
    submitted_on DATE,
    decide_by DATE,
    decided_on DATE,
    refusal_code TEXT,
    status_reason TEXT,
    offer JSONB,
    offer_digest CHAR(64),
    offer_expires_on DATE,
    acceptance_method TEXT,
    accepted_at TIMESTAMPTZ,
    acceptance_recorded_by UUID,
    signed_by_member_ids UUID[],
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_loan_application_guid UNIQUE (guid),
    CONSTRAINT uq_loan_application_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_loan_application_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT chk_loan_application_row_version CHECK (row_version >= 0),
    CONSTRAINT uq_loan_application_number UNIQUE (organisation_id, application_number),
    CONSTRAINT fk_loan_application_member
        FOREIGN KEY (organisation_id, member_id) REFERENCES public.member (organisation_id, id),
    CONSTRAINT fk_loan_application_branch
        FOREIGN KEY (organisation_id, branch_id) REFERENCES public.branch (organisation_id, id),
    CONSTRAINT fk_loan_application_version
        FOREIGN KEY (organisation_id, loan_product_version_id)
        REFERENCES public.loan_product_version (organisation_id, id),
    CONSTRAINT fk_loan_application_policy
        FOREIGN KEY (organisation_id, approval_policy_id)
        REFERENCES public.approval_policy (organisation_id, id),
    CONSTRAINT chk_loan_application_number CHECK (application_number > 0),
    CONSTRAINT chk_loan_application_origin CHECK (origin = 'STAFF'),
    CONSTRAINT chk_loan_application_kind CHECK (kind = 'NEW'),
    CONSTRAINT chk_loan_application_captured CHECK (origin <> 'STAFF' OR captured_by IS NOT NULL),
    CONSTRAINT chk_loan_application_amounts
        CHECK (requested_amount > 0 AND (approved_amount IS NULL OR approved_amount > 0)),
    CONSTRAINT chk_loan_application_instalments CHECK (instalments > 0),
    CONSTRAINT chk_loan_application_purpose
        CHECK (purpose IS NULL OR (char_length(purpose) BETWEEN 1 AND 500
            AND purpose ~ '[^[:space:]]')),
    CONSTRAINT chk_loan_application_sector
        CHECK (economic_sector IS NULL OR economic_sector ~ '^[A-Z][A-Z0-9_]{0,59}$'),
    CONSTRAINT chk_loan_application_flags
        CHECK (flags <@ ARRAY['INSIDER', 'TOP_UP', 'RESTRUCTURE', 'OVER_MULTIPLE', 'NEW_MEMBER']
            AND array_position(flags, NULL) IS NULL),
    CONSTRAINT chk_loan_application_appraisal
        CHECK ((appraisal IS NULL OR appraised_by IS NOT NULL)
            AND (appraisal_facts_enc IS NULL OR appraisal IS NOT NULL)),
    CONSTRAINT chk_loan_application_round CHECK (round >= 0),
    CONSTRAINT chk_loan_application_status
        CHECK (status IN ('DRAFT', 'SUBMITTED', 'IN_REVIEW', 'APPROVED', 'OFFERED', 'ACCEPTED',
            'DISBURSED', 'REJECTED', 'WITHDRAWN', 'EXPIRED')),
    -- What a submission fixed; a returned application keeps that of its last round.
    CONSTRAINT chk_loan_application_submitted
        CHECK (status IN ('DRAFT', 'WITHDRAWN')
            OR (round > 0 AND approval_policy_id IS NOT NULL AND submitted_by IS NOT NULL
                AND submitted_on IS NOT NULL AND decide_by IS NOT NULL
                AND insider_declared IS NOT NULL AND credit_consent IS TRUE)),
    CONSTRAINT chk_loan_application_decided
        CHECK (status NOT IN ('APPROVED', 'OFFERED', 'ACCEPTED', 'DISBURSED', 'EXPIRED', 'REJECTED')
            OR decided_on IS NOT NULL),
    CONSTRAINT chk_loan_application_refusal
        CHECK ((status = 'REJECTED') = (refusal_code IS NOT NULL)
            AND (refusal_code IS NULL OR refusal_code ~ '^[A-Z][A-Z_]{0,59}$')),
    CONSTRAINT chk_loan_application_reason
        CHECK (status_reason IS NULL OR (char_length(status_reason) BETWEEN 1 AND 500
            AND status_reason ~ '[^[:space:]]')),
    CONSTRAINT chk_loan_application_offer
        CHECK ((offer IS NULL) = (offer_digest IS NULL)
            AND (offer IS NULL) = (offer_expires_on IS NULL)
            AND (offer_digest IS NULL OR offer_digest ~ '^[0-9a-f]{64}$')
            AND (status NOT IN ('OFFERED', 'ACCEPTED', 'DISBURSED', 'EXPIRED')
                OR (offer IS NOT NULL AND approved_amount IS NOT NULL))
            AND (offer IS NULL
                OR status IN ('OFFERED', 'ACCEPTED', 'DISBURSED', 'EXPIRED', 'WITHDRAWN'))),
    CONSTRAINT chk_loan_application_acceptance
        CHECK ((acceptance_method IS NULL) = (accepted_at IS NULL)
            AND (acceptance_method IS NULL) = (acceptance_recorded_by IS NULL)
            AND (status NOT IN ('ACCEPTED', 'DISBURSED') OR acceptance_method IS NOT NULL)
            AND (acceptance_method IS NULL OR acceptance_method = 'SIGNED_AGREEMENT')
            AND (signed_by_member_ids IS NULL OR acceptance_method IS NOT NULL))
);

CREATE INDEX idx_loan_application_branch
    ON public.loan_application (organisation_id, branch_id, status, id);
CREATE INDEX idx_loan_application_member
    ON public.loan_application (organisation_id, member_id);
CREATE INDEX idx_loan_application_decide_by
    ON public.loan_application (organisation_id, decide_by)
    WHERE status IN ('SUBMITTED', 'IN_REVIEW');

COMMENT ON TABLE public.loan_application IS
    'A request for a loan, from its draft to the offer the applicant accepted (ADR 0069 N4).';
COMMENT ON COLUMN public.loan_application.finances_enc IS
    'What the applicant earns, spends and owes, as an envelope under the tenant data key.';
COMMENT ON COLUMN public.loan_application.appraisal_facts_enc IS
    'The figures the appraisal rules used, as an envelope under the tenant data key.';

CREATE TABLE public.loan_application_stage (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    loan_application_id UUID NOT NULL,
    round SMALLINT NOT NULL,
    sequence SMALLINT NOT NULL,
    stage_type TEXT NOT NULL,
    approval_policy_stage_id UUID,
    quorum SMALLINT NOT NULL,
    status TEXT NOT NULL,
    opened_at TIMESTAMPTZ,
    closed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_loan_application_stage_guid UNIQUE (guid),
    CONSTRAINT uq_loan_application_stage_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_loan_application_stage_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT chk_loan_application_stage_row_version CHECK (row_version >= 0),
    CONSTRAINT uq_loan_application_stage_sequence
        UNIQUE (organisation_id, loan_application_id, round, sequence),
    CONSTRAINT uq_loan_application_stage_application
        UNIQUE (organisation_id, id, loan_application_id),
    CONSTRAINT fk_loan_application_stage_application
        FOREIGN KEY (organisation_id, loan_application_id)
        REFERENCES public.loan_application (organisation_id, id),
    CONSTRAINT fk_loan_application_stage_policy_stage
        FOREIGN KEY (organisation_id, approval_policy_stage_id)
        REFERENCES public.approval_policy_stage (organisation_id, id),
    CONSTRAINT chk_loan_application_stage_order
        CHECK (round > 0 AND sequence > 0 AND quorum > 0),
    CONSTRAINT chk_loan_application_stage_type
        CHECK (stage_type IN ('EMPLOYER_CONFIRMATION', 'APPRAISAL', 'SECURITY_CONFIRMATION',
            'RECOMMENDATION', 'APPROVAL', 'COMMITTEE', 'BOARD')),
    -- The first three are the product's own stages; the others are the policy's.
    CONSTRAINT chk_loan_application_stage_source
        CHECK ((approval_policy_stage_id IS NULL) = (stage_type IN ('EMPLOYER_CONFIRMATION',
            'APPRAISAL', 'SECURITY_CONFIRMATION'))),
    CONSTRAINT chk_loan_application_stage_status
        CHECK (status IN ('WAITING', 'OPEN', 'PASSED', 'REJECTED', 'RETURNED', 'SKIPPED')),
    CONSTRAINT chk_loan_application_stage_times
        CHECK ((opened_at IS NOT NULL OR status IN ('WAITING', 'SKIPPED'))
            AND (closed_at IS NULL) = (status IN ('WAITING', 'OPEN')))
);

CREATE UNIQUE INDEX uq_loan_application_stage_open
    ON public.loan_application_stage (organisation_id, loan_application_id)
    WHERE status = 'OPEN';

COMMENT ON TABLE public.loan_application_stage IS
    'One stage of the route of one round of a loan application (ADR 0069 N4).';

CREATE TABLE public.loan_decision (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    loan_application_stage_id UUID NOT NULL,
    loan_application_id UUID NOT NULL,
    decided_by UUID NOT NULL,
    permission_used TEXT NOT NULL,
    outcome TEXT NOT NULL,
    amount NUMERIC(23, 6) NOT NULL,
    no_interest_declared BOOLEAN NOT NULL,
    overridden_rules TEXT[] NOT NULL DEFAULT ARRAY[]::TEXT[],
    reason TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    CONSTRAINT uq_loan_decision_guid UNIQUE (guid),
    CONSTRAINT uq_loan_decision_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_loan_decision_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT uq_loan_decision
        UNIQUE (organisation_id, loan_application_stage_id, decided_by),
    CONSTRAINT fk_loan_decision_stage
        FOREIGN KEY (organisation_id, loan_application_stage_id, loan_application_id)
        REFERENCES public.loan_application_stage (organisation_id, id, loan_application_id),
    CONSTRAINT chk_loan_decision_outcome
        CHECK (outcome IN ('CONFIRM', 'RECOMMEND', 'APPROVE', 'REJECT', 'RETURN')),
    CONSTRAINT chk_loan_decision_amount CHECK (amount > 0),
    -- Whoever decides says that they are neither the applicant nor related to them (N3).
    CONSTRAINT chk_loan_decision_no_interest CHECK (no_interest_declared),
    CONSTRAINT chk_loan_decision_overridden
        CHECK (overridden_rules <@ ARRAY['DEPOSIT_MULTIPLE', 'NET_PAY', 'TENURE', 'SHARES',
                'EXISTING_LOANS']
            AND array_position(overridden_rules, NULL) IS NULL
            AND (cardinality(overridden_rules) = 0 OR outcome = 'APPROVE')),
    CONSTRAINT chk_loan_decision_reason
        CHECK ((reason IS NOT NULL
                OR (outcome NOT IN ('REJECT', 'RETURN') AND cardinality(overridden_rules) = 0))
            AND (reason IS NULL OR (char_length(reason) BETWEEN 1 AND 500
                AND reason ~ '[^[:space:]]')))
);

CREATE INDEX idx_loan_decision_application
    ON public.loan_decision (organisation_id, loan_application_id, decided_by);

COMMENT ON TABLE public.loan_decision IS
    'What one person decided at one stage of a loan application (ADR 0069 N3, N4). Only erasure '
    'changes a row, and only its reason.';

CREATE TABLE public.loan_document (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    loan_application_id UUID NOT NULL,
    document_type TEXT NOT NULL,
    stored_object_id UUID NOT NULL,
    status TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_loan_document_guid UNIQUE (guid),
    CONSTRAINT uq_loan_document_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_loan_document_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT chk_loan_document_row_version CHECK (row_version >= 0),
    CONSTRAINT uq_loan_document_stored_object UNIQUE (organisation_id, stored_object_id),
    CONSTRAINT fk_loan_document_application
        FOREIGN KEY (organisation_id, loan_application_id)
        REFERENCES public.loan_application (organisation_id, id),
    CONSTRAINT fk_loan_document_stored_object
        FOREIGN KEY (organisation_id, stored_object_id)
        REFERENCES public.stored_object (organisation_id, id),
    CONSTRAINT chk_loan_document_type
        CHECK (document_type IN ('APPLICATION_FORM', 'PROOF_OF_INCOME', 'EMPLOYER_CONFIRMATION',
            'MINUTE', 'AGREEMENT', 'OTHER')),
    CONSTRAINT chk_loan_document_status CHECK (status IN ('CURRENT', 'REMOVED'))
);

CREATE INDEX idx_loan_document_application
    ON public.loan_document (organisation_id, loan_application_id, status);

COMMENT ON TABLE public.loan_document IS
    'A stored file of a loan application (ADR 0069 N4).';

CREATE TABLE public.loan_application_transition_log (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    branch_id UUID NOT NULL,
    entity_id UUID NOT NULL,
    transition_name TEXT NOT NULL,
    status_from TEXT NOT NULL,
    status_to TEXT NOT NULL,
    metadata_jsonb JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_loan_application_transition_log_guid UNIQUE (guid),
    CONSTRAINT uq_loan_application_transition_log_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_loan_application_transition_log_application
        FOREIGN KEY (organisation_id, entity_id)
        REFERENCES public.loan_application (organisation_id, id),
    CONSTRAINT chk_loan_application_transition_log_version CHECK (row_version >= 0)
);

CREATE INDEX idx_loan_application_transition_log_entity
    ON public.loan_application_transition_log (organisation_id, entity_id, created_at DESC);

COMMENT ON TABLE public.loan_application_transition_log IS
    'Append-only history of the loan application state machine; ids and codes only.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.loan_application FROM %I', app_role);
    EXECUTE format(
        'GRANT SELECT, INSERT ON TABLE public.loan_application TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (loan_product_version_id, approval_policy_id, requested_amount, '
        || 'approved_amount, instalments, purpose, economic_sector, insider_declared, '
        || 'credit_consent, finances_enc, flags, appraisal, appraisal_facts_enc, round, '
        || 'status, submitted_by, appraised_by, submitted_on, decide_by, decided_on, '
        || 'refusal_code, status_reason, offer, offer_digest, offer_expires_on, '
        || 'acceptance_method, accepted_at, acceptance_recorded_by, '
        || 'signed_by_member_ids, updated_at, updated_by, row_version) '
        || 'ON TABLE public.loan_application TO %I',
        app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.loan_application_stage FROM %I', app_role);
    EXECUTE format(
        'GRANT SELECT, INSERT ON TABLE public.loan_application_stage TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (status, opened_at, closed_at, updated_at, updated_by, row_version) '
        || 'ON TABLE public.loan_application_stage TO %I',
        app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.loan_decision FROM %I', app_role);
    EXECUTE format(
        'GRANT SELECT, INSERT ON TABLE public.loan_decision TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (reason) '
        || 'ON TABLE public.loan_decision TO %I',
        app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.loan_document FROM %I', app_role);
    EXECUTE format(
        'GRANT SELECT, INSERT ON TABLE public.loan_document TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (status, updated_at, updated_by, row_version) '
        || 'ON TABLE public.loan_document TO %I',
        app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.loan_application_transition_log FROM %I', app_role);
    EXECUTE format(
        'GRANT SELECT, INSERT ON TABLE public.loan_application_transition_log TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    checked record;
    privilege text;
    updatable text[];
BEGIN
    FOR checked IN
        SELECT 'loan_application' AS name,
            ARRAY['SELECT', 'INSERT'] AS held,
            ARRAY['acceptance_method', 'acceptance_recorded_by', 'accepted_at', 'appraisal',
            'appraisal_facts_enc', 'appraised_by', 'approval_policy_id', 'approved_amount',
            'credit_consent', 'decide_by', 'decided_on', 'economic_sector', 'finances_enc',
            'flags', 'insider_declared', 'instalments', 'loan_product_version_id', 'offer',
            'offer_digest', 'offer_expires_on', 'purpose', 'refusal_code', 'requested_amount',
            'round', 'row_version', 'signed_by_member_ids', 'status', 'status_reason',
            'submitted_by', 'submitted_on', 'updated_at', 'updated_by']::text[] AS columns
        UNION ALL
        SELECT 'loan_application_stage',
            ARRAY['SELECT', 'INSERT'],
            ARRAY['closed_at', 'opened_at', 'row_version', 'status', 'updated_at',
            'updated_by']::text[]
        UNION ALL
        SELECT 'loan_decision',
            ARRAY['SELECT', 'INSERT'],
            ARRAY['reason']::text[]
        UNION ALL
        SELECT 'loan_document',
            ARRAY['SELECT', 'INSERT'],
            ARRAY['row_version', 'status', 'updated_at', 'updated_by']::text[]
        UNION ALL
        SELECT 'loan_application_transition_log',
            ARRAY['SELECT', 'INSERT'],
            ARRAY[]::text[]
    LOOP
        FOREACH privilege IN ARRAY ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'TRUNCATE',
            'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, privilege)
                IS DISTINCT FROM (privilege = ANY (checked.held))
            THEN
                RAISE EXCEPTION 'V140 post-condition failed: % has the wrong table-level % on %',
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
            RAISE EXCEPTION 'V140 post-condition failed: % may update % on %',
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
    ('47000000-0000-0000-0000-000000000021', 'loan_application.capture',
     'Capture loan applications', 'lending',
     'Take a loan application, amend, submit and withdraw it, and record that the applicant '
     'accepted the offer (ADR 0069 N4).',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM (VALUES
    ('loan_application.capture', 'loan.view'),
    ('loan_application.capture', 'member.view')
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
      'loan_application.capture'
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
        ('47000000-0000-0000-0000-000000000021'::UUID, 'loan_application.capture',
         'MUTATION', 'MEDIUM')
    ) AS planned (id, code, kind, risk)
      ON planned.id = p.id AND planned.code = p.permission_code AND planned.kind = p.kind
     AND planned.risk = p.risk_level
    WHERE p.module_code = 'lending' AND p.grant_scope = 'TENANT' AND p.status = 'ACTIVE';
    IF seeded <> 1 THEN
        RAISE EXCEPTION 'V140 post-condition failed: the loan application code is not seeded '
            'as planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    WHERE m.permission_code IN (
          'loan_application.capture'
      );
    IF paired <> 2 THEN
        RAISE EXCEPTION 'V140 post-condition failed: expected 2 view requirements, found %',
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
          'loan_application.capture'
      )) <> 1;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V140 post-condition failed: % administrator role(s) lack a code of this '
            'file', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN (
          'loan_application.capture'
      )
      AND r.system_role
      AND NOT (r.id = '50000000-0000-0000-0000-000000000001'
           OR (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222'))));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V140 post-condition failed: % grant(s) of a code of this file sit outside '
            'the administrator roles', widened;
    END IF;
END $$;
