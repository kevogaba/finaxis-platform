-- Epic #530, owner decision: every entry of a member's application history keeps its own reason.
-- Design authority: docs/database/member-erd.md ("member_transition_reason") and ADR 0062.
--
-- WHAT IT ADDS. member_transition_reason: the reason of one member_transition_log row, written in
-- the transaction of the act. Until now only member.status_reason held a reason, so a later return
-- replaced the earlier one. The reason is free text and personal data, so it lives beside the
-- append-only log, never in it, and never in audit_event. It is stored as member.status_reason is:
-- plain text, not sealed. Erasure nulls it.
--
-- BACKFILL. member.status_reason is written by returning, rejecting and withdrawing alone, so it
-- explains the member's newest such log row. A member whose newest such rows share one instant is
-- left out, as is an erased one (its status_reason is NULL). Earlier reasons are gone.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT, INSERT and a
-- column-level UPDATE of reason and the update stamps, which erasure needs. No DELETE.
--
-- DEPLOY NOTE (rolling deploy). An instance of the previous release erases member.status_reason
-- but not this table. Approve no erasure until those instances are gone. Afterwards this query
-- must return no row:
--
--   SELECT r.organisation_id, r.member_id, r.id
--   FROM public.member_transition_reason r
--   JOIN public.member m ON m.organisation_id = r.organisation_id AND m.id = r.member_id
--   WHERE r.reason IS NOT NULL AND m.erased_at IS NOT NULL;
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout; not
-- re-runnable.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V90: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.member_transition_reason') IS NOT NULL THEN
        RAISE EXCEPTION 'V90: table member_transition_reason already exists';
    END IF;
END $$;

CREATE TABLE public.member_transition_reason (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    member_id UUID NOT NULL,
    member_transition_log_id UUID NOT NULL,
    reason TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_member_transition_reason_guid UNIQUE (guid),
    CONSTRAINT uq_member_transition_reason_log
        UNIQUE (organisation_id, member_transition_log_id),
    CONSTRAINT fk_member_transition_reason_member
        FOREIGN KEY (organisation_id, member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT fk_member_transition_reason_log
        FOREIGN KEY (organisation_id, member_transition_log_id)
        REFERENCES public.member_transition_log (organisation_id, id),
    CONSTRAINT chk_member_transition_reason_length
        CHECK (char_length(reason) BETWEEN 1 AND 500),
    CONSTRAINT chk_member_transition_reason_version CHECK (row_version >= 0)
);

CREATE INDEX idx_member_transition_reason_member
    ON public.member_transition_reason (organisation_id, member_id);

COMMENT ON TABLE public.member_transition_reason IS
    'Why a member was returned, rejected or withdrawn: one row per transition-log row that has a '
    'reason (ADR 0062). Personal data; no row is deleted.';
COMMENT ON COLUMN public.member_transition_reason.reason IS
    'Free text: never logged or audited. NULL once the member is erased.';

INSERT INTO public.member_transition_reason
    (organisation_id, member_id, member_transition_log_id, reason,
     created_at, created_by, updated_at, updated_by)
SELECT m.organisation_id, m.id, l.id, m.status_reason,
       l.created_at, l.created_by, l.created_at, l.created_by
FROM public.member m
JOIN (
    SELECT t.id, t.organisation_id, t.entity_id, t.created_at, t.created_by,
           pg_catalog.count(*) OVER newest AS peers,
           pg_catalog.rank() OVER newest AS place
    FROM public.member_transition_log t
    WHERE t.transition_name IN
        ('RETURN', 'RETURN_UNVERIFIED', 'REJECT', 'WITHDRAW', 'WITHDRAW_APPROVED')
    WINDOW newest AS
        (PARTITION BY t.organisation_id, t.entity_id ORDER BY t.created_at DESC)
) l ON l.organisation_id = m.organisation_id AND l.entity_id = m.id
WHERE m.status_reason IS NOT NULL AND l.place = 1 AND l.peers = 1;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.member_transition_reason FROM %I', app_role);
    EXECUTE format(
        'GRANT SELECT, INSERT ON TABLE public.member_transition_reason TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (reason, updated_at, updated_by) '
        'ON TABLE public.member_transition_reason TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    privilege text;
    updatable text;
BEGIN
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.member_transition_reason', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(
            app_role, 'public.member_transition_reason', 'INSERT')
    THEN
        RAISE EXCEPTION 'V90 post-condition failed: % must hold SELECT, INSERT', app_role;
    END IF;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
    LOOP
        IF pg_catalog.has_table_privilege(
            app_role, 'public.member_transition_reason', privilege)
        THEN
            RAISE EXCEPTION 'V90 post-condition failed: % holds % on member_transition_reason',
                app_role, privilege;
        END IF;
    END LOOP;
    SELECT pg_catalog.string_agg(a.attname::text, ',' ORDER BY a.attname::text) INTO updatable
    FROM pg_catalog.pg_attribute a
    WHERE a.attrelid = 'public.member_transition_reason'::pg_catalog.regclass
      AND a.attnum > 0 AND NOT a.attisdropped
      AND pg_catalog.has_column_privilege(app_role, a.attrelid, a.attnum, 'UPDATE');
    IF updatable IS DISTINCT FROM 'reason,updated_at,updated_by' THEN
        RAISE EXCEPTION 'V90 post-condition failed: % may update %', app_role, updatable;
    END IF;
END $$;
