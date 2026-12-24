-- Issue #541 (E2.11, epic #530): joint, group and corporate members, their signatories and the
-- mandate rule. Design authority: docs/database/member-erd.md and ADR 0062. If this file and the
-- ERD disagree, correct this file forward.
--
-- WHAT IT ADDS. member.mandate_rule (null for an individual) and member_signatory: the individual
-- members who sign for a joint, group or company member. A removed signatory is ended, never
-- deleted. Whether a signatory has left is derived from their member status, never stored. No
-- permission and no backfill.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT, INSERT and UPDATE
-- on member_signatory. No DELETE.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent). Pre- and post-conditions are asserted in-file.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V85: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.member_signatory') IS NOT NULL THEN
        RAISE EXCEPTION 'V85: table member_signatory already exists';
    END IF;
END $$;

ALTER TABLE public.member
    ADD COLUMN mandate_rule TEXT,
    ADD CONSTRAINT chk_member_mandate_rule
        CHECK (mandate_rule IN ('ANY_ONE', 'ANY_TWO', 'ALL')),
    ADD CONSTRAINT chk_member_mandate
        CHECK (mandate_rule IS NULL OR member_type <> 'INDIVIDUAL');

CREATE TABLE public.member_signatory (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    member_id UUID NOT NULL,
    signatory_member_id UUID NOT NULL,
    role TEXT NOT NULL,
    ended_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_member_signatory_guid UNIQUE (guid),
    CONSTRAINT uq_member_signatory_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_member_signatory_member
        FOREIGN KEY (organisation_id, member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT fk_member_signatory_signatory
        FOREIGN KEY (organisation_id, signatory_member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT chk_member_signatory_not_self CHECK (member_id <> signatory_member_id),
    CONSTRAINT chk_member_signatory_role CHECK (char_length(role) BETWEEN 1 AND 60),
    CONSTRAINT chk_member_signatory_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_member_signatory_current
    ON public.member_signatory (organisation_id, member_id, signatory_member_id)
    WHERE ended_at IS NULL;
CREATE INDEX idx_member_signatory_signatory
    ON public.member_signatory (organisation_id, signatory_member_id);

COMMENT ON TABLE public.member_signatory IS
    'The individual members who sign for a joint, group or company member (ADR 0062). A removed '
    'signatory is ended, never deleted.';
COMMENT ON COLUMN public.member.mandate_rule IS
    'How many signatories sign: ANY_ONE, ANY_TWO or ALL. Null for an individual.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.member_signatory FROM %I', app_role);
    EXECUTE format(
        'GRANT SELECT, INSERT, UPDATE ON TABLE public.member_signatory TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    privilege text;
BEGIN
    FOREACH privilege IN ARRAY ARRAY['SELECT', 'INSERT', 'UPDATE']
    LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, 'public.member_signatory', privilege) THEN
            RAISE EXCEPTION 'V85 post-condition failed: % lacks % on member_signatory',
                app_role, privilege;
        END IF;
    END LOOP;
    FOREACH privilege IN ARRAY ARRAY['DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
    LOOP
        IF pg_catalog.has_table_privilege(app_role, 'public.member_signatory', privilege) THEN
            RAISE EXCEPTION 'V85 post-condition failed: % holds % on member_signatory',
                app_role, privilege;
        END IF;
    END LOOP;
END $$;
