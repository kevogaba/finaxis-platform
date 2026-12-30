# Adopting a chart of accounts (#523, ADR 0061 D8 and B8)

A regulatory pack can offer a chart of accounts. A tenant adopts it once, before it has any
account. One person requests it and another approves it. A chart can also be built by hand, which
stays possible afterwards too.

## The seeded templates

`V75` seeded one template per pack, `SACCO-GENERIC`, "Generic SACCO chart (provisional)". Version 2,
from `V126`, is the one on offer: 191 accounts for `TZ-TCDC-TIER3A` and `TZ-TCDC-TIER3B` (languages `en` and `sw`; the `sw` names are
unreviewed drafts), 155 for
`KE-SASRA-DT` and `KE-SASRA-NWDT` (`en`). Its codes and its hierarchy are **provisional**: the
Tanzanian codes come from an unofficial reference copy of the TCDC reporting codes, many are
inferred, and the Kenyan codes are placeholders. `docs/database/accounting-erd.md`, "As built
(#525)", says which is which.

**Loan principal, withdrawable savings and non-withdrawable member deposits have one control account
each**, on an inferred code (`100902`, `200901` and `200902` in the Tanzanian chart). A tenant that
adopted version 1 adds the last one itself ([`bosa-control-account.md`](bosa-control-account.md)).
A tenant has one control account per sub-ledger class and currency. The listed accounts by maturity
or type beside them are not what a product posts to; a report by those codes needs the split from
the sub-ledger.

**Do not put an opening balance on `100010` to `100012`, `200016` to `200019` or `300006`** of the
Tanzanian chart. The loans, savings or shares would be counted twice once products post to the
control accounts `100902`, `200901`, `200902` and `300005`. Nothing in code refuses it. If it happens, see
`docs/operations/opening-balances.md`.

## Before you start

1. **Materialise the fiscal calendar.** A tenant with an approved account and no fiscal year has
   its business-date advance blocked (#437).
2. The tenant is bound to a regulatory pack and has a business date.
3. The chart has no account. A cancelled draft does not count.
4. The requester holds `chart_template.adopt` and the approver, a different person,
   `chart_template.approve`.

## Steps

1. `GET /api/v1/accounting/chart-templates` lists what the tenant's pack offers.
2. `GET /api/v1/accounting/chart-templates/{id}/accounts?language_code=en` previews it.
3. `POST /api/v1/accounting/chart-template-adoptions` with `chart_template_id` and
   `language_code`. Names are stored in that language.
4. The second person calls `POST .../chart-template-adoptions/{id}/approve`. Every account is
   created, classified, submitted and approved in one transaction, parents first. A refusal leaves
   none. A 500-account template in four levels took about 8 seconds in the test environment.
5. Check `GET /api/v1/accounting/classifications/incomplete`; it is empty after an approval.

## Refusals

- `accounting.chart_not_empty`: an account exists. Adoption is closed to this tenant unless every
  account is a cancelled draft.
- `accounting.chart_template_line_missing` or `accounting.gl_account_unclassified`: the template
  and the pack's reporting lines disagree. This is reference data: report it to the platform
  operator, and reject or withdraw the request.
- `accounting.chart_template_adoption_exists`: a request is open or one was approved.

## After a rejection or a withdrawal

The tenant may request again. An approved adoption cannot be repeated or undone: accounts are
changed one at a time through the chart of accounts.
