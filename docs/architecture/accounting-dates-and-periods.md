# Accounting dates and periods

> Only the posting date selects a fiscal period. Every other date is business or technical
> metadata. See [ADR 0022](../adr/0022-accounting-date-and-fiscal-period-concurrency.md).

This is the implementer's guide to accounting-date semantics and the posting-versus-close
concurrency protocol (GitHub issue #35), and, since issue #363, to how a fiscal calendar is built
and how a period is closed. The semantics were fixed here first so that the tables (issue #36) and
the lifecycle (issue #39) implemented a decided design rather than inventing one.

## The five values

| Value | Type | Source | Selects the period? |
| --- | --- | --- | --- |
| `recordedAt` | `Instant` | The `Clock` bean, UTC | No — technical only |
| `businessDate` | `LocalDate` | `business_date.current_business_date` via `AccountingBusinessDateLookup` | No — but bounds the others |
| `transactionDate` | `LocalDate` | The source module | No — descriptive |
| `valueDate` | `LocalDate` | The source module | No — interest and float effect |
| **`postingDate`** | `LocalDate` | Derived; defaults to the business date | **Yes, and only this** |

Two rules that catch people out:

- **The business date is never read from a clock.** `LocalDate.now()` in a posting path is a defect.
  A tenant's business date is a controlled value that an operator advances.
- **`businessDate != transactionDate` is normal.** A Friday-evening transaction may legitimately
  post on Monday's business date. Both are retained; neither is corrected to match the other.

## Posting rules

| Situation | Outcome | Error code |
| --- | --- | --- |
| Posting date after the business date | Rejected | `accounting.posting_date_in_future` |
| Transaction date after the business date | Rejected | `accounting.transaction_date_in_future` |
| Posting date equals the business date | `CURRENT`, no extra permission | — |
| Posting date before the business date | `BACKDATED`, requires `journal.post_prior_period` | — |
| Covering period is closed | Rejected **regardless of permission** | `accounting.fiscal_period_closed` |
| Covering period is provisioned but not yet opened (`FUTURE`) | Rejected; the remedy is to open it | `accounting.fiscal_period_not_yet_open` |
| No covering period | Rejected | `accounting.fiscal_period_not_found` |
| Business date not open, current-dated posting | Rejected | `accounting.business_date_not_open` |
| Business date not open, backdated posting | **Allowed** | — |
| Organisation has no business date | Rejected | `accounting.business_date_unavailable` |
| Every attempt lost a serialization race | Rejected, retryable | `accounting.posting_retries_exhausted` |

The last two rows are deliberate. Close-of-business must not deadlock corrections: a backdated
posting into a still-open prior period stays legal while the current day is closing.

And a closed period rejects a posting **even for an actor holding `journal.post_prior_period`**.
That permission opens a *prior open* period, not a closed one. Reopening is an explicit, audited
operation — never an implicit consequence of holding a code.

## Worked examples

**Ordinary same-day posting.** Business date 2026-08-31, open. No dates supplied. All four dates
resolve to 2026-08-31; classification `CURRENT`; no extra permission.

**Backdated correction.** Business date 2026-08-31; posting date 2026-08-28. Classification
`BACKDATED`, so `journal.post_prior_period` is required. If August is still open, it posts. If
August is closed, it is rejected whatever the actor holds.

**Future-dated interest.** Business date 2026-08-31; value date 2026-09-30. The value date is
allowed to be in the future because it carries the economic effect, not the period selection. The
posting date is still 2026-08-31.

**Close-of-business in progress.** Business date 2026-08-31, `postingAllowed` false. A current-dated
posting is rejected; a posting dated 2026-08-30 into the still-open period succeeds.

**Business date rolls mid-flight, and the answer now depends on which posting it is.**

A **backdated** correction captures 2026-08-28, holds its period lock, and commits against
2026-08-28 whatever the business date does meanwhile. August is open until it is closed, and the
correction never read the current day to decide its admissibility. This is correct, not a race, and
issue #125 deliberately left it alone — a backdated posting takes no lock on `business_date` at all.

A **current-dated** posting is a different claim: it said *"today"*, with no date of its own. If an
operator advances to 2026-09-01 and commits while it is in flight, its `FOR SHARE` read raises
`40001`, the retry resolves against the day that won, and the journal lands on 2026-09-01. Before
issue #125 it committed against 2026-08-31 from a snapshot taken before the advance — which looked
like stability and was really staleness, since the same blindness let it commit into a day whose
close-of-business had started.

The lock is per tuple and not per column, so an advance conflicts with it exactly as a close does.
That is the same trade [ADR 0023](../adr/0023-posting-idempotency-and-account-locking.md) records
for the `organisation` row, accepted for the same reason: these are rare, operator-driven writes on
the tenant's own control row, and the retry re-runs the posting against the state that won.

## The concurrency protocol

```mermaid
sequenceDiagram
    participant P as Posting transaction
    participant DB as PostgreSQL
    participant C as Close transaction

    P->>DB: BEGIN, then the reads that pin its snapshot
    C->>DB: SELECT ... FOR UPDATE
    C->>DB: UPDATE status = CLOSED
    C->>DB: COMMIT
    P->>DB: SELECT ... WHERE start <= d AND end >= d FOR SHARE
    Note over P,DB: One statement locks and reads; above READ COMMITTED a concurrent close aborts it
    DB-->>P: period, status CLOSED - or 40001 above READ COMMITTED
    P--xP: reject - fiscal_period_closed, or abort for the retry to re-run
```

Three properties make this work, and all three are load-bearing:

1. **The decision uses the status the locking statement returned**, and there is no other status to
   decide from. `lockCoveringForPosting` carries the date predicate, the tenant predicate and
   `FOR SHARE` in one `SELECT` and returns the columns of the row it locked. `findCovering` still
   exists for read-side queries and still returns a status, but the posting path no longer calls
   it, and the boolean-returning lock primitive that made the split shape writeable is gone.
2. **`FOR SHARE` for postings, `FOR UPDATE` for closes.** Postings do not block each other; a close
   waits for them. `FOR KEY SHARE` would be wrong — it does not conflict with the
   `FOR NO KEY UPDATE` a plain `UPDATE` takes.
3. **One statement.** The outcome is lock-or-abort, and it is the same property at every isolation
   level: at READ COMMITTED the statement takes a fresh snapshot and `EvalPlanQual` re-evaluates
   the row *and its quals*, so it returns the latest committed status or no row at all; above READ
   COMMITTED — where the posting path now runs, per
   [ADR 0025](../adr/0025-serializable-posting-and-the-covering-period-lock.md) — it raises `40001`
   instead. There is no third outcome in which a stale status comes back labelled as the covering
   period's. Note that the isolation level is **not** what supplies this: the `FOR SHARE` lock is.
   A serializable posting that read the period row without it was measured committing into an
   already-closed period.

## What the tests prove

`FiscalPeriodConcurrencyIntegrationTests` runs eight latch-driven scenarios against real
PostgreSQL, with relative ordering assertions and no wall-clock sleeps — a sleep-based race test
passes or fails on machine speed rather than on the property under test.

| Scenario | Proves |
| --- | --- |
| S1 | A close waits for an in-flight posting to commit |
| **S2** | The unlocked read sees OPEN, a close commits, and the **locking** read never sees OPEN |
| S3 | Two postings hold the shared lock concurrently |
| S4 | Concurrent closes serialise; the second observes the first |
| S5 | A bare `UPDATE` still blocks behind the posting's lock |
| S6 | A reopen after a rejected posting resurrects nothing |
| S7 | An unrelated write does not block behind a held period lock |
| S8 | Locking outside a transaction fails loudly |

`FiscalPeriodCloseRaceIntegrationTests` adds the two interleavings of the close guards (a reopen in
flight, a posting in flight) under the same lock-wait probe, and
`FiscalPeriodCloseGuardsIntegrationTests` each guard's refusal with its named code.

S2 is the one that matters, and it earns that only because both of its reads happen inside **one**
posting transaction with a close committing between them. Written as three sequential transactions
— as an earlier revision was — it passes with both locks deleted and at any isolation level, since
a fresh transaction takes a fresh snapshot for trivial reasons.

What S2 proves is now *"never a stale `OPEN`"* rather than *"`CLOSED` comes back"*, because the two
are the same property reached two ways. At READ COMMITTED the locking statement returns `CLOSED`
and the posting is rejected with `accounting.fiscal_period_closed`; at `SERIALIZABLE`, where the
posting path runs, the same statement raises `40001` and the posting is aborted for the retry to
re-run against a fresh snapshot. Either outcome satisfies the invariant; neither is a stale `OPEN`.
Asserting the literal `CLOSED` would pin one of the two mechanisms rather than the property.

The ordering scenarios (S1, S4, S5) have the same hazard in a different place: releasing the lock
holder immediately after starting the contending transaction lets the assertion hold on thread
scheduling rather than on the lock. Each waits for PostgreSQL to report a backend genuinely blocked
before releasing, so a missing lock times out instead of passing.

## The business date is locked too, and for the same reason the period is

The close-of-business gate has the same shape as the period gate and, until issue #125, the same
defect. `PostingEngine.post` pins the transaction's snapshot at its second statement, so the plain
read `PostingPeriodResolver.resolveDates` performs is answered from a snapshot a concurrent
`startCob` may already have superseded — and nothing locked the row or re-read it before the journal
committed. A current-dated journal therefore committed into a day whose close-of-business had
started, with `accounting.business_date_not_open` never firing. `SERIALIZABLE` catches nothing here:
the posting reads the row and `startCob` writes it, which is one rw-dependency edge and no cycle.

So `PostingPeriodResolver.lockAndValidate` re-reads the day through
`AccountingBusinessDateLookup.currentBusinessDateForPosting` — the same select with `FOR SHARE` —
and re-applies the close-of-business gate to the row it locked.

Three consequences worth knowing before touching either side:

- **Only a current-dated posting takes the lock**, and that is a correctness requirement rather
  than an optimisation. A backdated posting stays legal while the day is closing, so its
  admissibility does not rest on this row — and a backdated posting that *held* it would make
  `startCob` queue behind exactly the corrections close-of-business must not deadlock, and, because
  PostgreSQL queues incoming requests behind a pending exclusive one, park every new posting in the
  tenant behind that wait. An earlier revision took the lock unconditionally and inverted the rule
  it was added to serve.
- **The pre-claim read stays non-locking**, because a *replay* must take no lock at all, and it
  applies no open-day gate (#357): a faithful retry of a posting already recorded returns its
  receipt even once close-of-business has started, and the fingerprint covers the dates the caller
  asserted rather than the ones they resolved to, so a retry on a later business date matches too.
  `currentBusinessDate` keeps that job and carries a KDoc warning
  that it must never decide whether a posting may commit.
- **Every business-date mutation now waits for in-flight current-dated postings, and is bounded.**
  `advance`, `startCob`, `completeCob` and `reopen` all queue behind postings holding the shared
  lock, so each applies `finaxis.lifecycle.business-date-lock-timeout` and surfaces an expiry as the
  retryable `lifecycle.business_date_lock_timeout`. Unbounded, one slow posting would stall not just
  the operator but the tenant's whole posting path, for the queueing reason above.

See [ADR 0026](../adr/0026-real-time-gates-on-the-serializable-posting-path.md).

## Prior-period authority

A backdated posting requires `journal.post_prior_period`, and two things about that gate are
deliberate.

**Its exercise is audited where it is enforced, but only once the posting is admissible.** The
permission is checked at the gate; the record is written after the covering period has been found,
locked and validated. Writing it at the gate — as an earlier revision did — left a permanent
`SUCCESS` row for a backdated request into a closed or missing period, claiming a prior-period
posting that never happened.

Recorded through `recordIndependently`, so it survives a rollback of the posting that follows. That
is intentional, and the row says what it means: *authority was exercised on a posting the ledger
accepted as admissible*, not *a journal was committed*. The journal's own outcome is issue #41's to
audit, which is the only place a journal id exists. `AccountingSeparationOfDutiesPolicyTests` fails the
build if any file enforces a break-glass code without also calling the audit service, so the two
cannot drift apart again.

**System actors do not satisfy it.** The platform's ordinary permission check short-circuits to
allow for the system-actor sentinels (`AuthorizationService.hasPermission`), which is deliberate
for background provisioning and wrong for a ledger control: a batch job would exercise prior-period
authority that no principal holds, and a tenant administrator who revoked the permission could
neither observe nor prevent it. Accounting therefore calls
`AccountingPermissionGuard.requireBreakGlassPermission`, which never short-circuits.

That path also avoids `RequestPermissionCache`, which is `@RequestScope`: dereferencing it outside a
web request raises `ScopeNotActiveException` — which would have failed a background caller with a
scope error instead of evaluating its grant, defeating the very alternative this section prescribes.

**And it reads no cache at all, and takes a lock.** Until issue #123 it resolved through
`EffectivePermissionResolver`, which is cache-first, from inside the posting's `SERIALIZABLE`
transaction. Both cache outcomes were wrong and the miss was the worse one: revoking *evicts*, so
the revocation itself turned the check into a miss, and the miss fell through to a database read
taken from the posting's pinned, pre-revocation snapshot. The act that should have denied the
posting was what made the revocation invisible.

`AuthorizationService.requireBreakGlassPermission` now answers from
`PermissionResolutionQueries.lockedBreakGlassGrant`: one code, no cache, and every row the answer
rests on held `FOR SHARE` until the posting commits. A revocation therefore waits for in-flight
backdated postings, or the posting takes `40001` and its retry — at a fresh snapshot — is denied.
The ordinary `requirePermission` paths are unchanged and keep the cache; the asymmetry is
deliberate and argued in
[ADR 0026](../adr/0026-real-time-gates-on-the-serializable-posting-path.md), which also audits every
other authorization check reachable from this transaction.

The consequence is intended: a background job that legitimately needs to post into a prior period
must be given a real service identity holding the code, which is auditable. Opening that path is a
deliberate act, not an inherited default.

## Building a calendar (#363)

`FiscalCalendarService` is the only path that creates a fiscal year or a period. Its first
generator cut a year into equal day blocks, the remainder going to the last: twelve "monthly"
periods of a 365-day year came out as 30-day blocks (period 2 of FY2027 ran 31 January to 1 March)
and a 35-day last period, and because it tiled the whole year, `addPeriod` could never succeed on a
year it had made. A calendar month is not a fixed number of days, so no count of equal blocks can be
one. It was replaced outright rather than repaired: the platform had no calendar caller and no
accounting REST adapter, so no year had been built with it (owner decision Q1), and there is no
repair path.

A year's bounds are **derived from a layout** and never supplied beside it, so the two cannot
disagree:

| Layout | Periods | Year |
| --- | --- | --- |
| `CalendarMonths(startYear, startMonth)` | twelve calendar months, each from the 1st to the month's last day (a leap February included) | from the first of `startMonth` to the last day of the eleventh month after: January to December, July to June, or any other start month |
| `WeekPattern(startDate, FOUR_FOUR_FIVE)` | twelve periods of 4, 4 and 5 weeks, four times over | 52 weeks (364 days) from `startDate`; `fiftyThirdWeek` gives the extra week to the last period (371 days) |
| `WeekPattern(startDate, THIRTEEN_FOUR_WEEK)` | thirteen periods of 4 weeks | the same 52 or 53 weeks |
| `Explicit(periods)` | exactly the boundaries given, validated: each starts the day after the one before ends, none inverted, at most 53, each at most 366 days, the year at most 371 days | from the first period's start to the last period's end |

The fiscal start month is the layout's `startMonth`, chosen per tenant when a year is created, and
not a deployment setting: tenants of one platform have different year ends. A tenant going live
part-way through a year builds a short first year with `Explicit` from the go-live month, or opens
and closes the months it did not use, because a period cannot be closed while the one before it is
open.

**A year spans 1 to 371 days, whatever its layout (COA-17, #394).** Each period was bounded (366
days, 53 periods) but their sum was not, so an `Explicit` year of two long periods, or `createYear`
given two distant dates, could span years. `FiscalCalendarPlanner` refuses a planned or created
year longer than 371 days (the 53-week year, the longest a layout generates) with a 400
`accounting.fiscal_year_too_long`, as it refuses a wrong period count with
`accounting.fiscal_calendar_period_count_invalid`; inverted bounds stay
`accounting.fiscal_calendar_bounds_invalid`. Every generated layout already fits, so no year that
was valid before is refused. `addPeriod` does not re-check the bound: a year's span is fixed when
it is created, and a period must end inside it. A year created before #394 may therefore be longer
than 371 days, and periods can still be added to it; refusing them would be a new refusal for a
year that was valid when it was made.

`createYear` makes a year with no periods and `addPeriod` divides it **one period at a time**. A
period must carry the next number, begin the day after the year's last period ends (or on the
year's first day when it has none) and end inside the year, so a partially divided year is gapless
too. It may not be the 54th: a year appended to holds at most the 53 periods a layout may carry
(`accounting.fiscal_calendar_period_count_invalid`), the number the year's reads list in full. The
year row is locked `FOR UPDATE` first, so two callers appending at once serialise and the
second is refused with `accounting.fiscal_period_not_contiguous`. A duplicate year code
(`accounting.fiscal_year_code_taken`) and an overlapping year (`accounting.fiscal_year_overlaps`)
are named conflicts; the exclusion constraints stay the backstop for a race the checks cannot see,
reported as `accounting.fiscal_calendar_conflict`.

Whether a year is closed is **derived**, never stored: it is fully divided (its periods cover every
day) and each period is `CLOSED` or `LOCKED`. A year with days nobody divided is not closed however
its existing periods stand, because those days can still be posted into the moment a period is
added for them. `FiscalCalendarQueryService` serves years and periods in bounded pages
(`finaxis.pagination.max-page-size`), behind `fiscal_period.view`. The offset is computed as a
`Long`, so the last page a client can name (`page = Int.MAX_VALUE`) is an empty page, never an
overflowed, negative offset.

**Each calendar write records one audit row (#394)**, holding dates, counts, lengths and an
enumeration, never the year's or period's name: `materialiseYear` writes `fiscal_year.materialise`
(`startDate`, `endDate`, `nameLength`, `periodCount`, `layout`: `CALENDAR_MONTHS`, `FOUR_FOUR_FIVE`,
`THIRTEEN_FOUR_WEEK` or `EXPLICIT`), `createYear` writes `fiscal_year.create` (`startDate`,
`endDate`, `nameLength`) and `addPeriod` writes `fiscal_period.add` on the new period
(`fiscalYearId`, `periodNumber`, `startDate`, `endDate`, `nameLength`), each `MEDIUM`, in the
write's transaction, so a refused write records none. See
[audit logging](audit-logging.md).

### The statutory financial year (#522, ADR 0061 D9, A3)

A new year must also fit `financial_year_start` of the tenant's regulatory pack, read through
`RegulatoryPolicy` by the accounting port `StatutoryFiscalYear`. `materialiseYear` and `createYear`
check it, after the permission check and before the insert; `addPeriod` cannot change a year's
bounds. While the pack holds no value, or the tenant has no binding, any layout is allowed: only
`regulatory.binding_missing` and `regulatory.parameter_missing` are taken that way, and every other
policy refusal still refuses the year. The pack is read on the later of the year's first day and the
tenant's business date, because a published value never applies to a past date.

A year must end on the day before the statutory start and begin on it, and the refusal is
`accounting.fiscal_year_not_statutory` (422). It may be shorter in two cases only: the tenant's
**first year** (no year ends before it), or the one **transition year**, which starts **the day
after** the latest earlier year, one that ended on another day. A year that starts before the
statutory start is refused however its last day falls. A 4-4-5 or 13 x 4-week layout is refused by
its kind, because its year end moves; an `Explicit` layout is judged by its bounds. Existing years
are neither rewritten nor judged again.

**No year may strand a later short year.** When the tenant's next year after the new one is shorter
than a full year and does not start on the statutory start, the new year is refused: every accepted
year ends on the statutory end, so no run of years could ever fill the days between them. A first
year is therefore the earliest year a tenant can create; an earlier one cannot be added behind it.

## Closing a period (#363)

A close used to have a permission and a lock timeout and nothing else, so one holder of
`fiscal_period.close` could close the period containing today's business date (stopping every
current-dated posting for the tenant), close period N while N-1 was open, or close with manual
journals waiting to post into it. `FiscalPeriodCloseReadinessPolicy` now decides, **after the
period's exclusive lock is held and against the snapshot read under it**:

| Guard | Refusal (all `409`) |
| --- | --- |
| the business date is after the period's last day, unless the caller passes `closeBeforePeriodEnd` (which needs a reason) | `accounting.fiscal_period_not_ended` |
| the period before it, by date and across years, is `CLOSED` or `LOCKED` | `accounting.fiscal_period_previous_not_closed` |
| no manual journal awaiting approval would post into the period (an undated one posts on the business date) | `accounting.fiscal_period_pending_manual_journals` |
| no control account's latest reconciliation run is a `BREAK`, **only when** `finaxis.accounting.close-requires-no-reconciliation-break` is `true` (default `false`) | `accounting.fiscal_period_reconciliation_break` |
| no module has work left to post into the period, such as the interest of its last day (`PeriodCloseCheck`, #592) | `accounting.fiscal_period_work_outstanding` |
| the period's debits equal its credits (`INV-4`: a failure is evidence of a fault, and closing would freeze it) | `accounting.fiscal_period_trial_balance_unbalanced` |

A tenant with no business date cannot close, override or not
(`accounting.business_date_unavailable`). The override reaches the first guard only. An illegal
transition (closing a `FUTURE` period) is refused first, as before.

`GET /fiscal-periods/{id}/close-readiness` runs the same guards without a lock and answers all that
fail at once, so a person learns of them before asking for the close. It decides nothing.

**Why under the lock.** The previous period is read with `FOR SHARE`, so a reopen of it either
commits first (and the close is refused) or waits for this close. A close takes that lock after its
own and a reopen takes only its own, so the two cannot wait on each other. The pending count and the
proof are read after every posting into the period has finished, because the close queued behind
their shared locks. `FiscalPeriodCloseRaceIntegrationTests` holds a reopen and a posting in flight,
waits until PostgreSQL reports the close blocked behind them, and shows the close deciding on what
they committed: refused because the previous period was reopened, and proving totals that include
the posting. Deleting the `FOR SHARE` makes the first fail by timeout instead of passing.

One race stays open and is accepted: submitting a manual journal takes no lock on its period, so one
submitted after the count is pending against a closed period. Its approval is refused with
`accounting.fiscal_period_closed`, and its maker rejects it or a reopen releases it.

**The proof is recorded, so a reopen can show what was reported.** The totals the close proved
(`debitTotal`, `creditTotal`, `accountsMoved`, the period's bounds and the business date) are stored
as metadata on the `CLOSE` row of `fiscal_period_transition_log`, key `closeProof`, and read back
through `FiscalCalendarQueryService.closeEvidence`. They are the period's *movement*, summed from
`journal_line.functional_amount`. They are amounts, so they are **not** in `audit_event`, whose rows
hold identifiers, enumerations, dates, counts and lengths only (#366): the audit row names the
period and carries `periodEndOverridden`. After a close, a reopen and a second close the latest row
is the second close's and the first stays on its own row. It is not a snapshot of the statements:
those are still derived live, and a reopen followed by a prior-period posting changes them.

## The business date meets the calendar (#363)

Advancing the business date onto a day that no open period covers is a tenant-wide posting outage:
every current-dated posting fails, at local midnight for a scheduled advance, with nobody present.
Nothing used to predict it. Now:

- **Readiness.** `GET /api/v1/tenant/business-date/cob/readiness` gains the `BLOCKING` check
  `next_business_date_period_open`, which, for a tenant that has a fiscal calendar, fails unless
  the period covering the day after the business date is `OPEN`.
- **The scheduled advance holds back.** `BusinessDateAutoAdvance` does not advance a date whose
  next day has no open period, and the outcome says which: `NEXT_PERIOD_MISSING`,
  `NEXT_PERIOD_NOT_YET_OPEN` or `NEXT_PERIOD_CLOSED`.
- **A tenant that has not adopted accounting is not protected (#437).** One with no fiscal year
  **and no approved GL account** (`ACTIVE` or `INACTIVE`; a `DRAFT`, `PENDING_APPROVAL` or
  `CANCELLED` one does not count, as postings target `ACTIVE` accounts) has nothing to protect, so
  the check is
  not applicable to it: readiness reports it as passing with a detail saying so, the scheduled
  advance proceeds as before, and nothing is logged. A tenant with an approved account but no fiscal
  year is answered `MISSING`: it blocks readiness, stops the scheduled advance with
  `NEXT_PERIOD_MISSING` and logs the `WARN`, like any calendar gap. The tests are bounded,
  tenant-scoped existence reads with no lock (the account probe runs only when no year exists,
  served by `idx_gl_account_organisation_status`), so
  a first year or account created at the same moment only starts the protection at the next run.
  With a calendar, a stop short of the next day, a `FUTURE` or a `CLOSED` period holds the tenant
  back.
- **The alert hook for #53.** Each blocked day logs a `WARN` naming the organisation, the date left
  and the outcome, on every run it persists, and the run's `skipped` map counts it by outcome. The
  run also publishes the `finaxis.lifecycle.business_date.blocked_organisations` gauge (ADR 0052;
  see [accounting-observability](../operations/accounting-observability.md)).
- **A person's advance is not refused** (ADR 0038: a person may advance past a readiness finding)
  but logs the same `WARN` when the date it arrives at has no open period.

`FUTURE` has its own posting error, `accounting.fiscal_period_not_yet_open`: it is not closed, and
answering `fiscal_period_closed` sent a tenant looking for a reopen that does not apply.

## Advisory locks

Row locks cover an existing period. Materialising a period that does not exist yet has no row to
lock, so that needs an advisory lock — and new domains use the **two-`int4`** form via
`AdvisoryLockNamespace`.

The reason is concrete. Two single-key advisory call sites already exist — tenant settings and
idempotency — and both hash arbitrary text into the *same* `bigint` space, with nothing separating
them. PostgreSQL keeps the two-`int4` space structurally separate (`pg_locks.objsubid` 1 versus 2),
verified empirically rather than assumed, so a new domain cannot collide with either.

Within one class, a 32-bit `objid` collision causes false sharing: two unrelated keys serialise.
That costs throughput, never correctness.

## What issue #36 did, and what must not change now

Issue #36 discharged every obligation this section used to list as pending:

- `FiscalPeriodStandIn` is **deleted**, and every scenario runs against `accounting_fiscal_period`
  through the production `JooqFiscalPeriodStateStore`. Deleting the file is what forced the
  repointing: the compiler, not a checklist, is what stopped the proof quietly narrowing.
- The store, `PostingPeriodResolver` and `FiscalPeriodStateChangeGuard` became beans in **one**
  change, and a test now asserts all three exist — the inverse of the assertion that pinned their
  absence.
- `findCovering` executes its date predicate against a database for the first time. The stand-in
  ignored its `postingDate` parameter and returned hardcoded bounds, so the period-selection half
  of the protocol had never run. `JooqFiscalPeriodStateStoreIntegrationTests` covers it, including
  both inclusive boundary days, and deleting the predicate fails that test.

Issue #39 then made the period lifecycle real: an FSM over the four states with `open`, `close`,
`reopen` and `lock` transitions, each writing a `fiscal_period_transition_log` row through the
shared transition executor. `LOCKED` became reachable for the first time — until then it was a
state the enum carried, the guard refused transitions out of, and nothing could produce.

What still must not change:

- The posting date remains the only period selector.
- The decision must keep using the post-lock read — for the period, for the functional currency,
  for the business date, and for break-glass authority. All four are locking reads, and the lock is
  the guarantee in every case.
- The business date is re-read under `FOR SHARE` after the claim **for a current-dated posting
  only**, and the pre-claim read stays unlocked so a replay locks nothing.
- `FOR SHARE`/`FOR UPDATE` strengths stay as they are.
- The posting path's isolation refusal stays, and so does the `FOR SHARE` lock — the lock, not the
  isolation level, is what makes the posting-versus-close guarantee.
- The snapshot's organisation id is read from the **row**, never echoed back from the caller's key.
  Echoing it labels another tenant's period with the caller's organisation, which is how a
  cross-tenant write passes a downstream tenant check.

## Related documents

- [ADR 0022: Accounting date and fiscal-period concurrency][adr-0022]
- [ADR 0025: Serializable posting, and the covering-period lock][adr-0025]
- [ADR 0026: Real-time gates on the serializable posting path][adr-0026]
- [Accounting foundation](accounting-foundation.md)
- [Accounting module boundary](accounting-module-boundary.md)
- [Business date operations](../operations/business-date.md)

[adr-0022]: ../adr/0022-accounting-date-and-fiscal-period-concurrency.md
[adr-0025]: ../adr/0025-serializable-posting-and-the-covering-period-lock.md
[adr-0026]: ../adr/0026-real-time-gates-on-the-serializable-posting-path.md

## The year-end close (#370)

A fiscal year's closure is still derived from its periods. Closing the **final** period (the one
ending on the year's last day) is the year-end close: it also posts the `CLOSING` journals that
clear income and expense into retained earnings, in the close's own transaction and under the
period's lock, and it never accepts `close_before_period_end`. Reopening is ordered, final period
first, and the final period of a year with a posted surplus appropriation cannot be reopened (409
`accounting.fiscal_year_appropriated`, #524): reverse the appropriation first. See
[ADR 0059](../adr/0059-year-end-close-and-retained-earnings.md).
