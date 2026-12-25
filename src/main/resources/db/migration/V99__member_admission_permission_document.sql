-- A document type for the permission that lets a group or company join (ADR 0062, "As built
-- (admission permission)"): in one market the Registrar's, in another the general meeting's.
-- Design authority: docs/database/member-erd.md ("member_document").
--
-- WHAT IT CHANGES. chk_member_document_type also admits ADMISSION_PERMISSION. Whether a market
-- requires the document is its pack's entity_required_documents, never this file.
--
-- No data, grant, permission or trigger (ADR 0024 does not apply). The wider CHECK holds for every
-- existing row, so it is added NOT VALID and validated in the same transaction, under a 5 s lock
-- timeout. Not re-runnable: the pre-condition refuses a second run.

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint
        WHERE conrelid = 'public.member_document'::pg_catalog.regclass
          AND conname = 'chk_member_document_type'
          AND pg_catalog.pg_get_constraintdef(oid) NOT LIKE '%ADMISSION_PERMISSION%'
    ) THEN
        RAISE EXCEPTION 'V99: chk_member_document_type is missing or already widened';
    END IF;
END $$;

ALTER TABLE public.member_document DROP CONSTRAINT chk_member_document_type;
ALTER TABLE public.member_document
    ADD CONSTRAINT chk_member_document_type CHECK (document_type IN
        ('PHOTO', 'SIGNATURE', 'ID_SCAN', 'PROOF_OF_PAYMENT', 'REGISTRATION_CERTIFICATE',
         'MANDATE', 'ADMISSION_PERMISSION', 'DEATH_RECORD', 'SIGNED_FORM',
         'GUARANTOR_FORM')) NOT VALID;
ALTER TABLE public.member_document VALIDATE CONSTRAINT chk_member_document_type;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint
        WHERE conrelid = 'public.member_document'::pg_catalog.regclass
          AND conname = 'chk_member_document_type'
          AND convalidated
          AND pg_catalog.pg_get_constraintdef(oid) LIKE '%ADMISSION_PERMISSION%'
    ) THEN
        RAISE EXCEPTION 'V99 post-condition failed: chk_member_document_type is not as declared';
    END IF;
END $$;
