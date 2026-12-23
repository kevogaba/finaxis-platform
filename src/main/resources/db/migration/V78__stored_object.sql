-- Issue #535 (E2.5, epic #530): the metadata of the document store.
-- Design authority: docs/database/member-erd.md ("stored_object") and ADR 0062 (D7, P2). If this
-- file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS. stored_object: one row per document held in object storage, with the object's key
-- sealed by the tenant data key. The row is inserted PENDING before the upload, marked STORED after
-- it, marked PURGING (with its key destroyed) when a purge is requested, and PURGED once the object
-- is deleted. No permission: the routes that use the store carry their own.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT, and a
-- column-level UPDATE on the sealed key, the status and the bookkeeping. No DELETE.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent). Pre- and post-conditions are asserted in-file.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V78: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.stored_object') IS NOT NULL THEN
        RAISE EXCEPTION 'V78: table stored_object already exists';
    END IF;
END $$;

CREATE TABLE public.stored_object (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    storage_key TEXT NOT NULL,
    content_type TEXT NOT NULL,
    size_bytes BIGINT NOT NULL,
    sha256 BYTEA NOT NULL,
    object_key_enc TEXT NOT NULL,
    encryption_format TEXT NOT NULL,
    status TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_stored_object_guid UNIQUE (guid),
    CONSTRAINT uq_stored_object_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_stored_object_storage_key UNIQUE (storage_key),
    CONSTRAINT fk_stored_object_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT chk_stored_object_size CHECK (size_bytes BETWEEN 1 AND 5242880),
    CONSTRAINT chk_stored_object_sha256 CHECK (octet_length(sha256) = 32),
    CONSTRAINT chk_stored_object_status
        CHECK (status IN ('PENDING', 'STORED', 'PURGING', 'PURGED')),
    CONSTRAINT chk_stored_object_row_version CHECK (row_version >= 0)
);

-- The purge job's read: the two states it acts on, oldest first.
CREATE INDEX idx_stored_object_purge
    ON public.stored_object (updated_at)
    WHERE status IN ('PENDING', 'PURGING');

COMMENT ON TABLE public.stored_object IS
    'Metadata of one document in object storage (ADR 0062 P2). The object is encrypted under a '
    'key of its own, sealed by the tenant data key; a purge destroys that key. Never deleted.';
COMMENT ON COLUMN public.stored_object.sha256 IS 'SHA-256 of the stored (encrypted) bytes.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.stored_object FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.stored_object TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (object_key_enc, status, updated_at, updated_by, row_version) '
        || 'ON TABLE public.stored_object TO %I',
        app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    privilege text;
    updatable text[];
BEGIN
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.stored_object', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.stored_object', 'INSERT')
    THEN
        RAISE EXCEPTION 'V78 post-condition failed: % must hold SELECT, INSERT', app_role;
    END IF;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
    LOOP
        IF pg_catalog.has_table_privilege(app_role, 'public.stored_object', privilege) THEN
            RAISE EXCEPTION 'V78 post-condition failed: % holds table-level %', app_role, privilege;
        END IF;
    END LOOP;
    SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name) INTO updatable
    FROM information_schema.columns c
    WHERE c.table_schema = 'public' AND c.table_name = 'stored_object'
      AND pg_catalog.has_column_privilege(app_role, 'public.stored_object',
          c.column_name, 'UPDATE');
    IF updatable IS DISTINCT FROM ARRAY[
        'object_key_enc', 'row_version', 'status', 'updated_at', 'updated_by']
    THEN
        RAISE EXCEPTION 'V78 post-condition failed: % may update %', app_role, updatable;
    END IF;
END $$;
