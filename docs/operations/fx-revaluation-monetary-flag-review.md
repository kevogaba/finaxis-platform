# FX revaluation: reviewing the monetary flag

`V54` (#445, ADR 0055) adds `gl_account.is_monetary`. The period-end revaluation revalues only the
accounts that carry it, so a wrong flag either revalues something that must stay at its historical
rate or leaves an exposure unadjusted.

## What the migration did

It backfilled the flag from the account class: `TRUE` for `ASSET` and `LIABILITY`, `FALSE` for
`EQUITY`, `INCOME` and `EXPENSE` (`chk_gl_account_monetary_class` holds the last three at `FALSE`).
A class is a guess. Fixed assets, prepayments, deferred income and inventory are non-monetary
whatever their class.

## The review

Before the first revaluation run, run
[`sql/fx-revaluation-monetary-flag-review.sql`](sql/fx-revaluation-monetary-flag-review.sql)
for each tenant that holds a foreign-currency account. It lists every live foreign-currency account the run
will revalue, and every `ASSET` or `LIABILITY` foreign account it will not, with the reason to
look. It is read-only and takes `:organisation_id`.

Correct a flag with `PATCH /api/v1/accounting/gl-accounts/{id}` and `is_monetary`. An `ACTIVE`
account accepts a flag-only change, which the chart service audits like any amendment (the audit row
names the field, never a value). Once a revaluation line references the account the flag is fixed
(409 `accounting.gl_account_monetary_flag_fixed`): changing it would rewrite what an earlier run
did.

A foreign account with no balance needs no action: a run skips it.
