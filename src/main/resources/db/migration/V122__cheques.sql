-- Issue #580 (E4.14, epic #566): cheques, taken from members and drawn for them.
-- Design authority: docs/database/payments-erd.md ("Cheques (#580)") and ADR 0067 (M12).
-- If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS. cheque: one paper cheque. IN is one a member paid with: its receipt is UNCLEARED,
-- and reaches no product, until the cheque clears. OUT is one drawn on a bank account of the
-- society for a payout.
--
-- WHAT IT CHANGES ON receipt. A cheque that clears moves its receipt from the cheque-clearing
-- account to the bank account, on the day it cleared, because that is where the bank's statement
-- shows the money. So the application role may update settlement_account_id and value_date, which
-- V117 kept from it, and the value date of a cheque may come after the day it was recorded. Its
-- amount, channel, posting date and reference stay as V117 left them: never rewritten.
--
-- NO PERMISSION. Whoever records receipts records cheques, and whoever prepares and approves
-- payouts draws and cancels them (ADR 0067 M12).
--
-- GRANTS. After a REVOKE ALL (V42's default privileges give full DML): SELECT and INSERT, and a
-- column-level UPDATE of what became of the cheque, of what was paid of its fee and of the drawer,
-- which erasure destroys. What the paper says is never rewritten. No DELETE.
--
-- RE-RUNS. Not re-runnable (the pre-condition refuses a second run). Pre- and post-conditions are
-- asserted in-file.
--
-- No trigger (ADR 0024 does not apply). One transaction under a 5 s lock timeout. CREATE TABLE
-- without IF NOT EXISTS on purpose (V43's precedent). The check on receipt is only loosened, so
-- every receipt of a tenant in use passes it.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V122: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.receipt') IS NULL
        OR pg_catalog.to_regclass('public.payout_instruction') IS NULL
    THEN
        RAISE EXCEPTION 'V122 expects receipt (V117) and payout_instruction (V116)';
    END IF;
    IF pg_catalog.to_regclass('public.cheque') IS NOT NULL THEN
        RAISE EXCEPTION 'V122: cheque already exists';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint
        WHERE conrelid = 'public.receipt'::regclass AND conname = 'chk_receipt_value_date')
    THEN
        RAISE EXCEPTION 'V122 expects chk_receipt_value_date on receipt (V117)';
    END IF;
END $$;

CREATE TABLE public.cheque (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    direction TEXT NOT NULL,
    status TEXT NOT NULL,
    receipt_id UUID,
    payout_instruction_id UUID,
    settlement_account_id UUID NOT NULL,
    cheque_number TEXT NOT NULL,
    bank_code TEXT,
    drawer_enc TEXT,
    cheque_date DATE NOT NULL,
    settled_on DATE,
    settled_journal_id UUID,
    bounce_reason TEXT,
    bounce_fee NUMERIC(23, 6),
    bounce_fee_paid NUMERIC(23, 6) NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_cheque_guid UNIQUE (guid),
    CONSTRAINT uq_cheque_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_cheque_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_cheque_receipt
        FOREIGN KEY (organisation_id, receipt_id)
        REFERENCES public.receipt (organisation_id, id),
    CONSTRAINT fk_cheque_payout_instruction
        FOREIGN KEY (organisation_id, payout_instruction_id)
        REFERENCES public.payout_instruction (organisation_id, id),
    CONSTRAINT fk_cheque_settlement_account
        FOREIGN KEY (organisation_id, settlement_account_id)
        REFERENCES public.settlement_account (organisation_id, id),
    CONSTRAINT fk_cheque_settled_journal
        FOREIGN KEY (organisation_id, settled_journal_id)
        REFERENCES public.journal_entry (organisation_id, id),
    CONSTRAINT chk_cheque_direction CHECK (direction IN ('IN', 'OUT')),
    CONSTRAINT chk_cheque_status CHECK (CASE direction
        WHEN 'IN' THEN status IN ('RECEIVED', 'CLEARED', 'BOUNCED')
        ELSE status IN ('ISSUED', 'PRESENTED', 'CANCELLED')
    END),
    CONSTRAINT chk_cheque_subject
        CHECK ((direction = 'IN') = (receipt_id IS NOT NULL)
            AND (direction = 'OUT') = (payout_instruction_id IS NOT NULL)),
    CONSTRAINT chk_cheque_number CHECK (cheque_number ~ '^[0-9A-Z]{1,20}$'),
    CONSTRAINT chk_cheque_drawer
        CHECK ((direction = 'IN') = (bank_code IS NOT NULL)
            AND (bank_code IS NULL OR bank_code ~ '^[0-9A-Z]{1,20}$')
            AND (drawer_enc IS NULL OR (direction = 'IN' AND char_length(drawer_enc) > 0))),
    CONSTRAINT chk_cheque_settled
        CHECK ((status IN ('RECEIVED', 'ISSUED')) = (settled_on IS NULL)
            AND (status IN ('CLEARED', 'BOUNCED', 'CANCELLED')) = (settled_journal_id IS NOT NULL)),
    CONSTRAINT chk_cheque_bounced
        CHECK ((status = 'BOUNCED') = (bounce_reason IS NOT NULL)
            AND (bounce_reason IS NULL OR bounce_reason IN (
                'INSUFFICIENT_FUNDS', 'ACCOUNT_CLOSED', 'PAYMENT_STOPPED', 'NOT_IN_ORDER',
                'RECORDED_IN_ERROR', 'OTHER'))),
    CONSTRAINT chk_cheque_bounce_fee
        CHECK ((bounce_fee IS NULL OR (status = 'BOUNCED' AND bounce_fee > 0))
            AND bounce_fee_paid BETWEEN 0 AND COALESCE(bounce_fee, 0)),
    CONSTRAINT chk_cheque_row_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_cheque_receipt
    ON public.cheque (organisation_id, receipt_id)
    WHERE receipt_id IS NOT NULL;

-- A payout is drawn once. Cancelling the cheque ends the payout too.
CREATE UNIQUE INDEX uq_cheque_payout_instruction
    ON public.cheque (organisation_id, payout_instruction_id)
    WHERE payout_instruction_id IS NOT NULL AND status <> 'CANCELLED';

-- A leaf of the society's own cheque book is used once, even when it was cancelled, and with or
-- without the leading zeros printed on it. A cheque
-- somebody else drew may come back and be paid in again, so its number may repeat.
CREATE UNIQUE INDEX uq_cheque_issued_number
    ON public.cheque (organisation_id, settlement_account_id, ltrim(cheque_number, '0'))
    WHERE direction = 'OUT';

CREATE INDEX idx_cheque_account_number
    ON public.cheque (organisation_id, settlement_account_id, ltrim(cheque_number, '0'));

CREATE INDEX idx_cheque_open
    ON public.cheque (organisation_id, direction, status);

ALTER TABLE public.receipt
    DROP CONSTRAINT chk_receipt_value_date,
    ADD CONSTRAINT chk_receipt_value_date
        CHECK (value_date <= business_date OR channel = 'CHEQUE');

COMMENT ON COLUMN public.receipt.value_date IS
    'The day the channel says the money moved; for a cheque that cleared, the day it cleared. '
    'The posting date is business_date.';
COMMENT ON TABLE public.cheque IS
    'A cheque a member paid with, or one drawn for a payout (ADR 0067 M12).';
COMMENT ON COLUMN public.cheque.settlement_account_id IS
    'The bank account it is paid into, or drawn on.';
COMMENT ON COLUMN public.cheque.drawer_enc IS
    'Who drew it and on which account, as an envelope; erasure removes it.';
COMMENT ON COLUMN public.cheque.settled_journal_id IS
    'What put the money in the bank, or undid it; a presented cheque posts nothing.';
COMMENT ON COLUMN public.cheque.bounce_fee IS
    'What the by-laws charged when it bounced; null for nothing.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.cheque FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.cheque TO %I', app_role);
    EXECUTE format('GRANT UPDATE (bounce_fee, bounce_fee_paid, bounce_reason, drawer_enc, '
        || 'row_version, settled_journal_id, settled_on, status, updated_at, updated_by)'
        || ' ON TABLE public.cheque TO %I', app_role);
    EXECUTE format('GRANT UPDATE (settlement_account_id, value_date)'
        || ' ON TABLE public.receipt TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    checked CONSTANT text := 'public.cheque';
    privilege text;
    updatable text[];
BEGIN
    IF NOT pg_catalog.has_table_privilege(app_role, checked, 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, checked, 'INSERT')
    THEN
        RAISE EXCEPTION 'V122 post-condition failed: % must hold SELECT, INSERT on %',
            app_role, checked;
    END IF;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER']
    LOOP
        IF pg_catalog.has_table_privilege(app_role, checked, privilege) THEN
            RAISE EXCEPTION 'V122 post-condition failed: % holds table-level % on %',
                app_role, privilege, checked;
        END IF;
    END LOOP;
    SELECT pg_catalog.array_agg(a.attname::text ORDER BY a.attname) INTO updatable
    FROM pg_catalog.pg_attribute a
    WHERE a.attrelid = checked::regclass AND a.attnum > 0 AND NOT a.attisdropped
      AND pg_catalog.has_column_privilege(app_role, checked, a.attname, 'UPDATE');
    IF updatable IS DISTINCT FROM ARRAY[
        'bounce_fee', 'bounce_fee_paid', 'bounce_reason', 'drawer_enc', 'row_version',
        'settled_journal_id', 'settled_on', 'status', 'updated_at', 'updated_by']
    THEN
        RAISE EXCEPTION 'V122 post-condition failed: % may update % of %',
            app_role, updatable, checked;
    END IF;
    SELECT pg_catalog.array_agg(a.attname::text ORDER BY a.attname) INTO updatable
    FROM pg_catalog.pg_attribute a
    WHERE a.attrelid = 'public.receipt'::regclass AND a.attnum > 0 AND NOT a.attisdropped
      AND pg_catalog.has_column_privilege(app_role, 'public.receipt', a.attname, 'UPDATE');
    IF updatable IS DISTINCT FROM ARRAY[
        'member_id', 'payer_reference_enc', 'reversed_at', 'row_version', 'settlement_account_id',
        'split_by', 'status', 'updated_at', 'updated_by', 'value_date']
    THEN
        RAISE EXCEPTION 'V122 post-condition failed: % may update % of receipt',
            app_role, updatable;
    END IF;
END $$;
