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
-- A cold per-account repair is not a completed build: with no watermark, an operator rebuild of one
-- account stamps its rows with the tenant's earliest journal business date, so the watermark can
-- equal a date whose journals only that account has projected. A journal on a watermark date that
-- is also the tenant's earliest therefore counts as unprojected when one of its lines posts to an
-- account with no projection row at all (a completed build writes a row for every account that
-- moved). Limit: an account that has some row but is missing this day is not seen; the drift
-- proof (the sweep's projection step) is the detector for that.
--
-- A tenant whose projection was never built (no watermark) and that has a settled journal is
-- behind, measured from that journal.
--
-- Parameter, bound by name: :lag_days, the sweep's
-- finaxis.accounting.proof-sweep.projection-lag-days (default 1): only tenants whose lag is
-- greater are returned. With psql:
--   psql -v lag_days=1 --csv -f projection-freshness.sql
--
-- Cost: three index probes per tenant (idx_gl_account_daily_balance_watermark, then
-- idx_journal_entry_business_date twice, the second an equality on the watermark date), so it grows with the number of tenants and not with a ledger.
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
) after_wm
CROSS JOIN LATERAL (
    -- the cold-repair check: its own equality bound on the watermark date, so the lookup above
    -- keeps a plain lower bound and never walks history below the watermark
    SELECT pg_catalog.min(je.business_date) AS earliest
    FROM public.journal_entry je
    WHERE je.organisation_id = b.organisation_id
      AND je.business_date = wm.watermark
      AND je.business_date < b.current_business_date
      AND NOT EXISTS (
          SELECT 1 FROM public.journal_entry earlier
          WHERE earlier.organisation_id = je.organisation_id
            AND earlier.business_date < je.business_date)
      AND EXISTS (
          SELECT 1 FROM public.journal_line l
          WHERE l.organisation_id = je.organisation_id
            AND l.journal_entry_id = je.id
            AND NOT EXISTS (
                SELECT 1 FROM public.gl_account_daily_balance p
                WHERE p.organisation_id = l.organisation_id
                  AND p.gl_account_id = l.gl_account_id))
) cold
CROSS JOIN LATERAL (
    SELECT LEAST(after_wm.earliest, cold.earliest) AS earliest
) unprojected
WHERE b.current_business_date - unprojected.earliest > :lag_days
ORDER BY lag_days DESC, b.organisation_id;
