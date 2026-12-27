-- Payment files of a large society (#584, ADR 0067 M9): the deduction list of one employer with
-- 98,000 people does not fit 5 MiB once every line has a name, and 98,000 payouts need fewer files.
-- Design authority: docs/database/member-erd.md ("stored_object") and docs/database/payments-erd.md
-- ("payout_batch").
--
-- WHAT IT CHANGES. chk_stored_object_size admits up to 10 MiB for `application/octet-stream`, the
-- type of statements, payment files and check-off files; every other type keeps 5 MiB.
-- chk_payout_batch_payout_count admits 2,000 payouts in a batch instead of 1,000.
--
-- No data, grant, permission or trigger (ADR 0024 does not apply). Each wider CHECK holds for every
-- existing row, so it is added NOT VALID and validated in the same transaction, under a 5 s lock
-- timeout. Not re-runnable: the pre-condition refuses a second run.

SET LOCAL lock_timeout = '5s';

DO $$
BEGIN
    IF (
        SELECT pg_catalog.count(*) FROM pg_catalog.pg_constraint
        WHERE (conrelid = 'public.stored_object'::pg_catalog.regclass
                AND conname = 'chk_stored_object_size'
                AND pg_catalog.pg_get_constraintdef(oid) NOT LIKE '%10485760%')
           OR (conrelid = 'public.payout_batch'::pg_catalog.regclass
                AND conname = 'chk_payout_batch_payout_count'
                AND pg_catalog.pg_get_constraintdef(oid) NOT LIKE '%2000%')
    ) <> 2 THEN
        RAISE EXCEPTION 'V137: a constraint to widen is missing or already widened';
    END IF;
END $$;

ALTER TABLE public.stored_object DROP CONSTRAINT chk_stored_object_size;
ALTER TABLE public.stored_object
    ADD CONSTRAINT chk_stored_object_size CHECK (size_bytes >= 1 AND size_bytes
        <= CASE WHEN content_type = 'application/octet-stream' THEN 10485760 ELSE 5242880 END)
        NOT VALID;
ALTER TABLE public.stored_object VALIDATE CONSTRAINT chk_stored_object_size;

ALTER TABLE public.payout_batch DROP CONSTRAINT chk_payout_batch_payout_count;
ALTER TABLE public.payout_batch
    ADD CONSTRAINT chk_payout_batch_payout_count CHECK (payout_count BETWEEN 1 AND 2000) NOT VALID;
ALTER TABLE public.payout_batch VALIDATE CONSTRAINT chk_payout_batch_payout_count;

DO $$
BEGIN
    IF (
        SELECT pg_catalog.count(*) FROM pg_catalog.pg_constraint
        WHERE convalidated
          AND ((conrelid = 'public.stored_object'::pg_catalog.regclass
                AND conname = 'chk_stored_object_size'
                AND pg_catalog.pg_get_constraintdef(oid) LIKE '%10485760%')
            OR (conrelid = 'public.payout_batch'::pg_catalog.regclass
                AND conname = 'chk_payout_batch_payout_count'
                AND pg_catalog.pg_get_constraintdef(oid) LIKE '%2000%'))
    ) <> 2 THEN
        RAISE EXCEPTION 'V137 post-condition failed: a constraint is not as declared';
    END IF;
END $$;
