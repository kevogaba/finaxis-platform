# ADR 0038: Close-Of-Business Readiness And Pending-Approval Counts

## Status

Accepted, **implemented** in the release containing this change (issues #168 and #169).

Date: 2026-10-25

Amended 2026-12-26 by [ADR 0067](0067-payments-teller-and-check-off.md) (M14, built by #582): the
blocking checks now stop `cob/start` and a manual advance, unless a second person authorised an
override; see "Later: enforcement". Where the text below calls the readiness advice, it describes
the time before #582.

Amended 2026-12-24: accounting has a list of its pending approvals; see "Amendment: accounting
approvals".

Builds on [ADR 0028](0028-platform-checker-for-first-tenant-approvals.md) (who may approve what,
and never the maker), [ADR 0029](0029-approval-model-per-resource-extensions.md) (per-resource
approval, no inbox), [ADR 0030](0030-mutation-permission-implies-view-permission.md) (a mutation
implies its view; reads are gated) and the accounting module boundary
(`docs/architecture/accounting-module-boundary.md`). It supersedes nothing and adds no migration
and no permission code.

## Context

Two questions from the frontend have no answer today, and both are questions about work that is
already stored, not about new state:

- **#168.** An operator about to start close-of-business has no way to ask whether anything is
  still open. `startCob` and `completeCob` check one thing, the row status (`OPEN` and `CLOSING`),
  so a tenant with manual journals waiting for approval starts its close with nothing said.
- **#169.** A checker cannot tell, without opening every list, whether anything waits for them.
  Each resource lists its own `PENDING_APPROVAL` rows, but a badge needs a number.

## Decision

### Close-of-business readiness

1. **`GET /api/v1/tenant/business-date/cob/readiness`** returns one object, so it is not paginated:
   `{business_date, status, ready, checks: [{code, severity, status, detail, count?}]}`, with the
   business date as `dd-MM-yyyy`. `severity` is `BLOCKING` or `ADVISORY`; `status` is `PASS`, `FAIL`
   or `WARN`. A `BLOCKING` check can `FAIL`, an `ADVISORY` one can only `WARN`, and `ready` is true
   when no `BLOCKING` check failed.
2. **Seven checks, in this order** (the sixth, `reconciliation_tolerance_matches`, was added by
   #362, the seventh, `next_business_date_period_open`, by #363).

   | Code | Severity | Fails or warns when |
   | --- | --- | --- |
   | `business_date_open` | `BLOCKING` | the business date row is not `OPEN` |
   | `organisation_active` | `BLOCKING` | the organisation is not `ACTIVE` |
   | `manual_journals_pending_approval` | `BLOCKING` | any manual journal is `PENDING_APPROVAL` (`count`) |
   | `manual_journals_draft` | `ADVISORY` | any manual journal is `DRAFT` (`count`) |
   | `reconciliation_breaks` | `ADVISORY` | a control account's **latest run in any scope** is a `BREAK` (`count`) |
   | `reconciliation_tolerance_matches` | `ADVISORY` | a control account's **latest run in any scope** is a `MATCHED` whose balances differ, so a tolerance made it pass (`count`) |
   | `next_business_date_period_open` | `BLOCKING` | a tenant **with a fiscal calendar** has no `OPEN` fiscal period covering the day after the business date (missing, `FUTURE`, or closed): the next advance would leave every current-dated posting refused. A tenant with **no fiscal year and no approved GL account** passes, with a detail saying accounting is not in use (#363, #437); one with an approved chart and no year fails |

   The pending journals block because they are the one open item that changes the ledger once
   decided: closing around them leaves a posting to land in a closed day or to be backdated. A draft
   changes nothing until it is submitted, so it only warns. A break warns because it is a finding
   about the books to resolve, not a condition on closing them.
3. **The reconciliation count is latest-run-per-scope, not a count of `BREAK` rows.** A break is
   superseded by a later matching run, and a resolved break is no longer a `BREAK` row at all, so
   counting rows would keep reporting evidence that the tenant has already answered. The latest run
   is the one with the greatest `as_of_date`, then `id` (a time-ordered UUIDv7). **Amended by #362
   (RUL-12): the key is the control account and its scope (a branch, or the whole tenant), not the
   account alone.** Taking the newest run of the account whatever its scope let a maker holding only
   `reconciliation.run` clear a tenant-wide `BREAK` from the count by proving a branch the break is
   not in, for the same date: both sides are zero there, so the run is `MATCHED` and newest. A run
   now supersedes only a run that proved the same scope. A control account counts once however many
   scopes hold a break, so the number stays "control accounts". The query is a
   `DISTINCT ON (account, branch)` over the tenant's runs, not a probe per account
   (`uq_gl_account_control_kind` no longer bounds it); a
   `(organisation_id, gl_account_id, branch_id, as_of_date DESC, id DESC)` index would, if it is
   ever measured to matter.
4. **Accounting facts come through a new accounting-owned port.**
   `AccountingCloseReadiness.snapshot(organisationId)` returns
   `CloseReadinessSnapshot(pendingApprovalManualJournals, draftManualJournals, latestBreakRuns,
   latestToleranceMatchedRuns)`.
   It sits in the root package of `accounting` beside
   `AccountingDayRollover` and `AccountingLedgerActivity`, which is the package lifecycle's
   `@ApplicationModule` already allows, and a jOOQ adapter in `accounting/adapter/outbound/
   persistence` implements it with two tenant-filtered, non-locking statements. Lifecycle reads no
   accounting table, and accounting gains no dependency on lifecycle.
   **#363 adds two questions to the same port**, both read-only, non-locking and tenant-scoped:
   `postingPeriodAvailability(organisationId, date)` (the seventh check and the scheduled advance
   read it: `OPEN`, `NOT_YET_OPEN`, `CLOSED`, `MISSING` for a tenant with a calendar that has no
   period covering the date, or `NO_CALENDAR` for a tenant with no fiscal year and no approved
   GL account; #437) and
   `periodCloseSnapshot(organisationId, startDate, endDate, businessDate)`, which accounting's own
   period close reads under the period's lock (the manual journals awaiting approval that would
   post into the period, and the latest breaks).
5. **Permission `cob.start`, which implies `business_date.view`.** Whoever may start the close may
   ask whether to. The catalogue already pairs the two (`permission_view_requirement`), so the
   adapter checks both centrally and a refusal is the named 403. It is tenant-wide, a `@GatedRead`
   method (`BusinessDateService.cobReadiness`) that asks the guard before its first store call, as
   `get` and `listHistory` do.

#### Why readiness is advisory only

`cob/start` and `cob/complete` do **not** consult it: no new `409`, no enforcement. Readiness is a
point-in-time snapshot read without a lock. A posting, a submission or an approval can land between
the read and the `startCob` that follows, so a gate built on it would give a false assurance in the
very window it exists to cover. The real guarantee already exists and is untouched: posting while
the date is `CLOSING` is refused (`accounting.business_date_not_open`), and `startCob` takes the
`business_date` row lock that in-flight postings hold (ADR 0026 and issue #125).

#### Later: enforcement

If the owner wants `startCob` to refuse a not-ready tenant, it needs its own decision, because it
turns advice into a lock-sensitive rule: the pending-journal count would have to be read under the
same transaction and lock as the status change, a backdated posting would have to be considered, a
documented override (with a reason, audited, behind a permission) would be needed for the tenant
that must close anyway, and `completeCob` would need the same treatment or an explicit statement
that it does not. The check list and the `BLOCKING` / `ADVISORY` split are written so that this is
a change to who reads them, not to what they say.

[ADR 0067](0067-payments-teller-and-check-off.md) (M14) makes that decision, and #582 built it
(`V124`). Each point is answered so:

- The checks are read again under the business-date row's lock, in the transaction that ends the day
  (`EndOfDayGate`). Whatever can make a blocking check fail holds that row `FOR SHARE` and needs an
  `OPEN` day, the submission of a manual journal included. A backdated posting still changes no
  check.
- The override has a reason, a second person, the permission `business_date.override` and `HIGH`
  audit rows. It covers one day and only the checks that failed when it was asked.
- `completeCob` checks nothing more, because nothing can slip in once the day is `CLOSING`.

#### Checks that are not there, and why

- **No check for pending posting requests.** No committed `posting_request` is ever `PENDING`: the
  engine inserts and decides it in one transaction (`V7`, `PostingEngine`), so the check could only
  ever pass.
- **No check for background jobs or the audit stream.** No signal exists for either. A readiness
  answer that invented one would be a claim the platform cannot back.

### Pending-approval counts

6. **`GET /api/v1/tenant/approvals/pending-count`** returns `{memberships, branches}` and
   **`GET /api/v1/platform/approvals/pending-count`** returns `{tenants}`. Each count is one bounded
   `COUNT(*)`, tenant-filtered from the active context except the tenant count, which counts the
   `organisation` rows themselves (one row per tenant, so it is bounded by the number of tenants and
   by nothing a tenant writes). Accounting approvals are not included.
7. **Existing codes only, and a key is omitted when the caller lacks the authority.**

   | Key | Counted for | Implies | Scope |
   | --- | --- | --- | --- |
   | `memberships` | `user.approve` | `membership.view` | tenant |
   | `branches` | `branch.approve` | `branch.view` | tenant-wide only |
   | `tenants` (platform route) | `tenant.approve` | `tenant.view` | platform organisation |

   An omitted key is not a zero: a caller learns nothing about a resource it cannot act on. A tenant
   caller who may approve neither is refused with the named 403 (the first resource's code), as
   every other gated read is. A tenant administrator calling the platform route is refused: the
   route resolves the platform context and the check runs in the platform organisation.
8. **Branches count for tenant-wide holders only.** A branch-scope grant counts only while its
   branch is `ACTIVE` (#242), and a `PENDING_APPROVAL` branch has no `ACTIVE` grant, so only a
   tenant-wide `branch.approve` holder can approve a pending branch. The count asks
   `PermissionGuard.mutationBranchVisibility` for `branch.approve` and counts only on
   `AllBranches`, the same answer the branch routes' own combined lookups use.
9. **The caller's own items are excluded, and each count is an upper bound.** Memberships exclude
   those the caller invited (`created_by`), branches those the caller created, tenants those the
   caller requested or last submitted (`organisation_initial_administrator_bootstrap`). A tenant
   that has switched its maker-checker control off (ADR 0032) does not refuse the caller's own item,
   so for that tenant the count includes it. It does **not** replay every refusal: a branch the
   caller amended (`lifecycle.approver_is_branch_modifier`), a tenant the caller amended
   (`lifecycle.approver_is_tenant_modifier`), the platform checker's bootstrap-only window
   (ADR 0028) and an organisation that is not `ACTIVE` can still refuse an approval the count
   included. Replaying them would make a badge read as expensive as the approval, and an
   over-count is the safe direction: the caller opens the list, and the approval itself decides.
10. **`@GatedRead`, and no new surface in `ReadGateRules`.** `ApprovalCountQueryService` lives in
    `lifecycle.application.query`, takes the caller and asks the guard before its first store call.
    No allowlist entry was added.

#### Why there is still no inbox

ADR 0029's point stands: nothing needs one list of "things waiting for me" across resources. Each
resource already lists its own `PENDING_APPROVAL` rows, and a list with `size=1` returns
`total_items`, so the number for one resource was already one call away. What these routes add is
one call for the whole badge, the exclusion of items the caller could not approve anyway (a
resource list counts the caller's own submissions), and the platform tenant count. They are two
small reads over existing columns, not a new table or a new aggregate, and they add no notion of an
approval item that something else would then have to keep in step with each resource's status.

#### Amendment: accounting approvals

"No inbox" rested on each resource listing its own pending rows, with few resources to visit. In
accounting that stopped being true: eleven kinds of record now need a second person, several of
their lists have no pending filter, and a badge over them would take eleven calls. So accounting
alone has one:

- **`GET /api/v1/accounting/approvals`** is an offset page, oldest submission first, optionally of
  one `type`, and **`GET /api/v1/accounting/approvals/pending-count`** its size, in all and by type.
- It is a **read over the existing tables** (one bounded, tenant-filtered `UNION ALL`), not a table
  of approval items: nothing has to be kept in step, which is what the paragraph above guards
  against. Both routes read the same union, so the list and the counts cannot disagree.
- **Existing codes only.** Each type is shown to a holder of its own approve code; the rest is
  points 7 and 9 above: a type not held is omitted, a caller who holds none is refused by name, the
  caller's own records are left out, and the number is an upper bound.
- An item names what waits, who submitted it and when. It is never built from an amount, and the decision
  stays on the record's own route.
- The tenant and platform counts are unchanged and still count no accounting approval.

## Consequences

- An operator can see what is open before closing, and the answer is honest about being a snapshot.
  The readiness route is read-only and adds no lock, no write and no audit row.
- A tenant with no accounting data and no fiscal calendar is `ready` with every check `PASS` (the
  `next_business_date_period_open` check does not apply until the calendar exists, #363).
- `AccountingCloseReadiness` is a second accounting-owned port lifecycle reads, with the same
  restraint as `AccountingLedgerActivity`: counts, never rows.
- The badge counts can over-count (point 9) but never reveal a resource the caller cannot approve.
- `docs/api/foundation-api.md`, `docs/operations/business-date.md`,
  `docs/security/authorization-model.md` and `scripts/local-smoke.sh` describe and exercise the
  three routes.

## Not covered

- Enforcing readiness in `cob/complete`; see "Later: enforcement".
- A cross-resource inbox outside accounting (for accounting, see the amendment).
- Counts for resources that need no approval, such as assignments (ADR 0029, point 2).
