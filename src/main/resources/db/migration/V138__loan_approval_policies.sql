-- Issue #606 (E6.3, epic #603): who approves which loans, who the insiders are, and core capital.
-- Design authority: docs/database/lending-erd.md ("Policies and set-up (#606)") and ADR 0069 (D4,
-- D5, N2, N3, N5). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS.
--   1. approval_policy and approval_policy_stage: a policy is known by its code, and each version
--      of it is proposed whole by one person, approved or rejected by another, and superseded by
--      the next. That the bands of one sequence neither overlap nor leave a gap, and that every
--      amount has somebody who decides, are the service's rules: no CHECK sees more than one row.
--   2. loan_insider: which members sit on the board or a committee, manage or work here, or are
--      related to somebody who does, and their staff login. Nothing else on the platform links a
--      login to a member. An entry's end is asked for and agreed like the entry itself.
--   3. core_capital_figure: the figure that the limits on one borrower are a share of, until E8
--      works it out from the books.
--   4. The permission section (from the marker to the end): seventeen codes of the 47000000-...
--      block. The loan.* codes come here because a policy's stages rest on them; the routes that
--      check them follow in #608 and #610.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT on all
-- four tables, and a column-level UPDATE on the decision columns, so nothing approved is
-- rewritten. On an insider also what its end changes, and the relationship, which erasure
-- overwrites. Stages are never updated. No DELETE anywhere.
--
-- RE-RUNS. The tables are not re-runnable (the pre-condition refuses a second run). The permission
-- section is idempotent (ON CONFLICT DO NOTHING) and its test re-runs it alone
-- (LoanPolicyPermissionMigrationTests). Pre- and post-conditions are asserted in-file. No tenant's
-- row changes, and no trigger (ADR 0024 does not apply). CREATE TABLE without IF NOT EXISTS on
-- purpose (V43's precedent).

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    existing text[];
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V138: the application role % does not exist; V42 creates it', app_role;
    END IF;
    SELECT pg_catalog.array_agg(t ORDER BY t) INTO existing
    FROM unnest(ARRAY[
        'approval_policy', 'approval_policy_stage', 'loan_insider',
        'core_capital_figure'
    ]) AS t
    WHERE pg_catalog.to_regclass('public.' || t) IS NOT NULL;
    IF existing IS NOT NULL THEN
        RAISE EXCEPTION 'V138: tables % already exist', array_to_string(existing, ', ');
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE permission_code IN (
            'loan_policy.view', 'loan_policy.propose', 'loan_policy.approve',
            'loan_insider.view', 'loan_insider.propose',
            'loan_insider.approve', 'core_capital.view',
            'core_capital.propose', 'core_capital.approve', 'loan.view',
            'loan_finances.view', 'loan.appraise', 'loan.recommend',
            'loan.approve', 'loan.committee_approve', 'loan.board_approve',
            'loan.disburse'
        ) OR id IN (
            '47000000-0000-0000-0000-000000000001'::UUID,
            '47000000-0000-0000-0000-000000000002'::UUID,
            '47000000-0000-0000-0000-000000000003'::UUID,
            '47000000-0000-0000-0000-000000000004'::UUID,
            '47000000-0000-0000-0000-000000000005'::UUID,
            '47000000-0000-0000-0000-000000000006'::UUID,
            '47000000-0000-0000-0000-000000000007'::UUID,
            '47000000-0000-0000-0000-000000000008'::UUID,
            '47000000-0000-0000-0000-000000000009'::UUID,
            '47000000-0000-0000-0000-000000000010'::UUID,
            '47000000-0000-0000-0000-000000000011'::UUID,
            '47000000-0000-0000-0000-000000000012'::UUID,
            '47000000-0000-0000-0000-000000000013'::UUID,
            '47000000-0000-0000-0000-000000000014'::UUID,
            '47000000-0000-0000-0000-000000000015'::UUID,
            '47000000-0000-0000-0000-000000000016'::UUID,
            '47000000-0000-0000-0000-000000000017'::UUID
        )
    ) THEN
        RAISE EXCEPTION 'V138: a permission code or id of this file is already taken';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V138: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
    IF NOT EXISTS (
        SELECT 1
        FROM pg_catalog.pg_opclass oc
        JOIN pg_catalog.pg_namespace ns ON ns.oid = oc.opcnamespace
        JOIN pg_catalog.pg_am am ON am.oid = oc.opcmethod
        WHERE ns.nspname = 'extensions' AND am.amname = 'gist' AND oc.opcname = 'gist_uuid_ops'
    ) THEN
        RAISE EXCEPTION 'V138: the gist operator class gist_uuid_ops is missing from schema '
            'extensions (btree_gist, V6). The operator step: CREATE EXTENSION btree_gist SCHEMA '
            'extensions; or ALTER EXTENSION btree_gist SET SCHEMA extensions;';
    END IF;
END $$;

CREATE TABLE public.approval_policy (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    code TEXT NOT NULL,
    name TEXT NOT NULL,
    version_number INTEGER NOT NULL,
    status TEXT NOT NULL,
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
    CONSTRAINT uq_approval_policy_guid UNIQUE (guid),
    CONSTRAINT uq_approval_policy_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_approval_policy_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT chk_approval_policy_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN', 'SUPERSEDED')),
    CONSTRAINT chk_approval_policy_decision
        CHECK ((status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL)
            OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    CONSTRAINT chk_approval_policy_second_actor
        CHECK (status <> 'REJECTED' OR decided_by <> proposed_by),
    -- A tenant may let a proposer approve (ADR 0066); the row then has to say so.
    CONSTRAINT chk_approval_policy_self_approved
        CHECK (self_approved = (status IN ('APPROVED', 'SUPERSEDED') AND decided_by = proposed_by)),
    CONSTRAINT chk_approval_policy_withdrawn
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    CONSTRAINT chk_approval_policy_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_approval_policy_row_version CHECK (row_version >= 0),
    CONSTRAINT uq_approval_policy_version UNIQUE (organisation_id, code, version_number),
    CONSTRAINT chk_approval_policy_code CHECK (code ~ '^[A-Z][A-Z0-9_]{0,19}$'),
    CONSTRAINT chk_approval_policy_name
        CHECK (char_length(name) BETWEEN 1 AND 200 AND name ~ '[^[:space:]]'),
    CONSTRAINT chk_approval_policy_version_number CHECK (version_number > 0),
    CONSTRAINT chk_approval_policy_window
        CHECK (effective_to IS NULL OR effective_to >= effective_from),
    CONSTRAINT chk_approval_policy_superseded_closed
        CHECK (status <> 'SUPERSEDED' OR effective_to IS NOT NULL),
    CONSTRAINT ex_approval_policy_no_overlap EXCLUDE USING gist (
        organisation_id extensions.gist_uuid_ops WITH =,
        code extensions.gist_text_ops WITH =,
        daterange(effective_from, effective_to, '[]') WITH &&
    ) WHERE (status IN ('APPROVED', 'SUPERSEDED'))
);

CREATE UNIQUE INDEX uq_approval_policy_pending
    ON public.approval_policy (organisation_id, code)
    WHERE status = 'PENDING';

COMMENT ON TABLE public.approval_policy IS
    'One version of a policy that says who approves which loans (ADR 0069 N2). The versions of '
    'one policy share its code. Proposed whole, approved or rejected by a second person or '
    'withdrawn by its proposer, superseded by the next; never rewritten or deleted.';

CREATE TABLE public.approval_policy_stage (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    approval_policy_id UUID NOT NULL,
    sequence SMALLINT NOT NULL,
    stage_type TEXT NOT NULL,
    band_from NUMERIC(23, 6) NOT NULL,
    band_to NUMERIC(23, 6),
    flags TEXT[] NOT NULL,
    scope TEXT NOT NULL,
    quorum SMALLINT NOT NULL,
    rejection_rule TEXT NOT NULL,
    uses_authority_limit BOOLEAN NOT NULL,
    may_override_appraisal BOOLEAN NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    CONSTRAINT uq_approval_policy_stage_guid UNIQUE (guid),
    CONSTRAINT uq_approval_policy_stage_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_approval_policy_stage_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_approval_policy_stage_policy
        FOREIGN KEY (organisation_id, approval_policy_id)
        REFERENCES public.approval_policy (organisation_id, id),
    CONSTRAINT chk_approval_policy_stage_sequence CHECK (sequence BETWEEN 1 AND 20),
    CONSTRAINT chk_approval_policy_stage_type
        CHECK (stage_type IN ('RECOMMENDATION', 'APPROVAL', 'COMMITTEE', 'BOARD')),
    CONSTRAINT chk_approval_policy_stage_band
        CHECK (band_from >= 0 AND (band_to IS NULL OR band_to > band_from)),
    CONSTRAINT chk_approval_policy_stage_flags
        CHECK (flags <@ ARRAY[
            'INSIDER', 'TOP_UP', 'RESTRUCTURE', 'OVER_MULTIPLE', 'NEW_MEMBER'
        ]),
    CONSTRAINT chk_approval_policy_stage_scope CHECK (scope IN ('BRANCH', 'TENANT')),
    CONSTRAINT chk_approval_policy_stage_quorum CHECK (quorum BETWEEN 1 AND 15),
    CONSTRAINT chk_approval_policy_stage_rejection
        CHECK (rejection_rule IN ('ANY_REJECTS', 'MAJORITY')),
    CONSTRAINT chk_approval_policy_stage_limit
        CHECK (uses_authority_limit = (stage_type = 'APPROVAL')),
    CONSTRAINT chk_approval_policy_stage_override
        CHECK (NOT may_override_appraisal OR stage_type <> 'RECOMMENDATION')
);

CREATE INDEX idx_approval_policy_stage_policy
    ON public.approval_policy_stage (organisation_id, approval_policy_id, sequence, band_from);

COMMENT ON TABLE public.approval_policy_stage IS
    'A stage of a policy version: for which amounts and flags it applies, and what it asks for. '
    'Written with its version and never changed.';
COMMENT ON COLUMN public.approval_policy_stage.band_from IS
    'The stage applies to amounts above band_from and up to band_to; an open end is null.';
COMMENT ON COLUMN public.approval_policy_stage.flags IS
    'The stage applies when the application has at least one of these; always when empty.';

CREATE TABLE public.loan_insider (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    member_id UUID NOT NULL,
    capacity TEXT NOT NULL,
    related_to_member_id UUID,
    relationship TEXT,
    user_account_id UUID,
    effective_from DATE NOT NULL,
    status TEXT NOT NULL,
    end_proposed_by UUID,
    end_proposed_at TIMESTAMPTZ,
    ends_on DATE,
    ended_by UUID,
    ended_at TIMESTAMPTZ,
    end_self_approved BOOLEAN NOT NULL DEFAULT FALSE,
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
    CONSTRAINT uq_loan_insider_guid UNIQUE (guid),
    CONSTRAINT uq_loan_insider_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_loan_insider_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT chk_loan_insider_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN')),
    CONSTRAINT chk_loan_insider_decision
        CHECK ((status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL)
            OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    CONSTRAINT chk_loan_insider_second_actor
        CHECK (status <> 'REJECTED' OR decided_by <> proposed_by),
    -- A tenant may let a proposer approve (ADR 0066); the row then has to say so.
    CONSTRAINT chk_loan_insider_self_approved
        CHECK (self_approved = (status = 'APPROVED' AND decided_by = proposed_by)),
    CONSTRAINT chk_loan_insider_withdrawn
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    CONSTRAINT chk_loan_insider_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_loan_insider_row_version CHECK (row_version >= 0),
    CONSTRAINT fk_loan_insider_member
        FOREIGN KEY (organisation_id, member_id) REFERENCES public.member (organisation_id, id),
    CONSTRAINT fk_loan_insider_related_to
        FOREIGN KEY (organisation_id, related_to_member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT fk_loan_insider_user_account
        FOREIGN KEY (user_account_id) REFERENCES public.user_account (id),
    CONSTRAINT chk_loan_insider_capacity
        CHECK (capacity IN ('BOARD', 'COMMITTEE', 'MANAGER', 'EMPLOYEE', 'RELATED')),
    CONSTRAINT chk_loan_insider_related
        CHECK ((related_to_member_id IS NOT NULL) = (capacity = 'RELATED')
            AND (relationship IS NOT NULL) = (capacity = 'RELATED')
            AND related_to_member_id IS DISTINCT FROM member_id),
    CONSTRAINT chk_loan_insider_relationship
        CHECK (relationship IN ('SPOUSE', 'CHILD', 'PARENT', 'SIBLING', 'BUSINESS', 'OTHER')),
    CONSTRAINT chk_loan_insider_end_proposed
        CHECK ((end_proposed_by IS NULL) = (end_proposed_at IS NULL)
            AND (end_proposed_by IS NULL) = (ends_on IS NULL)
            AND (ends_on IS NULL OR (status = 'APPROVED' AND ends_on >= effective_from))),
    CONSTRAINT chk_loan_insider_ended
        CHECK ((ended_by IS NULL) = (ended_at IS NULL)
            AND (ended_by IS NULL OR end_proposed_by IS NOT NULL)),
    CONSTRAINT chk_loan_insider_end_self_approved
        CHECK (end_self_approved = (ended_by IS NOT NULL AND ended_by = end_proposed_by))
);

CREATE UNIQUE INDEX uq_loan_insider_login
    ON public.loan_insider (
        organisation_id, member_id, user_account_id, capacity, related_to_member_id)
    NULLS NOT DISTINCT
    WHERE status IN ('PENDING', 'APPROVED') AND ended_by IS NULL;

CREATE INDEX idx_loan_insider_related_to
    ON public.loan_insider (organisation_id, related_to_member_id)
    WHERE related_to_member_id IS NOT NULL;

CREATE INDEX idx_loan_insider_user_account
    ON public.loan_insider (organisation_id, user_account_id)
    WHERE user_account_id IS NOT NULL;

COMMENT ON TABLE public.loan_insider IS
    'The insider register (ADR 0069 N3): a member who sits on the board or a committee, manages '
    'or works for the society, or is related to one who does. It counts from its approval and '
    'effective_from until ends_on, once its end was agreed.';
COMMENT ON COLUMN public.loan_insider.user_account_id IS
    'The members own staff login, so that nobody decides on a loan to themselves.';

CREATE TABLE public.core_capital_figure (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    as_of DATE NOT NULL,
    amount NUMERIC(23, 6) NOT NULL,
    source_note TEXT NOT NULL,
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
    CONSTRAINT uq_core_capital_figure_guid UNIQUE (guid),
    CONSTRAINT uq_core_capital_figure_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_core_capital_figure_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT chk_core_capital_figure_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN', 'SUPERSEDED')),
    CONSTRAINT chk_core_capital_figure_decision
        CHECK ((status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL)
            OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL)),
    CONSTRAINT chk_core_capital_figure_second_actor
        CHECK (status <> 'REJECTED' OR decided_by <> proposed_by),
    -- A tenant may let a proposer approve (ADR 0066); the row then has to say so.
    CONSTRAINT chk_core_capital_figure_self_approved
        CHECK (self_approved = (status IN ('APPROVED', 'SUPERSEDED') AND decided_by = proposed_by)),
    CONSTRAINT chk_core_capital_figure_withdrawn
        CHECK (status <> 'WITHDRAWN' OR decided_by = proposed_by),
    CONSTRAINT chk_core_capital_figure_decision_reason
        CHECK ((status = 'REJECTED') = (decision_reason IS NOT NULL)
            AND (decision_reason IS NULL OR (char_length(decision_reason) BETWEEN 1 AND 500
                AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_core_capital_figure_row_version CHECK (row_version >= 0),
    CONSTRAINT chk_core_capital_figure_amount CHECK (amount > 0),
    CONSTRAINT chk_core_capital_figure_source_note
        CHECK (char_length(source_note) BETWEEN 1 AND 500 AND source_note ~ '[^[:space:]]')
);

CREATE UNIQUE INDEX uq_core_capital_figure_pending
    ON public.core_capital_figure (organisation_id)
    WHERE status = 'PENDING';

CREATE UNIQUE INDEX uq_core_capital_figure_approved
    ON public.core_capital_figure (organisation_id, as_of)
    WHERE status = 'APPROVED';

COMMENT ON TABLE public.core_capital_figure IS
    'The core capital of a tenant on a date (ADR 0069 N5), stated by one person and approved by '
    'another. The figure in force is the approved one of the latest date.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.approval_policy FROM %I', app_role);
    EXECUTE format(
        'GRANT SELECT, INSERT ON TABLE public.approval_policy TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (status, effective_to, decided_by, decided_at, decision_reason, '
        || 'self_approved, updated_at, updated_by, row_version) '
        || 'ON TABLE public.approval_policy TO %I',
        app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.approval_policy_stage FROM %I', app_role);
    EXECUTE format(
        'GRANT SELECT, INSERT ON TABLE public.approval_policy_stage TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.loan_insider FROM %I', app_role);
    EXECUTE format(
        'GRANT SELECT, INSERT ON TABLE public.loan_insider TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (status, decided_by, decided_at, decision_reason, self_approved, '
        || 'relationship, end_proposed_by, end_proposed_at, ends_on, ended_by, ended_at, '
        || 'end_self_approved, updated_at, updated_by, row_version) '
        || 'ON TABLE public.loan_insider TO %I',
        app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.core_capital_figure FROM %I', app_role);
    EXECUTE format(
        'GRANT SELECT, INSERT ON TABLE public.core_capital_figure TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (status, decided_by, decided_at, decision_reason, self_approved, updated_at, '
        || 'updated_by, row_version) '
        || 'ON TABLE public.core_capital_figure TO %I',
        app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    checked record;
    privilege text;
    updatable text[];
BEGIN
    FOR checked IN
        SELECT 'approval_policy' AS name,
            ARRAY['SELECT', 'INSERT'] AS held,
            ARRAY['decided_at', 'decided_by', 'decision_reason', 'effective_to',
            'row_version', 'self_approved', 'status', 'updated_at', 'updated_by']::text[] AS columns
        UNION ALL
        SELECT 'approval_policy_stage',
            ARRAY['SELECT', 'INSERT'],
            ARRAY[]::text[]
        UNION ALL
        SELECT 'loan_insider',
            ARRAY['SELECT', 'INSERT'],
            ARRAY['decided_at', 'decided_by', 'decision_reason', 'end_proposed_at',
            'end_proposed_by', 'end_self_approved', 'ended_at', 'ended_by', 'ends_on',
            'relationship', 'row_version', 'self_approved', 'status', 'updated_at',
            'updated_by']::text[]
        UNION ALL
        SELECT 'core_capital_figure',
            ARRAY['SELECT', 'INSERT'],
            ARRAY['decided_at', 'decided_by', 'decision_reason', 'row_version',
            'self_approved', 'status', 'updated_at', 'updated_by']::text[]
    LOOP
        FOREACH privilege IN ARRAY ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'TRUNCATE',
            'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || checked.name, privilege)
                IS DISTINCT FROM (privilege = ANY (checked.held))
            THEN
                RAISE EXCEPTION 'V138 post-condition failed: % has the wrong table-level % on %',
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
            RAISE EXCEPTION 'V138 post-condition failed: % may update % on %',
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
    ('47000000-0000-0000-0000-000000000001', 'loan_policy.view',
     'View loan approval policies', 'lending',
     'Read the policies that say who approves which loans, and every version of them (ADR '
     '0069 N2).',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('47000000-0000-0000-0000-000000000002', 'loan_policy.propose',
     'Propose loan approval policies', 'lending',
     'Propose a version of a loan approval policy and withdraw your own proposal (ADR 0069 '
     'N2).',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('47000000-0000-0000-0000-000000000003', 'loan_policy.approve',
     'Approve loan approval policies', 'lending',
     'Approve or reject a version of a loan approval policy another person proposed (ADR '
     '0069 N2).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('47000000-0000-0000-0000-000000000004', 'loan_insider.view',
     'View the insider register', 'lending',
     'Read which members are board or committee members, managers, employees or their '
     'relatives (ADR 0069 N3).',
     'MEDIUM', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('47000000-0000-0000-0000-000000000005', 'loan_insider.propose',
     'Propose insiders', 'lending',
     'Propose an entry of the insider register or its end, and withdraw your own proposal '
     '(ADR 0069 N3).',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('47000000-0000-0000-0000-000000000006', 'loan_insider.approve',
     'Approve insiders', 'lending',
     'Approve or reject an entry of the insider register, or its end, that another person '
     'proposed (ADR 0069 N3).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('47000000-0000-0000-0000-000000000007', 'core_capital.view',
     'View core capital', 'lending',
     'Read the core capital figures that limit what one member may borrow (ADR 0069 N5).',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('47000000-0000-0000-0000-000000000008', 'core_capital.propose',
     'Propose core capital', 'lending',
     'State the core capital of a date and withdraw your own statement (ADR 0069 N5).',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('47000000-0000-0000-0000-000000000009', 'core_capital.approve',
     'Approve core capital', 'lending',
     'Approve or reject a core capital figure another person stated (ADR 0069 N5).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('47000000-0000-0000-0000-000000000010', 'loan.view',
     'View loans', 'lending',
     'Read loan applications and loans, without what an applicant earns or owes elsewhere '
     '(ADR 0069 N4).',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('47000000-0000-0000-0000-000000000011', 'loan_finances.view',
     'View the finances of loan applicants', 'lending',
     'Read what loan applicants earn, spend and owe, and open the documents of their '
     'applications (ADR 0069 N4).',
     'MEDIUM', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('47000000-0000-0000-0000-000000000012', 'loan.appraise',
     'Appraise loan applications', 'lending',
     'Work out whether an application satisfies the appraisal rules, and pass it on or '
     'return it (ADR 0069 N5).',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('47000000-0000-0000-0000-000000000013', 'loan.recommend',
     'Recommend loan applications', 'lending',
     'Recommend a loan application at a recommendation stage (ADR 0069 N2).',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('47000000-0000-0000-0000-000000000014', 'loan.approve',
     'Approve loan applications', 'lending',
     'Approve or reject a loan application at an approval stage, up to your authority limit '
     '(ADR 0069 N2).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('47000000-0000-0000-0000-000000000015', 'loan.committee_approve',
     'Decide loans as a committee member', 'lending',
     'Decide on a loan application as a member of the credit committee (ADR 0069 N2).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('47000000-0000-0000-0000-000000000016', 'loan.board_approve',
     'Decide loans as a board member', 'lending',
     'Decide on a loan application as a member of the board (ADR 0069 N2).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('47000000-0000-0000-0000-000000000017', 'loan.disburse',
     'Pay loans out', 'lending',
     'Pay out an accepted loan that somebody else approved last (ADR 0069 N13).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM (VALUES
    ('loan_policy.propose', 'loan_policy.view'),
    ('loan_policy.approve', 'loan_policy.view'),
    ('loan_insider.propose', 'loan_insider.view'),
    ('loan_insider.propose', 'member.view'),
    ('loan_insider.approve', 'loan_insider.view'),
    ('core_capital.propose', 'core_capital.view'),
    ('core_capital.approve', 'core_capital.view'),
    ('loan.appraise', 'loan.view'),
    ('loan.appraise', 'loan_finances.view'),
    ('loan.recommend', 'loan.view'),
    ('loan.approve', 'loan.view'),
    ('loan.committee_approve', 'loan.view'),
    ('loan.board_approve', 'loan.view'),
    ('loan.disburse', 'loan.view')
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
      'loan_policy.view', 'loan_policy.propose', 'loan_policy.approve',
      'loan_insider.view', 'loan_insider.propose', 'loan_insider.approve',
      'core_capital.view', 'core_capital.propose', 'core_capital.approve',
      'loan.view', 'loan_finances.view', 'loan.appraise', 'loan.recommend',
      'loan.approve', 'loan.committee_approve', 'loan.board_approve',
      'loan.disburse'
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
        ('47000000-0000-0000-0000-000000000001'::UUID, 'loan_policy.view',
         'VIEW', 'LOW'),
        ('47000000-0000-0000-0000-000000000002'::UUID, 'loan_policy.propose',
         'MUTATION', 'MEDIUM'),
        ('47000000-0000-0000-0000-000000000003'::UUID, 'loan_policy.approve',
         'MUTATION', 'HIGH'),
        ('47000000-0000-0000-0000-000000000004'::UUID, 'loan_insider.view',
         'VIEW', 'MEDIUM'),
        ('47000000-0000-0000-0000-000000000005'::UUID, 'loan_insider.propose',
         'MUTATION', 'MEDIUM'),
        ('47000000-0000-0000-0000-000000000006'::UUID, 'loan_insider.approve',
         'MUTATION', 'HIGH'),
        ('47000000-0000-0000-0000-000000000007'::UUID, 'core_capital.view',
         'VIEW', 'LOW'),
        ('47000000-0000-0000-0000-000000000008'::UUID, 'core_capital.propose',
         'MUTATION', 'MEDIUM'),
        ('47000000-0000-0000-0000-000000000009'::UUID, 'core_capital.approve',
         'MUTATION', 'HIGH'),
        ('47000000-0000-0000-0000-000000000010'::UUID, 'loan.view',
         'VIEW', 'LOW'),
        ('47000000-0000-0000-0000-000000000011'::UUID, 'loan_finances.view',
         'VIEW', 'MEDIUM'),
        ('47000000-0000-0000-0000-000000000012'::UUID, 'loan.appraise',
         'MUTATION', 'MEDIUM'),
        ('47000000-0000-0000-0000-000000000013'::UUID, 'loan.recommend',
         'MUTATION', 'MEDIUM'),
        ('47000000-0000-0000-0000-000000000014'::UUID, 'loan.approve',
         'MUTATION', 'HIGH'),
        ('47000000-0000-0000-0000-000000000015'::UUID, 'loan.committee_approve',
         'MUTATION', 'HIGH'),
        ('47000000-0000-0000-0000-000000000016'::UUID, 'loan.board_approve',
         'MUTATION', 'HIGH'),
        ('47000000-0000-0000-0000-000000000017'::UUID, 'loan.disburse',
         'MUTATION', 'HIGH')
    ) AS planned (id, code, kind, risk)
      ON planned.id = p.id AND planned.code = p.permission_code AND planned.kind = p.kind
     AND planned.risk = p.risk_level
    WHERE p.module_code = 'lending' AND p.grant_scope = 'TENANT' AND p.status = 'ACTIVE';
    IF seeded <> 17 THEN
        RAISE EXCEPTION 'V138 post-condition failed: the lending permissions are not seeded '
            'as planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    WHERE m.permission_code IN (
          'loan_policy.view', 'loan_policy.propose', 'loan_policy.approve',
          'loan_insider.view', 'loan_insider.propose', 'loan_insider.approve',
          'core_capital.view', 'core_capital.propose', 'core_capital.approve',
          'loan.view', 'loan_finances.view', 'loan.appraise', 'loan.recommend',
          'loan.approve', 'loan.committee_approve', 'loan.board_approve',
          'loan.disburse'
      );
    IF paired <> 14 THEN
        RAISE EXCEPTION 'V138 post-condition failed: expected 14 view requirements, found %',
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
          'loan_policy.view', 'loan_policy.propose', 'loan_policy.approve',
          'loan_insider.view', 'loan_insider.propose', 'loan_insider.approve',
          'core_capital.view', 'core_capital.propose', 'core_capital.approve',
          'loan.view', 'loan_finances.view', 'loan.appraise', 'loan.recommend',
          'loan.approve', 'loan.committee_approve', 'loan.board_approve',
          'loan.disburse'
      )) <> 17;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V138 post-condition failed: % administrator role(s) lack a code of this '
            'file', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN (
          'loan_policy.view', 'loan_policy.propose', 'loan_policy.approve',
          'loan_insider.view', 'loan_insider.propose', 'loan_insider.approve',
          'core_capital.view', 'core_capital.propose', 'core_capital.approve',
          'loan.view', 'loan_finances.view', 'loan.appraise', 'loan.recommend',
          'loan.approve', 'loan.committee_approve', 'loan.board_approve',
          'loan.disburse'
      )
      AND r.system_role
      AND NOT (r.id = '50000000-0000-0000-0000-000000000001'
           OR (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222'))));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V138 post-condition failed: % grant(s) of a code of this file sit outside '
            'the administrator roles', widened;
    END IF;
END $$;
