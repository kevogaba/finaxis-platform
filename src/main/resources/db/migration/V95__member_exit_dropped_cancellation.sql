-- Epic #530, issue #547, owner decision: every reason is kept, so a cancellation of an exit that did
-- not go ahead keeps what was asked and why it was refused.
-- Design authority: docs/database/member-erd.md ("member_exit_dropped_cancellation") and ADR 0062.
--
-- WHAT IT ADDS. member_exit_dropped_cancellation: one row per cancellation of a member_exit that
-- waited for a second person and was rejected, or was taken back by whoever asked. member_exit's
-- withdrawal_* columns hold only the one waiting (or the one that withdrew the exit) and are
-- cleared here, so a later request cannot overwrite an earlier reason. The reasons are free text
-- and personal data: never audited, and overwritten by erasure.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT, INSERT and a
-- column-level UPDATE of the two reasons and the update stamps, which erasure needs. No DELETE.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout; not
-- re-runnable.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V95: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.member_exit_dropped_cancellation') IS NOT NULL THEN
        RAISE EXCEPTION 'V95: table member_exit_dropped_cancellation already exists';
    END IF;
END $$;

CREATE TABLE public.member_exit_dropped_cancellation (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    member_id UUID NOT NULL,
    member_exit_id UUID NOT NULL,
    outcome TEXT NOT NULL,
    requested_by UUID NOT NULL,
    requested_at TIMESTAMPTZ NOT NULL,
    request_reason TEXT,
    decided_by UUID NOT NULL,
    decided_at TIMESTAMPTZ NOT NULL,
    rejection_reason TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_member_exit_dropped_cancellation_guid UNIQUE (guid),
    CONSTRAINT fk_member_exit_dropped_cancellation_member
        FOREIGN KEY (organisation_id, member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT fk_member_exit_dropped_cancellation_exit
        FOREIGN KEY (organisation_id, member_exit_id)
        REFERENCES public.member_exit (organisation_id, id),
    CONSTRAINT chk_member_exit_dropped_cancellation_outcome
        CHECK (outcome IN ('REJECTED', 'TAKEN_BACK')),
    CONSTRAINT chk_member_exit_dropped_cancellation_rejection
        CHECK ((outcome = 'REJECTED') = (rejection_reason IS NOT NULL)),
    CONSTRAINT chk_member_exit_dropped_cancellation_request_reason CHECK (
        request_reason IS NULL OR (
            char_length(request_reason) BETWEEN 1 AND 500
            AND request_reason ~ '[^[:space:]]')),
    CONSTRAINT chk_member_exit_dropped_cancellation_rejection_reason CHECK (
        rejection_reason IS NULL OR (
            char_length(rejection_reason) BETWEEN 1 AND 500
            AND rejection_reason ~ '[^[:space:]]')),
    CONSTRAINT chk_member_exit_dropped_cancellation_version CHECK (row_version >= 0)
);

CREATE INDEX idx_member_exit_dropped_cancellation_exit
    ON public.member_exit_dropped_cancellation (organisation_id, member_exit_id, id DESC);
CREATE INDEX idx_member_exit_dropped_cancellation_member
    ON public.member_exit_dropped_cancellation (organisation_id, member_id);

COMMENT ON TABLE public.member_exit_dropped_cancellation IS
    'A cancellation of a member exit that was rejected or taken back (ADR 0062). Personal data; '
    'no row is deleted.';
COMMENT ON COLUMN public.member_exit_dropped_cancellation.request_reason IS
    'Why the cancellation was asked: never logged or audited. Overwritten by erasure.';
COMMENT ON COLUMN public.member_exit_dropped_cancellation.rejection_reason IS
    'Why it was rejected: never logged or audited. Overwritten by erasure.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format(
        'REVOKE ALL ON TABLE public.member_exit_dropped_cancellation FROM %I', app_role);
    EXECUTE format(
        'GRANT SELECT, INSERT ON TABLE public.member_exit_dropped_cancellation TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (request_reason, rejection_reason, updated_at, updated_by) '
        'ON TABLE public.member_exit_dropped_cancellation TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    privilege text;
    updatable text;
BEGIN
    IF NOT pg_catalog.has_table_privilege(
            app_role, 'public.member_exit_dropped_cancellation', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(
            app_role, 'public.member_exit_dropped_cancellation', 'INSERT')
    THEN
        RAISE EXCEPTION 'V95 post-condition failed: % must hold SELECT, INSERT', app_role;
    END IF;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
    LOOP
        IF pg_catalog.has_table_privilege(
            app_role, 'public.member_exit_dropped_cancellation', privilege)
        THEN
            RAISE EXCEPTION 'V95 post-condition failed: % holds % on the table',
                app_role, privilege;
        END IF;
    END LOOP;
    SELECT pg_catalog.string_agg(a.attname::text, ',' ORDER BY a.attname::text) INTO updatable
    FROM pg_catalog.pg_attribute a
    WHERE a.attrelid = 'public.member_exit_dropped_cancellation'::pg_catalog.regclass
      AND a.attnum > 0 AND NOT a.attisdropped
      AND pg_catalog.has_column_privilege(app_role, a.attrelid, a.attnum, 'UPDATE');
    IF updatable IS DISTINCT FROM 'rejection_reason,request_reason,updated_at,updated_by' THEN
        RAISE EXCEPTION 'V95 post-condition failed: % may update %', app_role, updatable;
    END IF;
END $$;
