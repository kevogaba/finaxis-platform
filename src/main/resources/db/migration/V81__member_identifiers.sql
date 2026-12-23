-- Issue #537 (E2.7, epic #530): the tenant blind index key and the member's identifiers.
-- Design authority: docs/database/member-erd.md and ADR 0062 (D4, P1, P4, P8). If this file and the
-- ERD disagree, correct this file forward.
--
-- WHAT IT ADDS. tenant_blind_index_key: one random HMAC key per tenant, sealed by the tenant data
-- key, created on first use and never replaced (a data-key rotation re-seals it). member_identifier:
-- a member's identifiers as an envelope and a blind index, with uniqueness among live values. No
-- permission and no backfill: nothing writes either table yet.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT, and a
-- column-level UPDATE on the envelope and, for an identifier, its index and state. No DELETE.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent). Pre- and post-conditions are asserted in-file.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    existing text[];
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V81: the application role % does not exist; V42 creates it', app_role;
    END IF;
    SELECT pg_catalog.array_agg(t ORDER BY t) INTO existing
    FROM unnest(ARRAY['tenant_blind_index_key', 'member_identifier']) AS t
    WHERE pg_catalog.to_regclass('public.' || t) IS NOT NULL;
    IF existing IS NOT NULL THEN
        RAISE EXCEPTION 'V81: tables % already exist', array_to_string(existing, ', ');
    END IF;
END $$;

CREATE TABLE public.tenant_blind_index_key (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    index_key_enc TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_tenant_blind_index_key_guid UNIQUE (guid),
    CONSTRAINT uq_tenant_blind_index_key_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_tenant_blind_index_key_organisation UNIQUE (organisation_id),
    CONSTRAINT fk_tenant_blind_index_key_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT chk_tenant_blind_index_key_version CHECK (row_version >= 0)
);

CREATE TABLE public.member_identifier (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    member_id UUID NOT NULL,
    identifier_type TEXT NOT NULL,
    value_enc TEXT NOT NULL,
    blind_index BYTEA NOT NULL,
    is_live BOOLEAN NOT NULL DEFAULT false,
    superseded_at TIMESTAMPTZ,
    verification_status TEXT NOT NULL,
    expires_on DATE,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_member_identifier_guid UNIQUE (guid),
    CONSTRAINT uq_member_identifier_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_member_identifier_member
        FOREIGN KEY (organisation_id, member_id)
        REFERENCES public.member (organisation_id, id),
    CONSTRAINT chk_member_identifier_type CHECK (identifier_type IN
        ('NATIONAL_ID', 'PASSPORT', 'TAX_ID', 'REGISTRATION_NUMBER', 'PHONE', 'EMAIL')),
    CONSTRAINT chk_member_identifier_blind_index CHECK (octet_length(blind_index) = 32),
    CONSTRAINT chk_member_identifier_verification
        CHECK (verification_status IN ('UNVERIFIED', 'VERIFIED', 'FAILED')),
    CONSTRAINT chk_member_identifier_superseded
        CHECK (NOT (is_live AND superseded_at IS NOT NULL)),
    CONSTRAINT chk_member_identifier_expiry
        CHECK (expires_on IS NULL OR identifier_type IN ('NATIONAL_ID', 'PASSPORT')),
    CONSTRAINT chk_member_identifier_version CHECK (row_version >= 0)
);

-- A value is unique per type among live identifiers; an email address is not (ADR 0062 P4).
CREATE UNIQUE INDEX uq_member_identifier_live
    ON public.member_identifier (organisation_id, identifier_type, blind_index)
    WHERE is_live AND identifier_type <> 'EMAIL';
-- A member holds one current identifier of each type.
CREATE UNIQUE INDEX uq_member_identifier_current
    ON public.member_identifier (organisation_id, member_id, identifier_type)
    WHERE superseded_at IS NULL;
CREATE INDEX idx_member_identifier_index
    ON public.member_identifier (organisation_id, identifier_type, blind_index);
CREATE INDEX idx_member_identifier_member
    ON public.member_identifier (organisation_id, member_id);

COMMENT ON TABLE public.tenant_blind_index_key IS
    'The HMAC key of one tenant''s blind indexes (ADR 0062 P1), sealed by its data key. Created on '
    'first use and never replaced; a data-key rotation re-seals the same key.';
COMMENT ON COLUMN public.tenant_blind_index_key.index_key_enc IS 'Tenant-data envelope.';
COMMENT ON TABLE public.member_identifier IS
    'A member''s identifiers (ADR 0062 D4). A changed value is a new row and the old one is '
    'superseded; never deleted. Values are never written to audit or logs.';
COMMENT ON COLUMN public.member_identifier.value_enc IS
    'Tenant-data envelope of the normalised value.';
COMMENT ON COLUMN public.member_identifier.blind_index IS
    'HMAC-SHA256 of the type and normalised value under the tenant''s index key.';
COMMENT ON COLUMN public.member_identifier.is_live IS
    'True from submission until return, rejection, withdrawal or exit (ADR 0062 P4).';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.tenant_blind_index_key FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.tenant_blind_index_key TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (index_key_enc, updated_at, updated_by, row_version) '
        || 'ON TABLE public.tenant_blind_index_key TO %I',
        app_role);
    EXECUTE format('REVOKE ALL ON TABLE public.member_identifier FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.member_identifier TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (value_enc, blind_index, is_live, superseded_at, verification_status, '
        || 'expires_on, updated_at, updated_by, row_version) '
        || 'ON TABLE public.member_identifier TO %I',
        app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    checked record;
    privilege text;
    updatable text[];
BEGIN
    FOR checked IN
        SELECT * FROM (VALUES
            ('tenant_blind_index_key',
                ARRAY['index_key_enc', 'row_version', 'updated_at', 'updated_by']),
            ('member_identifier',
                ARRAY['blind_index', 'expires_on', 'is_live', 'row_version', 'superseded_at',
                    'updated_at', 'updated_by', 'value_enc', 'verification_status'])
        ) AS expected(table_name, columns)
    LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || checked.table_name, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(
                app_role, 'public.' || checked.table_name, 'INSERT')
        THEN
            RAISE EXCEPTION 'V81 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, checked.table_name;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(
                app_role, 'public.' || checked.table_name, privilege)
            THEN
                RAISE EXCEPTION 'V81 post-condition failed: % holds table-level % on %',
                    app_role, privilege, checked.table_name;
            END IF;
        END LOOP;
        SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name) INTO updatable
        FROM information_schema.columns c
        WHERE c.table_schema = 'public' AND c.table_name = checked.table_name
          AND pg_catalog.has_column_privilege(app_role, 'public.' || checked.table_name,
              c.column_name, 'UPDATE');
        IF updatable IS DISTINCT FROM checked.columns THEN
            RAISE EXCEPTION 'V81 post-condition failed: % may update % of %',
                app_role, updatable, checked.table_name;
        END IF;
    END LOOP;
END $$;
