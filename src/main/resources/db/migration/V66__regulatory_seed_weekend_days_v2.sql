-- Readiness follow-up 3 (E0 readiness report, ADR 0060 Q16): the weekend of the four seeded packs.
-- Design authority: docs/adr/0060-regulatory-packs-and-market-policy.md (Q1 immutability and
-- Q2 no retroactive change, Q4, Q15, Q16) and docs/database/regulatory-erd.md. Every literal below
-- is generated from RegulatoryPackSeedV2 (src/test/kotlin, package
-- com.finaxis.platform.regulatory.seed), the one reviewable source; its definition tests pin the
-- digests to PackVersionDigest and the values to the catalogue. If this file and the ERD disagree,
-- the ERD wins and this file is corrected forward.
--
-- WHAT IT ADDS, for each of TZ-TCDC-TIER3A, TZ-TCDC-TIER3B, KE-SASRA-DT and KE-SASRA-NWDT:
--   * regulatory_pack_version: version 2, APPROVED, parameter_revision 1, effective from 2027-01-01
--     with no end, and content_digest: the SHA-256 that PackVersionDigest gives over version 2's
--     parameters. Version 1 is superseded: its status becomes SUPERSEDED and its effective_to
--     becomes 2026-12-31 (the day before), and its row_version becomes 1. The ex_regulatory_pack_
--     version_no_overlap exclusion holds because the two windows do not meet.
--   * regulatory_parameter: version 2's parameter_revision 1 holds every parameter of version 1's
--     revision 1, copied unchanged, and one more: weekend_days, ENUM, ["SATURDAY","SUNDAY"], cited
--     ADR 0060 Q16 (an owner policy choice, not a legal source). Version 1's rows are not touched.
--   * regulatory_pack_version_transition_log: version 2's PROPOSE, SUBMIT and APPROVE, and version
--     1's SUPERSEDE (ADR 0060 Q1, #509). The APPROVE row's metadata carries the digest and the
--     parameter_revision and the superseded version's id; the SUPERSEDE row names its successor.
--   * configuration_change: the rows the approval records (ADR 0060 W4, Q4), under the PLATFORM
--     organisation: version 2's own columns and one row per parameter as ADD, and version 1's
--     status and effective_to as MODIFY, the supersession.
--
-- WHY A NEW VERSION AND NOT AN EDIT. An approved version is immutable (ADR 0060 Q1): its content
-- is digested and a change is detected. A pack that lacks a weekend therefore takes a new version.
--
-- EFFECTIVE FROM. 2027-01-01 for version 2, the first day of a calendar year (the same rationale as
-- V64's 2026-01-01). It is fixed in the migration because the date is part of the digest, and a
-- forward-only migration cannot keep a date in the future. ADR 0060 Q2's purpose is kept by the
-- skip below: the migration writes nothing if a tenant bound to a pack has reached 2027-01-01,
-- since that would rewrite its past. The UTC-date part of Q2 is not applied (ADR 0060 Q16 records
-- the departure), as V64 seeded its 2026-01-01 date in the past.
--
-- FAIL-SAFE, ALL-OR-NOTHING (ADR 0060 Q16, readiness follow-up 3 review F1). Business dates track
-- the real date, so after 2027-01-01 a bound tenant is common, and a migration that refused would
-- fail Flyway at startup in every such environment. Two states are therefore SKIPS, not refusals:
--   (a) a seeded pack already holds a version other than exactly version 1 (for example a proposed
--       or approved version 2), so there is nothing to seed over;
--   (b) a tenant bound to a seeded pack has a business date on or after 2027-01-01.
-- The skip is decided for all four packs before any write. If ANY pack meets (a) or (b), the
-- migration raises a WARNING naming each pack and its reason with the remedy, sets the transaction-
-- local setting finaxis.v66_skip, and every later block returns at once: nothing is written, and
-- the calendar keeps its Saturday-Sunday stand-in until weekend_days is proposed through the
-- platform pack routes with a future effective date (docs/operations/regulatory-weekend-seed.md).
-- A DAMAGED seed (a pack missing, version 1 not APPROVED or not as V64 left it, a weekend already
-- present on version 1, a non-matching digest) still raises, because it is not a state a deploy
-- can wait out.
--
-- THE TWO SENTINELS (ADR 0060 Q1), as V64: 00000000-0000-0000-0511-000000000001 is the author
-- (proposed_by, submitted_by, created_by) and 00000000-0000-0000-0511-000000000002 the approver
-- (approved_by, updated_by, the APPROVE and SUPERSEDE rows' author). Neither is a person, a user
-- account, SystemActor.ID or the nil UUID, and the preconditions assert it.
--
-- No table, column, constraint, grant, permission or trigger, and no audit_event row (ADR 0060 D9:
-- the transition log and the change rows are the record). Data only. One transaction under a 5 s
-- lock timeout. Not idempotent: a re-run, or any database where a version 2 already exists, is a
-- skip (state (a)) and writes nothing. Pre- and post-conditions are asserted in-file, and are
-- skipped with the writes when the migration skips.

SET LOCAL lock_timeout = '5s';

-- ---------------------------------------------------------------------------------------------
-- Preconditions: a DAMAGED seed and a sentinel that is a user or SystemActor stop here (RAISE
-- EXCEPTION); a version 2 already present, or a bound tenant that has reached 2027-01-01, is a
-- skip (RAISE WARNING, finaxis.v66_skip). A message names a table, a pack code or a sentinel,
-- never a value.
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    v_author CONSTANT UUID := '00000000-0000-0000-0511-000000000001';
    v_approver CONSTANT UUID := '00000000-0000-0000-0511-000000000002';
    v_code TEXT;
    v_digest TEXT;
    v_bound DATE;
    v_count BIGINT;
    v_reasons TEXT := '';
BEGIN
    IF pg_catalog.to_regclass('public.regulatory_pack') IS NULL
        OR pg_catalog.to_regclass('public.regulatory_pack_version') IS NULL
        OR pg_catalog.to_regclass('public.regulatory_parameter') IS NULL
        OR pg_catalog.to_regclass('public.regulatory_pack_version_transition_log') IS NULL
        OR pg_catalog.to_regclass('public.configuration_change') IS NULL
        OR pg_catalog.to_regclass('public.organisation_regulatory_binding') IS NULL
        OR pg_catalog.to_regclass('public.business_date') IS NULL
    THEN
        RAISE EXCEPTION 'V66: a regulatory table, configuration_change or business_date is '
            'missing; V59, V60, V65 and V3 create them';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.organisation WHERE id = '00000000-0000-0000-0000-000000000000'
    ) THEN
        RAISE EXCEPTION 'V66: the PLATFORM organisation is missing; the change rows record '
            'under it (ADR 0060 Q4)';
    END IF;
    IF v_author = v_approver THEN
        RAISE EXCEPTION 'V66: the author and approver sentinels are the same id';
    END IF;
    IF v_author IN ('00000000-0000-0000-0000-000000000000',
                    '00000000-0000-0000-0000-000000000001')
        OR v_approver IN ('00000000-0000-0000-0000-000000000000',
                          '00000000-0000-0000-0000-000000000001')
    THEN
        RAISE EXCEPTION 'V66: a seeding sentinel is the nil id or SystemActor.ID';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.user_account WHERE id IN (v_author, v_approver)
    ) THEN
        RAISE EXCEPTION 'V66: a seeding sentinel is a user account; sentinels are never users';
    END IF;

    -- Version 1 must be exactly as V64 approved it: one version per pack, APPROVED, open-ended
    -- from 2026-01-01, revision 1, with V64's digest and no weekend_days key. A pack that is not
    -- so is DAMAGED and raises. Two states are SKIPS (see the header), collected for every pack
    -- and acted on after the loop: (a) more than one version (then version 1 is not checked, since
    -- a later version may have superseded it), and (b) a bound tenant dated 2027-01-01 or later.
    FOR v_code, v_digest IN
        SELECT s.pack_code, s.digest FROM (VALUES
            ('TZ-TCDC-TIER3A', '8a5592566da35cc6d0454cc10c408307b8bbea36d31a3276e148fd25649c675e'),
            ('TZ-TCDC-TIER3B', 'eb862d344772cc226500794a2119db8200ea4f54ccf4a4c90ec9b5a046fd4091'),
            ('KE-SASRA-DT', 'b0b4a47fd4aac97de8f8d227eb9f80e4a9e5bb82a965213c123f83976aa47e50'),
            ('KE-SASRA-NWDT', '604f7e11329fc08c0518da96303a5a981e8423db7e685ac2cd0c372c1142d1f5')
        ) AS s (pack_code, digest)
    LOOP
        IF NOT EXISTS (SELECT 1 FROM public.regulatory_pack WHERE pack_code = v_code) THEN
            RAISE EXCEPTION 'V66: pack % is missing', v_code;
        END IF;
        SELECT pg_catalog.count(*) INTO v_count
        FROM public.regulatory_pack_version v
        JOIN public.regulatory_pack p ON p.id = v.pack_id
        WHERE p.pack_code = v_code;

        IF v_count > 1 THEN
            v_reasons := v_reasons || pg_catalog.format(
                '%s holds %s versions, so a version other than version 1 was proposed or approved; ',
                v_code, v_count);
        ELSE
            IF NOT EXISTS (
                SELECT 1
                FROM public.regulatory_pack p
                JOIN public.regulatory_pack_version v ON v.pack_id = p.id
                WHERE p.pack_code = v_code
                  AND p.status = 'ACTIVE'
                  AND v.version_number = 1
                  AND v.status = 'APPROVED'
                  AND v.effective_from = DATE '2026-01-01'
                  AND v.effective_to IS NULL
                  AND v.parameter_revision = 1
                  AND v.content_digest = v_digest
            ) THEN
                RAISE EXCEPTION 'V66: pack % is not as V64 left it; V66 seeds version 2 only over '
                    'V64''s version 1', v_code;
            END IF;
            IF EXISTS (
                SELECT 1
                FROM public.regulatory_parameter r
                JOIN public.regulatory_pack_version v ON v.id = r.pack_version_id
                JOIN public.regulatory_pack p ON p.id = v.pack_id
                WHERE p.pack_code = v_code
                  AND r.parameter_key = 'weekend_days'
            ) THEN
                RAISE EXCEPTION 'V66: pack % version 1 already holds weekend_days', v_code;
            END IF;
        END IF;

        -- Q2's purpose: no tenant bound to the pack may have reached 2027-01-01, the day version 2
        -- starts, or version 2 would rewrite its past. The predicate is JooqMarketBusinessDates'.
        SELECT pg_catalog.max(b.current_business_date) INTO v_bound
        FROM public.business_date b
        WHERE b.organisation_id IN (
            SELECT r.organisation_id
            FROM public.organisation_regulatory_binding r
            JOIN public.regulatory_pack p ON p.id = r.pack_id
            WHERE p.pack_code = v_code
              AND r.status IN ('ACTIVE', 'ENDED')
        );
        IF v_bound IS NOT NULL AND v_bound >= DATE '2027-01-01' THEN
            v_reasons := v_reasons || pg_catalog.format(
                '%s has a tenant bound to it whose business date has reached 01-01-2027, so '
                'version 2 would rewrite its past (ADR 0060 Q2); ', v_code);
        END IF;
    END LOOP;

    -- ALL-OR-NOTHING: any skip reason skips the whole migration. The setting is transaction-local,
    -- so it ends with the migration's transaction, and every later block returns at once.
    IF v_reasons <> '' THEN
        PERFORM pg_catalog.set_config('finaxis.v66_skip', 'on', true);
        RAISE WARNING 'V66 skipped, and nothing was changed (ADR 0060 Q16). Reasons: %'
            'Remedy: propose weekend_days through the platform pack routes with a future effective '
            'date; the calendar keeps its Saturday-Sunday stand-in meanwhile. See '
            'docs/operations/regulatory-weekend-seed.md.', v_reasons;
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- Writes: the same steps for each pack. Version 1 is superseded first, then version 2 is inserted
-- and approved, so the exclusion constraint never sees the two as overlapping. Each log row takes
-- its own clock_timestamp() in statement order, so the rows sort as they were written.
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    v_author CONSTANT UUID := '00000000-0000-0000-0511-000000000001';
    v_approver CONSTANT UUID := '00000000-0000-0000-0511-000000000002';
    v_summary CONSTANT TEXT :=
        'Version 2, seeded by V66 (readiness follow-up 3): version 1''s parameters unchanged, '
        'plus weekend_days SATURDAY and SUNDAY, the owner''s policy choice recorded as ADR 0060 '
        'Q16 (not a legal source). Version 1 is superseded on 31-12-2026.';
    v_code TEXT;
    v_digest TEXT;
    v_pack_id UUID;
    v_v1 UUID;
    v_v2 UUID;
    v_parameters INTEGER;
BEGIN
    IF pg_catalog.current_setting('finaxis.v66_skip', true) = 'on' THEN
        RETURN;
    END IF;
    FOR v_code, v_digest IN
        SELECT s.pack_code, s.digest FROM (VALUES
            ('TZ-TCDC-TIER3A', 'dcfa213f0a34562a66373d37f673239c257a3be3941002628fdf3dea032cf573'),
            ('TZ-TCDC-TIER3B', '5dea90457f6b0a6d6d7b2e4a605482c0e0212fad674aca00fbc74c73bb347448'),
            ('KE-SASRA-DT', '9a28396f9a439fcbf53eca5a824ecc108abb1e2688d67c36f2f61c2b3b20ba4d'),
            ('KE-SASRA-NWDT', 'a67f2d0cdb3a88cd38886a6f9017cdb85dfc903a93b7005d5137cbaadaeb3636')
        ) AS s (pack_code, digest)
    LOOP
        SELECT p.id, v.id INTO v_pack_id, v_v1
        FROM public.regulatory_pack p
        JOIN public.regulatory_pack_version v ON v.pack_id = p.id AND v.version_number = 1
        WHERE p.pack_code = v_code
        FOR UPDATE OF v;

        SELECT pg_catalog.count(*) INTO v_parameters
        FROM public.regulatory_parameter r
        WHERE r.pack_version_id = v_v1 AND r.parameter_revision = 1;

        -- Version 1: supersede it. Its closing day is the day before version 2 starts.
        UPDATE public.regulatory_pack_version
           SET status = 'SUPERSEDED',
               effective_to = DATE '2026-12-31',
               updated_at = pg_catalog.now(),
               updated_by = v_approver,
               row_version = row_version + 1
         WHERE id = v_v1;

        -- Version 2: insert it as a proposal, then approve it by the second actor. Its columns are
        -- those of V64's approved version, with the new version number, window and digest.
        INSERT INTO public.regulatory_pack_version (
            pack_id, version_number, status, effective_from, effective_to, change_summary,
            parameter_revision, content_digest, proposed_by, submitted_by, submitted_at,
            approved_by, approved_at, created_at, created_by, updated_at, updated_by
        ) VALUES (
            v_pack_id, 2, 'APPROVED', DATE '2027-01-01', NULL, v_summary,
            1, v_digest, v_author, v_author, pg_catalog.now(),
            v_approver, pg_catalog.now(), pg_catalog.now(), v_author, pg_catalog.now(), v_approver
        )
        RETURNING id INTO v_v2;

        -- Version 2's parameters: version 1's revision 1, copied, and the weekend.
        INSERT INTO public.regulatory_parameter (
            pack_version_id, parameter_revision, parameter_key, value_type, value,
            source_citation, created_at, created_by
        )
        SELECT v_v2, 1, r.parameter_key, r.value_type, r.value, r.source_citation,
               pg_catalog.now(), v_author
        FROM public.regulatory_parameter r
        WHERE r.pack_version_id = v_v1 AND r.parameter_revision = 1;

        INSERT INTO public.regulatory_parameter (
            pack_version_id, parameter_revision, parameter_key, value_type, value,
            source_citation, created_at, created_by
        ) VALUES (
            v_v2, 1, 'weekend_days', 'ENUM', '["SATURDAY","SUNDAY"]'::jsonb,
            'ADR 0060 Q16', pg_catalog.now(), v_author
        );

        -- The transition log: PROPOSE, SUBMIT, then version 1's SUPERSEDE, then APPROVE (ADR 0060
        -- Q1). Each statement takes its own clock_timestamp().
        INSERT INTO public.regulatory_pack_version_transition_log (
            entity_id, transition_name, status_from, status_to, created_at, created_by,
            updated_at, updated_by, metadata_jsonb, reason
        ) VALUES (
            v_v2, 'PROPOSE', 'DRAFT', 'DRAFT',
            pg_catalog.clock_timestamp(), v_author, pg_catalog.clock_timestamp(), v_author,
            pg_catalog.jsonb_build_object('versionNumber', 2, 'parameterRevision', 1,
                'parameterCount', v_parameters + 1),
            NULL
        );
        INSERT INTO public.regulatory_pack_version_transition_log (
            entity_id, transition_name, status_from, status_to, created_at, created_by,
            updated_at, updated_by, metadata_jsonb, reason
        ) VALUES (
            v_v2, 'SUBMIT', 'DRAFT', 'PENDING_APPROVAL',
            pg_catalog.clock_timestamp(), v_author, pg_catalog.clock_timestamp(), v_author,
            pg_catalog.jsonb_build_object('contentDigest', v_digest, 'parameterRevision', 1),
            NULL
        );
        INSERT INTO public.regulatory_pack_version_transition_log (
            entity_id, transition_name, status_from, status_to, created_at, created_by,
            updated_at, updated_by, metadata_jsonb, reason
        ) VALUES (
            v_v1, 'SUPERSEDE', 'APPROVED', 'SUPERSEDED',
            pg_catalog.clock_timestamp(), v_approver, pg_catalog.clock_timestamp(), v_approver,
            pg_catalog.jsonb_build_object('supersededBy', v_v2::text),
            NULL
        );
        INSERT INTO public.regulatory_pack_version_transition_log (
            entity_id, transition_name, status_from, status_to, created_at, created_by,
            updated_at, updated_by, metadata_jsonb, reason
        ) VALUES (
            v_v2, 'APPROVE', 'PENDING_APPROVAL', 'APPROVED',
            pg_catalog.clock_timestamp(), v_approver, pg_catalog.clock_timestamp(), v_approver,
            pg_catalog.jsonb_build_object('contentDigest', v_digest, 'parameterRevision', 1,
                'supersededVersionId', v_v1::text),
            NULL
        );

        -- The change rows: version 1's two supersession columns as MODIFY (the JSON null of an
        -- open end is 'null'::jsonb, not SQL NULL, because MODIFY needs an old value), then version
        -- 2's approval as its end state, six version columns and one row per parameter, as ADD.
        INSERT INTO public.configuration_change (
            organisation_id, actor_type, actor_user_id, approved_by, branch_id, module,
            entity_type, entity_id, table_affected, column_affected, change_kind, old_value,
            new_value, value_masked, occurred_at, request_id, created_at
        )
        SELECT '00000000-0000-0000-0000-000000000000'::uuid, 'MIGRATION', NULL, v_approver, NULL,
               'regulatory', 'REGULATORY_PACK_VERSION', v_v1, 'regulatory_pack_version',
               c.column_affected, 'MODIFY', c.old_value, c.new_value, FALSE,
               pg_catalog.now(), NULL, pg_catalog.now()
        FROM (VALUES
            ('status', pg_catalog.to_jsonb('APPROVED'::text),
             pg_catalog.to_jsonb('SUPERSEDED'::text)),
            ('effective_to', 'null'::jsonb, pg_catalog.to_jsonb('31-12-2026'::text))
        ) AS c (column_affected, old_value, new_value);

        INSERT INTO public.configuration_change (
            organisation_id, actor_type, actor_user_id, approved_by, branch_id, module,
            entity_type, entity_id, table_affected, column_affected, change_kind, old_value,
            new_value, value_masked, occurred_at, request_id, created_at
        )
        SELECT '00000000-0000-0000-0000-000000000000'::uuid, 'MIGRATION', NULL, v_approver, NULL,
               'regulatory', 'REGULATORY_PACK_VERSION', v_v2, c.table_affected,
               c.column_affected, 'ADD', NULL, c.new_value, FALSE, pg_catalog.now(), NULL,
               pg_catalog.now()
        FROM (
            SELECT 'regulatory_pack_version'::text AS table_affected, 'pack_id'::text AS column_affected,
                   pg_catalog.to_jsonb(v_pack_id::text) AS new_value
            UNION ALL
            SELECT 'regulatory_pack_version', 'version_number', pg_catalog.to_jsonb(2)
            UNION ALL
            SELECT 'regulatory_pack_version', 'effective_from', pg_catalog.to_jsonb('01-01-2027'::text)
            UNION ALL
            SELECT 'regulatory_pack_version', 'change_summary', pg_catalog.to_jsonb(v_summary)
            UNION ALL
            SELECT 'regulatory_pack_version', 'status', pg_catalog.to_jsonb('APPROVED'::text)
            UNION ALL
            SELECT 'regulatory_pack_version', 'parameter_revision', pg_catalog.to_jsonb(1)
            UNION ALL
            SELECT 'regulatory_parameter', r.parameter_key,
                   pg_catalog.jsonb_build_object(
                       'value_type', r.value_type,
                       'value', r.value,
                       'source_citation', r.source_citation)
            FROM public.regulatory_parameter r
            WHERE r.pack_version_id = v_v2 AND r.parameter_revision = 1
        ) AS c;
    END LOOP;
END $$;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions: per pack, version 1 superseded and version 2 approved from 2027-01-01 with the
-- digest and the parameters of version 1 plus the weekend; the log and change rows of each; and
-- the totals (40 parameter rows, 72 change rows). A failure rolls the migration back.
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    v_approver CONSTANT UUID := '00000000-0000-0000-0511-000000000002';
    v_want RECORD;
    v_v1 RECORD;
    v_v2 RECORD;
    v_count BIGINT;
    v_total_changes BIGINT := 0;
    v_total_parameters BIGINT := 0;
BEGIN
    IF pg_catalog.current_setting('finaxis.v66_skip', true) = 'on' THEN
        RETURN;
    END IF;
    FOR v_want IN
        SELECT s.pack_code, s.digest, s.parameters FROM (VALUES
            ('TZ-TCDC-TIER3A', 'dcfa213f0a34562a66373d37f673239c257a3be3941002628fdf3dea032cf573', 12),
            ('TZ-TCDC-TIER3B', '5dea90457f6b0a6d6d7b2e4a605482c0e0212fad674aca00fbc74c73bb347448', 12),
            ('KE-SASRA-DT', '9a28396f9a439fcbf53eca5a824ecc108abb1e2688d67c36f2f61c2b3b20ba4d', 5),
            ('KE-SASRA-NWDT', 'a67f2d0cdb3a88cd38886a6f9017cdb85dfc903a93b7005d5137cbaadaeb3636', 11)
        ) AS s (pack_code, digest, parameters)
    LOOP
        SELECT v.* INTO v_v1
        FROM public.regulatory_pack p
        JOIN public.regulatory_pack_version v ON v.pack_id = p.id AND v.version_number = 1
        WHERE p.pack_code = v_want.pack_code;
        SELECT v.* INTO v_v2
        FROM public.regulatory_pack p
        JOIN public.regulatory_pack_version v ON v.pack_id = p.id AND v.version_number = 2
        WHERE p.pack_code = v_want.pack_code;
        IF v_v2.id IS NULL OR v_v1.id IS NULL THEN
            RAISE EXCEPTION 'V66 post-condition failed: % does not hold versions 1 and 2',
                v_want.pack_code;
        END IF;

        IF v_v1.status <> 'SUPERSEDED' OR v_v1.effective_to <> DATE '2026-12-31'
            OR v_v1.row_version <> 1 OR v_v1.updated_by <> v_approver
        THEN
            RAISE EXCEPTION 'V66 post-condition failed: version 1 of % is not superseded as written',
                v_want.pack_code;
        END IF;
        IF v_v2.status <> 'APPROVED' OR v_v2.effective_from <> DATE '2027-01-01'
            OR v_v2.effective_to IS NOT NULL OR v_v2.parameter_revision <> 1
            OR v_v2.content_digest <> v_want.digest OR v_v2.approved_by <> v_approver
        THEN
            RAISE EXCEPTION 'V66 post-condition failed: version 2 of % is not approved as written',
                v_want.pack_code;
        END IF;

        SELECT pg_catalog.count(*) INTO v_count
        FROM public.regulatory_parameter r
        WHERE r.pack_version_id = v_v2.id AND r.parameter_revision = 1;
        IF v_count <> v_want.parameters THEN
            RAISE EXCEPTION 'V66 post-condition failed: version 2 of % has % parameters, expected %',
                v_want.pack_code, v_count, v_want.parameters;
        END IF;
        v_total_parameters := v_total_parameters + v_count;

        -- Every version 1 parameter is in version 2 unchanged, and the weekend is exactly as written.
        SELECT pg_catalog.count(*) INTO v_count
        FROM public.regulatory_parameter a
        WHERE a.pack_version_id = v_v1.id AND a.parameter_revision = 1
          AND NOT EXISTS (
              SELECT 1 FROM public.regulatory_parameter b
              WHERE b.pack_version_id = v_v2.id AND b.parameter_revision = 1
                AND b.parameter_key = a.parameter_key
                AND b.value_type = a.value_type
                AND b.value = a.value
                AND b.source_citation = a.source_citation
          );
        IF v_count <> 0 THEN
            RAISE EXCEPTION 'V66 post-condition failed: a version 1 parameter of % changed in version 2',
                v_want.pack_code;
        END IF;
        IF NOT EXISTS (
            SELECT 1 FROM public.regulatory_parameter r
            WHERE r.pack_version_id = v_v2.id AND r.parameter_revision = 1
              AND r.parameter_key = 'weekend_days' AND r.value_type = 'ENUM'
              AND r.value = '["SATURDAY","SUNDAY"]'::jsonb AND r.source_citation = 'ADR 0060 Q16'
        ) THEN
            RAISE EXCEPTION 'V66 post-condition failed: the weekend of % is not as written',
                v_want.pack_code;
        END IF;

        SELECT pg_catalog.count(*) INTO v_count
        FROM public.regulatory_pack_version_transition_log l
        WHERE l.entity_id = v_v1.id;
        IF v_count <> 4 THEN
            RAISE EXCEPTION 'V66 post-condition failed: version 1 of % has % transition rows, '
                'expected 4', v_want.pack_code, v_count;
        END IF;
        SELECT pg_catalog.count(*) INTO v_count
        FROM public.regulatory_pack_version_transition_log l
        WHERE l.entity_id = v_v2.id;
        IF v_count <> 3 THEN
            RAISE EXCEPTION 'V66 post-condition failed: version 2 of % has % transition rows, '
                'expected 3', v_want.pack_code, v_count;
        END IF;
        SELECT pg_catalog.count(*) INTO v_count
        FROM public.regulatory_pack_version_transition_log l
        WHERE l.entity_id = v_v2.id
          AND l.transition_name = 'APPROVE'
          AND l.status_from = 'PENDING_APPROVAL' AND l.status_to = 'APPROVED'
          AND l.created_by = v_approver
          AND l.metadata_jsonb = pg_catalog.jsonb_build_object(
              'contentDigest', v_want.digest, 'parameterRevision', 1,
              'supersededVersionId', v_v1.id::text);
        IF v_count <> 1 THEN
            RAISE EXCEPTION 'V66 post-condition failed: version 2 of % does not have one APPROVE '
                'row as written', v_want.pack_code;
        END IF;
        SELECT pg_catalog.count(*) INTO v_count
        FROM public.regulatory_pack_version_transition_log l
        WHERE l.entity_id = v_v1.id
          AND l.transition_name = 'SUPERSEDE'
          AND l.status_from = 'APPROVED' AND l.status_to = 'SUPERSEDED'
          AND l.metadata_jsonb = pg_catalog.jsonb_build_object('supersededBy', v_v2.id::text);
        IF v_count <> 1 THEN
            RAISE EXCEPTION 'V66 post-condition failed: version 1 of % does not have one SUPERSEDE '
                'row as written', v_want.pack_code;
        END IF;

        -- Change rows written by V66: version 2's six columns and its parameters as ADD, and version
        -- 1's two columns as MODIFY. V64's own rows on version 1 are not counted here.
        SELECT pg_catalog.count(*) INTO v_count
        FROM public.configuration_change c
        WHERE c.entity_type = 'REGULATORY_PACK_VERSION'
          AND c.entity_id = v_v2.id
          AND c.organisation_id = '00000000-0000-0000-0000-000000000000'
          AND c.actor_type = 'MIGRATION'
          AND c.approved_by = v_approver
          AND c.change_kind = 'ADD'
          AND c.module = 'regulatory';
        IF v_count <> 6 + v_want.parameters THEN
            RAISE EXCEPTION 'V66 post-condition failed: version 2 of % has % change rows, expected %',
                v_want.pack_code, v_count, 6 + v_want.parameters;
        END IF;
        v_total_changes := v_total_changes + v_count;

        SELECT pg_catalog.count(*) INTO v_count
        FROM public.configuration_change c
        WHERE c.entity_type = 'REGULATORY_PACK_VERSION'
          AND c.entity_id = v_v1.id
          AND c.organisation_id = '00000000-0000-0000-0000-000000000000'
          AND c.actor_type = 'MIGRATION'
          AND c.approved_by = v_approver
          AND c.change_kind = 'MODIFY'
          AND c.module = 'regulatory';
        IF v_count <> 2 THEN
            RAISE EXCEPTION 'V66 post-condition failed: version 1 of % has % supersession rows, '
                'expected 2', v_want.pack_code, v_count;
        END IF;
        v_total_changes := v_total_changes + v_count;
    END LOOP;

    IF v_total_parameters <> 40 THEN
        RAISE EXCEPTION 'V66 post-condition failed: expected 40 version 2 parameter rows, found %',
            v_total_parameters;
    END IF;
    IF v_total_changes <> 72 THEN
        RAISE EXCEPTION 'V66 post-condition failed: expected 72 change rows, found %',
            v_total_changes;
    END IF;

    SELECT pg_catalog.count(*) INTO v_count
    FROM public.audit_event a
    WHERE a.entity_id IN (
        SELECT v.id FROM public.regulatory_pack_version v
        JOIN public.regulatory_pack p ON p.id = v.pack_id
        WHERE p.pack_code IN ('TZ-TCDC-TIER3A', 'TZ-TCDC-TIER3B', 'KE-SASRA-DT', 'KE-SASRA-NWDT')
          AND v.version_number = 2
    );
    IF v_count <> 0 THEN
        RAISE EXCEPTION 'V66 post-condition failed: an audit_event row names a version 2';
    END IF;
END $$;
