-- Readiness follow-up 11 (E0 readiness report; ADR 0060 Q18): the application role cannot rewrite
-- a pack version's lifecycle. Design authority: docs/database/regulatory-erd.md (to be amended with
-- this change) and ADR 0060 Q18 (text lands with the ADR wave). This migration removes the
-- application role's UPDATE on the nine lifecycle columns of regulatory_pack_version that V59
-- granted it, and routes every lifecycle write that remains through two SECURITY DEFINER functions
-- in the dedicated schema regulatory_lifecycle:
--   * regulatory_lifecycle.prepare_pack_version: the preparation acts (amend, submit, withdraw,
--     return, reject), each a transition the function names, never one out of APPROVED, SUPERSEDED,
--     REJECTED or CANCELLED;
--   * regulatory_lifecycle.approve_pack_version: approval, and the supersession of the open
--     approved predecessor, in ONE call, so a role cannot supersede alone and leave a gap.
--
-- WHAT THE RESIDUAL BECOMES. A stolen application role can no longer reopen a superseded
-- predecessor, cancel an approved version, re-point an approved revision or digest, or rewrite
-- approved_by, approved_at or effective_to by a direct statement. It can still propose and approve
-- a future-dated version through the functions (the database cannot tell a platform person from the
-- role). The owner and a superuser bypass all of it, as with V46.
--
-- WHY A DEFINER FUNCTION. ADR 0024 governs triggers; it does not forbid SECURITY DEFINER. A definer
-- function gives the application role no right beyond these two statements, because the role holds
-- no UPDATE on the columns it moves. The functions live in regulatory_lifecycle, which is not
-- public, so jOOQ codegen (inputSchema public) generates no routine for them. The functions write
-- the row only; the Kotlin services keep writing the transition log, the audit row and the change
-- rows through the transition executor in the same transaction (ADR 0060 D9).
--
-- GRANTS AFTER THIS MIGRATION (the application role):
--   * regulatory_pack_version: SELECT, INSERT (table); UPDATE (updated_at, updated_by, row_version)
--     only, which keeps the FOR UPDATE row locks the services take (a locking read needs UPDATE on
--     at least one column). The nine lifecycle columns are revoked.
--   * schema regulatory_lifecycle: USAGE; EXECUTE on the two functions; PUBLIC has neither.
-- INSERT is unchanged in this migration: narrowing it to draft columns (ADR 0060 Q18, optional) is
-- not part of item 11 as the owner decided it, so a version can still be inserted whole.
--
-- Preconditions refuse before any write: the application role exists; the schema does not exist;
-- the table is owned by the migrating role (a schema owner or table owner outside it would bypass
-- the revocation); and the application role holds exactly the V59 column UPDATE set.
-- Post-conditions re-read the catalogue. No trigger, no table, no data. One transaction under a 5 s
-- lock timeout. Not idempotent: CREATE SCHEMA without IF NOT EXISTS (V43's precedent). A rolling
-- deploy's old instance fails its direct UPDATE with SQLSTATE 42501 until it is replaced; that is
-- fail-safe, as V38's CHECK was. Pre- and post-conditions are asserted in-file.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    col text;
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V68: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname = 'regulatory_lifecycle') THEN
        RAISE EXCEPTION 'V68: the schema regulatory_lifecycle already exists; it was not created '
            'by this migration';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_class c
        WHERE c.oid = 'public.regulatory_pack_version'::regclass
          AND pg_catalog.pg_get_userbyid(c.relowner) = current_user
    ) THEN
        RAISE EXCEPTION 'V68: public.regulatory_pack_version is not owned by the migrating role; '
            'transfer it to that role before this migration (ALTER TABLE ... OWNER TO)';
    END IF;
    FOREACH col IN ARRAY ARRAY['status', 'status_reason', 'effective_to', 'parameter_revision',
        'content_digest', 'submitted_by', 'submitted_at', 'approved_by', 'approved_at',
        'updated_at', 'updated_by', 'row_version'] LOOP
        IF NOT pg_catalog.has_column_privilege(app_role, 'public.regulatory_pack_version', col,
            'UPDATE') THEN
            RAISE EXCEPTION 'V68: % lacks the V59 column UPDATE on regulatory_pack_version.%',
                app_role, col;
        END IF;
    END LOOP;
    IF pg_catalog.has_table_privilege(app_role, 'public.regulatory_pack_version', 'UPDATE') THEN
        RAISE EXCEPTION 'V68: % holds a table-level UPDATE on regulatory_pack_version, not the V59 '
            'column set', app_role;
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- The schema and the two functions
-- ---------------------------------------------------------------------------------------------

CREATE SCHEMA regulatory_lifecycle;
REVOKE ALL ON SCHEMA regulatory_lifecycle FROM PUBLIC;

-- prepare_pack_version: the preparation acts. The transition, the version and its revision are
-- checked under the version's FOR UPDATE lock; a stale call (the row changed since it was read)
-- returns no row, which the service reports as 409 stale. A refused call raises 42501 and writes
-- nothing; the message names no value.
CREATE FUNCTION regulatory_lifecycle.prepare_pack_version(
    p_id UUID,
    p_row_version BIGINT,
    p_status_from TEXT,
    p_status_to TEXT,
    p_status_reason TEXT,
    p_parameter_revision INTEGER,
    p_content_digest TEXT,
    p_submitted_by UUID,
    p_submitted_at TIMESTAMPTZ,
    p_updated_at TIMESTAMPTZ,
    p_updated_by UUID
)
RETURNS SETOF public.regulatory_pack_version
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog, public, pg_temp
AS $$
DECLARE
    v public.regulatory_pack_version;
BEGIN
    IF p_status_from IS NULL OR p_status_to IS NULL
        OR (p_status_from, p_status_to) NOT IN (
            ('DRAFT', 'DRAFT'),
            ('DRAFT', 'PENDING_APPROVAL'),
            ('DRAFT', 'CANCELLED'),
            ('PENDING_APPROVAL', 'DRAFT'),
            ('PENDING_APPROVAL', 'REJECTED'))
    THEN
        RAISE EXCEPTION USING ERRCODE = '42501',
            MESSAGE = 'regulatory_lifecycle: not a preparation transition of a pack version';
    END IF;

    SELECT * INTO v FROM public.regulatory_pack_version WHERE id = p_id FOR UPDATE;
    IF NOT FOUND OR v.row_version IS DISTINCT FROM p_row_version
        OR v.status IS DISTINCT FROM p_status_from
    THEN
        RETURN;
    END IF;

    -- The revision moves only up, and only by an amend (DRAFT to DRAFT); every other act keeps it.
    IF p_status_from = 'DRAFT' AND p_status_to = 'DRAFT' THEN
        IF p_parameter_revision IS NULL OR p_parameter_revision < v.parameter_revision THEN
            RAISE EXCEPTION USING ERRCODE = '42501',
                MESSAGE = 'regulatory_lifecycle: a pack version revision only moves up';
        END IF;
    ELSIF p_parameter_revision IS DISTINCT FROM v.parameter_revision THEN
        RAISE EXCEPTION USING ERRCODE = '42501',
            MESSAGE = 'regulatory_lifecycle: a preparation act does not change the revision';
    END IF;

    -- A draft carries no submission; a return clears the one it had.
    IF p_status_to = 'DRAFT' AND (p_content_digest IS NOT NULL OR p_submitted_by IS NOT NULL
        OR p_submitted_at IS NOT NULL)
    THEN
        RAISE EXCEPTION USING ERRCODE = '42501',
            MESSAGE = 'regulatory_lifecycle: a draft carries no submission';
    END IF;

    -- A rejection and a withdrawal keep the digest and submission they had.
    IF p_status_to IN ('REJECTED', 'CANCELLED')
        AND (p_content_digest IS DISTINCT FROM v.content_digest
            OR p_submitted_by IS DISTINCT FROM v.submitted_by
            OR p_submitted_at IS DISTINCT FROM v.submitted_at)
    THEN
        RAISE EXCEPTION USING ERRCODE = '42501',
            MESSAGE = 'regulatory_lifecycle: a refusal or withdrawal keeps the submission';
    END IF;

    UPDATE public.regulatory_pack_version
    SET status = p_status_to,
        status_reason = p_status_reason,
        parameter_revision = p_parameter_revision,
        content_digest = p_content_digest,
        submitted_by = p_submitted_by,
        submitted_at = p_submitted_at,
        updated_at = p_updated_at,
        updated_by = p_updated_by,
        row_version = v.row_version + 1
    WHERE id = p_id
    RETURNING * INTO v;

    RETURN NEXT v;
    RETURN;
END
$$;

-- approve_pack_version: approval and the supersession of the pack's open approved version, in one
-- call. The version must be PENDING_APPROVAL at p_row_version, its pack ACTIVE, and it must start
-- after today (ADR 0060 Q2): after the later of the UTC date and the greatest business date of any
-- tenant bound to the pack, so no bound tenant's past is rewritten. The predecessor, when there is
-- one, must be the approved version the caller named (its row version too), start before this one,
-- and be open or closed no earlier than the day before this one starts (a gapped predecessor is
-- refused, F3). It is closed the day before this one starts. Both rows are written here, the
-- predecessor first, so the exclusion constraint on approved windows sees it closed. A stale call
-- returns no row.
CREATE FUNCTION regulatory_lifecycle.approve_pack_version(
    p_id UUID,
    p_row_version BIGINT,
    p_predecessor_id UUID,
    p_predecessor_row_version BIGINT,
    p_approved_by UUID,
    p_approved_at TIMESTAMPTZ,
    p_updated_at TIMESTAMPTZ,
    p_updated_by UUID
)
RETURNS SETOF public.regulatory_pack_version
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = pg_catalog, public, pg_temp
AS $$
DECLARE
    v public.regulatory_pack_version;
    p public.regulatory_pack_version;
    v_today DATE;
    v_bound DATE;
    v_approved BIGINT;
BEGIN
    SELECT * INTO v FROM public.regulatory_pack_version WHERE id = p_id FOR UPDATE;
    IF NOT FOUND OR v.row_version IS DISTINCT FROM p_row_version
        OR v.status <> 'PENDING_APPROVAL'
    THEN
        RETURN;
    END IF;

    -- ADR 0060 Q2: never retroactive. The Kotlin service checks first; this binds a stolen role.
    v_today := (pg_catalog.now() AT TIME ZONE 'UTC')::date;
    SELECT pg_catalog.max(b.current_business_date) INTO v_bound
    FROM public.business_date b
    WHERE b.organisation_id IN (
        SELECT r.organisation_id FROM public.organisation_regulatory_binding r
        WHERE r.pack_id = v.pack_id AND r.status IN ('ACTIVE', 'ENDED'));
    IF v.effective_from <= GREATEST(v_today, COALESCE(v_bound, v_today)) THEN
        RAISE EXCEPTION USING ERRCODE = '42501',
            MESSAGE = 'regulatory_lifecycle: a pack version starts after the current date';
    END IF;

    -- The Kotlin service refuses a pack that is not ACTIVE first; a RETIRED pack takes no approval.
    IF NOT EXISTS (
        SELECT 1 FROM public.regulatory_pack WHERE id = v.pack_id AND status = 'ACTIVE')
    THEN
        RAISE EXCEPTION USING ERRCODE = '42501',
            MESSAGE = 'regulatory_lifecycle: the pack is not ACTIVE';
    END IF;

    SELECT pg_catalog.count(*) INTO v_approved FROM public.regulatory_pack_version
    WHERE pack_id = v.pack_id AND status = 'APPROVED';
    IF v_approved > 1 THEN
        RAISE EXCEPTION USING ERRCODE = '42501',
            MESSAGE = 'regulatory_lifecycle: a pack has more than one approved version';
    END IF;

    SELECT * INTO p FROM public.regulatory_pack_version
    WHERE pack_id = v.pack_id AND status = 'APPROVED'
    FOR UPDATE;
    IF FOUND THEN
        IF p_predecessor_id IS DISTINCT FROM p.id THEN
            RAISE EXCEPTION USING ERRCODE = '42501',
                MESSAGE = 'regulatory_lifecycle: the predecessor is not the open approved version';
        END IF;
        IF p.row_version IS DISTINCT FROM p_predecessor_row_version THEN
            RETURN;
        END IF;
        IF p.effective_from >= v.effective_from THEN
            RAISE EXCEPTION USING ERRCODE = '42501',
                MESSAGE = 'regulatory_lifecycle: the predecessor does not start before the version';
        END IF;
        -- A predecessor that is open (NULL) or closed no earlier than the day before the version
        -- is contiguous; a closed one that leaves a gap is refused (the Kotlin service's
        -- not_contiguous, defended here for a caller that skips the service).
        IF p.effective_to IS NOT NULL AND p.effective_to < v.effective_from - 1 THEN
            RAISE EXCEPTION USING ERRCODE = '42501',
                MESSAGE = 'regulatory_lifecycle: the predecessor leaves a gap before the version';
        END IF;
        UPDATE public.regulatory_pack_version
        SET status = 'SUPERSEDED',
            effective_to = v.effective_from - 1,
            updated_at = p_updated_at,
            updated_by = p_updated_by,
            row_version = p.row_version + 1
        WHERE id = p.id;
    ELSIF p_predecessor_id IS NOT NULL THEN
        RAISE EXCEPTION USING ERRCODE = '42501',
            MESSAGE = 'regulatory_lifecycle: a predecessor is named but the pack has none open';
    END IF;

    UPDATE public.regulatory_pack_version
    SET status = 'APPROVED',
        approved_by = p_approved_by,
        approved_at = p_approved_at,
        updated_at = p_updated_at,
        updated_by = p_updated_by,
        row_version = v.row_version + 1
    WHERE id = p_id
    RETURNING * INTO v;

    RETURN NEXT v;
    RETURN;
END
$$;

REVOKE ALL ON FUNCTION regulatory_lifecycle.prepare_pack_version(UUID, BIGINT, TEXT, TEXT, TEXT,
    INTEGER, TEXT, UUID, TIMESTAMPTZ, TIMESTAMPTZ, UUID) FROM PUBLIC;
REVOKE ALL ON FUNCTION regulatory_lifecycle.approve_pack_version(UUID, BIGINT, UUID, BIGINT, UUID,
    TIMESTAMPTZ, TIMESTAMPTZ, UUID) FROM PUBLIC;

COMMENT ON SCHEMA regulatory_lifecycle IS
    'The lifecycle write path of regulatory_pack_version (ADR 0060 Q18, issue follow-up 11). '
    'Not public: jOOQ does not generate its routines. Issue #503 follow-up 11.';
COMMENT ON FUNCTION regulatory_lifecycle.prepare_pack_version(UUID, BIGINT, TEXT, TEXT, TEXT,
    INTEGER, TEXT, UUID, TIMESTAMPTZ, TIMESTAMPTZ, UUID) IS
    'The preparation acts of a pack version (amend, submit, withdraw, return, reject), SECURITY '
    'DEFINER by ADR 0060 Q18. Writes the row only; the caller writes the log and the audit.';
COMMENT ON FUNCTION regulatory_lifecycle.approve_pack_version(UUID, BIGINT, UUID, BIGINT, UUID,
    TIMESTAMPTZ, TIMESTAMPTZ, UUID) IS
    'Approves a pending pack version and supersedes its open approved predecessor in one call, '
    'SECURITY DEFINER by ADR 0060 Q18, never retroactive (Q2). Writes the rows only.';

-- ---------------------------------------------------------------------------------------------
-- The grants: narrow the application role, then give it the two functions
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE UPDATE (status, status_reason, effective_to, parameter_revision, '
        'content_digest, submitted_by, submitted_at, approved_by, approved_at) '
        'ON TABLE public.regulatory_pack_version FROM %I', app_role);
    EXECUTE format('GRANT USAGE ON SCHEMA regulatory_lifecycle TO %I', app_role);
    EXECUTE format('GRANT EXECUTE ON FUNCTION regulatory_lifecycle.prepare_pack_version(UUID, '
        'BIGINT, TEXT, TEXT, TEXT, INTEGER, TEXT, UUID, TIMESTAMPTZ, TIMESTAMPTZ, UUID) TO %I',
        app_role);
    EXECUTE format('GRANT EXECUTE ON FUNCTION regulatory_lifecycle.approve_pack_version(UUID, '
        'BIGINT, UUID, BIGINT, UUID, TIMESTAMPTZ, TIMESTAMPTZ, UUID) TO %I', app_role);
END $$;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions: the catalogue says what the application role may now do
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    col text;
    fn regprocedure;
    cfg text;
    kept TEXT[] := ARRAY['updated_at', 'updated_by', 'row_version'];
BEGIN
    FOR col IN SELECT a.attname::text FROM pg_catalog.pg_attribute a
        WHERE a.attrelid = 'public.regulatory_pack_version'::regclass AND a.attnum > 0
          AND NOT a.attisdropped
    LOOP
        IF pg_catalog.has_column_privilege(app_role, 'public.regulatory_pack_version', col,
            'UPDATE') <> (col = ANY (kept))
        THEN
            RAISE EXCEPTION 'V68 post-condition failed: % holds the wrong UPDATE on '
                'regulatory_pack_version.%', app_role, col;
        END IF;
    END LOOP;
    IF pg_catalog.has_table_privilege(app_role, 'public.regulatory_pack_version', 'UPDATE')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.regulatory_pack_version', 'INSERT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.regulatory_pack_version', 'SELECT')
    THEN
        RAISE EXCEPTION 'V68 post-condition failed: % holds the wrong table privileges on '
            'regulatory_pack_version', app_role;
    END IF;

    IF NOT pg_catalog.has_schema_privilege(app_role, 'regulatory_lifecycle', 'USAGE')
        OR pg_catalog.has_schema_privilege(app_role, 'regulatory_lifecycle', 'CREATE')
    THEN
        RAISE EXCEPTION 'V68 post-condition failed: % must hold USAGE and not CREATE on '
            'regulatory_lifecycle', app_role;
    END IF;

    FOR fn IN SELECT 'regulatory_lifecycle.prepare_pack_version(uuid,bigint,text,text,text,'
            'integer,text,uuid,timestamptz,timestamptz,uuid)'::regprocedure
        UNION ALL SELECT 'regulatory_lifecycle.approve_pack_version(uuid,bigint,uuid,bigint,uuid,'
            'timestamptz,timestamptz,uuid)'::regprocedure
    LOOP
        IF NOT EXISTS (
            SELECT 1 FROM pg_catalog.pg_proc p
            WHERE p.oid = fn AND p.prosecdef
              AND p.proowner = (SELECT oid FROM pg_catalog.pg_roles WHERE rolname = current_user)
              AND p.prokind = 'f'
        ) THEN
            RAISE EXCEPTION 'V68 post-condition failed: % is not a SECURITY DEFINER function of '
                'the migrating role', fn;
        END IF;
        IF NOT EXISTS (
            SELECT 1 FROM pg_catalog.pg_proc p, unnest(p.proconfig) AS c(setting)
            WHERE p.oid = fn AND c.setting = 'search_path=pg_catalog, public, pg_temp'
        ) THEN
            RAISE EXCEPTION 'V68 post-condition failed: % does not pin its search_path', fn;
        END IF;
        IF NOT pg_catalog.has_function_privilege(app_role, fn, 'EXECUTE') THEN
            RAISE EXCEPTION 'V68 post-condition failed: % may not execute %', app_role, fn;
        END IF;
        IF EXISTS (
            SELECT 1 FROM pg_catalog.pg_proc p,
                LATERAL pg_catalog.aclexplode(COALESCE(p.proacl,
                    pg_catalog.acldefault('f', p.proowner))) AS a
            WHERE p.oid = fn AND a.grantee = 0 AND a.privilege_type = 'EXECUTE'
        ) THEN
            RAISE EXCEPTION 'V68 post-condition failed: PUBLIC may still execute %', fn;
        END IF;
    END LOOP;
END $$;
