-- The Kenyan legal values of the member module, as the next version of KE-SASRA-DT and
-- KE-SASRA-NWDT (ADR 0060 Q19; ADR 0062 P3 and P13). The owner reviewed the values on 25-12-2026
-- and decided that the platform ships them, to tenants already live too: that sign-off stands in
-- for the two platform people, as it did for V64 and V66. A later change is a new version, proposed
-- and approved on the platform pack routes.
--
-- WHAT IT ADDS to each pack:
--   * max_exit_notice_days: 60 (LN 95 of 2010, reg 22(3); LN 82 of 2020, reg 23(6));
--   * min_dormancy_months: 6 for deposit-taking (LN 95, reg 27(1)), 12 for the other pack (LN 82,
--     reg 27(1));
--   * entity_required_documents: ADMISSION_PERMISSION, the general meeting's resolution
--     (Co-operative Societies Act, Cap. 490, s.16).
--
-- OVER WHATEVER VERSION IS THERE. A live installation may hold versions its platform people
-- published, so the predecessor is the pack's open approved version, whatever its number. Its
-- parameters are copied unchanged. A limit it states is kept, and ADMISSION_PERMISSION joins
-- a document list it already has. A pack that states all three is left alone, which makes a second
-- run harmless.
--
-- THE START DATE IS WORKED OUT HERE, so that no tenant's past is rewritten (ADR 0060 Q2): the
-- latest of 02-01-2027, the day after the predecessor starts, the day after the UTC date, and the
-- day after the greatest business date of any tenant bound to the pack. The content digest covers
-- the date, so it is computed here too, over the canonical text PackVersionDigest digests. The
-- same function must first reproduce the predecessor's stored digest; a pack where it does not, or
-- one with no open approved version, is left as it is with a WARNING, never a failed upgrade
-- (docs/operations/publish-bylaw-limits.md).
--
-- Version, parameters, transition log and change rows have V66's shape, by its two sentinels (ADR
-- 0060 Q1), and there is no audit_event row (D9). Data only: no table, constraint, grant,
-- permission or trigger, and the one function is session-local and dropped at the end. One
-- transaction, lock_timeout 5 s.

SET LOCAL lock_timeout = '5s';

-- No business date moves and no tenant is bound between reading the dates and committing the start.
LOCK TABLE public.business_date, public.organisation_regulatory_binding IN SHARE MODE;

-- CanonicalJson.write in SQL: object keys sorted by code unit, no spaces, array order kept.
CREATE FUNCTION pg_temp.v93_canonical(p_value JSONB) RETURNS TEXT
LANGUAGE plpgsql IMMUTABLE AS $$
BEGIN
    CASE pg_catalog.jsonb_typeof(p_value)
        WHEN 'object' THEN
            RETURN '{' || COALESCE((
                SELECT pg_catalog.string_agg(
                    pg_catalog.to_jsonb(e.key)::text || ':' || pg_temp.v93_canonical(e.value),
                    ',' ORDER BY e.key COLLATE "C")
                FROM pg_catalog.jsonb_each(p_value) AS e), '') || '}';
        WHEN 'array' THEN
            RETURN '[' || COALESCE((
                SELECT pg_catalog.string_agg(pg_temp.v93_canonical(e.item), ',' ORDER BY e.place)
                FROM pg_catalog.jsonb_array_elements(p_value)
                    WITH ORDINALITY AS e (item, place)), '') || ']';
        ELSE
            RETURN p_value::text;
    END CASE;
END $$;

-- PackVersionDigest.of over the version's stored rows.
CREATE FUNCTION pg_temp.v93_digest(p_version UUID) RETURNS TEXT
LANGUAGE sql STABLE AS $$
    SELECT pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(
        pg_temp.v93_canonical(pg_catalog.jsonb_build_object(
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
    v_act CONSTANT TEXT := 'Co-operative Societies Act, Cap. 490, s.16';
    v_summary CONSTANT TEXT :=
        'Seeded by V100 (ADR 0060 Q19): the version before it, plus the legal limits on exit notice '
        'and dormancy, and the permission a group or company needs to join. Reviewed by the owner '
        'on 25-12-2026.';
    v_seed RECORD;
    v_old RECORD;
    v_from DATE;
    v_number INTEGER;
    v_new UUID;
    v_digest TEXT;
    v_parameters INTEGER;
BEGIN
    IF EXISTS (SELECT 1 FROM public.user_account WHERE id IN (v_author, v_approver)) THEN
        RAISE EXCEPTION 'V100: a seeding sentinel is a user account; sentinels are never users';
    END IF;

    FOR v_seed IN
        SELECT s.pack_code, s.notice_citation, s.dormancy, s.dormancy_citation FROM (VALUES
            ('KE-SASRA-DT', 'LN 95 of 2010, reg 22(3)', 6, 'LN 95 of 2010, reg 27(1)'),
            ('KE-SASRA-NWDT', 'LN 82 of 2020, reg 23(6)', 12, 'LN 82 of 2020, reg 27(1)')
        ) AS s (pack_code, notice_citation, dormancy, dormancy_citation)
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
        IF v_old.id IS NULL OR pg_temp.v93_digest(v_old.id) <> v_old.content_digest THEN
            RAISE WARNING 'V100 left % as it is: it has no open approved version whose content '
                'digest can be reproduced. Propose the values on the platform pack routes instead; '
                'see docs/operations/publish-bylaw-limits.md.', v_seed.pack_code;
            CONTINUE;
        END IF;

        CONTINUE WHEN (
            SELECT pg_catalog.count(*) = 3
            FROM public.regulatory_parameter r
            WHERE r.pack_version_id = v_old.id
              AND r.parameter_revision = v_old.parameter_revision
              AND (r.parameter_key IN ('max_exit_notice_days', 'min_dormancy_months')
                   OR (r.parameter_key = 'entity_required_documents'
                       AND r.value @> '["ADMISSION_PERMISSION"]'::jsonb)));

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
               CASE WHEN a.type = 'ENUM' AND r.value IS NOT NULL
                         AND NOT r.value @> a.value THEN r.value || a.value
                    ELSE COALESCE(r.value, a.value) END,
               CASE WHEN a.type = 'ENUM' AND r.value IS NOT NULL
                         AND NOT r.value @> a.value
                    THEN pg_catalog.left(r.source_citation || '; ' || a.citation, 500)
                    ELSE COALESCE(r.source_citation, a.citation) END,
               pg_catalog.now(), v_author
        FROM (
            SELECT * FROM public.regulatory_parameter o
            WHERE o.pack_version_id = v_old.id
              AND o.parameter_revision = v_old.parameter_revision
        ) AS r
        FULL JOIN (VALUES
            ('max_exit_notice_days', 'INTEGER', '60'::jsonb, v_seed.notice_citation),
            ('min_dormancy_months', 'INTEGER', pg_catalog.to_jsonb(v_seed.dormancy),
             v_seed.dormancy_citation),
            ('entity_required_documents', 'ENUM', '["ADMISSION_PERMISSION"]'::jsonb, v_act)
        ) AS a (key, type, value, citation) ON a.key = r.parameter_key;
        GET DIAGNOSTICS v_parameters = ROW_COUNT;

        v_digest := pg_temp.v93_digest(v_new);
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

DROP FUNCTION pg_temp.v93_digest(UUID);
DROP FUNCTION pg_temp.v93_canonical(JSONB);
