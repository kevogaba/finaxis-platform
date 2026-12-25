-- Issue #546 (E2.17, part 546b, epic #530): periodic KYC reviews.
-- Design authority: docs/database/member-erd.md ("kyc_review") and ADR 0062 ("As built
-- (#546b)"). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS. kyc_review: when a member's KYC is next due for review, who submitted the review
-- and who approved it. A member has at most one open (DUE or PENDING_APPROVAL) review. No
-- permission: a review is submitted under member.capture and decided under member_change.approve
-- (V88).
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT, INSERT and a
-- column-level UPDATE of the review's progress columns and update stamps. No DELETE. Whose review
-- it is and when it was due are never rewritten.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout; not
-- re-runnable.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V89: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.kyc_review') IS NOT NULL THEN
        RAISE EXCEPTION 'V89: table kyc_review already exists';
    END IF;
END $$;

CREATE TABLE public.kyc_review (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    member_id UUID NOT NULL,
    due_on DATE NOT NULL,
    status TEXT NOT NULL,
    completed_on DATE,
    outcome TEXT,
    submitted_by UUID,
    submitted_at TIMESTAMPTZ,
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    return_reason TEXT,
    -- Which reminder was last requested; the daily job's (#546c).
    last_reminder TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_kyc_review_guid UNIQUE (guid),
    CONSTRAINT uq_kyc_review_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_kyc_review_member
        FOREIGN KEY (organisation_id, member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT chk_kyc_review_status
        CHECK (status IN ('DUE', 'PENDING_APPROVAL', 'COMPLETED', 'CANCELLED')),
    CONSTRAINT chk_kyc_review_completion CHECK (
        (completed_on IS NOT NULL) = (status = 'COMPLETED')
        AND (outcome IS NOT NULL) = (status = 'COMPLETED')
        AND (decided_by IS NOT NULL) = (status = 'COMPLETED')
        AND (decided_at IS NOT NULL) = (status = 'COMPLETED')),
    CONSTRAINT chk_kyc_review_outcome CHECK (outcome IN ('CONFIRMED', 'UPDATED')),
    CONSTRAINT chk_kyc_review_submission CHECK (
        (submitted_by IS NULL) = (submitted_at IS NULL)
        AND (status NOT IN ('PENDING_APPROVAL', 'COMPLETED') OR submitted_by IS NOT NULL)
        AND (status <> 'DUE' OR submitted_by IS NULL)),
    CONSTRAINT chk_kyc_review_second_person CHECK (decided_by <> submitted_by),
    CONSTRAINT chk_kyc_review_return_reason CHECK (
        return_reason IS NULL OR (
            status IN ('DUE', 'CANCELLED')
            AND char_length(return_reason) BETWEEN 1 AND 500
            AND return_reason ~ '[^[:space:]]')),
    CONSTRAINT chk_kyc_review_reminder
        CHECK (last_reminder IN ('DUE_30', 'DUE_7', 'EXPIRED')),
    CONSTRAINT chk_kyc_review_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_kyc_review_open
    ON public.kyc_review (organisation_id, member_id)
    WHERE status IN ('DUE', 'PENDING_APPROVAL');
CREATE INDEX idx_kyc_review_open_due
    ON public.kyc_review (organisation_id, due_on, id)
    WHERE status IN ('DUE', 'PENDING_APPROVAL');
CREATE INDEX idx_kyc_review_member
    ON public.kyc_review (organisation_id, member_id, id DESC);

COMMENT ON TABLE public.kyc_review IS
    'A periodic review of a member''s KYC, submitted by one person and approved by another '
    '(ADR 0062 W4). No row is deleted.';
COMMENT ON COLUMN public.kyc_review.due_on IS
    'The business date the review is due by; the member''s KYC is not current after it.';
COMMENT ON COLUMN public.kyc_review.return_reason IS
    'Why the latest submission was returned. Free text: never logged or audited.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.kyc_review FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.kyc_review TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (status, completed_on, outcome, submitted_by, submitted_at, decided_by, '
        'decided_at, return_reason, last_reminder, updated_at, updated_by, row_version) '
        'ON TABLE public.kyc_review TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    privilege text;
    updatable text;
BEGIN
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.kyc_review', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.kyc_review', 'INSERT')
    THEN
        RAISE EXCEPTION 'V89 post-condition failed: % must hold SELECT, INSERT', app_role;
    END IF;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
    LOOP
        IF pg_catalog.has_table_privilege(app_role, 'public.kyc_review', privilege) THEN
            RAISE EXCEPTION 'V89 post-condition failed: % holds % on kyc_review',
                app_role, privilege;
        END IF;
    END LOOP;
    SELECT pg_catalog.string_agg(a.attname::text, ',' ORDER BY a.attname::text) INTO updatable
    FROM pg_catalog.pg_attribute a
    WHERE a.attrelid = 'public.kyc_review'::pg_catalog.regclass
      AND a.attnum > 0 AND NOT a.attisdropped
      AND pg_catalog.has_column_privilege(app_role, a.attrelid, a.attnum, 'UPDATE');
    IF updatable IS DISTINCT FROM 'completed_on,decided_at,decided_by,last_reminder,outcome,'
        'return_reason,row_version,status,submitted_at,submitted_by,updated_at,updated_by' THEN
        RAISE EXCEPTION 'V89 post-condition failed: % may update %', app_role, updatable;
    END IF;
END $$;
