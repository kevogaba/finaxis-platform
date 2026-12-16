-- Issue #447 (ADR 0057): a posting rule can carry the FX-rounding line of an exchange.
--
-- WHAT IT ADDS. posting_rule_leg.is_rounding (BOOLEAN NOT NULL, backfilled FALSE): a leg the rule's
-- author declares as the one line the engine derives, the difference between the two sides of an
-- exchange after every other leg has converted. A rounding leg carries no fact and no side, so
-- amount_source and direction become nullable, and chk_posting_rule_leg_rounding_shape ties a null
-- fact and a null side to a rounding leg exactly: an ordinary leg is what it was, a rounding leg is
-- the 100% non-residual leg with neither. uq_posting_rule_leg_rounding allows at most one per
-- version. Which account it names (the tenant's FX_ROUNDING account) and the bound on its amount
-- are rules no CHECK can state: the rule service checks the first at submission and approval and
-- the engine's FX-rounding bound (ADR 0050 decision 6) holds the second at every posting.
--
-- No new table, no grant (the application role's privileges on posting_rule_leg are unchanged), no
-- permission, no trigger. posting_rule_leg is configuration, not a hot table, so the ALTERs run in
-- this transaction under a bounded lock wait. Not idempotent, on purpose (V43, V47 and V49's
-- precedent): the precondition fails if the column already exists.

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = 'public' AND table_name = 'posting_rule_leg'
          AND column_name = 'is_rounding'
    ) THEN
        RAISE EXCEPTION 'public.posting_rule_leg.is_rounding already exists';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.posting_rule_leg
        WHERE amount_source IS NULL OR direction IS NULL
    ) THEN
        RAISE EXCEPTION 'Every existing posting_rule_leg must keep a fact and a side';
    END IF;
END $$;

ALTER TABLE public.posting_rule_leg ADD COLUMN is_rounding BOOLEAN;
UPDATE public.posting_rule_leg SET is_rounding = FALSE;
ALTER TABLE public.posting_rule_leg ALTER COLUMN is_rounding SET NOT NULL;
ALTER TABLE public.posting_rule_leg ALTER COLUMN is_rounding SET DEFAULT FALSE;

ALTER TABLE public.posting_rule_leg ALTER COLUMN amount_source DROP NOT NULL;
ALTER TABLE public.posting_rule_leg ALTER COLUMN direction DROP NOT NULL;

ALTER TABLE public.posting_rule_leg
    ADD CONSTRAINT chk_posting_rule_leg_rounding_shape CHECK (
        (NOT is_rounding AND amount_source IS NOT NULL AND direction IS NOT NULL)
        OR (is_rounding AND amount_source IS NULL AND direction IS NULL
            AND NOT is_residual AND amount_percentage = 100)
    );

CREATE UNIQUE INDEX uq_posting_rule_leg_rounding
    ON public.posting_rule_leg (organisation_id, posting_rule_version_id)
    WHERE is_rounding;

COMMENT ON COLUMN public.posting_rule_leg.is_rounding IS
    'The one leg of a version the engine derives (ADR 0057): the difference between the two '
    'sides after every other leg has converted, on the side that restores balance, and no line '
    'at all when the difference is zero. It names the tenant''s FX_ROUNDING account, carries no '
    'fact and no side, and is held to the FX-rounding bound of ADR 0050 decision 6 at every '
    'posting. At most one per version. Issue #447.';
COMMENT ON COLUMN public.posting_rule_leg.direction IS
    'DEBIT or CREDIT; NULL only on a rounding leg, whose side the engine derives from the '
    'difference it closes (chk_posting_rule_leg_rounding_shape).';
COMMENT ON COLUMN public.posting_rule_leg.amount_source IS
    'The FinancialFact code whose amount this leg carries, e.g. PRINCIPAL or FEE. A fact the '
    'intent does not supply is a resolution failure, never a zero line. NULL only on a rounding '
    'leg (chk_posting_rule_leg_rounding_shape).';

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = 'public' AND table_name = 'posting_rule_leg'
          AND column_name = 'is_rounding' AND is_nullable = 'NO'
    ) THEN
        RAISE EXCEPTION 'public.posting_rule_leg.is_rounding is missing or nullable';
    END IF;
    IF EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = 'public' AND table_name = 'posting_rule_leg'
          AND column_name IN ('amount_source', 'direction') AND is_nullable = 'NO'
    ) THEN
        RAISE EXCEPTION 'posting_rule_leg.amount_source and direction must be nullable';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint
        WHERE conname = 'chk_posting_rule_leg_rounding_shape'
          AND conrelid = 'public.posting_rule_leg'::regclass AND convalidated
    ) THEN
        RAISE EXCEPTION 'chk_posting_rule_leg_rounding_shape is missing or not validated';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_index i
        JOIN pg_catalog.pg_class c ON c.oid = i.indexrelid
        WHERE c.relname = 'uq_posting_rule_leg_rounding'
          AND c.relnamespace = 'public'::regnamespace
          AND i.indisvalid AND i.indisunique AND i.indpred IS NOT NULL
    ) THEN
        RAISE EXCEPTION 'uq_posting_rule_leg_rounding is missing, invalid or not a partial unique';
    END IF;
    IF EXISTS (SELECT 1 FROM public.posting_rule_leg WHERE is_rounding) THEN
        RAISE EXCEPTION 'No existing posting_rule_leg may be a rounding leg';
    END IF;
END $$;
