# Accounting dates and periods

> Only the posting date selects a fiscal period. Every other date is business or technical
> metadata. See [ADR 0022](../adr/0022-accounting-date-and-fiscal-period-concurrency.md).

This is the implementer's guide to accounting-date semantics and the posting-versus-close
concurrency protocol (GitHub issue #35). The fiscal-period tables arrive with issue #36; the
semantics are fixed here first so that issue implements a decided design rather than inventing one.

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
  asserted rather than the ones they resolved to, so a retry on a later business date matches too. `currentBusinessDate` keeps that job and carries a KDoc warning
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
