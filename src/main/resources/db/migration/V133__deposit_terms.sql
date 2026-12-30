-- Issue #596 (E5.11, epic #585): fixed and call deposits.
-- Design authority: docs/database/deposits-erd.md ("Terms (#596)") and ADR 0068 (N7, N8, N13, N14).
-- If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS.
--   1. deposit_term: one term of a fixed or call deposit, with the rules it was placed under. A
--      rollover is a new row.
--   2. deposit_opening_line.term_*: the running term an opening balance brings a fixed or call
--      deposit in with.
--   3. The platform default templates of member.deposit.matured, the message to a member whose
--      instruction could not be followed, by SMS and email, in English and Kiswahili.
-- No permission: placing and changing a term takes savings.maintain, ending one early the approval
-- of a request (savings.approve), and moving money into one savings.transfer.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT, and a
-- column-level UPDATE of what calling, instructing and ending a term sets. Nobody rewrites the
-- principal, the rate or the other rules. No DELETE. The new columns of the opening line fall under
-- its table-level grants.
--
-- EXISTING TENANTS. No tenant has a fixed or call deposit yet, and none gets a message.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout; not idempotent
-- (the pre-condition refuses a second run).

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = '${app-role}') THEN
        RAISE EXCEPTION 'V133: the application role ${app-role} does not exist; V42 creates it';
    END IF;
    IF pg_catalog.to_regclass('public.deposit_term') IS NOT NULL THEN
        RAISE EXCEPTION 'V133: table deposit_term already exists';
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 1. The terms
-- ---------------------------------------------------------------------------------------------

CREATE TABLE public.deposit_term (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    deposit_account_id UUID NOT NULL,
    deposit_family TEXT NOT NULL,
    deposit_product_version_id UUID NOT NULL,
    principal NUMERIC(23, 6) NOT NULL,
    rate_percent NUMERIC(9, 6) NOT NULL,
    day_count TEXT NOT NULL,
    early_interest_percent NUMERIC(5, 2) NOT NULL,
    term_months INTEGER,
    call_notice_days INTEGER,
    placed_on DATE NOT NULL,
    matures_on DATE,
    called_on DATE,
    instruction TEXT,
    transfer_to_account_id UUID,
    signed_by UUID[],
    status TEXT NOT NULL,
    ended_on DATE,
    forfeited_interest NUMERIC(23, 6),
    rolled_from_term_id UUID,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_deposit_term_guid UNIQUE (guid),
    CONSTRAINT uq_deposit_term_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_deposit_term_account UNIQUE (organisation_id, deposit_account_id, id),
    CONSTRAINT uq_deposit_term_rolled_from UNIQUE (organisation_id, rolled_from_term_id),
    CONSTRAINT fk_deposit_term_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_deposit_term_account
        FOREIGN KEY (organisation_id, deposit_account_id, deposit_family)
        REFERENCES public.deposit_account (organisation_id, id, deposit_family),
    CONSTRAINT fk_deposit_term_product_version
        FOREIGN KEY (organisation_id, deposit_product_version_id)
        REFERENCES public.deposit_product_version (organisation_id, id),
    CONSTRAINT fk_deposit_term_transfer_to
        FOREIGN KEY (organisation_id, transfer_to_account_id, deposit_family)
        REFERENCES public.deposit_account (organisation_id, id, deposit_family),
    CONSTRAINT fk_deposit_term_rolled_from
        FOREIGN KEY (organisation_id, deposit_account_id, rolled_from_term_id)
        REFERENCES public.deposit_term (organisation_id, deposit_account_id, id),
    CONSTRAINT chk_deposit_term_family CHECK (deposit_family = 'FOSA'),
    CONSTRAINT chk_deposit_term_principal CHECK (principal > 0),
    CONSTRAINT chk_deposit_term_rate CHECK (rate_percent BETWEEN 0 AND 100),
    CONSTRAINT chk_deposit_term_early_interest CHECK (early_interest_percent BETWEEN 0 AND 100),
    CONSTRAINT chk_deposit_term_day_count
        CHECK (day_count IN ('ACTUAL_365', 'ACTUAL_360', 'ACTUAL_ACTUAL')),
    -- A fixed deposit has months and a last day from its start; a call deposit has a notice, and a
    -- last day once it was called.
    CONSTRAINT chk_deposit_term_length
        CHECK (CASE WHEN call_notice_days IS NULL
            THEN term_months IS NOT NULL AND term_months > 0 AND matures_on IS NOT NULL
                AND called_on IS NULL
            ELSE call_notice_days > 0 AND term_months IS NULL
                AND num_nulls(matures_on, called_on) IN (0, 2)
        END),
    CONSTRAINT chk_deposit_term_dates
        CHECK (matures_on > placed_on AND called_on >= placed_on AND ended_on >= placed_on),
    CONSTRAINT chk_deposit_term_instruction
        CHECK (instruction IN ('ROLL_PRINCIPAL', 'ROLL_ALL', 'TRANSFER', 'PAY_OUT')
            AND (instruction IS NULL) = (matures_on IS NULL)
            AND (call_notice_days IS NULL OR instruction IN ('TRANSFER', 'PAY_OUT'))),
    CONSTRAINT chk_deposit_term_transfer_to
        CHECK ((transfer_to_account_id IS NOT NULL) = (instruction IS NOT DISTINCT FROM 'TRANSFER')
            AND transfer_to_account_id <> deposit_account_id),
    CONSTRAINT chk_deposit_term_signed_by
        CHECK (signed_by IS NULL OR (instruction IS NOT DISTINCT FROM 'PAY_OUT'
            AND cardinality(signed_by) BETWEEN 1 AND 50
            AND array_position(signed_by, NULL) IS NULL)),
    CONSTRAINT chk_deposit_term_status
        CHECK (status IN ('RUNNING', 'MATURED', 'ROLLED', 'ENDED', 'ENDED_EARLY')
            AND (ended_on IS NULL) = (status = 'RUNNING')
            AND (forfeited_interest IS NOT NULL) = (status = 'ENDED_EARLY')),
    CONSTRAINT chk_deposit_term_forfeited CHECK (forfeited_interest >= 0),
    CONSTRAINT chk_deposit_term_row_version CHECK (row_version >= 0)
);

-- One term of an account runs at a time.
CREATE UNIQUE INDEX uq_deposit_term_running
    ON public.deposit_term (organisation_id, deposit_account_id) WHERE status = 'RUNNING';
CREATE INDEX idx_deposit_term_account
    ON public.deposit_term (organisation_id, deposit_account_id, placed_on DESC, id DESC);
-- What the end of a day settles.
CREATE INDEX idx_deposit_term_maturing
    ON public.deposit_term (organisation_id, matures_on) WHERE status = 'RUNNING';

COMMENT ON TABLE public.deposit_term IS
    'One term of a fixed or call deposit and the rules it was placed under (ADR 0068 N7). A '
    'rollover is a new row.';
COMMENT ON COLUMN public.deposit_term.rate_percent IS
    'What the principal earns a year for the whole term, taken from the rate table when placed.';
COMMENT ON COLUMN public.deposit_term.matures_on IS
    'The first day the term no longer earns; of a call deposit once it was called.';
COMMENT ON COLUMN public.deposit_term.instruction IS
    'What becomes of the money when the term ends. MATURED says it could not be followed.';
COMMENT ON COLUMN public.deposit_term.signed_by IS
    'The signatories who signed for paying a joint, group or company member, by member id.';
COMMENT ON COLUMN public.deposit_term.forfeited_interest IS
    'What a member who ended the term early gave up of the interest it had earned.';

-- One list drives the grants and their proof: the columns the application may update.
CREATE TEMPORARY TABLE v133_updatable ON COMMIT DROP AS
SELECT 'deposit_term' AS name,
    ARRAY['called_on', 'ended_on', 'forfeited_interest', 'instruction', 'matures_on',
    'row_version', 'signed_by', 'status', 'transfer_to_account_id', 'updated_at',
    'updated_by'] AS columns;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    granted record;
    privilege text;
    updatable text[];
BEGIN
    FOR granted IN SELECT * FROM v133_updatable LOOP
        EXECUTE format('REVOKE ALL ON TABLE public.%I FROM %I', granted.name, app_role);
        EXECUTE format('GRANT SELECT, INSERT ON TABLE public.%I TO %I', granted.name, app_role);
        IF cardinality(granted.columns) > 0 THEN
            EXECUTE format('GRANT UPDATE (%s) ON TABLE public.%I TO %I',
                array_to_string(granted.columns, ', '), granted.name, app_role);
        END IF;

        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, 'INSERT')
        THEN
            RAISE EXCEPTION 'V133 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, granted.name;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, privilege) THEN
                RAISE EXCEPTION 'V133 post-condition failed: % holds table-level % on %',
                    app_role, privilege, granted.name;
            END IF;
        END LOOP;
        SELECT COALESCE(pg_catalog.array_agg(
            c.column_name::text ORDER BY c.column_name::text COLLATE "C"), ARRAY[]::text[])
        INTO updatable
        FROM information_schema.columns c
        WHERE c.table_schema = 'public' AND c.table_name = granted.name
          AND pg_catalog.has_column_privilege(app_role, 'public.' || granted.name,
              c.column_name, 'UPDATE');
        IF updatable IS DISTINCT FROM granted.columns THEN
            RAISE EXCEPTION 'V133 post-condition failed: % may update % on %',
                app_role, updatable, granted.name;
        END IF;
    END LOOP;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 2. The term an opening balance brings in
-- ---------------------------------------------------------------------------------------------

ALTER TABLE public.deposit_opening_line
    ADD COLUMN term_product_version_id UUID,
    ADD COLUMN term_rate_percent NUMERIC(9, 6),
    ADD COLUMN term_placed_on DATE,
    ADD COLUMN term_matures_on DATE,
    ADD COLUMN term_instruction TEXT,
    ADD CONSTRAINT fk_deposit_opening_line_term_version
        FOREIGN KEY (organisation_id, term_product_version_id)
        REFERENCES public.deposit_product_version (organisation_id, id),
    ADD CONSTRAINT chk_deposit_opening_line_term
        CHECK (num_nulls(term_product_version_id, term_rate_percent, term_placed_on) IN (0, 3)
            AND num_nulls(term_matures_on, term_instruction) IN (0, 2)
            AND (term_matures_on IS NULL OR term_placed_on IS NOT NULL)
            AND term_matures_on > term_placed_on
            AND term_rate_percent BETWEEN 0 AND 100
            AND term_instruction IN ('ROLL_PRINCIPAL', 'ROLL_ALL')
            AND (term_placed_on IS NULL OR deposit_family = 'FOSA'));

COMMENT ON COLUMN public.deposit_opening_line.term_product_version_id IS
    'The terms of the product whose other rules the opened term is held under.';

-- ---------------------------------------------------------------------------------------------
-- 3. The message about a term whose instruction could not be followed
-- ---------------------------------------------------------------------------------------------

-- It names no amount: a text may be read by someone else.
WITH wording (language, greeting, subject, sentence) AS (
    VALUES
        ('en', 'Dear', 'Your term deposit has ended',
         'Your term deposit has ended and we could not do as you asked with the money. It is '
             'safe in your account and earns no interest. Please contact our office. '
             'Member number: {member_number}.'),
        -- The Kiswahili wording needs a fluent reader, as V80's does.
        ('sw', 'Ndugu', 'Amana yako ya muda maalum imeisha',
         'Amana yako ya muda maalum imeisha na hatukuweza kutekeleza maelekezo yako. Fedha '
             'ziko salama kwenye akaunti yako bila kupata riba. Tafadhali wasiliana na ofisi '
             'yetu. Namba ya uanachama: {member_number}.')
)
INSERT INTO public.notification_template (
    event_code, channel, language, subject, body, active, created_at, updated_at
)
SELECT 'member.deposit.matured', 'SMS', language, CAST(NULL AS TEXT),
       '{society_name}: ' || greeting || ' {member_name}. ' || sentence, TRUE, NOW(), NOW()
FROM wording
UNION ALL
SELECT 'member.deposit.matured', 'EMAIL', language, subject,
       greeting || ' {member_name},' || E'\n\n' || sentence || E'\n\n' || '{society_name}',
       TRUE, NOW(), NOW()
FROM wording;

DO $$
BEGIN
    IF (
        SELECT COUNT(*)
        FROM public.notification_template
        WHERE organisation_id IS NULL AND active AND event_code = 'member.deposit.matured'
    ) <> 4 THEN
        RAISE EXCEPTION 'V133 post-condition failed: expected 4 default templates of '
            'member.deposit.matured';
    END IF;
END $$;
