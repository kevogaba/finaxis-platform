-- Issue #547 (E2.18, part 547a, epic #530): suspension, exit and death.
-- Design authority: docs/database/member-erd.md ("member_status_request", "member_exit") and
-- ADR 0062 ("As built (#547a)"). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS (all of #547; the exit table is written by the later parts).
--   1. member_status_request: a suspension, its lifting or a reactivation, proposed by one person
--      and decided by a second (while the tenant's switch is on). A member has at most one PENDING request.
--   2. member_exit: one exit of a member (voluntary, deceased or expelled). Its evidence is
--      required to COMPLETE, not to request. A member has at most one REQUESTED exit. Whether a
--      voluntary exit needs the signed request is a tenant setting, so no CHECK asks for it.
--   3. The default templates of member.deceased.nominee (en, sw; SMS and email).
--   4. The permission section: member_status.change (id 020) and member_status.approve (021) of
--      the 43000000-... block, to the administrator roles (V23). member_exit.approve is seeded by
--      #547c, in its own migration, with its audit call site.
--
-- SECOND PERSON. Each decision here has its own tenant switch (ADR 0065), so no CHECK compares
-- the decider with the requester: the service does.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT, INSERT and a
-- column-level UPDATE of the decision, evidence and erasable columns. No DELETE. Whose record it
-- is, what was asked, its dates and who asked are never rewritten.
--
-- RE-RUNS. Parts 1 to 3 are not re-runnable. Part 4 is idempotent (ON CONFLICT DO NOTHING) and
-- its test re-runs it alone (MemberStatusPermissionMigrationTests).
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent).

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V93: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.member_status_request') IS NOT NULL
        OR pg_catalog.to_regclass('public.member_exit') IS NOT NULL
    THEN
        RAISE EXCEPTION 'V93: a table of this migration already exists';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id IN ('43000000-0000-0000-0000-000000000020',
           '43000000-0000-0000-0000-000000000021')
           OR permission_code IN ('member_status.change', 'member_status.approve')
    ) THEN
        RAISE EXCEPTION 'V93: a permission code or id of this migration is already taken';
    END IF;
END $$;

CREATE TABLE public.member_status_request (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    member_id UUID NOT NULL,
    kind TEXT NOT NULL,
    reason TEXT NOT NULL,
    status TEXT NOT NULL,
    requested_by UUID NOT NULL,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_member_status_request_guid UNIQUE (guid),
    CONSTRAINT uq_member_status_request_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_member_status_request_member
        FOREIGN KEY (organisation_id, member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT chk_member_status_request_kind
        CHECK (kind IN ('SUSPEND', 'LIFT', 'REACTIVATE')),
    CONSTRAINT chk_member_status_request_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN')),
    CONSTRAINT chk_member_status_request_reason CHECK (
        char_length(reason) BETWEEN 1 AND 500 AND reason ~ '[^[:space:]]'),
    CONSTRAINT chk_member_status_request_decision CHECK (
        (decided_by IS NULL) = (decided_at IS NULL)
        AND (decided_at IS NULL) = (status = 'PENDING')),
    CONSTRAINT chk_member_status_request_withdrawal CHECK (
        status <> 'WITHDRAWN' OR decided_by = requested_by),
    CONSTRAINT chk_member_status_request_decision_reason CHECK (
        (decision_reason IS NOT NULL) = (status = 'REJECTED')
        AND (decision_reason IS NULL OR (
            char_length(decision_reason) BETWEEN 1 AND 500
            AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_member_status_request_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_member_status_request_pending
    ON public.member_status_request (organisation_id, member_id)
    WHERE status = 'PENDING';
CREATE INDEX idx_member_status_request_pending
    ON public.member_status_request (organisation_id, created_at, id)
    WHERE status = 'PENDING';
CREATE INDEX idx_member_status_request_member
    ON public.member_status_request (organisation_id, member_id, id DESC);

COMMENT ON TABLE public.member_status_request IS
    'A suspension, its lifting or a reactivation, proposed by one person and decided by another '
    '(ADR 0062). No row is deleted.';
COMMENT ON COLUMN public.member_status_request.reason IS
    'Why it was asked. Free text: never logged or audited.';
COMMENT ON COLUMN public.member_status_request.decision_reason IS
    'Why it was rejected. Free text: never logged or audited.';

-- A death record and a signed request are the leaving member's own documents.
ALTER TABLE public.member_document
    ADD CONSTRAINT uq_member_document_member UNIQUE (organisation_id, id, member_id);

CREATE TABLE public.member_exit (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    member_id UUID NOT NULL,
    exit_kind TEXT NOT NULL,
    notice_given_on DATE NOT NULL,
    effective_on DATE NOT NULL,
    previous_status TEXT NOT NULL,
    death_record_document_id UUID,
    signed_form_document_id UUID,
    resolution_reference TEXT,
    status TEXT NOT NULL,
    clearance JSONB NOT NULL DEFAULT '[]'::jsonb,
    requested_by UUID NOT NULL,
    -- A withdrawal waiting for a second person, who is needed after the effective date.
    withdrawal_requested_by UUID,
    withdrawal_requested_at TIMESTAMPTZ,
    withdrawal_reason TEXT,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_member_exit_guid UNIQUE (guid),
    CONSTRAINT uq_member_exit_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_member_exit_member
        FOREIGN KEY (organisation_id, member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT fk_member_exit_death_record
        FOREIGN KEY (organisation_id, death_record_document_id, member_id)
        REFERENCES public.member_document (organisation_id, id, member_id),
    CONSTRAINT fk_member_exit_signed_form
        FOREIGN KEY (organisation_id, signed_form_document_id, member_id)
        REFERENCES public.member_document (organisation_id, id, member_id),
    CONSTRAINT chk_member_exit_kind
        CHECK (exit_kind IN ('VOLUNTARY', 'DECEASED', 'EXPELLED')),
    CONSTRAINT chk_member_exit_dates CHECK (effective_on >= notice_given_on),
    CONSTRAINT chk_member_exit_previous_status
        CHECK (previous_status IN ('ACTIVE', 'DORMANT', 'SUSPENDED')),
    CONSTRAINT chk_member_exit_status
        CHECK (status IN ('REQUESTED', 'WITHDRAWN', 'COMPLETED')),
    CONSTRAINT chk_member_exit_decision CHECK (
        (decided_by IS NULL) = (decided_at IS NULL)
        AND (decided_at IS NULL) = (status = 'REQUESTED')),
    CONSTRAINT chk_member_exit_completion CHECK (
        status <> 'COMPLETED' OR (
            (exit_kind <> 'DECEASED' OR death_record_document_id IS NOT NULL)
            AND (exit_kind <> 'EXPELLED' OR resolution_reference IS NOT NULL))),
    CONSTRAINT chk_member_exit_withdrawal CHECK (
        (withdrawal_requested_by IS NULL) = (withdrawal_requested_at IS NULL)),
    CONSTRAINT chk_member_exit_resolution CHECK (
        resolution_reference IS NULL OR (
            char_length(resolution_reference) BETWEEN 1 AND 100
            AND resolution_reference ~ '[^[:space:]]')),
    CONSTRAINT chk_member_exit_withdrawal_reason CHECK (
        withdrawal_reason IS NULL OR (
            char_length(withdrawal_reason) BETWEEN 1 AND 500
            AND withdrawal_reason ~ '[^[:space:]]')),
    CONSTRAINT chk_member_exit_clearance
        CHECK (pg_catalog.jsonb_typeof(clearance) = 'array'),
    CONSTRAINT chk_member_exit_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_member_exit_requested
    ON public.member_exit (organisation_id, member_id)
    WHERE status = 'REQUESTED';
CREATE INDEX idx_member_exit_requested
    ON public.member_exit (organisation_id, effective_on, id)
    WHERE status = 'REQUESTED';
CREATE INDEX idx_member_exit_member
    ON public.member_exit (organisation_id, member_id, id DESC);

COMMENT ON TABLE public.member_exit IS
    'A member''s exit: requested, then withdrawn or completed (ADR 0062 W5). No row is deleted.';
COMMENT ON COLUMN public.member_exit.clearance IS
    'Product codes and reason codes only, never an amount or text.';
COMMENT ON COLUMN public.member_exit.resolution_reference IS
    'The resolution that expelled the member. Never logged or audited.';
COMMENT ON COLUMN public.member_exit.withdrawal_reason IS
    'Why the exit was withdrawn. Free text: never logged or audited.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.member_status_request FROM %I', app_role);
    EXECUTE format(
        'GRANT SELECT, INSERT ON TABLE public.member_status_request TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (reason, status, decided_by, decided_at, decision_reason, updated_at, '
        'updated_by, row_version) ON TABLE public.member_status_request TO %I', app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.member_exit FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.member_exit TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (death_record_document_id, signed_form_document_id, resolution_reference, '
        'status, clearance, withdrawal_requested_by, withdrawal_requested_at, '
        'withdrawal_reason, decided_by, decided_at, updated_at, updated_by, row_version) '
        'ON TABLE public.member_exit TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    subject text;
    expected text;
    privilege text;
    updatable text;
BEGIN
    FOR subject, expected IN VALUES
        ('public.member_status_request',
         'decided_at,decided_by,decision_reason,reason,row_version,status,updated_at,updated_by'),
        ('public.member_exit',
         'clearance,death_record_document_id,decided_at,decided_by,resolution_reference,'
         'row_version,signed_form_document_id,status,updated_at,updated_by,withdrawal_reason,'
         'withdrawal_requested_at,withdrawal_requested_by')
    LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, subject, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, subject, 'INSERT')
        THEN
            RAISE EXCEPTION 'V93 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, subject;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, subject, privilege) THEN
                RAISE EXCEPTION 'V93 post-condition failed: % holds % on %',
                    app_role, privilege, subject;
            END IF;
        END LOOP;
        SELECT pg_catalog.string_agg(a.attname::text, ',' ORDER BY a.attname::text) INTO updatable
        FROM pg_catalog.pg_attribute a
        WHERE a.attrelid = subject::pg_catalog.regclass
          AND a.attnum > 0 AND NOT a.attisdropped
          AND pg_catalog.has_column_privilege(app_role, a.attrelid, a.attnum, 'UPDATE');
        IF updatable IS DISTINCT FROM expected THEN
            RAISE EXCEPTION 'V93 post-condition failed: % may update % of %',
                app_role, updatable, subject;
        END IF;
    END LOOP;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The default templates of member.deceased.nominee (V80's wording form). No amount, no share.
--
-- {member_name} is the member who died. The Kiswahili wording needs a fluent reader, as V80's
-- does.
-- ---------------------------------------------------------------------------------------------

INSERT INTO public.notification_template (
    event_code, channel, language, subject, body, active, created_at, updated_at
) VALUES
    ('member.deceased.nominee', 'SMS', 'en', NULL,
     '{society_name}: We are sorry for your loss. Our records name you in connection with the '
         'membership of {member_name}. Please contact our office.',
     TRUE, NOW(), NOW()),
    ('member.deceased.nominee', 'SMS', 'sw', NULL,
     '{society_name}: Pole kwa msiba. Kumbukumbu zetu zinakutaja kuhusiana na uanachama wa '
         '{member_name}. Tafadhali wasiliana na ofisi yetu.',
     TRUE, NOW(), NOW()),
    ('member.deceased.nominee', 'EMAIL', 'en', 'About the membership of {member_name}',
     'We are sorry for your loss. Our records at {society_name} name you in connection with the '
         'membership of {member_name}. Please contact our office.',
     TRUE, NOW(), NOW()),
    ('member.deceased.nominee', 'EMAIL', 'sw', 'Kuhusu uanachama wa {member_name}',
     'Pole kwa msiba. Kumbukumbu zetu katika {society_name} zinakutaja kuhusiana na uanachama '
         'wa {member_name}. Tafadhali wasiliana na ofisi yetu.',
     TRUE, NOW(), NOW());

-- ---------------------------------------------------------------------------------------------
-- Permission section
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('43000000-0000-0000-0000-000000000020', 'member_status.change',
     'Change member status', 'member',
     'Propose suspending, lifting or reactivating a member.',
     'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW()),
    ('43000000-0000-0000-0000-000000000021', 'member_status.approve',
     'Decide member status changes', 'member',
     'Approve or reject, as a second person, a member status change.',
     'HIGH', 'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'member.view'
WHERE mutation.permission_code IN (
        'member_status.change', 'member_status.approve')
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN, every seeded tenant administrator and the bootstrap local-admin (V23's
-- rule). No other seeded bundle receives a code.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT r.organisation_id, r.id, p.id, NOW(), NOW(), NOW()
FROM role r
CROSS JOIN permission p
WHERE p.permission_code IN (
        'member_status.change', 'member_status.approve')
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
    code text;
    risk text;
    missing BIGINT;
    widened BIGINT;
BEGIN
    FOR code, risk IN VALUES
        ('member_status.change', 'MEDIUM'),
        ('member_status.approve', 'HIGH')
    LOOP
        IF (SELECT COUNT(*) FROM public.permission
            WHERE permission_code = code AND module_code = 'member' AND kind = 'MUTATION'
              AND risk_level = risk AND grant_scope = 'TENANT' AND status = 'ACTIVE') <> 1 THEN
            RAISE EXCEPTION 'V93 post-condition failed: % is not seeded as planned', code;
        END IF;
        IF NOT EXISTS (
            SELECT 1 FROM public.permission_view_requirement v
            JOIN public.permission m ON m.id = v.permission_id
            JOIN public.permission r ON r.id = v.required_view_permission_id
            WHERE m.permission_code = code AND r.permission_code = 'member.view'
        ) THEN
            RAISE EXCEPTION 'V93 post-condition failed: % must require member.view', code;
        END IF;
        SELECT COUNT(*) INTO missing
        FROM public.role r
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
            RAISE EXCEPTION 'V93 post-condition failed: % administrator role(s) lack %',
                missing, code;
        END IF;
        SELECT COUNT(*) INTO widened
        FROM public.role_permission rp
        JOIN public.role r ON r.id = rp.role_id
        JOIN public.permission p ON p.id = rp.permission_id
        WHERE p.permission_code = code
          AND r.system_role
          AND r.id <> '50000000-0000-0000-0000-000000000001'
          AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
                   AND (r.role_code = 'TENANT_ADMIN'
                        OR (r.role_code = 'local-admin'
                            AND r.organisation_id = '22222222-2222-2222-2222-222222222222')));
        IF widened > 0 THEN
            RAISE EXCEPTION 'V93 post-condition failed: % grant(s) of % sit outside the '
                'administrator roles', widened, code;
        END IF;
    END LOOP;
END $$;
