-- Issue #557 (E3.6, epic #551): the per-member detail of an opening batch.
-- Design authority: docs/database/shares-erd.md ("Opening detail (#557)") and ADR 0064 (S7, S15).
-- If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS: share_opening_line, what each member had paid for shares before the society used
-- Finaxis. The lines of a batch (V71) must total its SHARE_CAPITAL line; its approval turns each
-- into an OPENING movement (share_movement, V102), which is the lasting record.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT, INSERT and DELETE (a
-- draft's lines are replaced whole), and a column-level UPDATE of the stamps, which a row lock
-- needs. Whose shares, and how much, are never rewritten in place.
--
-- RE-RUNS. Not re-runnable (its pre-condition refuses a second run). Pre- and post-conditions are
-- asserted in-file. No data, no permission (openings use accounting's own), no trigger (ADR 0024
-- does not apply). One transaction under a 5 s lock timeout. CREATE TABLE without IF NOT EXISTS on
-- purpose (V43's precedent).

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = '${app-role}') THEN
        RAISE EXCEPTION 'V104: the application role does not exist; V42 creates it';
    END IF;
    IF pg_catalog.to_regclass('public.share_opening_line') IS NOT NULL THEN
        RAISE EXCEPTION 'V104: table share_opening_line already exists';
    END IF;
END $$;

CREATE TABLE public.share_opening_line (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    opening_balance_batch_id UUID NOT NULL,
    share_account_id UUID NOT NULL,
    amount NUMERIC(23, 6) NOT NULL,
    first_paid_on DATE,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_share_opening_line_guid UNIQUE (guid),
    CONSTRAINT uq_share_opening_line_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_share_opening_line_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_share_opening_line_batch
        FOREIGN KEY (organisation_id, opening_balance_batch_id)
        REFERENCES public.opening_balance_batch (organisation_id, id),
    CONSTRAINT fk_share_opening_line_share_account
        FOREIGN KEY (organisation_id, share_account_id)
        REFERENCES public.share_account (organisation_id, id),
    CONSTRAINT uq_share_opening_line_account
        UNIQUE (organisation_id, opening_balance_batch_id, share_account_id),
    CONSTRAINT chk_share_opening_line_amount CHECK (amount > 0),
    CONSTRAINT chk_share_opening_line_row_version CHECK (row_version >= 0)
);

CREATE INDEX idx_share_opening_line_account
    ON public.share_opening_line (organisation_id, share_account_id);

COMMENT ON TABLE public.share_opening_line IS
    'What a member had paid for shares when the society moved to Finaxis, as one opening batch '
    'states it (ADR 0064 S7). Changed only while the batch is a draft; its approval makes the '
    'OPENING movements, whose source_reference names the batch.';
COMMENT ON COLUMN public.share_opening_line.first_paid_on IS
    'When the member first paid for shares, if known. The build-up period and the time a transfer '
    'needs shares to have been held count from it; without it, from the opening date (ADR 0064 '
    'S15, S20).';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    planned CONSTANT text[] := ARRAY['row_version', 'updated_at', 'updated_by'];
    privilege text;
    updatable text[];
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.share_opening_line FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT, DELETE ON TABLE public.share_opening_line TO %I',
        app_role);
    EXECUTE format('GRANT UPDATE (%s) ON TABLE public.share_opening_line TO %I',
        array_to_string(planned, ', '), app_role);

    FOREACH privilege IN ARRAY ARRAY['SELECT', 'INSERT', 'DELETE']
    LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, 'public.share_opening_line', privilege)
        THEN
            RAISE EXCEPTION 'V104 post-condition failed: % must hold %', app_role, privilege;
        END IF;
    END LOOP;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
    LOOP
        IF pg_catalog.has_table_privilege(app_role, 'public.share_opening_line', privilege) THEN
            RAISE EXCEPTION 'V104 post-condition failed: % holds table-level %',
                app_role, privilege;
        END IF;
    END LOOP;
    SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name::text COLLATE "C")
    INTO updatable
    FROM information_schema.columns c
    WHERE c.table_schema = 'public' AND c.table_name = 'share_opening_line'
      AND pg_catalog.has_column_privilege(app_role, 'public.share_opening_line',
          c.column_name, 'UPDATE');
    IF updatable IS DISTINCT FROM planned THEN
        RAISE EXCEPTION 'V104 post-condition failed: % may update %', app_role, updatable;
    END IF;
END $$;
