-- Projection freshness (issue #451, #53): which tenants' daily-balance projection is behind.
--
-- The scheduled proof sweep publishes only the number of tenants that are behind and the largest
-- lag (a tenant label would break ADR 0052's no-organisation-label rule); this names them. One row
-- per tenant that has a journal recorded on a business date it has already left, after the
-- projection watermark (the latest business date a build settled), so the build has not projected
-- it. A tenant that is up to date returns NO row. Read-only. See
-- docs/operations/accounting-observability.md (alert W12).
--
-- Why this is "behind" and not "the watermark is old": the projection is sparse, so a build for a
-- quiet day writes nothing and the watermark stands still. A tenant that simply posted nothing for
-- a weekend is current. A journal recorded on a business date after the watermark and before the
-- tenant's current business date is a settled day the build has missed. A journal recorded on the
-- current business date is not behind: the build settles a day when the tenant leaves it.
--
-- A tenant whose projection was never built (no watermark) and that has a settled journal is
-- behind, measured from that journal.
--
-- Parameter, bound by name: :lag_days, the sweep's
-- finaxis.accounting.proof-sweep.projection-lag-days (default 1): only tenants whose lag is
-- greater are returned. With psql:
--   psql -v lag_days=1 --csv -f projection-freshness.sql
--
-- Cost: two index probes per tenant (idx_gl_account_daily_balance_watermark, then
-- idx_journal_entry_business_date), so it grows with the number of tenants and not with a ledger.
--
-- Columns: organisation_id, current_business_date, projection_watermark (NULL when never built),
-- earliest_unprojected_business_date and lag_days (current_business_date less that date).
-- Remedy: let the failed build job retry, or run the operator rebuild
-- (reconciliation.run) for the tenant's accounts; do not edit the projection.

SELECT b.organisation_id,
       b.current_business_date,
       wm.watermark AS projection_watermark,
       unprojected.earliest AS earliest_unprojected_business_date,
       b.current_business_date - unprojected.earliest AS lag_days
FROM public.business_date b
CROSS JOIN LATERAL (
    SELECT pg_catalog.max(w.built_for_business_date) AS watermark
    FROM public.gl_account_daily_balance w
    WHERE w.organisation_id = b.organisation_id
) wm
CROSS JOIN LATERAL (
    SELECT pg_catalog.min(je.business_date) AS earliest
    FROM public.journal_entry je
    WHERE je.organisation_id = b.organisation_id
      AND je.business_date > COALESCE(wm.watermark, DATE '1900-01-01')
      AND je.business_date < b.current_business_date
) unprojected
WHERE b.current_business_date - unprojected.earliest > :lag_days
ORDER BY lag_days DESC, b.organisation_id;
