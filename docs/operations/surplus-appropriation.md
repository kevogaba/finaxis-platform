# Surplus appropriation

After the AGM a closed year's surplus is appropriated: one person prepares the request, another
approves it, and the approval posts one head-office journal out of retained earnings
(ADR 0061 D11). The routes are in `docs/api/foundation-api.md` ("Surplus appropriations").

## Before deploying `V74`

Approved posting rules and unposted manual journals that name a retained-earnings account are
refused from this release. List them first, read-only:

Run `docs/operations/sql/surplus-appropriation-pre-deploy.sql`. It lists, for every tenant, the
draft, pending, active, superseded and retired posting-rule versions and the draft and pending
manual journals that name such an account. A superseded or retired version cannot be changed, and
from this release a backdated posting that resolves to it is refused.

A rule that resolves an account role through a mapping set is not listed: check the sets that map
a role to the account. Replace each rule with a successor and reject or cancel each draft.

## Set up once

1. Designate the retained-earnings account and the statutory reserve account (`designation`
   `STATUTORY_RESERVE`) while each is a `DRAFT`; the designation is fixed once it is `ACTIVE`.
2. The tenant's pack must hold `reserve_transfer_min_of_surplus` on the posting date. If it does
   not, two platform people publish a pack version that does, with its source citation. No
   value is assumed.

| Refusal | Meaning |
| --- | --- |
| `regulatory.binding_missing` | The tenant is bound to no pack on the posting date |
| `regulatory.parameter_missing` | The pack version in force holds no percentage |
| `regulatory.pack_version_missing` | No pack version is in force on the posting date |
| `regulatory.pack_version_content_mismatch` | The stored version does not match its approval: stop and investigate |

## The flow

Close the year, then `POST` the request with the year's last day, the AGM date, the posting date,
the statutory reserve amount and any other transfers; submit it; a second person approves it.
The minimum is the surplus times the percentage, rounded up to the minor unit, and a loss needs no
statutory line. A transfer of earlier years' earnings is allowed up to what retained earnings
holds.

`DECLARED` is only for a year on or before the opening balances' date whose close the ledger does
not hold. A date inside the fiscal calendar must be the last day of a year that is closed. The
system cannot verify a declared figure, so the approver checks it against the audited accounts.
The ledger holds a year's close when that close posted a closing journal. Where income and expense
netted to zero, that is a surplus of zero, taken with `LEDGER`; a year that had nothing to clear
posts no journal.

A year end before the fiscal calendar must also be twelve months or more from the year end of every
posted appropriation (409 `accounting.appropriation_declared_year_overlaps`), at preparation,
amendment, submission and approval. A reversed appropriation does not count. Known limit: two
52-week year ends 364 days apart are refused.

## A profitable year after accumulated losses

The statutory minimum is a share of the year's surplus, but the lines may not exceed the
retained-earnings credit at the business date, which is net of earlier losses. When the minimum is
above that credit, every request for the year is refused: a smaller statutory line is below the
minimum, and a larger one exceeds retained earnings. It can be appropriated only once retained
earnings holds the minimum.

Branch views show retained earnings before appropriation, because the journal is posted at head
office.

## Correcting and reopening

A draft whose maker has left is cancelled by a holder of `accounting_draft.cancel` and
`appropriation.view`, with a reason (`POST .../{id}/cancel-stranded`).

A wrong appropriation is reversed (`journal.reverse` and `appropriation.view`, a reason, a third person who is not
its maker, submitter or approver) and prepared again. A year with a posted appropriation cannot be
reopened: reverse it first. An appropriation with a declared dividend is not reversed either
(#559): cancel the dividend first (`POST /api/v1/dividend-declarations/{id}/cancel`).
