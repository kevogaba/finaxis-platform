-- Issue #548 (E2.19, part 548a, epic #530): member acknowledgements.
-- Design authority: docs/database/member-erd.md ("member_acknowledgement") and ADR 0062 ("As
-- built (#548a)"). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS. member_acknowledgement: one request that a member agree to something a product
-- holds (subject_ref, the product's id), until when, and how it ended. A signed form is confirmed
-- by a second person unless the tenant turned that off, when its uploader may confirm it. The code_* and counter columns are for
-- the SMS code of #548b, which needs no further migration. No amount column: a guarantee's amount
-- is the product's (#527 and later). A member has at most one PENDING request per purpose and
-- subject. No permission: member.view, member.capture and member.approve cover it.
--
-- WHAT IT CHANGES. chk_member_document_type admits GUARANTOR_FORM. The two platform default
-- messages for member.acknowledgement.requested name the one purpose there is, only where a
-- platform administrator has not rewritten them (V91).
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT, INSERT and a
-- column-level UPDATE of the progress columns and update stamps. No DELETE. Whose request it is,
-- what it is for and when it ends are never rewritten.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout; not
-- re-runnable.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V94: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.member_acknowledgement') IS NOT NULL THEN
        RAISE EXCEPTION 'V94: table member_acknowledgement already exists';
    END IF;
END $$;

ALTER TABLE public.member_document DROP CONSTRAINT chk_member_document_type;
ALTER TABLE public.member_document ADD CONSTRAINT chk_member_document_type CHECK (document_type IN
    ('PHOTO', 'SIGNATURE', 'ID_SCAN', 'PROOF_OF_PAYMENT', 'REGISTRATION_CERTIFICATE',
     'MANDATE', 'DEATH_RECORD', 'SIGNED_FORM', 'GUARANTOR_FORM'));

CREATE TABLE public.member_acknowledgement (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    member_id UUID NOT NULL,
    purpose TEXT NOT NULL,
    subject_ref UUID NOT NULL,
    status TEXT NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    method TEXT,
    -- A keyed hash of the code sent, never the code (#548b).
    code_hmac BYTEA,
    code_expires_at TIMESTAMPTZ,
    codes_sent INTEGER NOT NULL DEFAULT 0,
    failed_attempts INTEGER NOT NULL DEFAULT 0,
    signed_form_document_id UUID,
    recorded_by UUID,
    recorded_at TIMESTAMPTZ,
    confirmed_by UUID,
    confirmed_at TIMESTAMPTZ,
    decided_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_member_acknowledgement_guid UNIQUE (guid),
    CONSTRAINT uq_member_acknowledgement_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_member_acknowledgement_member
        FOREIGN KEY (organisation_id, member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT fk_member_acknowledgement_form
        FOREIGN KEY (organisation_id, signed_form_document_id)
        REFERENCES public.member_document (organisation_id, id),
    CONSTRAINT chk_member_acknowledgement_purpose CHECK (purpose IN ('GUARANTEE')),
    CONSTRAINT chk_member_acknowledgement_status
        CHECK (status IN ('PENDING', 'CONFIRMED', 'DECLINED', 'EXPIRED', 'CANCELLED')),
    CONSTRAINT chk_member_acknowledgement_decided
        CHECK ((decided_at IS NOT NULL) = (status <> 'PENDING')),
    CONSTRAINT chk_member_acknowledgement_method CHECK (
        (method IS NOT NULL) = (status = 'CONFIRMED')
        AND (method IS NULL OR method IN ('SMS_CODE', 'SIGNED_FORM'))
        AND (method IS DISTINCT FROM 'SIGNED_FORM' OR signed_form_document_id IS NOT NULL)),
    CONSTRAINT chk_member_acknowledgement_form CHECK (
        (signed_form_document_id IS NULL) = (recorded_by IS NULL)
        AND (recorded_by IS NULL) = (recorded_at IS NULL)),
    CONSTRAINT chk_member_acknowledgement_confirmation CHECK (
        (confirmed_by IS NULL) = (confirmed_at IS NULL)
        AND (confirmed_by IS NOT NULL) = (method IS NOT DISTINCT FROM 'SIGNED_FORM')),
    CONSTRAINT chk_member_acknowledgement_code CHECK (
        (code_hmac IS NULL) = (code_expires_at IS NULL)
        AND (code_hmac IS NULL OR pg_catalog.octet_length(code_hmac) = 32)
        AND codes_sent >= 0 AND failed_attempts >= 0),
    CONSTRAINT chk_member_acknowledgement_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_member_acknowledgement_pending
    ON public.member_acknowledgement (organisation_id, member_id, purpose, subject_ref)
    WHERE status = 'PENDING';
CREATE INDEX idx_member_acknowledgement_member
    ON public.member_acknowledgement (organisation_id, member_id, id DESC);
CREATE INDEX idx_member_acknowledgement_waiting
    ON public.member_acknowledgement (organisation_id, recorded_at, id)
    WHERE status = 'PENDING' AND signed_form_document_id IS NOT NULL;

COMMENT ON TABLE public.member_acknowledgement IS
    'A request that a member agree to something a product holds (ADR 0062 D12, W6). No amount. '
    'No row is deleted.';
COMMENT ON COLUMN public.member_acknowledgement.subject_ref IS
    'The product''s own id of what is agreed to.';
COMMENT ON COLUMN public.member_acknowledgement.status IS
    'A PENDING row past expires_at is expired; it is rewritten only when a successor is made.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.member_acknowledgement FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.member_acknowledgement TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (status, method, code_hmac, code_expires_at, codes_sent, failed_attempts, '
        'signed_form_document_id, recorded_by, recorded_at, confirmed_by, confirmed_at, '
        'decided_at, updated_at, updated_by, row_version) '
        'ON TABLE public.member_acknowledgement TO %I', app_role);
END $$;

UPDATE public.notification_template
SET body = pg_catalog.replace(
        body, 'only if you agree to the request.', 'only if you agree to guarantee a loan.'),
    updated_at = NOW()
WHERE organisation_id IS NULL AND channel = 'SMS' AND language = 'en'
  AND event_code = 'member.acknowledgement.requested'
  AND body = '{society_name}: Dear {member_name}. Your confirmation code is {code}. Give it to '
      'our officer only if you agree to the request.';

UPDATE public.notification_template
SET body = pg_catalog.replace(
        body, 'ikiwa unakubali ombi hilo.', 'ikiwa unakubali kudhamini mkopo.'),
    updated_at = NOW()
WHERE organisation_id IS NULL AND channel = 'SMS' AND language = 'sw'
  AND event_code = 'member.acknowledgement.requested'
  AND body = '{society_name}: Ndugu {member_name}. Namba yako ya uthibitisho ni {code}. Mpe '
      'afisa wetu tu ikiwa unakubali ombi hilo.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    privilege text;
    updatable text;
BEGIN
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.member_acknowledgement', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.member_acknowledgement', 'INSERT')
    THEN
        RAISE EXCEPTION 'V94 post-condition failed: % must hold SELECT, INSERT', app_role;
    END IF;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
    LOOP
        IF pg_catalog.has_table_privilege(app_role, 'public.member_acknowledgement', privilege)
        THEN
            RAISE EXCEPTION 'V94 post-condition failed: % holds % on member_acknowledgement',
                app_role, privilege;
        END IF;
    END LOOP;
    SELECT pg_catalog.string_agg(a.attname::text, ',' ORDER BY a.attname::text) INTO updatable
    FROM pg_catalog.pg_attribute a
    WHERE a.attrelid = 'public.member_acknowledgement'::pg_catalog.regclass
      AND a.attnum > 0 AND NOT a.attisdropped
      AND pg_catalog.has_column_privilege(app_role, a.attrelid, a.attnum, 'UPDATE');
    IF updatable IS DISTINCT FROM 'code_expires_at,code_hmac,codes_sent,confirmed_at,'
        'confirmed_by,decided_at,failed_attempts,method,recorded_at,recorded_by,row_version,'
        'signed_form_document_id,status,updated_at,updated_by' THEN
        RAISE EXCEPTION 'V94 post-condition failed: % may update %', app_role, updatable;
    END IF;
END $$;
