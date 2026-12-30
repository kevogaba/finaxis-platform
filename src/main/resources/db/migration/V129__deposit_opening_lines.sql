-- Issue #591 (E5.6, epic #585): what each deposit account held when the society moved to Finaxis.
-- Design authority: docs/database/deposits-erd.md ("Opening detail (#591)") and ADR 0068 (N14).
-- If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS: deposit_opening_line, one row for each account an opening batch (V71) brings in,
-- for both families. The lines of a family must total the batch's line on that family's control
-- account in each branch. The batch's approval opens the accounts and turns each line into an
-- OPENING movement (deposit_movement, V127), which is the lasting record. A family is copied under
-- a key to the product, so a line can never count for the other family.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT, INSERT and DELETE (a
-- draft's line is replaced whole), and a column-level UPDATE of the stamps, which a row lock needs.
-- Whose money, and how much, is never rewritten in place.
--
-- RE-RUNS. Not re-runnable (its pre-condition refuses a second run). Pre- and post-conditions are
-- asserted in-file. No data, no permission (openings use accounting's own), no trigger (ADR 0024
-- does not apply). One transaction under a 5 s lock timeout. CREATE TABLE without IF NOT EXISTS on
-- purpose (V43's precedent). No tenant has a deposit product yet, so nothing of theirs changes.

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = '${app-role}') THEN
        RAISE EXCEPTION 'V129: the application role does not exist; V42 creates it';
    END IF;
    IF pg_catalog.to_regclass('public.deposit_opening_line') IS NOT NULL THEN
        RAISE EXCEPTION 'V129: table deposit_opening_line already exists';
    END IF;
END $$;

CREATE TABLE public.deposit_opening_line (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    opening_balance_batch_id UUID NOT NULL,
    member_id UUID NOT NULL,
    deposit_product_id UUID NOT NULL,
    deposit_family TEXT NOT NULL,
    branch_id UUID NOT NULL,
    account_number_stem TEXT NOT NULL,
    line_reference TEXT,
    amount NUMERIC(23, 6) NOT NULL,
    monthly_amount NUMERIC(23, 6),
    last_activity_on DATE,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_deposit_opening_line_guid UNIQUE (guid),
    CONSTRAINT uq_deposit_opening_line_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_deposit_opening_line_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_deposit_opening_line_batch
        FOREIGN KEY (organisation_id, opening_balance_batch_id)
        REFERENCES public.opening_balance_batch (organisation_id, id),
    CONSTRAINT fk_deposit_opening_line_member
        FOREIGN KEY (organisation_id, member_id) REFERENCES public.member (organisation_id, id),
    CONSTRAINT fk_deposit_opening_line_product
        FOREIGN KEY (organisation_id, deposit_product_id, deposit_family)
        REFERENCES public.deposit_product (organisation_id, id, deposit_family),
    CONSTRAINT fk_deposit_opening_line_branch
        FOREIGN KEY (organisation_id, branch_id) REFERENCES public.branch (organisation_id, id),
    CONSTRAINT chk_deposit_opening_line_amount CHECK (amount > 0),
    CONSTRAINT chk_deposit_opening_line_account_number_stem
        CHECK (char_length(account_number_stem) BETWEEN 1 AND 65
            AND account_number_stem ~ '[^[:space:]]'),
    CONSTRAINT chk_deposit_opening_line_reference
        CHECK (line_reference ~ '^[A-Za-z0-9][A-Za-z0-9 ./_-]{0,59}$'),
    CONSTRAINT chk_deposit_opening_line_monthly_amount CHECK (monthly_amount >= 0),
    -- A member may have several savings accounts of one product, told apart by their old numbers;
    -- they have one BOSA account of it, which alone has an agreed monthly amount.
    CONSTRAINT chk_deposit_opening_line_family_details
        CHECK (CASE deposit_family
            WHEN 'BOSA' THEN line_reference IS NULL AND last_activity_on IS NULL
            ELSE line_reference IS NOT NULL AND monthly_amount IS NULL
        END),
    CONSTRAINT chk_deposit_opening_line_row_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_deposit_opening_line_bosa
    ON public.deposit_opening_line
        (organisation_id, opening_balance_batch_id, deposit_product_id, member_id)
    WHERE deposit_family = 'BOSA';
CREATE UNIQUE INDEX uq_deposit_opening_line_fosa
    ON public.deposit_opening_line
        (organisation_id, opening_balance_batch_id, deposit_product_id, line_reference)
    WHERE deposit_family = 'FOSA';
CREATE INDEX idx_deposit_opening_line_member
    ON public.deposit_opening_line (organisation_id, member_id);

COMMENT ON TABLE public.deposit_opening_line IS
    'What a member''s deposit account held when the society moved to Finaxis, as one opening batch '
    'states it (ADR 0068 N14). Changed only while the batch is a draft; its approval opens the '
    'account and makes the OPENING movement, whose source_reference names the batch.';
COMMENT ON COLUMN public.deposit_opening_line.account_number_stem IS
    'The start of the number the account gets, which a counter follows when it is taken.';
COMMENT ON COLUMN public.deposit_opening_line.line_reference IS
    'The savings account''s number in the old books, which names the line.';
COMMENT ON COLUMN public.deposit_opening_line.last_activity_on IS
    'When the member last used the savings account, if known; dormancy counts from it. Without it '
    'the opening date counts, so nobody turns dormant for want of history.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    planned CONSTANT text[] := ARRAY['row_version', 'updated_at', 'updated_by'];
    privilege text;
    updatable text[];
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.deposit_opening_line FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT, DELETE ON TABLE public.deposit_opening_line TO %I',
        app_role);
    EXECUTE format('GRANT UPDATE (%s) ON TABLE public.deposit_opening_line TO %I',
        array_to_string(planned, ', '), app_role);

    FOREACH privilege IN ARRAY ARRAY['SELECT', 'INSERT', 'DELETE']
    LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, 'public.deposit_opening_line', privilege)
        THEN
            RAISE EXCEPTION 'V129 post-condition failed: % must hold %', app_role, privilege;
        END IF;
    END LOOP;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
    LOOP
        IF pg_catalog.has_table_privilege(app_role, 'public.deposit_opening_line', privilege) THEN
            RAISE EXCEPTION 'V129 post-condition failed: % holds table-level %',
                app_role, privilege;
        END IF;
    END LOOP;
    SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name::text COLLATE "C")
    INTO updatable
    FROM information_schema.columns c
    WHERE c.table_schema = 'public' AND c.table_name = 'deposit_opening_line'
      AND pg_catalog.has_column_privilege(app_role, 'public.deposit_opening_line',
          c.column_name, 'UPDATE');
    IF updatable IS DISTINCT FROM planned THEN
        RAISE EXCEPTION 'V129 post-condition failed: % may update %', app_role, updatable;
    END IF;
END $$;
