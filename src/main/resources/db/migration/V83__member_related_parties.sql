-- Issue #539 (E2.9, epic #530): a member's next of kin, nominees and beneficiaries.
-- Design authority: docs/database/member-erd.md and ADR 0062. If this file and the ERD disagree,
-- correct this file forward.
--
-- WHAT IT ADDS. member_related_party: one related person of a member, with contacts, date of birth
-- and identification number as tenant-data envelopes. A changed or removed party is ended, never
-- deleted. No permission and no backfill.
--
-- The nominees' total of 100.00 spans rows and is the service's rule, under the member row lock.
-- A nominee's contact and date of birth are the service's too, so that erasure can null them.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT, INSERT, UPDATE.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent). Pre- and post-conditions are asserted in-file.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V83: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.member_related_party') IS NOT NULL THEN
        RAISE EXCEPTION 'V83: table member_related_party already exists';
    END IF;
END $$;

CREATE TABLE public.member_related_party (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    member_id UUID NOT NULL,
    relation_kind TEXT NOT NULL,
    full_name TEXT NOT NULL,
    relationship TEXT NOT NULL,
    contact_enc TEXT,
    allocation_percent NUMERIC(5, 2),
    date_of_birth_enc TEXT,
    guardian_name TEXT,
    guardian_contact_enc TEXT,
    identification_type TEXT,
    identification_number_enc TEXT,
    ended_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_member_related_party_guid UNIQUE (guid),
    CONSTRAINT uq_member_related_party_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_member_related_party_member
        FOREIGN KEY (organisation_id, member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT chk_member_related_party_kind
        CHECK (relation_kind IN ('NEXT_OF_KIN', 'NOMINEE', 'BENEFICIARY')),
    CONSTRAINT chk_member_related_party_name
        CHECK (char_length(full_name) BETWEEN 1 AND 200),
    CONSTRAINT chk_member_related_party_relationship
        CHECK (char_length(relationship) BETWEEN 1 AND 60),
    CONSTRAINT chk_member_related_party_guardian_name
        CHECK (guardian_name IS NULL OR char_length(guardian_name) BETWEEN 1 AND 200),
    CONSTRAINT chk_member_related_party_guardian
        CHECK ((guardian_name IS NULL) = (guardian_contact_enc IS NULL)),
    CONSTRAINT chk_member_related_party_allocation
        CHECK ((relation_kind = 'NOMINEE') = (allocation_percent IS NOT NULL)),
    CONSTRAINT chk_member_related_party_allocation_range
        CHECK (allocation_percent > 0 AND allocation_percent <= 100),
    CONSTRAINT chk_member_related_party_identification_type
        CHECK (identification_type IN ('NATIONAL_ID', 'PASSPORT', 'BIRTH_CERTIFICATE')),
    CONSTRAINT chk_member_related_party_identification
        CHECK ((identification_type IS NULL) = (identification_number_enc IS NULL)),
    CONSTRAINT chk_member_related_party_version CHECK (row_version >= 0)
);

CREATE INDEX idx_member_related_party_member
    ON public.member_related_party (organisation_id, member_id)
    WHERE ended_at IS NULL;

COMMENT ON TABLE public.member_related_party IS
    'A member''s next of kin, nominees and beneficiaries (ADR 0062). A change or removal ends the '
    'row. Names and contacts are never written to audit or logs.';
COMMENT ON COLUMN public.member_related_party.contact_enc IS 'Tenant-data envelope.';
COMMENT ON COLUMN public.member_related_party.date_of_birth_enc IS
    'Tenant-data envelope of the ISO date.';
COMMENT ON COLUMN public.member_related_party.guardian_contact_enc IS
    'Tenant-data envelope; stated with guardian_name.';
COMMENT ON COLUMN public.member_related_party.identification_number_enc IS
    'Tenant-data envelope. Wanted, not required (owner decision, #539).';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.member_related_party FROM %I', app_role);
    EXECUTE format(
        'GRANT SELECT, INSERT, UPDATE ON TABLE public.member_related_party TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    privilege text;
BEGIN
    FOREACH privilege IN ARRAY ARRAY['SELECT', 'INSERT', 'UPDATE']
    LOOP
        IF NOT pg_catalog.has_table_privilege(
            app_role, 'public.member_related_party', privilege)
        THEN
            RAISE EXCEPTION 'V83 post-condition failed: % lacks % on member_related_party',
                app_role, privilege;
        END IF;
    END LOOP;
    FOREACH privilege IN ARRAY ARRAY['DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
    LOOP
        IF pg_catalog.has_table_privilege(
            app_role, 'public.member_related_party', privilege)
        THEN
            RAISE EXCEPTION 'V83 post-condition failed: % holds % on member_related_party',
                app_role, privilege;
        END IF;
    END LOOP;
END $$;
