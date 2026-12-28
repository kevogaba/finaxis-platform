-- Issue #599 (E5.14, epic #585): savings nobody touches, and what the law does with them.
-- Design authority: docs/database/deposits-erd.md ("Unclaimed money (#599)") and ADR 0068 (N10,
-- O7). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS.
--   1. unclaimed_asset_case: a savings account whose member has not been heard of for as long as
--      the regulatory pack says, from the notice to what became of the money. The rule of the pack
--      that opened it is copied onto it, so a later version changes no case.
--   2. The default messages of a dormant account and of money about to be given up, SMS and email,
--      in English and Kiswahili. They name no amount.
--   3. The next version of the two Tanzanian packs with the values of GN 496 of 2014, regulation 62
--      (the owner's decision O7 of 27-12-2026: built and turned on). See below.
--   4. The permission section (from the marker to the end): unclaimed_asset.manage and
--      unclaimed_asset.approve (ids 017 and 018 of the 46000000-... block), their view requirement
--      and their grants to the administrator roles (V23's rule).
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT, and a
-- column-level UPDATE of what an act sets. Nobody rewrites the account, the rule or the day the
-- money was presumed unclaimed. No DELETE.
--
-- THE TANZANIAN VERSION. In V100's way: over whatever approved version is open, its parameters
-- copied, a key it already states kept, the start worked out so that no tenant's past changes, and
-- the content digest computed here, after the same function reproduced the predecessor's. A pack
-- where it does not, or one with no open approved version, is left as it is with a WARNING, never a
-- failed upgrade (docs/operations/publish-deposit-keys.md). A pack that states all six keys is left
-- alone. No Kenyan pack is touched: a platform pair publishes theirs.
--
-- RE-RUNS. Part 1 is not re-runnable (the pre-condition refuses a second run). Part 4 is idempotent
-- (ON CONFLICT DO NOTHING) and its test re-runs it alone (UnclaimedAssetPermissionMigrationTests).
-- Pre- and post-conditions are asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout.

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = '${app-role}') THEN
        RAISE EXCEPTION 'V135: the application role ${app-role} does not exist; V42 creates it';
    END IF;
    IF pg_catalog.to_regclass('public.unclaimed_asset_case') IS NOT NULL THEN
        RAISE EXCEPTION 'V135: table unclaimed_asset_case already exists';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id IN ('46000000-0000-0000-0000-000000000017',
                     '46000000-0000-0000-0000-000000000018')
           OR permission_code LIKE 'unclaimed_asset.%'
    ) THEN
        RAISE EXCEPTION 'V135: 46000000-...-017 or -018 or an unclaimed_asset code is already '
            'taken';
    END IF;
    IF (SELECT COUNT(*) FROM public.permission
        WHERE permission_code = 'savings.view' AND kind = 'VIEW' AND status = 'ACTIVE') <> 1
    THEN
        RAISE EXCEPTION 'V135: expected the active view savings.view (V127)';
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 1. The cases
-- ---------------------------------------------------------------------------------------------

CREATE TABLE public.unclaimed_asset_case (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    deposit_account_id UUID NOT NULL,
    deposit_family TEXT NOT NULL,
    asset_class TEXT NOT NULL,
    presumed_on DATE NOT NULL,
    pack_version_id UUID NOT NULL,
    destination TEXT NOT NULL,
    notice_days INTEGER NOT NULL,
    needs_general_meeting BOOLEAN NOT NULL,
    member_told_on DATE,
    kin_told_on DATE,
    notice_ends_on DATE,
    status TEXT NOT NULL,
    meeting_document_id UUID,
    proposed_by UUID,
    proposed_at TIMESTAMPTZ,
    return_reason TEXT,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    self_approved BOOLEAN NOT NULL DEFAULT FALSE,
    amount NUMERIC(23, 6),
    movement_id UUID,
    restored_movement_id UUID,
    external_reference TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_unclaimed_asset_case_guid UNIQUE (guid),
    CONSTRAINT uq_unclaimed_asset_case_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_unclaimed_asset_case_movement UNIQUE (organisation_id, movement_id),
    CONSTRAINT uq_unclaimed_asset_case_restored UNIQUE (organisation_id, restored_movement_id),
    CONSTRAINT fk_unclaimed_asset_case_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_unclaimed_asset_case_account
        FOREIGN KEY (organisation_id, deposit_account_id, deposit_family)
        REFERENCES public.deposit_account (organisation_id, id, deposit_family),
    CONSTRAINT fk_unclaimed_asset_case_pack_version
        FOREIGN KEY (pack_version_id) REFERENCES public.regulatory_pack_version (id),
    CONSTRAINT fk_unclaimed_asset_case_meeting_document
        FOREIGN KEY (organisation_id, meeting_document_id)
        REFERENCES public.stored_object (organisation_id, id),
    CONSTRAINT fk_unclaimed_asset_case_movement
        FOREIGN KEY (organisation_id, deposit_account_id, movement_id)
        REFERENCES public.deposit_movement (organisation_id, deposit_account_id, id),
    CONSTRAINT fk_unclaimed_asset_case_restored
        FOREIGN KEY (organisation_id, deposit_account_id, restored_movement_id)
        REFERENCES public.deposit_movement (organisation_id, deposit_account_id, id),
    CONSTRAINT chk_unclaimed_asset_case_family CHECK (deposit_family = 'FOSA'),
    CONSTRAINT chk_unclaimed_asset_case_class
        CHECK (asset_class IN ('SAVINGS', 'MATURED_TERM', 'RENEWING_TERM')),
    CONSTRAINT chk_unclaimed_asset_case_destination
        CHECK (destination IN ('AUTHORITY', 'SOCIETY_RESERVE')),
    CONSTRAINT chk_unclaimed_asset_case_notice_days CHECK (notice_days BETWEEN 1 AND 3650),
    CONSTRAINT chk_unclaimed_asset_case_status
        CHECK (status IN ('OPEN', 'NOTIFIED', 'PENDING', 'REMITTED', 'RESERVED', 'RETURNED',
            'RESTORED', 'RECLAIMED')),
    -- The notice counts from the last day the member or their next of kin was told.
    CONSTRAINT chk_unclaimed_asset_case_notice
        CHECK ((notice_ends_on IS NULL) = (num_nonnulls(member_told_on, kin_told_on) = 0)
            AND notice_ends_on >= GREATEST(member_told_on, kin_told_on)
            AND CASE WHEN status = 'OPEN' THEN notice_ends_on IS NULL
                WHEN status = 'RETURNED' THEN TRUE
                ELSE notice_ends_on IS NOT NULL END),
    CONSTRAINT chk_unclaimed_asset_case_proposal
        CHECK ((proposed_by IS NULL) = (proposed_at IS NULL)
            AND (proposed_by IS NULL) = (status IN ('OPEN', 'NOTIFIED', 'RETURNED'))
            AND (proposed_by IS NULL OR NOT needs_general_meeting
                OR meeting_document_id IS NOT NULL)),
    CONSTRAINT chk_unclaimed_asset_case_decision
        CHECK ((decided_by IS NULL) = (decided_at IS NULL)
            AND (decided_by IS NOT NULL)
                = (status IN ('REMITTED', 'RESERVED', 'RESTORED', 'RECLAIMED'))),
    -- A tenant may let the person who proposed it approve (ADR 0066); the row then has to say so.
    CONSTRAINT chk_unclaimed_asset_case_self_approved
        CHECK (self_approved = (decided_by IS NOT NULL AND decided_by = proposed_by)),
    CONSTRAINT chk_unclaimed_asset_case_return_reason
        CHECK (return_reason IS NULL OR (char_length(return_reason) BETWEEN 1 AND 500
            AND return_reason ~ '[^[:space:]]')),
    CONSTRAINT chk_unclaimed_asset_case_paid
        CHECK ((amount IS NULL) = (movement_id IS NULL)
            AND amount > 0
            AND (movement_id IS NOT NULL) = (decided_by IS NOT NULL)
            AND CASE WHEN status IN ('REMITTED', 'RECLAIMED') THEN destination = 'AUTHORITY'
                WHEN status IN ('RESERVED', 'RESTORED') THEN destination = 'SOCIETY_RESERVE'
                ELSE TRUE END),
    CONSTRAINT chk_unclaimed_asset_case_restored
        CHECK ((restored_movement_id IS NOT NULL) = (status = 'RESTORED')),
    CONSTRAINT chk_unclaimed_asset_case_external_reference
        CHECK ((external_reference IS NOT NULL) = (status = 'RECLAIMED')
            AND (external_reference IS NULL
                OR (char_length(external_reference) BETWEEN 1 AND 200
                    AND external_reference ~ '[^[:space:]]'))),
    CONSTRAINT chk_unclaimed_asset_case_row_version CHECK (row_version >= 0)
);

-- One case of an account at a time; one that ended does not stop another.
CREATE UNIQUE INDEX uq_unclaimed_asset_case_open
    ON public.unclaimed_asset_case (organisation_id, deposit_account_id)
    WHERE status IN ('OPEN', 'NOTIFIED', 'PENDING');
CREATE INDEX idx_unclaimed_asset_case_account
    ON public.unclaimed_asset_case (organisation_id, deposit_account_id, id DESC);
CREATE INDEX idx_unclaimed_asset_case_status
    ON public.unclaimed_asset_case (organisation_id, status, id DESC);

COMMENT ON TABLE public.unclaimed_asset_case IS
    'A savings account whose member has not been heard of for as long as the law allows, and what '
    'became of its money (ADR 0068 N10).';
COMMENT ON COLUMN public.unclaimed_asset_case.pack_version_id IS
    'The regulatory pack version whose rule opened it; destination, notice_days and '
    'needs_general_meeting are copied from it.';
COMMENT ON COLUMN public.unclaimed_asset_case.return_reason IS
    'Why the last proposal was sent back. Typed text.';
COMMENT ON COLUMN public.unclaimed_asset_case.external_reference IS
    'The authority''s own reference of the member''s claim there.';

-- One list drives the grants and their proof: the columns the application may update.
CREATE TEMPORARY TABLE v135_updatable ON COMMIT DROP AS
SELECT 'unclaimed_asset_case' AS name,
    ARRAY['amount', 'decided_at', 'decided_by', 'external_reference', 'kin_told_on',
    'meeting_document_id', 'member_told_on', 'movement_id', 'notice_ends_on', 'proposed_at',
    'proposed_by', 'restored_movement_id', 'return_reason', 'row_version', 'self_approved',
    'status', 'updated_at', 'updated_by'] AS columns;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    granted record;
    privilege text;
    updatable text[];
BEGIN
    FOR granted IN SELECT * FROM v135_updatable LOOP
        EXECUTE format('REVOKE ALL ON TABLE public.%I FROM %I', granted.name, app_role);
        EXECUTE format('GRANT SELECT, INSERT ON TABLE public.%I TO %I', granted.name, app_role);
        IF cardinality(granted.columns) > 0 THEN
            EXECUTE format('GRANT UPDATE (%s) ON TABLE public.%I TO %I',
                array_to_string(granted.columns, ', '), granted.name, app_role);
        END IF;

        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, 'INSERT')
        THEN
            RAISE EXCEPTION 'V135 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, granted.name;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, privilege) THEN
                RAISE EXCEPTION 'V135 post-condition failed: % holds table-level % on %',
                    app_role, privilege, granted.name;
            END IF;
        END LOOP;
        SELECT COALESCE(pg_catalog.array_agg(
            c.column_name::text ORDER BY c.column_name::text COLLATE "C"), ARRAY[]::text[])
        INTO updatable
        FROM information_schema.columns c
        WHERE c.table_schema = 'public' AND c.table_name = granted.name
          AND pg_catalog.has_column_privilege(app_role, 'public.' || granted.name,
              c.column_name, 'UPDATE');
        IF updatable IS DISTINCT FROM granted.columns THEN
            RAISE EXCEPTION 'V135 post-condition failed: % may update % on %',
                app_role, updatable, granted.name;
        END IF;
    END LOOP;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 2. The messages
-- ---------------------------------------------------------------------------------------------

WITH wording (event_code, language, greeting, subject, sentence) AS (
    VALUES
        ('member.savings.dormant', 'en', 'Dear', 'Your savings account is dormant',
         'You have not used one of your savings accounts for a long time, so it is now dormant. '
             'Your money is safe. Please visit our office to use the account again. Member '
             'number: {member_number}.'),
        ('member.savings.unclaimed', 'en', 'Dear', 'Please claim your savings',
         'We have not heard from you for a long time about one of your savings accounts. Please '
             'contact our office soon, or the law may require us to close the account and '
             'transfer the money. Member number: {member_number}.'),
        -- The Kiswahili wording needs a fluent reader, as V80's does.
        ('member.savings.dormant', 'sw', 'Ndugu', 'Akaunti yako ya akiba imelala',
         'Hujatumia moja ya akaunti zako za akiba kwa muda mrefu, hivyo sasa imelala. Fedha yako '
             'iko salama. Tafadhali fika ofisini kwetu ili uitumie tena. Namba ya uanachama: '
             '{member_number}.'),
        ('member.savings.unclaimed', 'sw', 'Ndugu', 'Tafadhali dai akiba yako',
         'Hatujasikia kutoka kwako kwa muda mrefu kuhusu moja ya akaunti zako za akiba. Tafadhali '
             'wasiliana na ofisi yetu mapema, la sivyo sheria inaweza kututaka tufunge akaunti '
             'na kuhamisha fedha. Namba ya uanachama: {member_number}.')
)
INSERT INTO public.notification_template (
    event_code, channel, language, subject, body, active, created_at, updated_at
)
SELECT event_code, 'SMS', language, CAST(NULL AS TEXT),
       '{society_name}: ' || greeting || ' {member_name}. ' || sentence, TRUE, NOW(), NOW()
FROM wording
UNION ALL
SELECT event_code, 'EMAIL', language, subject,
       greeting || ' {member_name},' || E'\n\n' || sentence || E'\n\n' || '{society_name}',
       TRUE, NOW(), NOW()
FROM wording;

DO $$
BEGIN
    IF (
        SELECT COUNT(*)
        FROM public.notification_template
        WHERE organisation_id IS NULL AND active
          AND event_code IN ('member.savings.dormant', 'member.savings.unclaimed')
    ) <> 8 THEN
        RAISE EXCEPTION 'V135 post-condition failed: expected 8 default templates';
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 3. The Tanzanian packs' next version (O7)
-- ---------------------------------------------------------------------------------------------

-- No business date moves and no tenant is bound between reading the dates and committing the start.
LOCK TABLE public.business_date, public.organisation_regulatory_binding IN SHARE MODE;

-- CanonicalJson.write in SQL: object keys sorted by code unit, no spaces, array order kept.
CREATE FUNCTION pg_temp.v135_canonical(p_value JSONB) RETURNS TEXT
LANGUAGE plpgsql IMMUTABLE AS $$
BEGIN
    CASE pg_catalog.jsonb_typeof(p_value)
        WHEN 'object' THEN
            RETURN '{' || COALESCE((
                SELECT pg_catalog.string_agg(
                    pg_catalog.to_jsonb(e.key)::text || ':' || pg_temp.v135_canonical(e.value),
                    ',' ORDER BY e.key COLLATE "C")
                FROM pg_catalog.jsonb_each(p_value) AS e), '') || '}';
        WHEN 'array' THEN
            RETURN '[' || COALESCE((
                SELECT pg_catalog.string_agg(pg_temp.v135_canonical(e.item), ',' ORDER BY e.place)
                FROM pg_catalog.jsonb_array_elements(p_value)
                    WITH ORDINALITY AS e (item, place)), '') || ']';
        ELSE
            RETURN p_value::text;
    END CASE;
END $$;

-- PackVersionDigest.of over the version's stored rows.
CREATE FUNCTION pg_temp.v135_digest(p_version UUID) RETURNS TEXT
LANGUAGE sql STABLE AS $$
    SELECT pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(
        pg_temp.v135_canonical(pg_catalog.jsonb_build_object(
            'effective_from', pg_catalog.to_char(v.effective_from, 'YYYY-MM-DD'),
            'pack_code', p.pack_code,
            'version_number', v.version_number,
            'parameters', (
                SELECT pg_catalog.jsonb_agg(
                    pg_catalog.jsonb_build_object('key', r.parameter_key, 'value', r.value,
                        'value_type', r.value_type, 'source_citation', r.source_citation)
                    ORDER BY r.parameter_key COLLATE "C")
                FROM public.regulatory_parameter r
                WHERE r.pack_version_id = v.id
                  AND r.parameter_revision = v.parameter_revision))),
        'UTF8')), 'hex')
    FROM public.regulatory_pack_version v
    JOIN public.regulatory_pack p ON p.id = v.pack_id
    WHERE v.id = p_version
$$;

DO $$
DECLARE
    v_platform CONSTANT UUID := '00000000-0000-0000-0000-000000000000';
    v_author CONSTANT UUID := '00000000-0000-0000-0511-000000000001';
    v_approver CONSTANT UUID := '00000000-0000-0000-0511-000000000002';
    v_source CONSTANT TEXT := 'GN 496 of 2014, reg 62';
    v_summary CONSTANT TEXT :=
        'Seeded by V135 (ADR 0068 N10, O7): the version before it, plus when savings are dormant '
        'and unclaimed and what becomes of them. Turned on by the owner on 27-12-2026; whether GN '
        '496 of 2014 still applies is to be confirmed before go-live.';
    v_seed RECORD;
    v_old RECORD;
    v_from DATE;
    v_number INTEGER;
    v_new UUID;
    v_digest TEXT;
    v_parameters INTEGER;
BEGIN
    IF EXISTS (SELECT 1 FROM public.user_account WHERE id IN (v_author, v_approver)) THEN
        RAISE EXCEPTION 'V135: a seeding sentinel is a user account; sentinels are never users';
    END IF;

    FOR v_seed IN
        SELECT s.pack_code
        FROM (VALUES ('TZ-TCDC-TIER3A'), ('TZ-TCDC-TIER3B')) AS s (pack_code)
    LOOP
        SELECT v.id, v.pack_id, v.effective_from, v.content_digest, v.parameter_revision
          INTO v_old
        FROM public.regulatory_pack p
        JOIN public.regulatory_pack_version v ON v.pack_id = p.id
        WHERE p.pack_code = v_seed.pack_code
          AND p.status = 'ACTIVE'
          AND v.status = 'APPROVED'
          AND v.effective_to IS NULL
        FOR UPDATE OF p, v;
        IF v_old.id IS NULL OR pg_temp.v135_digest(v_old.id) <> v_old.content_digest THEN
            RAISE WARNING 'V135 left % as it is: it has no open approved version whose content '
                'digest can be reproduced. Propose the values on the platform pack routes instead; '
                'see docs/operations/publish-deposit-keys.md.', v_seed.pack_code;
            CONTINUE;
        END IF;

        CONTINUE WHEN (
            SELECT pg_catalog.count(*) = 6
            FROM public.regulatory_parameter r
            WHERE r.pack_version_id = v_old.id
              AND r.parameter_revision = v_old.parameter_revision
              AND r.parameter_key IN ('savings_dormancy_months', 'unclaimed_after_months',
                  'unclaimed_after_months_renewing_term', 'unclaimed_destination',
                  'unclaimed_needs_general_meeting', 'unclaimed_notice_days'));

        -- The tenants are JooqMarketBusinessDates'.
        SELECT GREATEST(
            DATE '2027-01-02',
            v_old.effective_from + 1,
            (pg_catalog.now() AT TIME ZONE 'UTC')::date + 1,
            pg_catalog.max(b.current_business_date) + 1)
          INTO v_from
        FROM public.business_date b
        JOIN public.organisation_regulatory_binding o ON o.organisation_id = b.organisation_id
        WHERE o.pack_id = v_old.pack_id
          AND o.status IN ('ACTIVE', 'ENDED');
        SELECT pg_catalog.max(v.version_number) + 1 INTO v_number
        FROM public.regulatory_pack_version v
        WHERE v.pack_id = v_old.pack_id;

        -- The predecessor is closed first, so the exclusion constraint never sees an overlap.
        UPDATE public.regulatory_pack_version
           SET status = 'SUPERSEDED',
               effective_to = v_from - 1,
               updated_at = pg_catalog.now(),
               updated_by = v_approver,
               row_version = row_version + 1
         WHERE id = v_old.id;

        INSERT INTO public.regulatory_pack_version (
            pack_id, version_number, status, effective_from, effective_to, change_summary,
            parameter_revision, content_digest, proposed_by, submitted_by, submitted_at,
            approved_by, approved_at, created_at, created_by, updated_at, updated_by
        ) VALUES (
            v_old.pack_id, v_number, 'APPROVED', v_from, NULL, v_summary,
            1, v_old.content_digest, v_author, v_author, pg_catalog.now(),
            v_approver, pg_catalog.now(), pg_catalog.now(), v_author, pg_catalog.now(), v_approver
        )
        RETURNING id INTO v_new;

        INSERT INTO public.regulatory_parameter (
            pack_version_id, parameter_revision, parameter_key, value_type, value,
            source_citation, created_at, created_by
        )
        SELECT v_new, 1, COALESCE(r.parameter_key, a.key), COALESCE(r.value_type, a.type),
               COALESCE(r.value, a.value), COALESCE(r.source_citation, v_source || a.place),
               pg_catalog.now(), v_author
        FROM (
            SELECT * FROM public.regulatory_parameter o
            WHERE o.pack_version_id = v_old.id
              AND o.parameter_revision = v_old.parameter_revision
        ) AS r
        FULL JOIN (VALUES
            ('savings_dormancy_months', 'INTEGER', '12'::jsonb, '(1)'),
            ('unclaimed_after_months', 'INTEGER', '60'::jsonb, '(2)'),
            ('unclaimed_after_months_renewing_term', 'INTEGER', '60'::jsonb, '(2)'),
            ('unclaimed_destination', 'ENUM', '"SOCIETY_RESERVE"'::jsonb, '(3)'),
            ('unclaimed_needs_general_meeting', 'BOOLEAN', 'true'::jsonb, '(5)'),
            ('unclaimed_notice_days', 'INTEGER', '90'::jsonb, '(3)')
        ) AS a (key, type, value, place) ON a.key = r.parameter_key;
        GET DIAGNOSTICS v_parameters = ROW_COUNT;

        v_digest := pg_temp.v135_digest(v_new);
        UPDATE public.regulatory_pack_version SET content_digest = v_digest WHERE id = v_new;

        -- PROPOSE, SUBMIT, the predecessor's SUPERSEDE, then APPROVE, each with its own time so
        -- that the rows sort as they were written.
        INSERT INTO public.regulatory_pack_version_transition_log (
            entity_id, transition_name, status_from, status_to, created_at, created_by,
            updated_at, updated_by, metadata_jsonb
        )
        SELECT l.entity_id, l.transition_name, l.status_from, l.status_to,
               pg_catalog.clock_timestamp(), l.actor, pg_catalog.clock_timestamp(), l.actor,
               l.metadata
        FROM (VALUES
            (1, v_new, 'PROPOSE', 'DRAFT', 'DRAFT', v_author,
             pg_catalog.jsonb_build_object('versionNumber', v_number, 'parameterRevision', 1,
                 'parameterCount', v_parameters)),
            (2, v_new, 'SUBMIT', 'DRAFT', 'PENDING_APPROVAL', v_author,
             pg_catalog.jsonb_build_object('contentDigest', v_digest, 'parameterRevision', 1)),
            (3, v_old.id, 'SUPERSEDE', 'APPROVED', 'SUPERSEDED', v_approver,
             pg_catalog.jsonb_build_object('supersededBy', v_new::text)),
            (4, v_new, 'APPROVE', 'PENDING_APPROVAL', 'APPROVED', v_approver,
             pg_catalog.jsonb_build_object('contentDigest', v_digest, 'parameterRevision', 1,
                 'supersededVersionId', v_old.id::text))
        ) AS l (step, entity_id, transition_name, status_from, status_to, actor, metadata)
        ORDER BY l.step;

        INSERT INTO public.configuration_change (
            organisation_id, actor_type, approved_by, module, entity_type, entity_id,
            table_affected, column_affected, change_kind, old_value, new_value, value_masked,
            occurred_at, created_at
        )
        SELECT v_platform, 'MIGRATION', v_approver, 'regulatory', 'REGULATORY_PACK_VERSION',
               c.entity_id, c.table_affected, c.column_affected, c.change_kind, c.old_value,
               c.new_value, FALSE, pg_catalog.now(), pg_catalog.now()
        FROM (
            SELECT v_old.id AS entity_id, 'regulatory_pack_version' AS table_affected,
                   'status' AS column_affected, 'MODIFY' AS change_kind,
                   '"APPROVED"'::jsonb AS old_value, '"SUPERSEDED"'::jsonb AS new_value
            UNION ALL
            SELECT v_old.id, 'regulatory_pack_version', 'effective_to', 'MODIFY', 'null'::jsonb,
                   pg_catalog.to_jsonb(pg_catalog.to_char(v_from - 1, 'DD-MM-YYYY'))
            UNION ALL
            SELECT v_new, 'regulatory_pack_version', a.column_name, 'ADD', NULL, a.new_value
            FROM (VALUES
                ('pack_id', pg_catalog.to_jsonb(v_old.pack_id::text)),
                ('version_number', pg_catalog.to_jsonb(v_number)),
                ('effective_from', pg_catalog.to_jsonb(pg_catalog.to_char(v_from, 'DD-MM-YYYY'))),
                ('change_summary', pg_catalog.to_jsonb(v_summary)),
                ('status', '"APPROVED"'::jsonb),
                ('parameter_revision', '1'::jsonb)
            ) AS a (column_name, new_value)
            UNION ALL
            SELECT v_new, 'regulatory_parameter', r.parameter_key, 'ADD', NULL,
                   pg_catalog.jsonb_build_object('value_type', r.value_type, 'value', r.value,
                       'source_citation', r.source_citation)
            FROM public.regulatory_parameter r
            WHERE r.pack_version_id = v_new
        ) AS c;
    END LOOP;
END $$;

DROP FUNCTION pg_temp.v135_digest(UUID);
DROP FUNCTION pg_temp.v135_canonical(JSONB);

-- ---------------------------------------------------------------------------------------------
-- 4. The permissions (ADR 0068, block 46000000-..., module deposits)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('46000000-0000-0000-0000-000000000017', 'unclaimed_asset.manage', 'Manage unclaimed savings',
     'deposits', 'Record the notice of unclaimed savings, propose what the law does with them, and '
     'record a claim at the authority (ADR 0068 N10).', 'MEDIUM', 'ACTIVE', 'MUTATION', 'TENANT',
     NOW(), NOW()),
    ('46000000-0000-0000-0000-000000000018', 'unclaimed_asset.approve',
     'Approve the end of unclaimed savings', 'deposits', 'Approve or send back a proposal to pay '
     'unclaimed savings to the authority or move them to the reserve (ADR 0068 N10).', 'HIGH',
     'ACTIVE', 'MUTATION', 'TENANT', NOW(), NOW())
ON CONFLICT DO NOTHING;

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'savings.view'
WHERE mutation.permission_code LIKE 'unclaimed_asset.%'
ON CONFLICT DO NOTHING;

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23): the new codes.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code LIKE 'unclaimed_asset.%'
ON CONFLICT DO NOTHING;

-- Every seeded tenant administrator and the bootstrap local-admin hold them (V23's rule). No
-- other seeded bundle does.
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
  AND p.permission_code LIKE 'unclaimed_asset.%'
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
    WHERE module_code = 'deposits' AND grant_scope = 'TENANT' AND status = 'ACTIVE'
      AND kind = 'MUTATION'
      AND (id, permission_code, risk_level) IN (
          ('46000000-0000-0000-0000-000000000017', 'unclaimed_asset.manage', 'MEDIUM'),
          ('46000000-0000-0000-0000-000000000018', 'unclaimed_asset.approve', 'HIGH'));
    IF seeded <> 2 THEN
        RAISE EXCEPTION 'V135 post-condition failed: the unclaimed_asset codes are not seeded '
            'as planned';
    END IF;

    SELECT COUNT(*) INTO paired
    FROM public.permission_view_requirement r
    JOIN public.permission m ON m.id = r.permission_id
    JOIN public.permission v ON v.id = r.required_view_permission_id
    WHERE v.permission_code = 'savings.view'
      AND m.permission_code LIKE 'unclaimed_asset.%';
    IF paired <> 2 OR (SELECT COUNT(*) FROM public.permission_view_requirement r
                       JOIN public.permission m ON m.id = r.permission_id
                       WHERE m.permission_code LIKE 'unclaimed_asset.%') <> 2 THEN
        RAISE EXCEPTION 'V135 post-condition failed: expected one view requirement of each '
            'unclaimed_asset code, found %', paired;
    END IF;

    SELECT COUNT(*) INTO held FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code LIKE 'unclaimed_asset.%'
      AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    IF held <> 2 THEN
        RAISE EXCEPTION 'V135 post-condition failed: PLATFORM_SUPER_ADMIN lacks '
            'the unclaimed_asset codes';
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
             AND p.permission_code LIKE 'unclaimed_asset.%') <> 2;
    IF missing > 0 THEN
        RAISE EXCEPTION 'V135 post-condition failed: % tenant administrator role(s) lack '
            'the unclaimed_asset codes', missing;
    END IF;

    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code LIKE 'unclaimed_asset.%'
      AND r.id <> '50000000-0000-0000-0000-000000000001'
      AND r.system_role
      AND NOT (r.organisation_id <> '00000000-0000-0000-0000-000000000000'
               AND (r.role_code = 'TENANT_ADMIN'
                    OR (r.role_code = 'local-admin'
                        AND r.organisation_id = '22222222-2222-2222-2222-222222222222')));
    IF widened > 0 THEN
        RAISE EXCEPTION 'V135 post-condition failed: % grant(s) of the unclaimed_asset codes sit '
            'outside the administrator roles', widened;
    END IF;
END $$;
