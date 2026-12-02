# The accounting proof sweep

The ledger's detective controls, on a schedule (#362). Before it, nothing ran the control-account
reconciliation (`INV-14`) or the daily-balance projection's proofs: the controls existed only for a
person who remembered to call them (RUL-12, BAL-06).

## What one run does

The recurring JobRunr job `accounting-proof-sweep` (hosted by lifecycle, because accounting may not
use JobRunr; the work is accounting's) takes a bounded window of control accounts across tenants and
proves each in its own `REPEATABLE READ` transaction:

1. **Eligibility.** The organisation must be postable and have a business date; else the account is
   counted `notEligible`.
2. **The projection's proofs**, over the last `window-days` ending on the tenant's business date:
   the drift proof (projection against journal, a `FULL OUTER JOIN`) and the opening-chain proof
   (each row continues the one before it). A tenant whose projection has never been built has
   nothing to prove and passes.
3. **If either proof found anything, stop**: the account is counted `projectionUnsound` with its
   drift rows and opening-chain breaks, a `WARN` names the account, and **no reconciliation is
   recorded**. The ledger side of a reconciliation is a checkpoint of that projection, and a
   `MATCHED` or `BREAK` read from a balance the journal contradicts is evidence that is wrong rather
   than absent. Repair with the operator `rebuild` (`reconciliation.run`); the next run reconciles.
4. **The reconciliation**, tenant-wide, as of the business date, through the same code a person's
   run uses, recorded as the system (`created_by` is the system actor). A class with no provider
   (no product module yet) is counted `noProvider`.

A `BREAK` it records is resolved by a person holding `reconciliation.resolve`, as any other. Nothing
here mutates a journal, resolves a break or advances a date.

## What it emits

One result per run, returned by `AccountingProofSweep.run()` and logged as one line (`INFO`, or
`WARN` when something needs a person), as counts a monitoring rule can alert on (#53; no metrics
infrastructure is added here):

| Count | Alert when |
| --- | --- |
| `controlAccounts` | the run considered none while control accounts exist (the job is not running) |
| `matched`, `toleranceMatched` | `toleranceMatched` > 0 when no tolerance was meant to be configured |
| `breaks` | > 0: a new `BREAK` evidence row |
| `projectionUnsound`, `driftRows`, `openingChainBreaks` | > 0: the projection disagrees with the journal |
| `noProvider`, `notEligible` | informational |
| `failed` | > 0: a proof threw (logged by exception class or error code, never its message) |

The seven outcome counts add up to `controlAccounts`.

## Bounds and locks

- **Window.** At most `max-control-accounts-per-run` accounts per run, in tenant order; when more
  exist, each UTC day takes the next window, so every account is reached within
  `ceil(total / limit)` days. The date window is `window-days` (default 31, at most 366).
- **No locks.** Every read is a snapshot read, and the one write is an evidence row. The sweep takes
  no advisory lock, no `business_date` lock and no row lock, so a posting in flight is never waited
  for and never waits (`ControlAccountProofSweepIntegrationTests` commits a posting from another
  connection while a proof is open). It does not call the rebuild, which takes the tenant's build
  lock.
- **One account, one transaction.** One tenant's failure rolls back only its own proof and never
  stops another's; the next run tries it again.
- **One replica.** JobRunr's master schedules a recurring job and never overlaps it.

## Configuration

| Property | Default | Meaning |
| --- | --- | --- |
| `finaxis.accounting.proof-sweep.enabled` | `true` | `false` reads and records nothing |
| `finaxis.accounting.proof-sweep.schedule` | `0 15 3 * * *` | Cron, UTC; daily |
| `finaxis.accounting.proof-sweep.window-days` | `31` | Days of the projection each run proves (1-366) |
| `finaxis.accounting.proof-sweep.max-control-accounts-per-run` | `1000` | Accounts per run |
| `finaxis.accounting.reconciliation-tolerance` | `0` | See below |

On by default, unlike the retention job and the scheduled advance: it deletes nothing and moves no
date, and a detective control that is off until somebody remembers to switch it on is the gap it
exists to close. The rotation is by UTC day, so a schedule more frequent than daily re-proves the
same window until the day changes.

## The tolerance

`finaxis.accounting.reconciliation-tolerance` is the one tolerance every run applies, scheduled or a
person's: zero (exact equality) by default, never more than 1 in functional-currency units (the
service refuses to start with more). **It is not a request field**: the run command carries none
(#362, SEC-01), so no `reconciliation.run` holder can turn a break into `MATCHED`. A run that a
tolerance, and not equality, made `MATCHED` is audited `reconciliation.tolerance_match` (`HIGH`) and
counted by close-of-business readiness (`reconciliation_tolerance_matches`) and by the sweep
(`toleranceMatched`). Each evidence row names the tolerance in `tolerance` and its source and the
checkpoint it leaned on in `subledger_detail_jsonb` (`toleranceSource`, `glCheckpointDate`,
`glProjectionWatermark`).

## What it does not see

- **Drift older than the window**, or in an account that is not a control account. A rebuild or a
  hand-run proof reaches those.
- **A projection that was never built** (no watermark), including a tenant whose first builds were
  lost: with nothing projected there is nothing to compare. It is reconciled from the journal.
- **A transient false alarm** is possible for a backdated posting recorded on the watermark's own
  business date and committed after that day's build; the next build's trailing re-scan repairs it
  (until then an as-of balance still counts it, because the reader's guard starts where the
  re-scan does).
- **A break signed off with no proving run.** `resolve` still needs only a different actor and a
  reason; requiring a later `MATCHED` run first is #54's.
