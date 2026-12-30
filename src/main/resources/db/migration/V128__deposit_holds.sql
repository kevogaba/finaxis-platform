-- Issue #590 (E5.5, epic #585): holds on deposit accounts, and the legal orders a second person
-- approves.
-- Design authority: docs/database/deposits-erd.md ("Holds (#590)") and ADR 0068 (D7, N9, N13). If
-- this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS.
--   1. deposit_hold: money of an account that may not leave it. A loan's collateral and a guarantee
--      are placed by the lender's own transaction, a legal order by an approved request. What is
--      available is worked out from the ACTIVE rows, never stored.
--   2. Two kinds of deposit_account_request, PLACE_HOLD and RELEASE_HOLD, and what they state: the
--      amount and the order's reference, and the hold.
--
-- A PLEDGE IS USED ONCE: uq_deposit_hold_pledge allows one ACTIVE hold for each kind and obligation
-- in the tenant, whichever account it is on. One legal order may name several accounts of a member,
-- so uq_deposit_hold_legal is for each account.
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT on
-- deposit_hold, and a column-level UPDATE of what an act changes. Nobody rewrites which account a
-- hold is on or its kind. No DELETE. The request gains an UPDATE of its hold and of the order's
-- reference, which erasure overwrites. It seeds no permission: a legal hold is asked for with the
-- family's `maintain` code and approved with its `approve` code, as a freeze is.
--
-- RE-RUNS. Not re-runnable (its pre-condition refuses a second run). Pre- and post-conditions are
-- asserted in-file. No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout;
-- the rebuilt CHECK scans deposit_account_request, a small table of requests people make.

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = '${app-role}') THEN
        RAISE EXCEPTION 'V128: the application role ${app-role} does not exist; V42 creates it';
    END IF;
    IF pg_catalog.to_regclass('public.deposit_hold') IS NOT NULL THEN
        RAISE EXCEPTION 'V128: table deposit_hold already exists';
    END IF;
    IF pg_catalog.to_regclass('public.deposit_account_request') IS NULL THEN
        RAISE EXCEPTION 'V128: expected deposit_account_request (V127)';
    END IF;
END $$;

CREATE TABLE public.deposit_hold (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    deposit_account_id UUID NOT NULL,
    hold_kind TEXT NOT NULL,
    amount NUMERIC(23, 6) NOT NULL,
    obligation_reference TEXT NOT NULL,
    status TEXT NOT NULL,
    ended_by UUID,
    ended_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_deposit_hold_guid UNIQUE (guid),
    CONSTRAINT uq_deposit_hold_organisation_id UNIQUE (organisation_id, id),
    -- The target of a request's key: a request names a hold of its own account.
    CONSTRAINT uq_deposit_hold_account_id UNIQUE (organisation_id, deposit_account_id, id),
    CONSTRAINT fk_deposit_hold_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_deposit_hold_account
        FOREIGN KEY (organisation_id, deposit_account_id)
        REFERENCES public.deposit_account (organisation_id, id),
    CONSTRAINT chk_deposit_hold_kind
        CHECK (hold_kind IN ('LOAN_COLLATERAL', 'GUARANTEE_LIEN', 'UNCLEARED', 'LEGAL')),
    CONSTRAINT chk_deposit_hold_amount CHECK (amount > 0),
    CONSTRAINT chk_deposit_hold_reference
        CHECK (char_length(obligation_reference) BETWEEN 1 AND 200
            AND obligation_reference ~ '[^[:space:]]'),
    CONSTRAINT chk_deposit_hold_status CHECK (status IN ('ACTIVE', 'RELEASED', 'OFFSET')),
    CONSTRAINT chk_deposit_hold_ended
        CHECK ((status = 'ACTIVE') = (ended_at IS NULL)
            AND (ended_at IS NULL) = (ended_by IS NULL)),
    CONSTRAINT chk_deposit_hold_row_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_deposit_hold_pledge
    ON public.deposit_hold (organisation_id, hold_kind, obligation_reference)
    WHERE status = 'ACTIVE' AND hold_kind <> 'LEGAL';
CREATE UNIQUE INDEX uq_deposit_hold_legal
    ON public.deposit_hold (organisation_id, deposit_account_id, obligation_reference)
    WHERE status = 'ACTIVE' AND hold_kind = 'LEGAL';
CREATE INDEX idx_deposit_hold_account
    ON public.deposit_hold (organisation_id, deposit_account_id, status);

COMMENT ON TABLE public.deposit_hold IS
    'Money of a deposit account that may not leave it (ADR 0068 N9): a pledge, or a legal order. '
    'An account''s available balance is its ledger balance less its ACTIVE holds.';
COMMENT ON COLUMN public.deposit_hold.obligation_reference IS
    'What the money answers for: the lender''s opaque id of a loan or guarantee, or the reference '
    'of a legal order, which is typed text and so personal data; erasure overwrites that one.';

ALTER TABLE public.deposit_account_request
    ADD COLUMN hold_amount NUMERIC(23, 6),
    ADD COLUMN hold_reference TEXT,
    ADD COLUMN deposit_hold_id UUID,
    ADD CONSTRAINT fk_deposit_account_request_hold
        FOREIGN KEY (organisation_id, deposit_account_id, deposit_hold_id)
        REFERENCES public.deposit_hold (organisation_id, deposit_account_id, id),
    DROP CONSTRAINT chk_deposit_account_request_kind,
    ADD CONSTRAINT chk_deposit_account_request_kind
        CHECK (kind IN ('FREEZE', 'UNFREEZE', 'REACTIVATE', 'END_TERM', 'PLACE_HOLD',
            'RELEASE_HOLD')),
    -- An approved order names the hold it placed; a release names its hold from the start.
    ADD CONSTRAINT chk_deposit_account_request_hold
        CHECK (CASE kind
            WHEN 'PLACE_HOLD' THEN hold_amount IS NOT NULL AND hold_reference IS NOT NULL
                AND (deposit_hold_id IS NOT NULL) = (status = 'APPROVED')
            WHEN 'RELEASE_HOLD' THEN hold_amount IS NULL AND hold_reference IS NULL
                AND deposit_hold_id IS NOT NULL
            ELSE hold_amount IS NULL AND hold_reference IS NULL AND deposit_hold_id IS NULL
        END),
    ADD CONSTRAINT chk_deposit_account_request_hold_amount
        CHECK (hold_amount IS NULL OR hold_amount > 0),
    ADD CONSTRAINT chk_deposit_account_request_hold_reference
        CHECK (hold_reference IS NULL OR (char_length(hold_reference) BETWEEN 1 AND 200
            AND hold_reference ~ '[^[:space:]]'));

-- One list drives the grants and their proof: the columns the application may update.
CREATE TEMPORARY TABLE v128_updatable ON COMMIT DROP AS
SELECT name, columns FROM (
    SELECT 'deposit_account_request' AS name,
        ARRAY['decided_at', 'decided_by', 'decision_reason', 'deposit_hold_id', 'hold_reference',
        'request_reason', 'row_version', 'self_approved', 'status', 'updated_at',
        'updated_by'] AS columns
    UNION ALL
    SELECT 'deposit_hold',
        ARRAY['amount', 'ended_at', 'ended_by', 'obligation_reference', 'row_version', 'status',
        'updated_at', 'updated_by']
) AS updatable;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    granted record;
    privilege text;
    updatable text[];
BEGIN
    FOR granted IN SELECT * FROM v128_updatable LOOP
        EXECUTE format('REVOKE ALL ON TABLE public.%I FROM %I', granted.name, app_role);
        EXECUTE format('GRANT SELECT, INSERT ON TABLE public.%I TO %I', granted.name, app_role);
        IF cardinality(granted.columns) > 0 THEN
            EXECUTE format('GRANT UPDATE (%s) ON TABLE public.%I TO %I',
                array_to_string(granted.columns, ', '), granted.name, app_role);
        END IF;

        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, 'SELECT')
            OR NOT pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, 'INSERT')
        THEN
            RAISE EXCEPTION 'V128 post-condition failed: % must hold SELECT, INSERT on %',
                app_role, granted.name;
        END IF;
        FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
        LOOP
            IF pg_catalog.has_table_privilege(app_role, 'public.' || granted.name, privilege) THEN
                RAISE EXCEPTION 'V128 post-condition failed: % holds table-level % on %',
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
            RAISE EXCEPTION 'V128 post-condition failed: % may update % on %',
                app_role, updatable, granted.name;
        END IF;
    END LOOP;
END $$;
