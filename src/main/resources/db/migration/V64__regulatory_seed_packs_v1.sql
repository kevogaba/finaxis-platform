-- Issue #511 (E0.6, epic #501): the four regulatory seed packs, each with its version 1.
-- Design authority: docs/adr/0060-regulatory-packs-and-market-policy.md (D2 as amended by Q10,
-- D5, D7, W1, W4, W7, Q1, Q2, Q3, Q4, Q10, Q14, Q15) and docs/database/regulatory-erd.md ("The
-- #511 seed contract", "What #511 needs before it seeds", "The keys", "Quoted clauses"). Every
-- literal below is generated from RegulatoryPackSeedV1 (src/test/kotlin, package
-- com.finaxis.platform.regulatory.seed), the one reviewable source; its tests pin the values to
-- the catalogue and the digests to PackVersionDigest. If this file and the ERD disagree, the ERD
-- wins and this file is corrected forward.
--
-- WHAT IT ADDS, for each of TZ-TCDC-TIER3A, TZ-TCDC-TIER3B, KE-SASRA-DT and KE-SASRA-NWDT:
--   * regulatory_pack: one ACTIVE pack (ADR 0060 D2), with no organisation_id (D1).
--   * regulatory_pack_version: version 1, APPROVED, parameter_revision 1, effective from
--     2026-01-01 with no end, and content_digest: the SHA-256 that PackVersionDigest gives over the
--     version's parameters. #510's content check recomputes it on load and daily.
--   * regulatory_parameter: the seeded keys only, each cited (Q15): a quoted primary clause (GN 675
--     of 2019 for the Tanzanian packs, LN 82 of 2020 for NWDT), an owner decision (ADR 0060 W7), or
--     an identity fact awaiting the owner's decision (market_currency and market_timezone, ERD
--     "Open items" item 1). A key the ERD marks UNVERIFIED or GAP is not seeded; an accessor for
--     one refuses regulatory.parameter_missing (#510).
--   * regulatory_pack_version_transition_log: PROPOSE, SUBMIT and APPROVE (#509). The APPROVE row's
--     metadata carries the digest and parameter_revision (ADR 0060 Q1).
--   * configuration_change: the rows the approval records (ADR 0060 W4, Q4): the version's own
--     columns, then one row per seeded parameter, under the PLATFORM organisation.
--
-- THE TWO SENTINELS (ADR 0060 Q1). 00000000-0000-0000-0511-000000000001 is the author: it is
-- proposed_by, submitted_by and created_by. 00000000-0000-0000-0511-000000000002 is the approver:
-- it is approved_by, updated_by and the APPROVE row's author. Neither is a person. Neither is a
-- user account, SystemActor.ID or the nil UUID, and the preconditions assert it.
--
-- EFFECTIVE FROM. 2026-01-01 for every version 1: the first day of a calendar year (GN 675 of 2019,
-- reg 51(3)), before the platform's date, so a tenant bound from its business date resolves a
-- version at once. The migration refuses to run if a tenant is bound, that is if
-- organisation_regulatory_binding holds a row (ADR 0060 Q2: no tenant's past is rewritten), or if
-- the date is after today. The table may exist empty (#512 creates it), and the merge order is a
-- preference, not a blocker (ERD, Follow-ups and merge order).
--
-- WHAT IS NOT SEEDED (ADR 0060 Q15, the owner's review list). No prudential figure for KE-SASRA-DT:
-- LN 95 of 2010 was not read. Every GAP and UNVERIFIED key is left out of every version. The owner
-- signs off each seeded value on the #511 pull request.
--
-- No table, column, constraint, grant, permission or trigger, and no audit_event row (ADR 0060
-- D9: the transition log and the change rows are the record). Data only. One transaction under a
-- 5 s lock timeout. Not idempotent: the preconditions refuse a re-run before any write. Pre- and
-- post-conditions are asserted in-file.


SET LOCAL lock_timeout = '5s';

-- ---------------------------------------------------------------------------------------------
-- Preconditions: refused before any write. A re-run, a bound tenant, a sentinel that is a user
-- or SystemActor, and a version 1 that starts after today all stop here. A message names a
-- table, a pack code or a sentinel, never a value.
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    v_author CONSTANT UUID := '00000000-0000-0000-0511-000000000001';
    v_approver CONSTANT UUID := '00000000-0000-0000-0511-000000000002';
    v_code TEXT;
    v_bound BOOLEAN;
BEGIN
    IF pg_catalog.to_regclass('public.regulatory_pack') IS NULL
        OR pg_catalog.to_regclass('public.regulatory_pack_version') IS NULL
        OR pg_catalog.to_regclass('public.regulatory_parameter') IS NULL
        OR pg_catalog.to_regclass('public.regulatory_pack_version_transition_log') IS NULL
        OR pg_catalog.to_regclass('public.configuration_change') IS NULL
    THEN
        RAISE EXCEPTION 'V64: a regulatory table or configuration_change is missing; V59 and '
            'V60 create them';
    END IF;
    IF pg_catalog.to_regclass('public.organisation_regulatory_binding') IS NOT NULL THEN
        EXECUTE 'SELECT EXISTS (SELECT 1 FROM public.organisation_regulatory_binding)'
            INTO v_bound;
        IF v_bound THEN
            RAISE EXCEPTION 'V64: organisation_regulatory_binding holds a row, so a tenant is '
                'already bound; seeding version 1 now would rewrite its past (ADR 0060 Q2); '
                'merge #511 before #512 (ERD Follow-ups and merge order)';
        END IF;
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.organisation WHERE id = '00000000-0000-0000-0000-000000000000'
    ) THEN
        RAISE EXCEPTION 'V64: the PLATFORM organisation is missing; the change rows record '
            'under it (ADR 0060 Q4)';
    END IF;

    FOREACH v_code IN ARRAY ARRAY['TZ-TCDC-TIER3A', 'TZ-TCDC-TIER3B', 'KE-SASRA-DT',
        'KE-SASRA-NWDT']
    LOOP
        IF EXISTS (SELECT 1 FROM public.regulatory_pack WHERE pack_code = v_code) THEN
            RAISE EXCEPTION 'V64: regulatory pack % already exists; V64 seeds each pack once',
                v_code;
        END IF;
    END LOOP;
    IF EXISTS (
        SELECT 1
        FROM public.regulatory_pack p
        JOIN (VALUES ('TZ', 'TCDC', 'TIER3A'), ('TZ', 'TCDC', 'TIER3B'),
                     ('KE', 'SASRA', 'DT'), ('KE', 'SASRA', 'NWDT'))
            AS s (market_code, regulator, licence_class)
          ON p.market_code = s.market_code
         AND p.regulator = s.regulator
         AND p.licence_class = s.licence_class
    ) THEN
        RAISE EXCEPTION 'V64: a regulatory pack for one of the four markets, regulators and '
            'licence classes already exists; V64 seeds each pack once';
    END IF;

    IF v_author = v_approver THEN
        RAISE EXCEPTION 'V64: the author and approver sentinels are the same id';
    END IF;
    IF v_author IN ('00000000-0000-0000-0000-000000000000',
                    '00000000-0000-0000-0000-000000000001')
        OR v_approver IN ('00000000-0000-0000-0000-000000000000',
                          '00000000-0000-0000-0000-000000000001')
    THEN
        RAISE EXCEPTION 'V64: a seeding sentinel is the nil id or SystemActor.ID';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.user_account WHERE id IN (v_author, v_approver)
    ) THEN
        RAISE EXCEPTION 'V64: a seeding sentinel is a user account; sentinels are never users';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.regulatory_pack_version
        WHERE proposed_by IN (v_author, v_approver)
           OR submitted_by IN (v_author, v_approver)
           OR approved_by IN (v_author, v_approver)
    ) THEN
        RAISE EXCEPTION 'V64: a regulatory pack version already names a seeding sentinel';
    END IF;

    IF DATE '2026-01-01' > CURRENT_DATE THEN
        RAISE EXCEPTION 'V64: version 1 would start after the current date, so it would not '
            'govern today (#511)';
    END IF;
END $$;

-- Pack 1 of 4: TZ-TCDC-TIER3A (11 parameters, the digest of the version below).
DO $$
DECLARE
    v_author UUID := '00000000-0000-0000-0511-000000000001'::uuid;
    v_approver UUID := '00000000-0000-0000-0511-000000000002'::uuid;
    v_digest TEXT := '8a5592566da35cc6d0454cc10c408307b8bbea36d31a3276e148fd25649c675e';
    v_pack_id UUID;
    v_version_id UUID;
BEGIN
    INSERT INTO public.regulatory_pack (
        pack_code, market_code, regulator, licence_class, name, status,
        created_at, created_by, updated_at, updated_by
    ) VALUES (
        'TZ-TCDC-TIER3A', 'TZ', 'TCDC', 'TIER3A',
        'Tanzania Tier 3 SACCOS, category A licence (GN 675 of 2019)', 'ACTIVE',
        pg_catalog.now(), v_author, pg_catalog.now(), v_author
    )
    RETURNING id INTO v_pack_id;

    INSERT INTO public.regulatory_pack_version (
        pack_id, version_number, status, effective_from, effective_to, change_summary,
        parameter_revision, content_digest, proposed_by, submitted_by, submitted_at,
        approved_by, approved_at, created_at, created_by, updated_at, updated_by
    ) VALUES (
        v_pack_id, 1, 'APPROVED', DATE '2026-01-01', NULL,
        'Version 1, seeded by V64 (#511): the values of GN 675 of 2019 (as made, '
        'Bank of Tanzania copy) marked VERIFIED in docs/database/regulatory-erd.md '
        'and the languages of ADR 0060 W7, signed off by the owner on the #511 pull '
        'request. Keys not verified are left out (ADR 0060 Q15) except '
        'market_currency and market_timezone, which are cited to ISO 4217 and the '
        'IANA Time Zone Database, not to a regulator, and await owner sign-off (ERD '
        'Open items, item 1).',
        1, v_digest, v_author, v_author, pg_catalog.now(),
        v_approver, pg_catalog.now(), pg_catalog.now(), v_author, pg_catalog.now(), v_approver
    )
    RETURNING id INTO v_version_id;

    INSERT INTO public.regulatory_parameter (
        pack_version_id, parameter_revision, parameter_key, value_type, value,
        source_citation, created_at, created_by
    ) VALUES
        (v_version_id, 1, 'supported_languages', 'LANGUAGE_LIST',
         '["en","sw"]'::jsonb, 'ADR 0060 W7', pg_catalog.now(), v_author),
        (v_version_id, 1, 'default_language', 'LANGUAGE',
         '"en"'::jsonb, 'ADR 0060 W7', pg_catalog.now(), v_author),
        (v_version_id, 1, 'market_currency', 'CURRENCY',
         '"TZS"'::jsonb, 'ISO 4217', pg_catalog.now(), v_author),
        (v_version_id, 1, 'market_timezone', 'TIMEZONE',
         '"Africa/Dar_es_Salaam"'::jsonb, 'IANA Time Zone Database', pg_catalog.now(), v_author),
        (v_version_id, 1, 'financial_year_start', 'MONTH_DAY',
         '"01-01"'::jsonb, 'GN 675 of 2019, reg 51(3)', pg_catalog.now(), v_author),
        (v_version_id, 1, 'min_core_capital_amount', 'MONEY',
         '{"amount":"10000000","currency":"TZS"}'::jsonb, 'GN 675 of 2019, reg 18(1)', pg_catalog.now(), v_author),
        (v_version_id, 1, 'min_core_capital_to_total_assets_pct', 'PERCENT',
         '"8"'::jsonb, 'GN 675 of 2019, reg 18(3)(a)', pg_catalog.now(), v_author),
        (v_version_id, 1, 'min_institutional_capital_to_total_assets_pct', 'PERCENT',
         '"6"'::jsonb, 'GN 675 of 2019, reg 18(3)(b)', pg_catalog.now(), v_author),
        (v_version_id, 1, 'min_net_institutional_capital_to_total_assets_pct', 'PERCENT',
         '"6"'::jsonb, 'GN 675 of 2019, reg 18(3)(c)', pg_catalog.now(), v_author),
        (v_version_id, 1, 'min_liquidity_ratio_pct', 'PERCENT',
         '"15"'::jsonb, 'GN 675 of 2019, reg 46(1)', pg_catalog.now(), v_author),
        (v_version_id, 1, 'max_external_borrowing_to_total_assets_pct', 'PERCENT',
         '"25"'::jsonb, 'GN 675 of 2019, reg 48(1)(b)', pg_catalog.now(), v_author);

    INSERT INTO public.regulatory_pack_version_transition_log (
        entity_id, transition_name, status_from, status_to, created_at, created_by,
        updated_at, updated_by, metadata_jsonb, reason
    ) VALUES
        (v_version_id, 'PROPOSE', 'DRAFT', 'DRAFT',
         pg_catalog.clock_timestamp(), v_author, pg_catalog.clock_timestamp(), v_author,
         pg_catalog.jsonb_build_object('versionNumber', 1, 'parameterRevision', 1,
             'parameterCount', 11), NULL),
        (v_version_id, 'SUBMIT', 'DRAFT', 'PENDING_APPROVAL',
         pg_catalog.clock_timestamp(), v_author, pg_catalog.clock_timestamp(), v_author,
         pg_catalog.jsonb_build_object('contentDigest', v_digest, 'parameterRevision', 1),
         NULL),
        (v_version_id, 'APPROVE', 'PENDING_APPROVAL', 'APPROVED',
         pg_catalog.clock_timestamp(), v_approver, pg_catalog.clock_timestamp(), v_approver,
         pg_catalog.jsonb_build_object('contentDigest', v_digest, 'parameterRevision', 1),
         NULL);

    INSERT INTO public.configuration_change (
        organisation_id, actor_type, actor_user_id, approved_by, branch_id, module,
        entity_type, entity_id, table_affected, column_affected, change_kind, old_value,
        new_value, value_masked, occurred_at, request_id, created_at
    )
    SELECT '00000000-0000-0000-0000-000000000000'::uuid, 'MIGRATION', NULL, v_approver, NULL,
           'regulatory', 'REGULATORY_PACK_VERSION', v_version_id, c.table_affected,
           c.column_affected, 'ADD', NULL, c.new_value, FALSE, pg_catalog.now(), NULL,
           pg_catalog.now()
    FROM (VALUES
        ('regulatory_pack_version',
         'pack_id',
         pg_catalog.to_jsonb(v_pack_id::text)),
        ('regulatory_pack_version',
         'version_number',
         pg_catalog.to_jsonb(1)),
        ('regulatory_pack_version',
         'effective_from',
         pg_catalog.to_jsonb('01-01-2026'::text)),
        ('regulatory_pack_version',
         'change_summary',
         pg_catalog.to_jsonb('Version 1, seeded by V64 (#511): the values of GN 675 of 2019 (as made, '
           'Bank of Tanzania copy) marked VERIFIED in docs/database/regulatory-erd.md '
           'and the languages of ADR 0060 W7, signed off by the owner on the #511 pull '
           'request. Keys not verified are left out (ADR 0060 Q15) except '
           'market_currency and market_timezone, which are cited to ISO 4217 and the '
           'IANA Time Zone Database, not to a regulator, and await owner sign-off (ERD '
           'Open items, item 1).'::text)),
        ('regulatory_pack_version',
         'status',
         pg_catalog.to_jsonb('APPROVED'::text)),
        ('regulatory_pack_version',
         'parameter_revision',
         pg_catalog.to_jsonb(1)),
        ('regulatory_parameter',
         'supported_languages',
         pg_catalog.jsonb_build_object(
             'value_type', 'LANGUAGE_LIST',
             'value', '["en","sw"]'::jsonb,
             'source_citation', 'ADR 0060 W7')),
        ('regulatory_parameter',
         'default_language',
         pg_catalog.jsonb_build_object(
             'value_type', 'LANGUAGE',
             'value', '"en"'::jsonb,
             'source_citation', 'ADR 0060 W7')),
        ('regulatory_parameter',
         'market_currency',
         pg_catalog.jsonb_build_object(
             'value_type', 'CURRENCY',
             'value', '"TZS"'::jsonb,
             'source_citation', 'ISO 4217')),
        ('regulatory_parameter',
         'market_timezone',
         pg_catalog.jsonb_build_object(
             'value_type', 'TIMEZONE',
             'value', '"Africa/Dar_es_Salaam"'::jsonb,
             'source_citation', 'IANA Time Zone Database')),
        ('regulatory_parameter',
         'financial_year_start',
         pg_catalog.jsonb_build_object(
             'value_type', 'MONTH_DAY',
             'value', '"01-01"'::jsonb,
             'source_citation', 'GN 675 of 2019, reg 51(3)')),
        ('regulatory_parameter',
         'min_core_capital_amount',
         pg_catalog.jsonb_build_object(
             'value_type', 'MONEY',
             'value', '{"amount":"10000000","currency":"TZS"}'::jsonb,
             'source_citation', 'GN 675 of 2019, reg 18(1)')),
        ('regulatory_parameter',
         'min_core_capital_to_total_assets_pct',
         pg_catalog.jsonb_build_object(
             'value_type', 'PERCENT',
             'value', '"8"'::jsonb,
             'source_citation', 'GN 675 of 2019, reg 18(3)(a)')),
        ('regulatory_parameter',
         'min_institutional_capital_to_total_assets_pct',
         pg_catalog.jsonb_build_object(
             'value_type', 'PERCENT',
             'value', '"6"'::jsonb,
             'source_citation', 'GN 675 of 2019, reg 18(3)(b)')),
        ('regulatory_parameter',
         'min_net_institutional_capital_to_total_assets_pct',
         pg_catalog.jsonb_build_object(
             'value_type', 'PERCENT',
             'value', '"6"'::jsonb,
             'source_citation', 'GN 675 of 2019, reg 18(3)(c)')),
        ('regulatory_parameter',
         'min_liquidity_ratio_pct',
         pg_catalog.jsonb_build_object(
             'value_type', 'PERCENT',
             'value', '"15"'::jsonb,
             'source_citation', 'GN 675 of 2019, reg 46(1)')),
        ('regulatory_parameter',
         'max_external_borrowing_to_total_assets_pct',
         pg_catalog.jsonb_build_object(
             'value_type', 'PERCENT',
             'value', '"25"'::jsonb,
             'source_citation', 'GN 675 of 2019, reg 48(1)(b)'))
    ) AS c(table_affected, column_affected, new_value);
END $$;

-- Pack 2 of 4: TZ-TCDC-TIER3B (11 parameters, the digest of the version below).
DO $$
DECLARE
    v_author UUID := '00000000-0000-0000-0511-000000000001'::uuid;
    v_approver UUID := '00000000-0000-0000-0511-000000000002'::uuid;
    v_digest TEXT := 'eb862d344772cc226500794a2119db8200ea4f54ccf4a4c90ec9b5a046fd4091';
    v_pack_id UUID;
    v_version_id UUID;
BEGIN
    INSERT INTO public.regulatory_pack (
        pack_code, market_code, regulator, licence_class, name, status,
        created_at, created_by, updated_at, updated_by
    ) VALUES (
        'TZ-TCDC-TIER3B', 'TZ', 'TCDC', 'TIER3B',
        'Tanzania Tier 3 SACCOS, category B licence (GN 675 of 2019)', 'ACTIVE',
        pg_catalog.now(), v_author, pg_catalog.now(), v_author
    )
    RETURNING id INTO v_pack_id;

    INSERT INTO public.regulatory_pack_version (
        pack_id, version_number, status, effective_from, effective_to, change_summary,
        parameter_revision, content_digest, proposed_by, submitted_by, submitted_at,
        approved_by, approved_at, created_at, created_by, updated_at, updated_by
    ) VALUES (
        v_pack_id, 1, 'APPROVED', DATE '2026-01-01', NULL,
        'Version 1, seeded by V64 (#511): the values of GN 675 of 2019 (as made, '
        'Bank of Tanzania copy) marked VERIFIED in docs/database/regulatory-erd.md '
        'and the languages of ADR 0060 W7, signed off by the owner on the #511 pull '
        'request. Keys not verified are left out (ADR 0060 Q15) except '
        'market_currency and market_timezone, which are cited to ISO 4217 and the '
        'IANA Time Zone Database, not to a regulator, and await owner sign-off (ERD '
        'Open items, item 1).',
        1, v_digest, v_author, v_author, pg_catalog.now(),
        v_approver, pg_catalog.now(), pg_catalog.now(), v_author, pg_catalog.now(), v_approver
    )
    RETURNING id INTO v_version_id;

    INSERT INTO public.regulatory_parameter (
        pack_version_id, parameter_revision, parameter_key, value_type, value,
        source_citation, created_at, created_by
    ) VALUES
        (v_version_id, 1, 'supported_languages', 'LANGUAGE_LIST',
         '["en","sw"]'::jsonb, 'ADR 0060 W7', pg_catalog.now(), v_author),
        (v_version_id, 1, 'default_language', 'LANGUAGE',
         '"en"'::jsonb, 'ADR 0060 W7', pg_catalog.now(), v_author),
        (v_version_id, 1, 'market_currency', 'CURRENCY',
         '"TZS"'::jsonb, 'ISO 4217', pg_catalog.now(), v_author),
        (v_version_id, 1, 'market_timezone', 'TIMEZONE',
         '"Africa/Dar_es_Salaam"'::jsonb, 'IANA Time Zone Database', pg_catalog.now(), v_author),
        (v_version_id, 1, 'financial_year_start', 'MONTH_DAY',
         '"01-01"'::jsonb, 'GN 675 of 2019, reg 51(3)', pg_catalog.now(), v_author),
        (v_version_id, 1, 'min_core_capital_amount', 'MONEY',
         '{"amount":"200000000","currency":"TZS"}'::jsonb, 'GN 675 of 2019, reg 18(2)', pg_catalog.now(), v_author),
        (v_version_id, 1, 'min_core_capital_to_total_assets_pct', 'PERCENT',
         '"8"'::jsonb, 'GN 675 of 2019, reg 18(3)(a)', pg_catalog.now(), v_author),
        (v_version_id, 1, 'min_institutional_capital_to_total_assets_pct', 'PERCENT',
         '"6"'::jsonb, 'GN 675 of 2019, reg 18(3)(b)', pg_catalog.now(), v_author),
        (v_version_id, 1, 'min_net_institutional_capital_to_total_assets_pct', 'PERCENT',
         '"6"'::jsonb, 'GN 675 of 2019, reg 18(3)(c)', pg_catalog.now(), v_author),
        (v_version_id, 1, 'min_liquidity_ratio_pct', 'PERCENT',
         '"15"'::jsonb, 'GN 675 of 2019, reg 46(1)', pg_catalog.now(), v_author),
        (v_version_id, 1, 'max_external_borrowing_to_total_assets_pct', 'PERCENT',
         '"25"'::jsonb, 'GN 675 of 2019, reg 48(1)(b)', pg_catalog.now(), v_author);

    INSERT INTO public.regulatory_pack_version_transition_log (
        entity_id, transition_name, status_from, status_to, created_at, created_by,
        updated_at, updated_by, metadata_jsonb, reason
    ) VALUES
        (v_version_id, 'PROPOSE', 'DRAFT', 'DRAFT',
         pg_catalog.clock_timestamp(), v_author, pg_catalog.clock_timestamp(), v_author,
         pg_catalog.jsonb_build_object('versionNumber', 1, 'parameterRevision', 1,
             'parameterCount', 11), NULL),
        (v_version_id, 'SUBMIT', 'DRAFT', 'PENDING_APPROVAL',
         pg_catalog.clock_timestamp(), v_author, pg_catalog.clock_timestamp(), v_author,
         pg_catalog.jsonb_build_object('contentDigest', v_digest, 'parameterRevision', 1),
         NULL),
        (v_version_id, 'APPROVE', 'PENDING_APPROVAL', 'APPROVED',
         pg_catalog.clock_timestamp(), v_approver, pg_catalog.clock_timestamp(), v_approver,
         pg_catalog.jsonb_build_object('contentDigest', v_digest, 'parameterRevision', 1),
         NULL);

    INSERT INTO public.configuration_change (
        organisation_id, actor_type, actor_user_id, approved_by, branch_id, module,
        entity_type, entity_id, table_affected, column_affected, change_kind, old_value,
        new_value, value_masked, occurred_at, request_id, created_at
    )
    SELECT '00000000-0000-0000-0000-000000000000'::uuid, 'MIGRATION', NULL, v_approver, NULL,
           'regulatory', 'REGULATORY_PACK_VERSION', v_version_id, c.table_affected,
           c.column_affected, 'ADD', NULL, c.new_value, FALSE, pg_catalog.now(), NULL,
           pg_catalog.now()
    FROM (VALUES
        ('regulatory_pack_version',
         'pack_id',
         pg_catalog.to_jsonb(v_pack_id::text)),
        ('regulatory_pack_version',
         'version_number',
         pg_catalog.to_jsonb(1)),
        ('regulatory_pack_version',
         'effective_from',
         pg_catalog.to_jsonb('01-01-2026'::text)),
        ('regulatory_pack_version',
         'change_summary',
         pg_catalog.to_jsonb('Version 1, seeded by V64 (#511): the values of GN 675 of 2019 (as made, '
           'Bank of Tanzania copy) marked VERIFIED in docs/database/regulatory-erd.md '
           'and the languages of ADR 0060 W7, signed off by the owner on the #511 pull '
           'request. Keys not verified are left out (ADR 0060 Q15) except '
           'market_currency and market_timezone, which are cited to ISO 4217 and the '
           'IANA Time Zone Database, not to a regulator, and await owner sign-off (ERD '
           'Open items, item 1).'::text)),
        ('regulatory_pack_version',
         'status',
         pg_catalog.to_jsonb('APPROVED'::text)),
        ('regulatory_pack_version',
         'parameter_revision',
         pg_catalog.to_jsonb(1)),
        ('regulatory_parameter',
         'supported_languages',
         pg_catalog.jsonb_build_object(
             'value_type', 'LANGUAGE_LIST',
             'value', '["en","sw"]'::jsonb,
             'source_citation', 'ADR 0060 W7')),
        ('regulatory_parameter',
         'default_language',
         pg_catalog.jsonb_build_object(
             'value_type', 'LANGUAGE',
             'value', '"en"'::jsonb,
             'source_citation', 'ADR 0060 W7')),
        ('regulatory_parameter',
         'market_currency',
         pg_catalog.jsonb_build_object(
             'value_type', 'CURRENCY',
             'value', '"TZS"'::jsonb,
             'source_citation', 'ISO 4217')),
        ('regulatory_parameter',
         'market_timezone',
         pg_catalog.jsonb_build_object(
             'value_type', 'TIMEZONE',
             'value', '"Africa/Dar_es_Salaam"'::jsonb,
             'source_citation', 'IANA Time Zone Database')),
        ('regulatory_parameter',
         'financial_year_start',
         pg_catalog.jsonb_build_object(
             'value_type', 'MONTH_DAY',
             'value', '"01-01"'::jsonb,
             'source_citation', 'GN 675 of 2019, reg 51(3)')),
        ('regulatory_parameter',
         'min_core_capital_amount',
         pg_catalog.jsonb_build_object(
             'value_type', 'MONEY',
             'value', '{"amount":"200000000","currency":"TZS"}'::jsonb,
             'source_citation', 'GN 675 of 2019, reg 18(2)')),
        ('regulatory_parameter',
         'min_core_capital_to_total_assets_pct',
         pg_catalog.jsonb_build_object(
             'value_type', 'PERCENT',
             'value', '"8"'::jsonb,
             'source_citation', 'GN 675 of 2019, reg 18(3)(a)')),
        ('regulatory_parameter',
         'min_institutional_capital_to_total_assets_pct',
         pg_catalog.jsonb_build_object(
             'value_type', 'PERCENT',
             'value', '"6"'::jsonb,
             'source_citation', 'GN 675 of 2019, reg 18(3)(b)')),
        ('regulatory_parameter',
         'min_net_institutional_capital_to_total_assets_pct',
         pg_catalog.jsonb_build_object(
             'value_type', 'PERCENT',
             'value', '"6"'::jsonb,
             'source_citation', 'GN 675 of 2019, reg 18(3)(c)')),
        ('regulatory_parameter',
         'min_liquidity_ratio_pct',
         pg_catalog.jsonb_build_object(
             'value_type', 'PERCENT',
             'value', '"15"'::jsonb,
             'source_citation', 'GN 675 of 2019, reg 46(1)')),
        ('regulatory_parameter',
         'max_external_borrowing_to_total_assets_pct',
         pg_catalog.jsonb_build_object(
             'value_type', 'PERCENT',
             'value', '"25"'::jsonb,
             'source_citation', 'GN 675 of 2019, reg 48(1)(b)'))
    ) AS c(table_affected, column_affected, new_value);
END $$;

-- Pack 3 of 4: KE-SASRA-DT (4 parameters, the digest of the version below).
DO $$
DECLARE
    v_author UUID := '00000000-0000-0000-0511-000000000001'::uuid;
    v_approver UUID := '00000000-0000-0000-0511-000000000002'::uuid;
    v_digest TEXT := 'b0b4a47fd4aac97de8f8d227eb9f80e4a9e5bb82a965213c123f83976aa47e50';
    v_pack_id UUID;
    v_version_id UUID;
BEGIN
    INSERT INTO public.regulatory_pack (
        pack_code, market_code, regulator, licence_class, name, status,
        created_at, created_by, updated_at, updated_by
    ) VALUES (
        'KE-SASRA-DT', 'KE', 'SASRA', 'DT',
        'Kenya deposit-taking Sacco societies (LN 95 of 2010)', 'ACTIVE',
        pg_catalog.now(), v_author, pg_catalog.now(), v_author
    )
    RETURNING id INTO v_pack_id;

    INSERT INTO public.regulatory_pack_version (
        pack_id, version_number, status, effective_from, effective_to, change_summary,
        parameter_revision, content_digest, proposed_by, submitted_by, submitted_at,
        approved_by, approved_at, created_at, created_by, updated_at, updated_by
    ) VALUES (
        v_pack_id, 1, 'APPROVED', DATE '2026-01-01', NULL,
        'Version 1, seeded by V64 (#511): the languages of ADR 0060 W7 and the market currency '
        'and time zone only. LN 95 of 2010 could not be read, so no prudential value is seeded '
        '(ADR 0060 Q15); a later version adds them through the lifecycle.',
        1, v_digest, v_author, v_author, pg_catalog.now(),
        v_approver, pg_catalog.now(), pg_catalog.now(), v_author, pg_catalog.now(), v_approver
    )
    RETURNING id INTO v_version_id;

    INSERT INTO public.regulatory_parameter (
        pack_version_id, parameter_revision, parameter_key, value_type, value,
        source_citation, created_at, created_by
    ) VALUES
        (v_version_id, 1, 'supported_languages', 'LANGUAGE_LIST',
         '["en"]'::jsonb, 'ADR 0060 W7', pg_catalog.now(), v_author),
        (v_version_id, 1, 'default_language', 'LANGUAGE',
         '"en"'::jsonb, 'ADR 0060 W7', pg_catalog.now(), v_author),
        (v_version_id, 1, 'market_currency', 'CURRENCY',
         '"KES"'::jsonb, 'ISO 4217', pg_catalog.now(), v_author),
        (v_version_id, 1, 'market_timezone', 'TIMEZONE',
         '"Africa/Nairobi"'::jsonb, 'IANA Time Zone Database', pg_catalog.now(), v_author);

    INSERT INTO public.regulatory_pack_version_transition_log (
        entity_id, transition_name, status_from, status_to, created_at, created_by,
        updated_at, updated_by, metadata_jsonb, reason
    ) VALUES
        (v_version_id, 'PROPOSE', 'DRAFT', 'DRAFT',
         pg_catalog.clock_timestamp(), v_author, pg_catalog.clock_timestamp(), v_author,
         pg_catalog.jsonb_build_object('versionNumber', 1, 'parameterRevision', 1,
             'parameterCount', 4), NULL),
        (v_version_id, 'SUBMIT', 'DRAFT', 'PENDING_APPROVAL',
         pg_catalog.clock_timestamp(), v_author, pg_catalog.clock_timestamp(), v_author,
         pg_catalog.jsonb_build_object('contentDigest', v_digest, 'parameterRevision', 1),
         NULL),
        (v_version_id, 'APPROVE', 'PENDING_APPROVAL', 'APPROVED',
         pg_catalog.clock_timestamp(), v_approver, pg_catalog.clock_timestamp(), v_approver,
         pg_catalog.jsonb_build_object('contentDigest', v_digest, 'parameterRevision', 1),
         NULL);

    INSERT INTO public.configuration_change (
        organisation_id, actor_type, actor_user_id, approved_by, branch_id, module,
        entity_type, entity_id, table_affected, column_affected, change_kind, old_value,
        new_value, value_masked, occurred_at, request_id, created_at
    )
    SELECT '00000000-0000-0000-0000-000000000000'::uuid, 'MIGRATION', NULL, v_approver, NULL,
           'regulatory', 'REGULATORY_PACK_VERSION', v_version_id, c.table_affected,
           c.column_affected, 'ADD', NULL, c.new_value, FALSE, pg_catalog.now(), NULL,
           pg_catalog.now()
    FROM (VALUES
        ('regulatory_pack_version',
         'pack_id',
         pg_catalog.to_jsonb(v_pack_id::text)),
        ('regulatory_pack_version',
         'version_number',
         pg_catalog.to_jsonb(1)),
        ('regulatory_pack_version',
         'effective_from',
         pg_catalog.to_jsonb('01-01-2026'::text)),
        ('regulatory_pack_version',
         'change_summary',
         pg_catalog.to_jsonb('Version 1, seeded by V64 (#511): the languages of ADR 0060 W7 and the market currency '
           'and time zone only. LN 95 of 2010 could not be read, so no prudential value is seeded '
           '(ADR 0060 Q15); a later version adds them through the lifecycle.'::text)),
        ('regulatory_pack_version',
         'status',
         pg_catalog.to_jsonb('APPROVED'::text)),
        ('regulatory_pack_version',
         'parameter_revision',
         pg_catalog.to_jsonb(1)),
        ('regulatory_parameter',
         'supported_languages',
         pg_catalog.jsonb_build_object(
             'value_type', 'LANGUAGE_LIST',
             'value', '["en"]'::jsonb,
             'source_citation', 'ADR 0060 W7')),
        ('regulatory_parameter',
         'default_language',
         pg_catalog.jsonb_build_object(
             'value_type', 'LANGUAGE',
             'value', '"en"'::jsonb,
             'source_citation', 'ADR 0060 W7')),
        ('regulatory_parameter',
         'market_currency',
         pg_catalog.jsonb_build_object(
             'value_type', 'CURRENCY',
             'value', '"KES"'::jsonb,
             'source_citation', 'ISO 4217')),
        ('regulatory_parameter',
         'market_timezone',
         pg_catalog.jsonb_build_object(
             'value_type', 'TIMEZONE',
             'value', '"Africa/Nairobi"'::jsonb,
             'source_citation', 'IANA Time Zone Database'))
    ) AS c(table_affected, column_affected, new_value);
END $$;

-- Pack 4 of 4: KE-SASRA-NWDT (10 parameters, the digest of the version below).
DO $$
DECLARE
    v_author UUID := '00000000-0000-0000-0511-000000000001'::uuid;
    v_approver UUID := '00000000-0000-0000-0511-000000000002'::uuid;
    v_digest TEXT := '604f7e11329fc08c0518da96303a5a981e8423db7e685ac2cd0c372c1142d1f5';
    v_pack_id UUID;
    v_version_id UUID;
BEGIN
    INSERT INTO public.regulatory_pack (
        pack_code, market_code, regulator, licence_class, name, status,
        created_at, created_by, updated_at, updated_by
    ) VALUES (
        'KE-SASRA-NWDT', 'KE', 'SASRA', 'NWDT',
        'Kenya specified non-deposit-taking Sacco societies (LN 82 of 2020)', 'ACTIVE',
        pg_catalog.now(), v_author, pg_catalog.now(), v_author
    )
    RETURNING id INTO v_pack_id;

    INSERT INTO public.regulatory_pack_version (
        pack_id, version_number, status, effective_from, effective_to, change_summary,
        parameter_revision, content_digest, proposed_by, submitted_by, submitted_at,
        approved_by, approved_at, created_at, created_by, updated_at, updated_by
    ) VALUES (
        v_pack_id, 1, 'APPROVED', DATE '2026-01-01', NULL,
        'Version 1, seeded by V64 (#511): the values of LN 82 of 2020 (as made, '
        'Kenya Gazette Supplement No. 67) marked VERIFIED in '
        'docs/database/regulatory-erd.md and the languages of ADR 0060 W7, signed '
        'off by the owner on the #511 pull request. Keys not verified are left out '
        '(ADR 0060 Q15) except market_currency and market_timezone, which are cited '
        'to ISO 4217 and the IANA Time Zone Database, not to a regulator, and await '
        'owner sign-off (ERD Open items, item 1).',
        1, v_digest, v_author, v_author, pg_catalog.now(),
        v_approver, pg_catalog.now(), pg_catalog.now(), v_author, pg_catalog.now(), v_approver
    )
    RETURNING id INTO v_version_id;

    INSERT INTO public.regulatory_parameter (
        pack_version_id, parameter_revision, parameter_key, value_type, value,
        source_citation, created_at, created_by
    ) VALUES
        (v_version_id, 1, 'supported_languages', 'LANGUAGE_LIST',
         '["en"]'::jsonb, 'ADR 0060 W7', pg_catalog.now(), v_author),
        (v_version_id, 1, 'default_language', 'LANGUAGE',
         '"en"'::jsonb, 'ADR 0060 W7', pg_catalog.now(), v_author),
        (v_version_id, 1, 'market_currency', 'CURRENCY',
         '"KES"'::jsonb, 'ISO 4217', pg_catalog.now(), v_author),
        (v_version_id, 1, 'market_timezone', 'TIMEZONE',
         '"Africa/Nairobi"'::jsonb, 'IANA Time Zone Database', pg_catalog.now(), v_author),
        (v_version_id, 1, 'min_core_capital_amount', 'MONEY',
         '{"amount":"5000000","currency":"KES"}'::jsonb, 'LN 82 of 2020, reg 11(1)(a)', pg_catalog.now(), v_author),
        (v_version_id, 1, 'min_core_capital_to_total_assets_pct', 'PERCENT',
         '"8"'::jsonb, 'LN 82 of 2020, reg 11(1)(b)', pg_catalog.now(), v_author),
        (v_version_id, 1, 'min_core_capital_to_deposits_pct', 'PERCENT',
         '"5"'::jsonb, 'LN 82 of 2020, reg 11(1)(c)', pg_catalog.now(), v_author),
        (v_version_id, 1, 'min_retained_and_reserves_share_of_core_capital_pct', 'PERCENT',
         '"50"'::jsonb, 'LN 82 of 2020, reg 11(1)(b) proviso', pg_catalog.now(), v_author),
        (v_version_id, 1, 'min_liquidity_ratio_pct', 'PERCENT',
         '"10"'::jsonb, 'LN 82 of 2020, reg 14(3)', pg_catalog.now(), v_author),
        (v_version_id, 1, 'max_external_borrowing_to_total_assets_pct', 'PERCENT',
         '"25"'::jsonb, 'LN 82 of 2020, reg 35(1)', pg_catalog.now(), v_author);

    INSERT INTO public.regulatory_pack_version_transition_log (
        entity_id, transition_name, status_from, status_to, created_at, created_by,
        updated_at, updated_by, metadata_jsonb, reason
    ) VALUES
        (v_version_id, 'PROPOSE', 'DRAFT', 'DRAFT',
         pg_catalog.clock_timestamp(), v_author, pg_catalog.clock_timestamp(), v_author,
         pg_catalog.jsonb_build_object('versionNumber', 1, 'parameterRevision', 1,
             'parameterCount', 10), NULL),
        (v_version_id, 'SUBMIT', 'DRAFT', 'PENDING_APPROVAL',
         pg_catalog.clock_timestamp(), v_author, pg_catalog.clock_timestamp(), v_author,
         pg_catalog.jsonb_build_object('contentDigest', v_digest, 'parameterRevision', 1),
         NULL),
        (v_version_id, 'APPROVE', 'PENDING_APPROVAL', 'APPROVED',
         pg_catalog.clock_timestamp(), v_approver, pg_catalog.clock_timestamp(), v_approver,
         pg_catalog.jsonb_build_object('contentDigest', v_digest, 'parameterRevision', 1),
         NULL);

    INSERT INTO public.configuration_change (
        organisation_id, actor_type, actor_user_id, approved_by, branch_id, module,
        entity_type, entity_id, table_affected, column_affected, change_kind, old_value,
        new_value, value_masked, occurred_at, request_id, created_at
    )
    SELECT '00000000-0000-0000-0000-000000000000'::uuid, 'MIGRATION', NULL, v_approver, NULL,
           'regulatory', 'REGULATORY_PACK_VERSION', v_version_id, c.table_affected,
           c.column_affected, 'ADD', NULL, c.new_value, FALSE, pg_catalog.now(), NULL,
           pg_catalog.now()
    FROM (VALUES
        ('regulatory_pack_version',
         'pack_id',
         pg_catalog.to_jsonb(v_pack_id::text)),
        ('regulatory_pack_version',
         'version_number',
         pg_catalog.to_jsonb(1)),
        ('regulatory_pack_version',
         'effective_from',
         pg_catalog.to_jsonb('01-01-2026'::text)),
        ('regulatory_pack_version',
         'change_summary',
         pg_catalog.to_jsonb('Version 1, seeded by V64 (#511): the values of LN 82 of 2020 (as made, '
           'Kenya Gazette Supplement No. 67) marked VERIFIED in '
           'docs/database/regulatory-erd.md and the languages of ADR 0060 W7, signed '
           'off by the owner on the #511 pull request. Keys not verified are left out '
           '(ADR 0060 Q15) except market_currency and market_timezone, which are cited '
           'to ISO 4217 and the IANA Time Zone Database, not to a regulator, and await '
           'owner sign-off (ERD Open items, item 1).'::text)),
        ('regulatory_pack_version',
         'status',
         pg_catalog.to_jsonb('APPROVED'::text)),
        ('regulatory_pack_version',
         'parameter_revision',
         pg_catalog.to_jsonb(1)),
        ('regulatory_parameter',
         'supported_languages',
         pg_catalog.jsonb_build_object(
             'value_type', 'LANGUAGE_LIST',
             'value', '["en"]'::jsonb,
             'source_citation', 'ADR 0060 W7')),
        ('regulatory_parameter',
         'default_language',
         pg_catalog.jsonb_build_object(
             'value_type', 'LANGUAGE',
             'value', '"en"'::jsonb,
             'source_citation', 'ADR 0060 W7')),
        ('regulatory_parameter',
         'market_currency',
         pg_catalog.jsonb_build_object(
             'value_type', 'CURRENCY',
             'value', '"KES"'::jsonb,
             'source_citation', 'ISO 4217')),
        ('regulatory_parameter',
         'market_timezone',
         pg_catalog.jsonb_build_object(
             'value_type', 'TIMEZONE',
             'value', '"Africa/Nairobi"'::jsonb,
             'source_citation', 'IANA Time Zone Database')),
        ('regulatory_parameter',
         'min_core_capital_amount',
         pg_catalog.jsonb_build_object(
             'value_type', 'MONEY',
             'value', '{"amount":"5000000","currency":"KES"}'::jsonb,
             'source_citation', 'LN 82 of 2020, reg 11(1)(a)')),
        ('regulatory_parameter',
         'min_core_capital_to_total_assets_pct',
         pg_catalog.jsonb_build_object(
             'value_type', 'PERCENT',
             'value', '"8"'::jsonb,
             'source_citation', 'LN 82 of 2020, reg 11(1)(b)')),
        ('regulatory_parameter',
         'min_core_capital_to_deposits_pct',
         pg_catalog.jsonb_build_object(
             'value_type', 'PERCENT',
             'value', '"5"'::jsonb,
             'source_citation', 'LN 82 of 2020, reg 11(1)(c)')),
        ('regulatory_parameter',
         'min_retained_and_reserves_share_of_core_capital_pct',
         pg_catalog.jsonb_build_object(
             'value_type', 'PERCENT',
             'value', '"50"'::jsonb,
             'source_citation', 'LN 82 of 2020, reg 11(1)(b) proviso')),
        ('regulatory_parameter',
         'min_liquidity_ratio_pct',
         pg_catalog.jsonb_build_object(
             'value_type', 'PERCENT',
             'value', '"10"'::jsonb,
             'source_citation', 'LN 82 of 2020, reg 14(3)')),
        ('regulatory_parameter',
         'max_external_borrowing_to_total_assets_pct',
         pg_catalog.jsonb_build_object(
             'value_type', 'PERCENT',
             'value', '"25"'::jsonb,
             'source_citation', 'LN 82 of 2020, reg 35(1)'))
    ) AS c(table_affected, column_affected, new_value);
END $$;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions: each pack, its version, parameters, transition log and change rows are as
-- seeded. A failure names a pack code, never a value.
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    want RECORD;
    v_author CONSTANT UUID := '00000000-0000-0000-0511-000000000001';
    v_approver CONSTANT UUID := '00000000-0000-0000-0511-000000000002';
    v_pack_id UUID;
    v_version_id UUID;
    v_count BIGINT;
BEGIN
    SELECT pg_catalog.count(*) INTO v_count
    FROM public.regulatory_pack p
    WHERE p.pack_code IN ('TZ-TCDC-TIER3A', 'TZ-TCDC-TIER3B', 'KE-SASRA-DT', 'KE-SASRA-NWDT')
      AND p.status = 'ACTIVE';
    IF v_count <> 4 THEN
        RAISE EXCEPTION 'V64 post-condition failed: expected four ACTIVE seeded packs, found %',
            v_count;
    END IF;

    FOR want IN
        SELECT * FROM (VALUES
        ('TZ-TCDC-TIER3A', '8a5592566da35cc6d0454cc10c408307b8bbea36d31a3276e148fd25649c675e', 11),
        ('TZ-TCDC-TIER3B', 'eb862d344772cc226500794a2119db8200ea4f54ccf4a4c90ec9b5a046fd4091', 11),
        ('KE-SASRA-DT', 'b0b4a47fd4aac97de8f8d227eb9f80e4a9e5bb82a965213c123f83976aa47e50', 4),
        ('KE-SASRA-NWDT', '604f7e11329fc08c0518da96303a5a981e8423db7e685ac2cd0c372c1142d1f5', 10)
        ) AS w (pack_code, digest, parameters)
    LOOP
        SELECT p.id INTO v_pack_id
        FROM public.regulatory_pack p
        WHERE p.pack_code = want.pack_code;

        SELECT pg_catalog.count(*) INTO v_count
        FROM public.regulatory_pack_version v
        WHERE v.pack_id = v_pack_id;
        IF v_count <> 1 THEN
            RAISE EXCEPTION 'V64 post-condition failed: % does not have exactly one version',
                want.pack_code;
        END IF;

        SELECT v.id INTO v_version_id
        FROM public.regulatory_pack_version v
        WHERE v.pack_id = v_pack_id;
        IF NOT EXISTS (
            SELECT 1 FROM public.regulatory_pack_version v
            WHERE v.id = v_version_id
              AND v.version_number = 1
              AND v.status = 'APPROVED'
              AND v.parameter_revision = 1
              AND v.effective_from = DATE '2026-01-01'
              AND v.effective_to IS NULL
              AND v.content_digest::text = want.digest
              AND v.proposed_by = v_author
              AND v.submitted_by = v_author
              AND v.approved_by = v_approver
        ) THEN
            RAISE EXCEPTION 'V64 post-condition failed: version 1 of % is not as seeded',
                want.pack_code;
        END IF;

        SELECT pg_catalog.count(*) INTO v_count
        FROM public.regulatory_parameter r
        WHERE r.pack_version_id = v_version_id AND r.parameter_revision = 1;
        IF v_count <> want.parameters THEN
            RAISE EXCEPTION 'V64 post-condition failed: % has % parameters, expected %',
                want.pack_code, v_count, want.parameters;
        END IF;
        IF EXISTS (
            SELECT 1 FROM public.regulatory_parameter r
            WHERE r.pack_version_id = v_version_id
              AND (r.parameter_revision <> 1
                   OR pg_catalog.char_length(r.source_citation) < 1
                   OR r.source_citation !~ '[^[:space:]]')
        ) THEN
            RAISE EXCEPTION 'V64 post-condition failed: a parameter of % is not at revision 1 '
                'with a citation', want.pack_code;
        END IF;

        SELECT pg_catalog.count(*) INTO v_count
        FROM public.regulatory_pack_version_transition_log l
        WHERE l.entity_id = v_version_id;
        IF v_count <> 3 THEN
            RAISE EXCEPTION 'V64 post-condition failed: % has % transition rows, expected 3',
                want.pack_code, v_count;
        END IF;
        SELECT pg_catalog.count(*) INTO v_count
        FROM public.regulatory_pack_version_transition_log l
        WHERE l.entity_id = v_version_id
          AND l.transition_name = 'APPROVE'
          AND l.status_from = 'PENDING_APPROVAL'
          AND l.status_to = 'APPROVED'
          AND l.created_by = v_approver
          AND l.metadata_jsonb = pg_catalog.jsonb_build_object(
              'contentDigest', want.digest, 'parameterRevision', 1);
        IF v_count <> 1 THEN
            RAISE EXCEPTION 'V64 post-condition failed: % does not have one APPROVE row as '
                'seeded', want.pack_code;
        END IF;

        SELECT pg_catalog.count(*) INTO v_count
        FROM public.configuration_change c
        WHERE c.entity_type = 'REGULATORY_PACK_VERSION'
          AND c.entity_id = v_version_id
          AND c.organisation_id = '00000000-0000-0000-0000-000000000000'
          AND c.actor_type = 'MIGRATION'
          AND c.approved_by = v_approver
          AND c.change_kind = 'ADD'
          AND c.module = 'regulatory';
        IF v_count <> 6 + want.parameters THEN
            RAISE EXCEPTION 'V64 post-condition failed: % has % change rows, expected %',
                want.pack_code, v_count, 6 + want.parameters;
        END IF;
    END LOOP;

    SELECT pg_catalog.count(*) INTO v_count
    FROM public.configuration_change c
    WHERE c.entity_type = 'REGULATORY_PACK_VERSION'
      AND c.approved_by = v_approver
      AND c.actor_type = 'MIGRATION';
    IF v_count <> 60 THEN
        RAISE EXCEPTION 'V64 post-condition failed: expected 60 seeded change rows, found %',
            v_count;
    END IF;
END $$;
