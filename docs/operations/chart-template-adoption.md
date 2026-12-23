# Adopting a chart of accounts (#523, ADR 0061 D8 and B8)

A regulatory pack can offer a chart of accounts. A tenant adopts it once, before it has any
account. One person requests it and another approves it. Until templates are seeded (#525) the
template list is empty, and the chart is built by hand, which stays possible afterwards too.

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
   none. A 500-account template in four levels took SECONDS in the test environment.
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
