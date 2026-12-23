-- Issue #532 (E2.1, epic #530): the SACCO member register.
-- Design authority: docs/database/member-erd.md and ADR 0062 (D1-D3, W1, P7). If this file and the
-- ERD disagree, correct this file forward.
--
-- NUMBERING. V69 to V75 are E1's (#516).
--
-- WHAT IT ADDS, in three parts.
--   1. member, member_person, member_address and member_transition_log, with the application
--      role's grants. mandate_rule (#541) and erased_at (#542) are added by those issues.
--   2. A SACCO_MEMBER row in reference_sequence for every organisation that lacks one, the
--      PLATFORM and bootstrap organisations included (V7's statement).
--   3. The permission section (from the marker to the end): member.view, member.capture and
--      member.approve (ids 001 to 003 of the 43000000-... block), their view requirements and
--      their grants to the administrator roles (V23's rule).
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT, INSERT and UPDATE
-- on the three record tables, SELECT and INSERT on the transition log. No DELETE anywhere.
--
-- RE-RUNS. Parts 1 and 2 are not re-runnable (part 1's pre-condition refuses a second run). Part 3
-- is idempotent (ON CONFLICT DO NOTHING) and its test re-runs it alone
-- (MemberPermissionMigrationTests). Pre- and post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent).

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    existing text[];
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V76: the application role % does not exist; V42 creates it', app_role;
    END IF;
    SELECT pg_catalog.array_agg(t ORDER BY t) INTO existing
    FROM unnest(ARRAY['member', 'member_person', 'member_address', 'member_transition_log']) AS t
    WHERE pg_catalog.to_regclass('public.' || t) IS NOT NULL;
    IF existing IS NOT NULL THEN
        RAISE EXCEPTION 'V76: tables % already exist', array_to_string(existing, ', ');
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id::text LIKE '43000000-%'
           OR permission_code IN ('member.view', 'member.capture', 'member.approve')
    ) THEN
        RAISE EXCEPTION 'V76: a 43000000-... id or a member permission code is already taken';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V76: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
END $$;

CREATE TABLE public.member (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    member_number TEXT,
    member_type TEXT NOT NULL,
    status TEXT NOT NULL,
    home_branch_id UUID NOT NULL,
    display_name TEXT NOT NULL,
    preferred_language TEXT NOT NULL DEFAULT 'en',
    submitted_by UUID,
    submitted_at TIMESTAMPTZ,
    status_reason TEXT,
    admitted_on DATE,
    exited_on DATE,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_member_guid UNIQUE (guid),
    CONSTRAINT uq_member_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_member_number UNIQUE (organisation_id, member_number),
    CONSTRAINT fk_member_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_member_home_branch
        FOREIGN KEY (organisation_id, home_branch_id)
        REFERENCES public.branch (organisation_id, id),
    CONSTRAINT chk_member_number
        CHECK (char_length(member_number) BETWEEN 1 AND 40),
    CONSTRAINT chk_member_type
        CHECK (member_type IN ('INDIVIDUAL', 'JOINT', 'GROUP', 'CORPORATE')),
    CONSTRAINT chk_member_status
        CHECK (status IN ('DRAFT', 'SUBMITTED', 'UNDER_REVIEW', 'APPROVED', 'ACTIVE', 'DORMANT',
            'SUSPENDED', 'EXITING', 'EXITED', 'REJECTED', 'WITHDRAWN')),
    CONSTRAINT chk_member_display_name
        CHECK (char_length(display_name) BETWEEN 1 AND 200 AND display_name ~ '[^[:space:]]'),
    CONSTRAINT chk_member_status_reason
        CHECK (char_length(status_reason) BETWEEN 1 AND 500),
    CONSTRAINT chk_member_number_admitted CHECK (
        (member_number IS NOT NULL)
            = (status IN ('ACTIVE', 'DORMANT', 'SUSPENDED', 'EXITING', 'EXITED'))),
    CONSTRAINT chk_member_admitted_on CHECK (
        (admitted_on IS NOT NULL)
            = (status IN ('ACTIVE', 'DORMANT', 'SUSPENDED', 'EXITING', 'EXITED'))),
    CONSTRAINT chk_member_exited_on CHECK (
        (exited_on IS NOT NULL) = (status = 'EXITED')
            AND (exited_on IS NULL OR exited_on >= admitted_on)),
    CONSTRAINT chk_member_submitted_pair
        CHECK ((submitted_by IS NULL) = (submitted_at IS NULL)),
    CONSTRAINT chk_member_submitted_state CHECK (
        status NOT IN ('SUBMITTED', 'UNDER_REVIEW', 'APPROVED') OR submitted_by IS NOT NULL),
    CONSTRAINT chk_member_version CHECK (row_version >= 0)
);

CREATE INDEX idx_member_branch_status
    ON public.member (organisation_id, home_branch_id, status);
CREATE INDEX idx_member_name
    ON public.member (organisation_id, lower(display_name), id);

CREATE TABLE public.member_person (
    member_id UUID PRIMARY KEY,
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    first_name TEXT NOT NULL,
    middle_name TEXT,
    last_name TEXT NOT NULL,
    date_of_birth_enc TEXT,
    place_of_birth TEXT,
    occupation TEXT,
    gender TEXT,
    marital_status TEXT,
    nationality CHAR(2),
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_member_person_guid UNIQUE (guid),
    CONSTRAINT fk_member_person_member
        FOREIGN KEY (organisation_id, member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT chk_member_person_names CHECK (
        char_length(first_name) BETWEEN 1 AND 100 AND char_length(last_name) BETWEEN 1 AND 100
            AND char_length(middle_name) BETWEEN 1 AND 100
            AND char_length(place_of_birth) BETWEEN 1 AND 100
            AND char_length(occupation) BETWEEN 1 AND 100),
    CONSTRAINT chk_member_person_gender
        CHECK (gender IN ('FEMALE', 'MALE', 'OTHER', 'UNDISCLOSED')),
    CONSTRAINT chk_member_person_marital_status
        CHECK (marital_status IN ('SINGLE', 'MARRIED', 'DIVORCED', 'WIDOWED', 'SEPARATED',
            'UNDISCLOSED')),
    CONSTRAINT chk_member_person_nationality CHECK (nationality ~ '^[A-Z]{2}$'),
    CONSTRAINT chk_member_person_version CHECK (row_version >= 0)
);

CREATE TABLE public.member_address (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    member_id UUID NOT NULL,
    address_type TEXT NOT NULL,
    line_1 TEXT NOT NULL,
    line_2 TEXT,
    locality TEXT,
    region TEXT,
    postal_code TEXT,
    country_code CHAR(2) NOT NULL,
    ended_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_member_address_guid UNIQUE (guid),
    CONSTRAINT uq_member_address_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_member_address_member
        FOREIGN KEY (organisation_id, member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT chk_member_address_type CHECK (address_type IN ('PHYSICAL', 'POSTAL')),
    CONSTRAINT chk_member_address_lines CHECK (
        char_length(line_1) BETWEEN 1 AND 200 AND char_length(line_2) BETWEEN 1 AND 200
            AND char_length(locality) BETWEEN 1 AND 100
            AND char_length(region) BETWEEN 1 AND 100
            AND char_length(postal_code) BETWEEN 1 AND 20),
    CONSTRAINT chk_member_address_country CHECK (country_code ~ '^[A-Z]{2}$'),
    CONSTRAINT chk_member_address_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_member_address_current
    ON public.member_address (organisation_id, member_id, address_type)
    WHERE ended_at IS NULL;

CREATE TABLE public.member_transition_log (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    branch_id UUID,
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
    CONSTRAINT uq_member_transition_log_guid UNIQUE (guid),
    CONSTRAINT uq_member_transition_log_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_member_transition_log_member
        FOREIGN KEY (organisation_id, entity_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT chk_member_transition_log_version CHECK (row_version >= 0)
);

CREATE INDEX idx_member_transition_log_entity
    ON public.member_transition_log (organisation_id, entity_id, created_at DESC);

COMMENT ON TABLE public.member IS
    'A SACCO member, one aggregate from application to exit (ADR 0062 D3). Not a staff user. The '
    'number is set at admission or import; personal columns are never written to audit or logs.';
COMMENT ON TABLE public.member_person IS
    'The personal details of an individual member; date_of_birth_enc is a tenant-data envelope.';
COMMENT ON TABLE public.member_address IS
    'A member''s addresses; a replaced one is ended, never deleted.';
COMMENT ON TABLE public.member_transition_log IS
    'Append-only history of the member state machine; ids and codes only, no reason text.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    record_table text;
BEGIN
    FOREACH record_table IN ARRAY ARRAY['member', 'member_person', 'member_address'] LOOP
        EXECUTE format('REVOKE ALL ON TABLE public.%I FROM %I', record_table, app_role);
        EXECUTE format('GRANT SELECT, INSERT, UPDATE ON TABLE public.%I TO %I', record_table,
            app_role);
    END LOOP;
    EXECUTE format('REVOKE ALL ON TABLE public.member_transition_log FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.member_transition_log TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    checked record;
    privilege text;
BEGIN
    FOR checked IN
        SELECT * FROM (VALUES
            ('member', ARRAY['SELECT', 'INSERT', 'UPDATE']),
            ('member_person', ARRAY['SELECT', 'INSERT', 'UPDATE']),
            ('member_address', ARRAY['SELECT', 'INSERT', 'UPDATE']),
            ('member_transition_log', ARRAY['SELECT', 'INSERT'])
        ) AS expected(table_name, granted)
    LOOP
        FOREACH privilege IN ARRAY ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'TRUNCATE',
            'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || checked.table_name, privilege)
                IS DISTINCT FROM (privilege = ANY (checked.granted))
            THEN
                RAISE EXCEPTION 'V76 post-condition failed: % has the wrong % privilege on %',
                    app_role, privilege, checked.table_name;
            END IF;
        END LOOP;
    END LOOP;
END $$;

-- ---------------------------------------------------------------------------------------------
-- reference_sequence backfill: the SACCO_MEMBER counter (ADR 0062 D2)
-- ---------------------------------------------------------------------------------------------

INSERT INTO reference_sequence (
    organisation_id, sequence_code, next_value, created_at, created_by, updated_at, updated_by
)
SELECT o.id, 'SACCO_MEMBER', 1, NOW(),
       '00000000-0000-0000-0000-000000000001', NOW(), '00000000-0000-0000-0000-000000000001'
FROM organisation o
ON CONFLICT ON CONSTRAINT uq_reference_sequence_organisation_code DO NOTHING;

-- ---------------------------------------------------------------------------------------------
-- The permissions (ADR 0062 "Permissions", block 43000000-..., module member)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('43000000-0000-0000-0000-000000000001', 'member.view', 'View members', 'member',
     'Read the SACCO member register of the tenant (ADR 0062).',
     'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('43000000-0000-0000-0000-000000000002', 'member.capture', 'Capture members', 'member',
     'Capture, amend and submit a member application (ADR 0062 W2).',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('43000000-0000-0000-0000-000000000003', 'member.approve', 'Approve members', 'member',
     'Approve, return or reject a member application another person submitted (ADR 0062 W1).',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'member.view'
WHERE mutation.permission_code IN ('member.capture', 'member.approve')
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23): all three codes.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code IN ('member.view', 'member.capture', 'member.approve')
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
  AND p.permission_code IN ('member.view', 'member.capture', 'member.approve')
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
    WHERE module_code = 'member' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND ((id = '43000000-0000-0000-0000-000000000001' AND permission_code = 'member.view'
            AND kind = 'VIEW' AND risk_level = 'LOW')
        OR (id = '43000000-0000-0000-0000-000000000002' AND permission_code = 'member.capture'
            AND kind = 'MUTATION' AND risk_level = 'MEDIUM')
        OR (id = '43000000-0000-0000-0000-000000000003' AND permission_code = 'member.approve'
            AND kind = 'MUTATION' AND risk_level = 'HIGH'));
    IF seeded <> 3 THEN
        RAISE EXCEPTION 'V76 post-condition failed: the three member permissions are not seeded '
            'as planned (found %)', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE v.permission_code = 'member.view'
      AND m.permission_code IN ('member.capture', 'member.approve');
    IF paired <> 2 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.module_code = 'member') <> 2 THEN
        RAISE EXCEPTION 'V76 post-condition failed: expected exactly two view requirements for '
            'the member mutations, found %', paired;
    END IF;

    SELECT COUNT(*) INTO held FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.module_code = 'member' AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    IF held <> 3 THEN
        RAISE EXCEPTION 'V76 post-condition failed: PLATFORM_SUPER_ADMIN holds % of 3 member '
            'codes', held;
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
           WHERE rp.role_id = r.id AND p.module_code = 'member') <> 3;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V76 post-condition failed: % tenant administrator role(s) lack a member '
            'code', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.module_code = 'member'
      AND r.id <> '50000000-0000-0000-0000-000000000001'
      AND r.system_role
      AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222')));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V76 post-condition failed: % grant(s) of a member code sit outside the '
            'administrator roles', widened;
    END IF;
END $$;
