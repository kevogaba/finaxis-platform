-- FX revaluation: the accounts whose is_monetary flag deserves a human look (issue #445, ADR 0055).
--
-- V54 backfilled gl_account.is_monetary from the account class: TRUE for ASSET and LIABILITY, FALSE
-- for the rest. A class is only a guess at "settles in a fixed number of currency units". This
-- lists every live account in a currency other than the tenant's functional one that the period-end
-- revaluation WILL revalue (is_monetary = TRUE), and every ASSET or LIABILITY foreign account it
-- will NOT (is_monetary = FALSE, a deliberate or earlier correction), so an operator can confirm
-- each against the chart: fixed assets, prepayments, deferred income and inventory held in a
-- foreign currency are non-monetary and must be flagged FALSE before the first run. Read-only.
-- See docs/operations/fx-revaluation-monetary-flag-review.md.
--
-- A flag can be corrected through PATCH /api/v1/accounting/gl-accounts/{id} while no revaluation
-- line references the account.
--
-- Parameter, bound by name: :organisation_id. With psql:
--   psql -v organisation_id="'<uuid>'" --csv -f fx-revaluation-monetary-flag-review.sql
--
-- Columns: code, name, account_class, currency_code, is_monetary, status and review_reason.

SELECT a.account_code AS code,
       a.account_name AS name,
       a.account_class,
       a.currency_code,
       a.is_monetary,
       a.status,
       CASE
           WHEN a.is_monetary THEN 'REVALUED: confirm it settles in fixed currency units'
           ELSE 'NOT REVALUED: confirm it is a non-monetary item'
       END AS review_reason
FROM public.gl_account AS a
JOIN public.organisation AS o
  ON o.id = a.organisation_id
WHERE a.organisation_id = :organisation_id
  AND a.status <> 'CANCELLED'
  AND a.currency_code <> o.base_currency_code
  AND (a.is_monetary OR a.account_class IN ('ASSET', 'LIABILITY'))
ORDER BY a.account_code;
