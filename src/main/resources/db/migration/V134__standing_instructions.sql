-- Issue #597 (E5.12, epic #585): standing instructions on savings accounts, and month-end charges.
-- Design authority: docs/database/deposits-erd.md ("Charges and standing orders (#597)") and
-- ADR 0068 (N8, N13, N15). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS.
--   1. standing_instruction: money a member wants moved out of a savings account again and again,
--      a fixed amount or all that is above one.
--   2. standing_instruction_run: what became of each due date, one row a date.
--   3. deposit_charge_run: how far one kind of charge of one month is, for the accounts of a
--      product in a branch, so that an account that had nothing is not charged later.
--   4. The platform default templates, by SMS and email, in English and Kiswahili, of
--      member.standing_instruction.failed and of member.deposits.behind (#598, which adds no
--      migration).
-- A charge itself is a movement whose reference names the month or the withdrawal.
-- No permission: an instruction takes savings.maintain, and what moving the money takes.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT, and a
-- column-level UPDATE of what running, pausing and ending an instruction sets, and of how far the
-- charges of a month are. Another amount or target is another instruction. No DELETE.
--
-- EXISTING TENANTS. None has an instruction, and none gets a message.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout; not idempotent
-- (the pre-condition refuses a second run).

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = '${app-role}') THEN
        RAISE EXCEPTION 'V134: the application role ${app-role} does not exist; V42 creates it';
    END IF;
    IF pg_catalog.to_regclass('public.standing_instruction') IS NOT NULL THEN
        RAISE EXCEPTION 'V134: table standing_instruction already exists';
    END IF;
    IF pg_catalog.to_regclass('public.deposit_charge_run') IS NOT NULL THEN
        RAISE EXCEPTION 'V134: table deposit_charge_run already exists';
    END IF;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 1. The instructions
-- ---------------------------------------------------------------------------------------------

CREATE TABLE public.standing_instruction (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    from_account_id UUID NOT NULL,
    deposit_family TEXT NOT NULL,
    kind TEXT NOT NULL,
    amount NUMERIC(23, 6) NOT NULL,
    target_type TEXT NOT NULL,
    target_account_id UUID,
    target_obligation TEXT,
    signed_by UUID[],
    frequency TEXT NOT NULL,
    given_on DATE NOT NULL,
    starts_on DATE NOT NULL,
    ends_on DATE,
    next_run_on DATE,
    retries SMALLINT NOT NULL,
    status TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_standing_instruction_guid UNIQUE (guid),
    CONSTRAINT uq_standing_instruction_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_standing_instruction_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_standing_instruction_from_account
        FOREIGN KEY (organisation_id, from_account_id, deposit_family)
        REFERENCES public.deposit_account (organisation_id, id, deposit_family),
    CONSTRAINT fk_standing_instruction_target_account
        FOREIGN KEY (organisation_id, target_account_id)
        REFERENCES public.deposit_account (organisation_id, id),
    CONSTRAINT chk_standing_instruction_family CHECK (deposit_family = 'FOSA'),
    CONSTRAINT chk_standing_instruction_kind CHECK (kind IN ('FIXED_AMOUNT', 'SWEEP_ABOVE')),
    CONSTRAINT chk_standing_instruction_amount CHECK (amount > 0),
    CONSTRAINT chk_standing_instruction_target
        CHECK (target_type IN ('DEPOSIT_ACCOUNT', 'OBLIGATION', 'PAYOUT')
            AND (target_account_id IS NOT NULL) = (target_type = 'DEPOSIT_ACCOUNT')
            AND target_account_id <> from_account_id),
    -- Null for an obligation of any kind, in the order of the by-laws.
    CONSTRAINT chk_standing_instruction_target_obligation
        CHECK (target_obligation IS NULL OR (target_type = 'OBLIGATION'
            AND target_obligation IN ('FEE', 'LOAN', 'SHARES'))),
    CONSTRAINT chk_standing_instruction_signed_by
        CHECK (signed_by IS NULL OR (target_type = 'PAYOUT'
            AND cardinality(signed_by) BETWEEN 1 AND 50
            AND array_position(signed_by, NULL) IS NULL)),
    CONSTRAINT chk_standing_instruction_frequency
        CHECK (frequency IN ('WEEKLY', 'MONTHLY', 'QUARTERLY', 'YEARLY')),
    CONSTRAINT chk_standing_instruction_dates
        CHECK (starts_on > given_on AND ends_on >= starts_on AND next_run_on >= starts_on
            AND next_run_on <= ends_on),
    CONSTRAINT chk_standing_instruction_retries CHECK (retries BETWEEN 0 AND 5),
    CONSTRAINT chk_standing_instruction_status
        CHECK (status IN ('ACTIVE', 'PAUSED', 'ENDED')
            AND (next_run_on IS NOT NULL) = (status = 'ACTIVE')),
    CONSTRAINT chk_standing_instruction_row_version CHECK (row_version >= 0)
);

CREATE INDEX idx_standing_instruction_from_account
    ON public.standing_instruction (organisation_id, from_account_id, id DESC);
CREATE INDEX idx_standing_instruction_target_account
    ON public.standing_instruction (organisation_id, target_account_id)
    WHERE target_account_id IS NOT NULL;
-- What the end of a day carries out.
CREATE INDEX idx_standing_instruction_due
    ON public.standing_instruction (organisation_id, next_run_on) WHERE status = 'ACTIVE';

COMMENT ON TABLE public.standing_instruction IS
    'Money a member wants moved out of a savings account again and again (ADR 0068 N8).';
COMMENT ON COLUMN public.standing_instruction.amount IS
    'What to move, or for SWEEP_ABOVE what to leave in the account.';
COMMENT ON COLUMN public.standing_instruction.given_on IS
    'The business date the member gave it, from which the by-laws'' notice of a withdrawal runs.';
COMMENT ON COLUMN public.standing_instruction.next_run_on IS
    'The due date that is carried out next; it stays until that one is done or given up.';
COMMENT ON COLUMN public.standing_instruction.signed_by IS
    'The signatories who signed for paying a joint, group or company member, by member id.';

-- ---------------------------------------------------------------------------------------------
-- 2. What became of each due date
-- ---------------------------------------------------------------------------------------------

CREATE TABLE public.standing_instruction_run (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    standing_instruction_id UUID NOT NULL,
    due_on DATE NOT NULL,
    status TEXT NOT NULL,
    attempts SMALLINT NOT NULL,
    attempted_on DATE NOT NULL,
    failure_code TEXT,
    movement_id UUID,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_standing_instruction_run_guid UNIQUE (guid),
    CONSTRAINT uq_standing_instruction_run_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_standing_instruction_run_due
        UNIQUE (organisation_id, standing_instruction_id, due_on),
    CONSTRAINT fk_standing_instruction_run_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_standing_instruction_run_instruction
        FOREIGN KEY (organisation_id, standing_instruction_id)
        REFERENCES public.standing_instruction (organisation_id, id),
    CONSTRAINT fk_standing_instruction_run_movement
        FOREIGN KEY (organisation_id, movement_id)
        REFERENCES public.deposit_movement (organisation_id, id),
    CONSTRAINT chk_standing_instruction_run_status
        CHECK (status IN ('RETRYING', 'DONE', 'FAILED', 'NOTHING_DUE')
            AND (movement_id IS NOT NULL) = (status = 'DONE')
            AND (failure_code IS NOT NULL) = (status IN ('RETRYING', 'FAILED'))),
    CONSTRAINT chk_standing_instruction_run_attempts
        CHECK (attempts > 0 AND attempted_on >= due_on),
    CONSTRAINT chk_standing_instruction_run_failure_code
        CHECK (failure_code ~ '^[a-z0-9_.]{1,100}$'),
    CONSTRAINT chk_standing_instruction_run_row_version CHECK (row_version >= 0)
);

COMMENT ON TABLE public.standing_instruction_run IS
    'What became of one due date of a standing instruction; it is carried out at most once.';
COMMENT ON COLUMN public.standing_instruction_run.attempted_on IS
    'The business date it was last tried on; it is tried once a day.';
COMMENT ON COLUMN public.standing_instruction_run.failure_code IS
    'The stable code of the refusal, never a message.';

-- ---------------------------------------------------------------------------------------------
-- 3. How far the charges of a month are
-- ---------------------------------------------------------------------------------------------

CREATE TABLE public.deposit_charge_run (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    deposit_product_id UUID NOT NULL,
    branch_id UUID NOT NULL,
    kind TEXT NOT NULL,
    charge_month DATE NOT NULL,
    status TEXT NOT NULL,
    last_account_id UUID,
    accounts INTEGER NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_deposit_charge_run_guid UNIQUE (guid),
    CONSTRAINT uq_deposit_charge_run_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT uq_deposit_charge_run
        UNIQUE (organisation_id, deposit_product_id, branch_id, charge_month, kind),
    CONSTRAINT fk_deposit_charge_run_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_deposit_charge_run_product
        FOREIGN KEY (organisation_id, deposit_product_id)
        REFERENCES public.deposit_product (organisation_id, id),
    CONSTRAINT fk_deposit_charge_run_branch
        FOREIGN KEY (organisation_id, branch_id) REFERENCES public.branch (organisation_id, id),
    CONSTRAINT fk_deposit_charge_run_last_account
        FOREIGN KEY (organisation_id, last_account_id)
        REFERENCES public.deposit_account (organisation_id, id),
    CONSTRAINT chk_deposit_charge_run_kind CHECK (kind IN ('MONTHLY', 'BELOW_MINIMUM')),
    CONSTRAINT chk_deposit_charge_run_month CHECK (extract(DAY FROM charge_month) = 1),
    CONSTRAINT chk_deposit_charge_run_status CHECK (status IN ('RUNNING', 'DONE')),
    CONSTRAINT chk_deposit_charge_run_accounts CHECK (accounts >= 0),
    CONSTRAINT chk_deposit_charge_run_row_version CHECK (row_version >= 0)
);

COMMENT ON TABLE public.deposit_charge_run IS
    'How far one kind of charge of one month is, for the accounts of a product in a branch.';
COMMENT ON COLUMN public.deposit_charge_run.charge_month IS 'The first day of the month.';
COMMENT ON COLUMN public.deposit_charge_run.last_account_id IS
    'The last account that was looked at, whether it had money to pay the charge or not.';
COMMENT ON COLUMN public.deposit_charge_run.accounts IS 'How many accounts paid it.';

-- One list drives the grants and their proof: the columns the application may update.
CREATE TEMPORARY TABLE v134_updatable ON COMMIT DROP AS
SELECT 'standing_instruction' AS name,
    ARRAY['next_run_on', 'row_version', 'status', 'updated_at', 'updated_by'] AS columns
UNION ALL
SELECT 'standing_instruction_run',
    ARRAY['attempted_on', 'attempts', 'failure_code', 'movement_id', 'row_version', 'status',
    'updated_at', 'updated_by']
UNION ALL
SELECT 'deposit_charge_run',
    ARRAY['accounts', 'last_account_id', 'row_version', 'status', 'updated_at', 'updated_by'];

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    granted record;
    privilege text;
    updatable text[];
BEGIN
    FOR granted IN SELECT * FROM v134_updatable LOOP
        EXECUTE format('REVOKE ALL ON TABLE public.%I FROM %I', granted.name, app_role);
        EXECUTE format('GRANT SELECT, INSERT ON TABLE public.%I TO %I', granted.name, app_role);
        IF cardinality(granted.columns) > 0 THEN
            EXECUTE format('GRANT UPDATE (%s) ON TABLE public.%I TO %I',
                array_to_string(granted.columns, ', '), granted.name, app_role);
        END IF;

        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, 'INSERT')
        THEN
            RAISE EXCEPTION 'V134 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, granted.name;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, privilege) THEN
                RAISE EXCEPTION 'V134 post-condition failed: % holds table-level % on %',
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
            RAISE EXCEPTION 'V134 post-condition failed: % may update % on %',
                app_role, updatable, granted.name;
        END IF;
    END LOOP;
END $$;

-- ---------------------------------------------------------------------------------------------
-- 4. The messages about a failed instruction, and about contributions that are behind (#598)
-- ---------------------------------------------------------------------------------------------

-- They name no amount: a text may be read by someone else.
WITH wording (event_code, language, greeting, subject, sentence) AS (
    VALUES
        ('member.standing_instruction.failed', 'en', 'Dear', 'Your standing order was not done',
         'We could not carry out your standing order. No money left your account for it. Please '
             'check your balance or contact our office. Member number: {member_number}.'),
        ('member.deposits.behind', 'en', 'Dear', 'Your monthly deposit is behind',
         'Your monthly member deposits are behind what was agreed. Please pay as soon as you '
             'can or contact our office. Member number: {member_number}.'),
        -- The Kiswahili wording needs a fluent reader, as V80's does.
        ('member.standing_instruction.failed', 'sw', 'Ndugu',
         'Agizo lako la kudumu halijatekelezwa',
         'Hatukuweza kutekeleza agizo lako la kudumu. Hakuna fedha iliyotoka kwenye akaunti yako '
             'kwa ajili yake. Tafadhali angalia salio lako au wasiliana na ofisi yetu. Namba ya '
             'uanachama: {member_number}.'),
        ('member.deposits.behind', 'sw', 'Ndugu', 'Amana yako ya kila mwezi imechelewa',
         'Amana yako ya uanachama ya kila mwezi iko nyuma ya kiasi kilichokubaliwa. Tafadhali '
             'lipa mapema iwezekanavyo au wasiliana na ofisi yetu. Namba ya uanachama: '
             '{member_number}.')
)
INSERT INTO public.notification_template (
    event_code, channel, language, subject, body, active, created_at, updated_at
)
SELECT event_code, 'SMS', language, CAST(NULL AS TEXT),
       '{society_name}: ' || greeting || ' {member_name}. ' || sentence, TRUE, NOW(), NOW()
FROM wording
UNION ALL
SELECT event_code, 'EMAIL', language, subject,
       greeting || ' {member_name},' || E'\n\n' || sentence || E'\n\n' || '{society_name}',
       TRUE, NOW(), NOW()
FROM wording;

DO $$
BEGIN
    IF (
        SELECT COUNT(*)
        FROM public.notification_template
        WHERE organisation_id IS NULL AND active
          AND event_code IN ('member.standing_instruction.failed', 'member.deposits.behind')
    ) <> 8 THEN
        RAISE EXCEPTION 'V134 post-condition failed: expected 8 default templates';
    END IF;
END $$;
