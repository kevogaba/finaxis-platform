# Business date and COB status

The business date feature manages one controlled business-date row per organisation and a
close-of-business (COB) status foundation. It is deliberately status-only: it does not perform
financial end-of-day processing, day-close posting, accounting, interest accrual, or settlement.

This document describes the application service surface implemented by `BusinessDateService`.
`BusinessDateController` exposes it over REST at `/api/v1/tenant/business-date` — see the
[foundation API contract](../api/foundation-api.md#business-date) for the route table, request
shapes, and per-route permissions.

Read this with [organisation provisioning](tenant-provisioning.md),
[branch provisioning](branch-provisioning.md), and
[transactional outbox](../architecture/transactional-outbox.md).

## Singleton row

`business_date` is unique per organisation. The current row stores the current business date,
current COB date, status, advance metadata, and an optimistic-lock `row_version`.

Organisation provisioning initializes this row automatically:

- `createDraft` saves an initial business date only when the request names one (#271).
- `approveProvisioning` ensures a business date before activation: a draft that named none takes
  the organisation timezone's current local date at approval.

Application code rarely needs to call `InitializeBusinessDate` directly. The operation exists for
completeness and rejects a second initialization when the singleton row already exists.

## Status model

```mermaid
stateDiagram-v2
    OPEN --> OPEN: advance
    OPEN --> CLOSING: StartCob
    CLOSING --> CLOSED: CompleteCob
    CLOSED --> OPEN: Reopen
```

`ADVANCING` is a reserved database status value. The current service does not drive it.

`advance` is allowed only while status is `OPEN` and the new business date is after the current
business date. COB transitions do not change the business date; `StartCob` captures the current
business date as the COB date and moves status to `CLOSING`.

## Commands and permissions

Only active organisations can be mutated.

| Operation | Permission | Precondition | Result |
|---|---|---|---|
| `InitializeBusinessDate` | `business_date.advance` | no row exists | `OPEN` |
| `AdvanceBusinessDate` | `business_date.advance` | `OPEN`, new date later | `OPEN` |
| `StartCob` | `cob.start` | `OPEN` | `CLOSING` |
| `CompleteCob` | `cob.complete` | `CLOSING` | `CLOSED` |
| `ReopenBusinessDate` | `business_date.reopen` | `CLOSED` | `OPEN` |
| `GetBusinessDate` | `business_date.view` | row exists | current view |
| `GetCobReadiness` | `cob.start` (+ `business_date.view`) | row exists | readiness view |
| `ListBusinessDateHistory` | `business_date.view` | row may have history | page |

`business_date.reopen` is the only permission that authorizes reopen. There is no fallback to
`business_date.advance`, tenant administration, or COB permissions.

Each mutation uses optimistic locking. A stale `row_version` causes the command to fail and the
caller must retry with the latest current row.

**Each mutation also waits for in-flight postings, and the wait is bounded.** Since issue #125 a
*current-dated* posting holds a shared row lock on `business_date` until it commits, so `Advance`,
`StartCob`, `CompleteCob` and `Reopen` queue behind those. Backdated corrections take no such lock
and never make an operator wait — deliberately, because close-of-business must not deadlock them.

Waiting is the intended behaviour: a close-of-business that starts while current-dated postings are
in flight is the defect issue #125 closes. But it is new, and an operator who used to see an instant
status flip may now see a short wait. It is bounded by
`finaxis.lifecycle.business-date-lock-timeout` (ten seconds by default); an expiry is a `409`
carrying `lifecycle.business_date_lock_timeout` and is safe to retry. `Initialize` is unaffected:
it inserts a row nothing can be holding.

## Close-of-business readiness

`GET /api/v1/tenant/business-date/cob/readiness` (#168) answers *"is this tenant ready to start
close-of-business?"* before an operator calls `cob/start`. It is a snapshot read without a lock.
**`StartCob` and a manual `Advance` read the same checks again under the business date's lock and
are refused while a `BLOCKING` one fails** (#582, `409 lifecycle.end_of_day_blocked`), unless a
second person authorised an override (below). `CompleteCob` checks nothing more. See
`docs/adr/0038-cob-readiness-and-approval-counts.md` and ADR 0067 (M14).

| Check | Severity | Result when open |
|---|---|---|
| `business_date_open` | `BLOCKING` | `FAIL` unless the row is `OPEN` |
| `organisation_active` | `BLOCKING` | `FAIL` unless the organisation is `ACTIVE` |
| `manual_journals_pending_approval` | `BLOCKING` | `FAIL` with the count of `PENDING_APPROVAL` journals |
| `manual_journals_draft` | `ADVISORY` | `WARN` with the count of `DRAFT` journals |
| `reconciliation_breaks` | `ADVISORY` | `WARN` with the control accounts whose latest run in any scope (tenant-wide or one branch) is a `BREAK` |
| `reconciliation_tolerance_matches` | `ADVISORY` | `WARN` with the control accounts whose latest run in any scope is a `MATCHED` that passed only within a tolerance (#362) |
| `next_business_date_period_open` | `BLOCKING` | for a tenant **with a fiscal calendar**: `FAIL` unless the fiscal period covering the **day after** the business date is `OPEN` (it names whether none covers it, it is not yet opened, or it is closed); for a tenant with **no fiscal year and no approved GL account**: `PASS` with a detail saying accounting is not in use (#363, #437); with an approved chart and no year: `FAIL`, no period covers the date |
| `retained_earnings_account_designated` | `ADVISORY` | `WARN` while a fiscal year ends within 60 days of the business date (or has ended) with its final period not yet `CLOSED` or `LOCKED`, and no `ACTIVE` account carries the `RETAINED_EARNINGS` designation: that period's close would be refused (#370, ADR 0059 decision 5). `PASS` otherwise, including a tenant with no fiscal year |

Payments adds (#582), each `PASS` for a tenant that does not use it:

| Check | Severity | What to do when it is open |
|---|---|---|
| `tills_closed`, `vaults_closed` | `BLOCKING` | Close and count the till or the vault |
| `till_variances_decided` | `BLOCKING` | Approve or reject the cash difference |
| `till_cash_returned` | `BLOCKING` | Transfer the closed till's cash to the vault |
| `cash_transfers_decided`, `payout_batches_decided` | `BLOCKING` | Decide what waits for an approval |
| `checkoff_credited` | `BLOCKING` | Wait for the crediting, or run it on (`.../credit`) |
| `statements_imported` | `BLOCKING` | Import the statement whose period holds the day, or carry it forward |
| `suspense_resolved`, `reconciliation_resolved` | `BLOCKING` | Settle what is past its last day, or carry it forward |
| `receipts_cleared` | `BLOCKING` | Find the posting that moved the receipts clearing account without a receipt |
| `floats_within_limits` | `ADVISORY` | Fund or sweep the account |

A carry-forward (`POST /api/v1/day-end-carry-forwards`, `day_end.carry_forward`) states why, for
that day only.

### Ending a day that cannot be settled (#582)

1. Someone who may start close of business asks: `POST .../business-date/overrides` with a reason,
   and with `new_business_date` when the date is to move further than the next day. The request
   keeps the checks that fail at that moment.
2. A second person with `business_date.override` authorises it (`.../approve`), or rejects it.
3. Anyone but the person who authorised it starts close of business or advances the date. A check
   that failed after step 1 still stops the day: ask again.

The tenant switch `require_maker_checker_for_end_of_day_overrides` is on by default. The scheduled
advance never uses an override.

`ready` is true when no `BLOCKING` check failed. The accounting checks come from the
accounting-owned `AccountingCloseReadiness` port, implemented by accounting's own jOOQ adapter, so
this module reads no accounting table. A tenant with no accounting data, no fiscal calendar and no
approved GL account is `ready` with every check `PASS`. There is no check for pending posting
requests (none is ever committed `PENDING`), nor for background jobs or the audit stream (no signal
exists).

One race is accepted and not closed by the pending-journals check: submitting a manual journal
takes no fiscal-period lock, so a journal submitted after the readiness count, or after a period
close read its own, can be left pending against a period that has since closed. Its approval is
then refused with `accounting.fiscal_period_closed`; the fix is to reopen the period (break-glass,
two actors) or to reject the draft back to `DRAFT` so its author can re-date it into an open
period. See ADR 0022 ("One race is left and accepted") and ADR 0038, and the runbook below.

### Runbook: a manual journal submitted while its period closed (#394)

*Why it happens.* A close locks its period `FOR UPDATE`, then the previous period `FOR SHARE`, and
counts the period's pending manual journals under those locks
(`FiscalPeriodCloseReadinessPolicy`). Submitting a manual journal (`DRAFT` to `PENDING_APPROVAL`)
takes no fiscal-period lock, so a submission that commits after the close read its count is not
seen: the period closes with a journal pending against it.

*How it shows.* The checker's approval is refused with 409 `accounting.fiscal_period_closed`. To
list the stranded journals of a tenant, run as a read-only role:

```sql
SELECT mj.id, mj.posting_date,
       COALESCE(mj.posting_date, bd.current_business_date) AS effective_posting_date,
       fp.id AS fiscal_period_id, fp.status
FROM manual_journal mj
LEFT JOIN business_date bd
  ON bd.organisation_id = mj.organisation_id
JOIN accounting_fiscal_period fp
  ON fp.organisation_id = mj.organisation_id
 AND COALESCE(mj.posting_date, bd.current_business_date) BETWEEN fp.start_date AND fp.end_date
WHERE mj.organisation_id = :organisation_id
  AND mj.status = 'PENDING_APPROVAL'
  AND fp.status IN ('CLOSED', 'LOCKED');
```

A journal with a `NULL` `posting_date` (allowed since `V10`) posts on the business date at approval
time, so the query places it by today's business date, as the close's own count does
(`JooqAccountingCloseReadiness.periodCloseSnapshot`); it shows here when the period holding the
current business date is closed. The `business_date` join is a `LEFT JOIN`, so a dated journal is
found even for a tenant with no `business_date` row; a `NULL`-dated journal of such a tenant has no
date to be placed by and is not listed.

*How to fix it.* Choose one, and record why on the act itself (each takes a reason). The journal is
`PENDING_APPROVAL`, so option 1's rejection comes first whenever the journal is to be cancelled
rather than posted:

1. The checker **rejects** the journal back to `DRAFT`; its author re-dates it into an open period
   and submits it again. This is the default: nothing about the closed period changes.
2. If the journal truly belongs in the closed period, **reopen** the period (break-glass
   `fiscal_period.reopen`, two actors), approve the journal, then close the period again.
3. If the author can no longer act on it, the checker first **rejects** it back to `DRAFT` (as in
   option 1), and then an administrator **cancels** the draft (`accounting_draft.cancel`, which
   applies to a `DRAFT` only, see
   [accounting authorization](../security/accounting-authorization.md)).

A `LOCKED` period cannot be reopened; only option 1 or 3 applies.

Making `StartCob` refuse a not-ready tenant is a separate decision (ADR 0038, "Later:
enforcement"): it would need the count read under the same lock, an audited override and a rule for
`CompleteCob`.

## Scheduled advance

A tenant that stores `business_date_auto_advance_enabled = true` has its business date advanced by
the platform (#277, [ADR 0041](../adr/0041-scheduled-business-date-advance.md)). The recurring
JobRunr job `business-date-auto-advance` (`BusinessDateAutoAdvanceJob`, cron
`finaxis.lifecycle.business-date.auto-advance.schedule`, default hourly at minute 5) runs
`BusinessDateAutoAdvance`, which:

1. reads at most `max-organisations-per-run` (default 500) candidates: `ACTIVE` organisations, the
   platform organisation excepted, whose business date is `OPEN` and whose current setting row is
   `true`, in organisation-id order. The setting defaults to `false`, so a tenant with no row is
   never read. When more are opted in, each hour's run reads the next window of that many, so
   every tenant is considered within `ceil(opted-in / max-organisations-per-run)` hours and tenants
   whose dates cannot move never hold the others back for good;
2. computes each candidate's local date from the organisation's `timezone` (in Kotlin, never with
   SQL `AT TIME ZONE`), and while the business date is earlier, advances it **one day at a time**,
   each day its own transaction through `BusinessDateService.advanceAsSystem`, at most
   `max-steps-per-run` (default 7) days per run, so a long gap catches up over several runs;
3. stops that organisation for this run at the first day it may not advance, and tries again next
   run: the tenant has opted out since the run read it (the setting is read again in each day's
   transaction, under the lock every writer of it takes, so an opt-out stops the very next day),
   the organisation is no longer `ACTIVE`, the date is not `OPEN` (a close-of-business is under
   way or done), someone moved the date first, a **BLOCKING** close-of-business readiness check
   fails (a manual journal pending approval, above), for a tenant that has a fiscal calendar **no
   `OPEN` fiscal period covers the day it would arrive at** (#363, below), the lock wait expires
   (the retryable `409` above), or anything else fails (logged as a `WARN` naming the exception
   class, never its message). One organisation's failure never stops another's.

Each day advanced writes exactly what a manual advance writes: the `business_date` row, an
`ADVANCED` history row, a `business_date.advance` audit row, the `BusinessDateAdvanced` outbox event
and the daily-balance build for the date left. The actor is the system actor (`SystemActor.ID`), with
actor type `SYSTEM` in the audit row **and** in the outbox event, and the reason
`Scheduled advance (business_date_auto_advance_enabled)`. No actor permission is asked: the
tenant's opt-in is the authority, and storing `true` needs `business_date.advance` as well as
`settings.update`, so only someone who may advance by hand can hand the act to the platform.
Switching it off needs only `settings.update`.

**A day with no open period is held back, and reported** (#363, COA-14). Moving the date onto a
day that no open fiscal period covers leaves every current-dated posting refused, which at local
midnight is an outage with nobody present. So the run asks accounting about the day it would
arrive at, and stops that organisation, naming why in the run's `skipped` counts and in a `WARN`
(`Scheduled advance of organisation <id> from <date> is blocked: <outcome> for <next date>`, every
run until it is fixed):

| Outcome | Meaning | Fix |
| --- | --- | --- |
| `NEXT_PERIOD_MISSING` | no period covers the next day: a gap, the last year has ended, or the tenant has an approved chart of accounts but no fiscal year at all (#437) | add the period or the next year (`FiscalCalendarService`); with no year yet, create the first one (`POST /api/v1/accounting/fiscal-years`) and open its period |
| `NEXT_PERIOD_NOT_YET_OPEN` | the period is provisioned (`FUTURE`) | open it (`fiscal_period.open`) |
| `NEXT_PERIOD_CLOSED` | the period is `CLOSED` or `LOCKED` | reopen it, or build the right calendar |

**A tenant that has not adopted accounting** (no `accounting_fiscal_year` row and no approved
GL account, that is none `ACTIVE` or `INACTIVE`) is not held back and is not reported: it cannot
post yet (postings target `ACTIVE` accounts), so there is nothing to protect, and the advance
proceeds exactly as it did before #363. A tenant with an approved chart of accounts but **no
fiscal year at all** is not exempt (#437): it is answered `NEXT_PERIOD_MISSING` like any gap, and
fails the readiness check. Fix it by creating its first fiscal year
(`POST /api/v1/accounting/fiscal-years`, #52); periods are created `FUTURE`, so the tenant then
reports `NEXT_PERIOD_NOT_YET_OPEN` until the period covering the next day is opened. The test is
bounded, tenant-scoped existence reads with no lock (the account read runs only when no year
exists, served by `idx_gl_account_organisation_status`), so a first year created while a run is in
flight only starts the protection at the next run. This is the alert hook #53 reads: the `WARN`
line and the `finaxis.lifecycle.business_date.blocked_organisations` gauge (ADR 0052; alert and
runbook in [accounting-observability.md](accounting-observability.md)). A person's advance is held
back for the same reason since #582 (`lifecycle.end_of_day_blocked`); under an authorised override
it goes on, and logs a `WARN` when the date it arrives at has no open period.
`DRY_RUN` asks the same question under the same rules (#394: `previewAdvanceAsSystem`, which
writes nothing), so it reports the outcome the real run would reach, the `NO_CALENDAR` exemption
included, rather than "would advance" for a date the real run would hold back.

### Upgrading to #437

From this release an auto-advance tenant with an approved GL account and no fiscal year stops
advancing nightly with `NEXT_PERIOD_MISSING` (one `WARN` per run until fixed). Find them before
deploying (read-only):

```sql
SELECT o.id, o.display_name
FROM public.organisation o
JOIN public.organisation_setting s
  ON s.organisation_id = o.id
 AND s.setting_key = 'business_date_auto_advance_enabled'
 AND s.effective_to IS NULL
 AND (s.setting_value #>> '{}') = 'true'
WHERE o.status = 'ACTIVE'
  AND EXISTS (SELECT 1 FROM public.gl_account g
              WHERE g.organisation_id = o.id AND g.status IN ('ACTIVE', 'INACTIVE'))
  AND NOT EXISTS (SELECT 1 FROM public.accounting_fiscal_year y
                  WHERE y.organisation_id = o.id);
```

For each tenant: create its first fiscal year (`POST /api/v1/accounting/fiscal-years`), then open
the period covering the business date's next day (`fiscal_period.open`). Until then its date holds
where it is; nothing else changes.

The scheduled advance never runs close-of-business: a tenant that closes its days by hand stays
`CLOSED` until it reopens, and the job skips it until then. It never moves a date past the
organisation's local date, so it never creates a future business date.

**Operator switch.** `finaxis.lifecycle.business-date.auto-advance.mode` is `OFF` by default
(`FINAXIS_LIFECYCLE_BUSINESS_DATE_AUTO_ADVANCE_MODE`): a tenant's opt-in does nothing until the
platform operator turns it on, and while it is `OFF` and some tenant has opted in, the first run
after start logs a `WARN` saying so. `DRY_RUN` logs each day it would advance, and each skip and
period `WARN` the real run would log, and writes nothing; `ON` advances. JobRunr's master server
alone schedules recurring jobs and never starts a run while the previous one is still in flight, so
one run is active across all replicas; a second run finds
each date already moved. The job has no retries: the next run is the retry.

## History

Every mutation appends a row to `business_date_history`. The table is append-only and records:

- `event_type`
- from/to status
- from/to business date
- actor
- reason
- occurrence time

`ListBusinessDateHistory` returns a paginated, newest-first page from this table. Do not add an
unbounded history read.

## Audit

Every mutation records one audit event: `business_date.initialize`, `business_date.advance`,
`cob.start`, `cob.complete` or `business_date.reopen`. None publishes an event.

History `event_type` values are `INITIALIZED`, `ADVANCED`, `COB_STARTED`, `COB_COMPLETED`, and
`REOPENED`.

## Query surface

`BusinessDateService` exposes application-service operations:

- `InitializeBusinessDate`
- `AdvanceBusinessDate`
- `StartCob`
- `CompleteCob`
- `ReopenBusinessDate`
- `GetBusinessDate`
- `ListBusinessDateHistory`
- `GetCobReadiness`

These are exposed by `BusinessDateController` under `/api/v1/tenant/business-date`:

| Method | Path | Permission |
| --- | --- | --- |
| GET | `/` | `business_date.view` |
| GET | `/history` | `business_date.view` |
| GET | `/cob/readiness` | `cob.start` |
| POST | `/advance` | `business_date.advance` |
| POST | `/cob/start` | `cob.start` |
| POST | `/cob/complete` | `cob.complete` |
| POST | `/reopen` | `business_date.reopen` |

The controller is a thin inbound adapter: it validates transport concerns and delegates to
`BusinessDateService`, which performs the authorization. History listing stays paginated and
tenant-filtered.

## Out of scope

This feature does not implement financial EOD, day-close, accounting posting, or downstream
ledger behavior.

COB status remains a plain `business_date.status` column. It is not promoted into the reusable FSM
transition engine.

## Accounting reads the business date

Since the accounting module landed, the business date is read cross-module through
`AccountingBusinessDateLookup`, implemented by this module's
`LifecycleAccountingBusinessDateAdapter`. Accounting sees a single `postingAllowed` boolean rather
than the status string, so a new business-date status cannot silently change posting behaviour.

Two consequences worth knowing when operating close-of-business:

- While the business date is not `OPEN`, a **current-dated** posting is rejected, but a
  **backdated** posting into a still-open prior period is still allowed. Close-of-business
  deliberately does not deadlock corrections.
- A **backdated** correction captures its date once and commits with it whatever the business date
  does meanwhile. The prior period stays open until it is closed, and the correction never consulted
  the current day to decide it was admissible.
- A **current-dated** posting re-reads the date and status **under a shared row lock** after it
  claims its source reference. Before issue #125 that read was unlocked and answered from a snapshot
  pinned earlier in the transaction, so a close-of-business starting mid-posting was invisible and
  the posting committed into a closing day. The lock is the whole guarantee — the database's
  isolation level supplies none of it.
- Consequently a current-dated posting can now be **aborted and retried** by a concurrent close *or
  advance*, and a concurrent mutation can now **wait** for one. Both are correct and both are new.
  An advance that lands mid-posting moves that posting to the new day, which is the honest reading
  of a request that said "today"; the bound above is what keeps the waiting side finite.

See [accounting dates and periods](../architecture/accounting-dates-and-periods.md) and
[ADR 0026](../adr/0026-real-time-gates-on-the-serializable-posting-path.md).
