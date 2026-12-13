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
   nothing to prove and passes, and the account is counted in `projectionNotBuilt` (#392), so
   "passed" and "nothing to check" are told apart.
3. **If either proof found anything, stop**: the account is counted `projectionUnsound` with its
   drift rows and opening-chain breaks, a `WARN` names the account, and **no reconciliation is
   recorded**. The ledger side of a reconciliation is a checkpoint of that projection, and a
   `MATCHED` or `BREAK` read from a balance the journal contradicts is evidence that is wrong rather
   than absent. Repair with the operator `rebuild` (`reconciliation.run`); the next run reconciles.
4. **The reconciliation**, tenant-wide, as of the business date, through the same code a person's
   run uses, recorded as the system (`created_by` is the system actor). A class with no provider
   (no product module yet) is counted `noProvider`.

Then, in the same run, **the journal proof** (#361), per tenant rather than per control account, so
it runs whether or not a tenant has any control account:

5. **Eligibility.** The tenant must have a business date (it has a window to prove); else it is
   counted `journalOrganisationsNotEligible`. Postability is not asked: a suspended tenant's ledger
   can still be wrong.
6. **The header-versus-lines proof** over the journals *posted* in the last `window-days` ending on
   the business date, in one read-only `REPEATABLE READ` transaction: the query
   [`sql/journal-header-vs-lines.sql`](sql/journal-header-vs-lines.sql), clause for clause
   (`JooqJournalIntegrityStore`; `JournalIntegrityProofIntegrationTests` runs both against the same
   planted defects and requires the same rows). It lists a journal whose lines do not sum to its
   header or do not balance (`INV-4`, which PostgreSQL does not refuse at commit), whose line count
   differs from `line_count` (an empty header included), or one of whose lines disagrees with its
   header on a copied column. A tenant with any such journal is counted
   `journalOrganisationsUnsound`, its journals (at most 100 per tenant) in `unsoundJournals`, and a
   `WARN` names the tenant, the window and up to ten entry numbers, never an amount. **Do not edit
   the journal**: see [journal integrity proofs](journal-integrity-proofs.md#what-to-do-with-a-finding).

A `BREAK` it records is resolved by a person holding `reconciliation.resolve`, as any other. Nothing
here mutates a journal, resolves a break or advances a date.

## What it emits

One result per run, returned by `AccountingProofSweep.run()` and logged as one line (`INFO`, or
`WARN` when something needs a person), as counts a monitoring rule can alert on. Since #53 the same
counts are the `finaxis.accounting.proof_sweep.findings` gauges (ADR 0052, decision 5); the alert
rules and runbooks are in [accounting-observability.md](accounting-observability.md):

| Count | Alert when |
| --- | --- |
| `controlAccounts` | the run considered none while control accounts exist (the job is not running) |
| `matched`, `toleranceMatched` | `toleranceMatched` > 0 when no tolerance was meant to be configured |
| `breaks` | > 0: a new `BREAK` evidence row |
| `projectionUnsound`, `driftRows`, `openingChainBreaks` | > 0: the projection disagrees with the journal |
| `noProvider`, `notEligible` | informational |
| `failed` | > 0: a proof threw (logged by exception class or error code, never its message) |
| `projectionNotBuilt` | stays > 0 for a tenant beyond its first business days: its daily-balance projection is never built, so its projection proofs check nothing |
| `journalOrganisations` | the run considered none while tenants with a fiscal calendar exist (the job is not running) |
| `journalOrganisationsUnsound`, `unsoundJournals` | > 0: **critical**. A journal disagrees with its lines; nothing in the posting path writes one, so a writer bypassed it or a constraint was off |
| `journalOrganisationsSound`, `journalOrganisationsNotEligible` | informational |
| `journalProofsFailed` | > 0: a tenant's journal proof threw |
| `foreignAccounts` | the run considered none while foreign-currency accounts exist (the foreign step is not running) |
| `foreignProjectionUnsound`, `foreignDriftRows`, `foreignOpeningChainBreaks` | > 0: a foreign account's projection disagrees with the journal, in either currency |
| `foreignProofsFailed` | > 0: a foreign account's proof threw |
| `foreignProjectionSound`, `foreignNotEligible` | informational |
| `foreignProjectionNotBuilt` | stays > 0 for a tenant beyond its first business days: nothing was built to prove |

The seven outcome counts add up to `controlAccounts`, and the four `journalOrganisations...` counts
add up to `journalOrganisations`. `projectionNotBuilt` cuts across them (an account in it was still
reconciled, or counted `noProvider`), and on its own does not make the line a `WARN`.

## Foreign-currency accounts (#443)

After the journal proof, the sweep proves the daily-balance projection of every live (`ACTIVE` or
`INACTIVE`) account whose currency is not its organisation's base currency, since a control account
is functional and the control-account step never reaches them. Each account is one read-only
`REPEATABLE_READ` transaction (`ControlAccountScheduledProof.proveProjection`) running the drift and
opening-chain proofs over `window-days`, in both currencies, with no reconciliation and no evidence
row; an unsound projection logs a `WARN`. The run reports `foreignAccounts`,
`foreignProjectionSound`, `foreignProjectionUnsound`, `foreignNotEligible` and
`foreignProofsFailed` (which add up to `foreignAccounts`) plus the drift rows and opening-chain
breaks found and `foreignProjectionNotBuilt`; `foreignProjectionUnsound + foreignProofsFailed`
count toward `needsAttention`. It has its own window
and rotation, `max-foreign-accounts-per-run`, in account `id` order, and a failure of one account
never stops another. The remedy for an unsound account is the operator rebuild of that account.

## Bounds and locks

- **Window.** At most `max-control-accounts-per-run` accounts per run, in creation (`id`) order;
  when more exist, each UTC day takes the next window, so every account is reached within
  `ceil(total / limit)` days. A new control account joins the end of the order, so it moves no
  account already in it and no account is skipped when the count grows (#392; tenant order used
  to push the account at a window's edge into the window already proven). An existing account
  reclassified as a control account, or a draft's classification released, can still delay one
  account by one rotation. The date window is `window-days` (default 31, at most 366).
  The foreign-currency accounts have their own window of `max-foreign-accounts-per-run`, taken in
  the same `id` order and rotated by UTC day in the same way.
- **Tenants.** The journal proof takes at most `max-organisations-per-run` tenants per run, in
  `organisation_id` order (a UUIDv7, so creation order), rotating by UTC day in the same way. Each
  tenant's proof is one range scan of `idx_journal_entry_posting_date` over `window-days`, and each
  journal's lines are read through `uq_journal_line_entry_number`.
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
| `finaxis.accounting.proof-sweep.max-foreign-accounts-per-run` | `1000` | Foreign-currency accounts whose projection one run proves (`FINAXIS_ACCOUNTING_PROOF_SWEEP_MAX_FOREIGN_ACCOUNTS`) |
| `finaxis.accounting.proof-sweep.max-organisations-per-run` | `1000` | Tenants whose journals one run proves (`FINAXIS_ACCOUNTING_PROOF_SWEEP_MAX_ORGANISATIONS`) |
| `finaxis.accounting.reconciliation-tolerance` | `0` | See below |

On by default, unlike the retention job and the scheduled advance: it deletes nothing and moves no
date, and a detective control that is off until somebody remembers to switch it on is the gap it
exists to close. The rotation is by UTC day, so a schedule more frequent than daily re-proves the
same window until the day changes.

**What being on by default costs** (#392). Each daily run, for up to `max-control-accounts-per-run`
control accounts: one `REPEATABLE READ` transaction per account; the drift proof, a `FULL OUTER
JOIN` of that account's `gl_account_daily_balance` rows against its `journal_line` aggregate over
`window-days` (31 by default); the opening-chain proof over the same rows; and, where a sub-ledger
provider exists, one reconciliation (a projection checkpoint plus a bounded journal delta, the
provider's own aggregate, one evidence row). Where no product module provides a sub-ledger yet
(today, every class), each account costs the two proofs and nothing else, and is counted
`noProvider`: no evidence row is written and nothing is audited. The proofs still pay for
themselves there, since they are what finds a drifting projection. It is left on: it takes no
lock, so a posting never waits for it, and turning it off when no providers exist would also stop
the projection proofs. A deployment that wants it off sets `enabled: false`; the cost of that is
that nothing proves the projection unless a person asks.

## The tolerance

`finaxis.accounting.reconciliation-tolerance` is the one tolerance every run applies, scheduled or a
person's: zero (exact equality) by default, never more than 1 in functional-currency units (the
service refuses to start with more). **It is applied in the run's currency** (#392): truncated to
the currency's minor unit (so `0.005` forgives nothing in a two-decimal currency, and the run is
`EXACT`) and capped at 100 minor units (`1.00` in a two-decimal currency, `0.100` in a three-decimal
one, and at most `1` in a zero-decimal one); the evidence row's `tolerance` is what was applied. A
non-zero value is announced by one `WARN` at startup naming it. **It is not a request field**: the
run command carries none (#362, SEC-01), so no `reconciliation.run` holder can turn a break into
`MATCHED`. A run that a tolerance, and not equality, made `MATCHED` is audited
`reconciliation.tolerance_match` (`HIGH`) and counted by close-of-business readiness
(`reconciliation_tolerance_matches`) and by the sweep (`toleranceMatched`). Each evidence row names
the tolerance in `tolerance` and its source and the checkpoint it leaned on in
`subledger_detail_jsonb` (`toleranceSource`, `glCheckpointDate`, `glProjectionWatermark`).

## What it does not see

- **Drift older than the window**, or in an account that is not a control account. A rebuild or a
  hand-run proof reaches those.
- **A projection that was never built** (no watermark), including a tenant whose first builds were
  lost: with nothing projected there is nothing to compare. It is reconciled from the journal, and
  counted in `projectionNotBuilt` so an alert can see it.
- **A transient false alarm** is possible for a backdated posting recorded on the watermark's own
  business date and committed after that day's build; the next build's trailing re-scan repairs it
  (until then an as-of balance still counts it, because the reader's guard starts where the
  re-scan does).
- **A journal posted before the window.** A backdated posting into an older open period, or a
  defect written by hand into an old date, is outside the journal proof's window. A period close
  refuses a period whose debits and credits differ (`PERIOD_TRIAL_BALANCE_UNBALANCED`), so it is
  still caught before the period freezes, at month end rather than overnight; the operator query
  covers any range by hand.
- **A journal completed after it committed short** (`V13`'s limit (a)): once complete it is
  indistinguishable from a sound one, so only a run that falls inside the window in which it was
  short reports it.
- **A break signed off with no proving run.** `resolve` still needs only a different actor and a
  reason; requiring a later `MATCHED` run first is #54's.
