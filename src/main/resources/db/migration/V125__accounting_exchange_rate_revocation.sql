-- Reference exchange rates: revoking an approved rate, the rate that replaced one, and why a
-- tolerance was retired. Design authority: ADR 0054 ("Amendment: revocation and reasons") and
-- docs/database/accounting-erd.md ("#444"). Extends V53.
--
-- WHAT IT ADDS.
--   1. exchange_rate gains the status REVOKED with revoked_by, revoked_at and revocation_reason: an
--      approved rate taken out of force with nothing in its place, by somebody other than the
--      person who approved it. Its approval stays on the row (decided_by, decided_at).
--   2. exchange_rate.superseded_by_rate_id: the approved correction that replaced a rate, of the
--      same tenant. NULL for one replaced before this migration, which a reader finds by its
--      currency, type and date.
--   3. exchange_rate_tolerance.retirement_reason: why a band was switched off. NULL for one its
--      successor replaced, and for one retired before this migration.
--
-- GRANTS. UPDATE on the five new columns, and nothing else (NarrowedTablePrivileges).
--
-- No permission: revoking is exchange_rate.approve's. No trigger (ADR 0024 does not apply). One
-- transaction under a 5 s lock timeout; both tables are small. Not re-runnable.

SET LOCAL lock_timeout = '5s';

ALTER TABLE public.exchange_rate
    ADD COLUMN revoked_by UUID,
    ADD COLUMN revoked_at TIMESTAMPTZ,
    ADD COLUMN revocation_reason TEXT,
    ADD COLUMN superseded_by_rate_id UUID,
    DROP CONSTRAINT chk_exchange_rate_status,
    DROP CONSTRAINT chk_exchange_rate_second_actor;

ALTER TABLE public.exchange_rate
    ADD CONSTRAINT chk_exchange_rate_status
        CHECK (status IN (
            'PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN', 'SUPERSEDED', 'REVOKED')),
    ADD CONSTRAINT chk_exchange_rate_second_actor
        CHECK (status NOT IN ('APPROVED', 'REJECTED', 'SUPERSEDED', 'REVOKED')
            OR decided_by <> proposed_by),
    ADD CONSTRAINT chk_exchange_rate_revocation
        CHECK (pg_catalog.num_nonnulls(revoked_by, revoked_at, revocation_reason)
                = CASE WHEN status = 'REVOKED' THEN 3 ELSE 0 END
            AND (revoked_by IS NULL OR revoked_by <> decided_by)
            AND (revocation_reason IS NULL
                OR (pg_catalog.char_length(revocation_reason) BETWEEN 1 AND 500
                    AND revocation_reason ~ '[^[:space:]]'))),
    ADD CONSTRAINT chk_exchange_rate_superseded_by
        CHECK (superseded_by_rate_id IS NULL
            OR (status = 'SUPERSEDED' AND superseded_by_rate_id <> id)),
    ADD CONSTRAINT fk_exchange_rate_superseded_by
        FOREIGN KEY (organisation_id, superseded_by_rate_id)
        REFERENCES public.exchange_rate (organisation_id, id);

ALTER TABLE public.exchange_rate_tolerance
    ADD COLUMN retirement_reason TEXT,
    ADD CONSTRAINT chk_exchange_rate_tolerance_retirement_reason
        CHECK (retirement_reason IS NULL
            OR (status = 'RETIRED'
                AND pg_catalog.char_length(retirement_reason) BETWEEN 1 AND 500
                AND retirement_reason ~ '[^[:space:]]'));

COMMENT ON COLUMN public.exchange_rate.revoked_by IS
    'Who took the approved rate out of force; never the person who approved it.';
COMMENT ON COLUMN public.exchange_rate.revoked_at IS 'When the approved rate was revoked.';
COMMENT ON COLUMN public.exchange_rate.revocation_reason IS
    'Why the approved rate was revoked. Kept here and never in audit_event.';
COMMENT ON COLUMN public.exchange_rate.superseded_by_rate_id IS
    'The approved correction that replaced this rate, for the same currency, type and date.';
COMMENT ON COLUMN public.exchange_rate_tolerance.retirement_reason IS
    'Why the band was switched off; null for one an approved successor replaced.';

-- ---------------------------------------------------------------------------------------------
-- Grants
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('GRANT UPDATE (revoked_by, revoked_at, revocation_reason, '
        'superseded_by_rate_id) ON TABLE public.exchange_rate TO %I', app_role);
    EXECUTE format('GRANT UPDATE (retirement_reason) '
        'ON TABLE public.exchange_rate_tolerance TO %I', app_role);
    IF NOT pg_catalog.has_column_privilege(
            app_role, 'public.exchange_rate', 'revocation_reason', 'UPDATE')
        OR NOT pg_catalog.has_column_privilege(
            app_role, 'public.exchange_rate_tolerance', 'retirement_reason', 'UPDATE')
        OR pg_catalog.has_column_privilege(
            app_role, 'public.exchange_rate', 'functional_per_unit_rate', 'UPDATE') THEN
        RAISE EXCEPTION 'V125 post-condition failed: the privileges of % are not as intended',
            app_role;
    END IF;
END $$;
