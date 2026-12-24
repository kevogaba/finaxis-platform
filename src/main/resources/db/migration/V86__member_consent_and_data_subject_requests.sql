-- Issue #542 (E2.12, epic #530): the consent register and data-subject requests.
-- Design authority: docs/database/member-erd.md and ADR 0062 (D14, P15). If this file and the ERD
-- disagree, correct this file forward.
--
-- WHAT IT ADDS.
--   1. member_consent: one append-only row per consent given, refused or withdrawn: the purpose,
--      the channel (marketing only), how it was given, the wording's version, who recorded it and
--      when. The latest row is in force; no row means no consent.
--   2. data_subject_request: a request for access, rectification, erasure or objection, or the
--      case a withdrawal opens, with its due date and its answer.
--   3. member.erased_at: when the member's personal data was pseudonymised.
--   4. The permission section (from the marker to the end): member_consent.record (id 013),
--      data_subject_request.view (014), .manage (015) and .approve (016) of the 43000000-...
--      block, their view requirements and their grants to the administrator roles (V23).
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): member_consent SELECT and
-- INSERT only; data_subject_request SELECT, INSERT and UPDATE of its answer columns. It also
-- grants UPDATE of member_employment.payroll_blind_index, which erasure nulls.
--
-- RE-RUNS. Part 1 is not re-runnable (its pre-condition refuses a second run). Part 2 is
-- idempotent (ON CONFLICT DO NOTHING) and its test re-runs it alone
-- (MemberPrivacyPermissionMigrationTests). Pre- and post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent).

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V86: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.member_consent') IS NOT NULL
        OR pg_catalog.to_regclass('public.data_subject_request') IS NOT NULL THEN
        RAISE EXCEPTION 'V86: a table of this migration already exists';
    END IF;
END $$;

ALTER TABLE public.member ADD COLUMN erased_at TIMESTAMPTZ;

COMMENT ON COLUMN public.member.erased_at IS
    'When the member''s personal data was pseudonymised (ADR 0062 P15). Null until then.';

CREATE TABLE public.member_consent (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    member_id UUID NOT NULL,
    purpose TEXT NOT NULL,
    channel TEXT,
    granted BOOLEAN NOT NULL,
    method TEXT NOT NULL,
    wording_version TEXT NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT pg_catalog.clock_timestamp(),
    recorded_by UUID NOT NULL,
    CONSTRAINT uq_member_consent_guid UNIQUE (guid),
    CONSTRAINT uq_member_consent_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_member_consent_member
        FOREIGN KEY (organisation_id, member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT chk_member_consent_purpose
        CHECK (purpose IN ('PROCESSING', 'MARKETING', 'CREDIT_BUREAU')),
    CONSTRAINT chk_member_consent_channel CHECK (channel IS NULL
        OR (purpose = 'MARKETING' AND channel IN ('SMS', 'EMAIL'))),
    CONSTRAINT chk_member_consent_method
        CHECK (method IN ('SIGNED_FORM', 'IN_PERSON', 'SMS')),
    CONSTRAINT chk_member_consent_wording
        CHECK (wording_version ~ '^[A-Za-z0-9._-]{1,40}$')
);

CREATE INDEX idx_member_consent_latest
    ON public.member_consent (organisation_id, member_id, purpose, recorded_at DESC, id DESC);

COMMENT ON TABLE public.member_consent IS
    'Append-only consent history (ADR 0062 D14): who recorded, when, how and the wording''s '
    'version. The latest row per purpose and channel is in force; no row means no.';

CREATE TABLE public.data_subject_request (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    member_id UUID NOT NULL,
    kind TEXT NOT NULL,
    received_on DATE NOT NULL,
    due_on DATE,
    status TEXT NOT NULL,
    outcome_code TEXT,
    refusal_reason TEXT,
    completed_by UUID,
    completed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_data_subject_request_guid UNIQUE (guid),
    CONSTRAINT uq_data_subject_request_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_data_subject_request_member
        FOREIGN KEY (organisation_id, member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT chk_data_subject_request_kind CHECK (kind IN
        ('ACCESS', 'RECTIFICATION', 'ERASURE', 'OBJECTION', 'CONSENT_WITHDRAWAL')),
    CONSTRAINT chk_data_subject_request_status
        CHECK (status IN ('OPEN', 'COMPLETED', 'REFUSED')),
    CONSTRAINT chk_data_subject_request_due CHECK (due_on >= received_on),
    -- A withdrawal's case has no deadline where no pack states the response period.
    CONSTRAINT chk_data_subject_request_due_stated
        CHECK (due_on IS NOT NULL OR kind = 'CONSENT_WITHDRAWAL'),
    CONSTRAINT chk_data_subject_request_outcome CHECK (outcome_code IN
        ('FULFILLED', 'PARTLY_FULFILLED', 'NO_ACTION_NEEDED', 'ERASED')),
    CONSTRAINT chk_data_subject_request_answered CHECK (
        (status <> 'OPEN') = (completed_by IS NOT NULL)
        AND (completed_by IS NULL) = (completed_at IS NULL)),
    CONSTRAINT chk_data_subject_request_completed
        CHECK ((status = 'COMPLETED') = (outcome_code IS NOT NULL)),
    CONSTRAINT chk_data_subject_request_refused
        CHECK ((status = 'REFUSED') = (refusal_reason IS NOT NULL)),
    CONSTRAINT chk_data_subject_request_reason
        CHECK (char_length(refusal_reason) BETWEEN 1 AND 500),
    -- An erasure is a request and a second person's approval.
    CONSTRAINT chk_data_subject_request_erasure_approver CHECK (
        outcome_code <> 'ERASED' OR (kind = 'ERASURE' AND completed_by <> created_by)),
    CONSTRAINT chk_data_subject_request_version CHECK (row_version >= 0)
);

CREATE INDEX idx_data_subject_request_open
    ON public.data_subject_request (organisation_id, due_on)
    WHERE status = 'OPEN';
CREATE INDEX idx_data_subject_request_member
    ON public.data_subject_request (organisation_id, member_id);

COMMENT ON TABLE public.data_subject_request IS
    'Requests of the people whose data is held, and their answers (ADR 0062 D14).';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.member_consent FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.member_consent TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.data_subject_request FROM %I', app_role);
    EXECUTE format(
        'GRANT SELECT, INSERT ON TABLE public.data_subject_request TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (status, outcome_code, refusal_reason, completed_by, completed_at, '
        'updated_at, updated_by, row_version) ON TABLE public.data_subject_request TO %I',
        app_role);
    -- Erasure nulls a payroll number with its blind index (chk_member_employment_payroll).
    EXECUTE format(
        'GRANT UPDATE (payroll_blind_index) ON TABLE public.member_employment TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    relation text;
    privilege text;
BEGIN
    FOREACH relation IN ARRAY ARRAY['public.member_consent', 'public.data_subject_request']
    LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, relation, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, relation, 'INSERT') THEN
            RAISE EXCEPTION 'V86 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, relation;
        END IF;
        FOREACH privilege IN ARRAY
            ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, relation, privilege) THEN
                RAISE EXCEPTION 'V86 post-condition failed: % holds % on %',
                    app_role, privilege, relation;
            END IF;
        END LOOP;
    END LOOP;
    IF pg_catalog.has_any_column_privilege(app_role, 'public.member_consent', 'UPDATE') THEN
        RAISE EXCEPTION 'V86 post-condition failed: % may update a consent', app_role;
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- Permission section
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('43000000-0000-0000-0000-000000000013', 'member_consent.record',
     'Record member consent', 'member',
     'Record a member''s consent or its withdrawal (ADR 0062 D14).',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('43000000-0000-0000-0000-000000000014', 'data_subject_request.view',
     'View data-subject requests', 'member',
     'Read data-subject requests; the data protection officer''s permission.',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('43000000-0000-0000-0000-000000000015', 'data_subject_request.manage',
     'Manage data-subject requests', 'member',
     'Record, answer and export data-subject requests.',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('43000000-0000-0000-0000-000000000016', 'data_subject_request.approve',
     'Approve an erasure', 'member',
     'Approve, as a second person, the erasure of a member''s personal data.',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM (VALUES
    ('member_consent.record', 'member.view'),
    ('data_subject_request.manage', 'data_subject_request.view'),
    ('data_subject_request.approve', 'data_subject_request.view')
) AS pair (mutation_code, view_code)
JOIN permission mutation ON mutation.permission_code = pair.mutation_code
JOIN permission required_view ON required_view.permission_code = pair.view_code
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN, every seeded tenant administrator and the bootstrap local-admin (V23's
-- rule). No other seeded bundle receives a code.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT r.organisation_id, r.id, p.id, NOW(), NOW(), NOW()
FROM role r
CROSS JOIN permission p
WHERE p.permission_code IN ('member_consent.record', 'data_subject_request.view',
    'data_subject_request.manage', 'data_subject_request.approve')
  AND (
      r.id = '50000000-0000-0000-0000-000000000001'
      OR (r.system_role
          AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
          AND (r.role_code = 'TENANT_ADMIN'
               OR (r.role_code = 'local-admin'
                   AND r.organisation_id = '22222222-2222-2222-2222-222222222222')))
  )
ON CONFLICT DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions (the permission section)
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    codes CONSTANT text[] := ARRAY['member_consent.record', 'data_subject_request.view',
        'data_subject_request.manage', 'data_subject_request.approve'];
    missing BIGINT;
    widened BIGINT;
BEGIN
    IF (SELECT COUNT(*) FROM public.permission
        WHERE permission_code = ANY (codes) AND module_code = 'member'
          AND grant_scope = 'TENANT' AND status = 'ACTIVE'
          AND id::text LIKE '43000000-%') <> 4 THEN
        RAISE EXCEPTION 'V86 post-condition failed: the permissions are not seeded as planned';
    END IF;
    IF (SELECT COUNT(*)
        FROM public.permission_view_requirement r
        JOIN public.permission m ON m.id = r.permission_id
        WHERE m.permission_code = ANY (codes)) <> 3 THEN
        RAISE EXCEPTION 'V86 post-condition failed: each mutation requires one view';
    END IF;
    SELECT COUNT(*) INTO missing
    FROM public.role r
    CROSS JOIN unnest(codes) AS code
    WHERE (r.id = '50000000-0000-0000-0000-000000000001'
           OR (r.system_role
               AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222'))))
      AND NOT EXISTS (
          SELECT 1 FROM public.role_permission rp
          JOIN public.permission p ON p.id = rp.permission_id
          WHERE rp.role_id = r.id AND p.permission_code = code);
    IF missing > 0 THEN
        RAISE EXCEPTION 'V86 post-condition failed: % administrator grant(s) missing', missing;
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
        RAISE EXCEPTION 'V86 post-condition failed: % grant(s) sit outside the '
            'administrator roles', widened;
    END IF;
END $$;
