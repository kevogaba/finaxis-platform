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

Three more proofs run in the same per-tenant transaction (#450), whatever the header proof found:

7. **The numbering counter.** The tenant's highest `entry_number` (a backward index-only probe of
   `uq_journal_entry_number`) against its `JOURNAL` counter: sound when the counter exists and
   `highest = next_value - 1` (`0 = 1 - 1` for a tenant that has posted nothing). A counter that
   is missing, behind (the next posting would collide) or ahead (a number burned) counts the
   tenant in `numberingCounterUnsound`.
8. **The numbering gaps.** [`sql/journal-numbering-gaps.sql`](sql/journal-numbering-gaps.sql) over
   the tenant's newest `numbering-window-entries` entry numbers, ending at the highest (the whole
   sequence while it is shorter). A tenant with a gap is counted in `numberingGapOrganisations`
   and its gaps (at most 100 per tenant) in `numberingGaps`.
9. **The posting-rule window.** The predicate of
   [`sql/posting-rule-version-window.sql`](sql/posting-rule-version-window.sql) (#365: a posting's
   date lies inside the window of the rule version it cites, and that version is approved) over the
   postings whose journal was posted in the last `window-days`, reached from the journal header
   through `idx_journal_entry_posting_date`. The operator file ranges over `posting_request` by
   date, which has no date index, so it reads the tenant's whole history; the sweep's form is
   bounded by the window. A tenant with such a posting is counted in
   `postingRuleWindowOrganisations` and its postings (at most 100) in `postingRuleWindowViolations`.
9a. **The realised foreign-exchange line** (#489, ADR 0058).
   [`sql/journal-realised-fx.sql`](sql/journal-realised-fx.sql) over the journals posted in the last
   `window-days`: a journal's net on the `FX_REALISED` account must equal what its restated lines
   declare (a reversal, the exact opposite of the journal it reverses; a year-end `CLOSING` journal
   and an `OPENING` journal (#520) are not settlements and are skipped). A range of
   `idx_journal_entry_posting_date`, so bounded by the window. A tenant with such a journal is
   counted in `realisedFxOrganisations` and its journals (at most 100) in `realisedFxViolations`.
9b. **The year-close balance** (#370, ADR 0059).
   [`sql/fiscal-year-close-zero-pnl.sql`](sql/fiscal-year-close-zero-pnl.sql) for the tenant's
   **newest** fiscal year whose final period is `CLOSED` or `LOCKED`: no branch scope may hold an
   income or expense balance at the year's last day. Only the newest closed year is read per run
   (counted in `yearCloseYears`): the proof reads that tenant's income and expense lines to the
   year's end, so its cost grows with one tenant's history and not with a window, and an older
   year can only be broken by a break-glass backdate, which the audit trail and the period's
   reopen rules already name. A tenant whose year still holds a balance is counted in
   `yearCloseOrganisations` and its scopes (at most 100) in `yearCloseViolations`. A tenant with no
   closed year proves nothing and counts in neither.

Then, once per run and across every tenant rather than per tenant (#451):

9c. **The inter-branch net** (#519, ADR 0061 R5).
   [`sql/inter-branch-net-zero.sql`](sql/inter-branch-net-zero.sql), its `REQUEST` form, over the
   postings whose journal was posted in the last `window-days`. Each posting request whose journals
   net to something other than zero on the tenant's `INTER_BRANCH` account is a finding. The sweep
   never reads the tenant total: the period close proves that (it is the close guard, not a step
   here). A tenant with such a request is counted in `interBranchOrganisations` and its requests (at
   most 100) in `interBranchViolations`.
9d. **What other modules prove of themselves** (#573, ADR 0067). Every implementation of
   `ModuleLedgerProof` is asked, over the same window and in the same transaction, how many of its
   records disagree with the ledger. Payments is the first:
   [`sql/payments-clearing.sql`](sql/payments-clearing.sql) says that each receipt clears in every
   branch and is wholly applied, and that both clearing accounts hold only what is still on its way.
   A tenant with such a record is counted in `moduleLedgerOrganisations` and its records (at most
   100 a module) in `moduleLedgerViolations`.
10. **Projection freshness.** One aggregate over every tenant that has a business date: how many
    have a journal recorded on a business date they have already left, after the projection
    watermark (so the daily-balance build missed or did not finish that day), how many of those
    are more than `projection-lag-days` behind, and the largest lag. The statement starts from
    `business_date` and probes, per tenant, `idx_gl_account_daily_balance_watermark` (the
    watermark) and `idx_journal_entry_business_date` (the earliest unprojected journal, with an
    equality probe on the watermark date for the cold-repair check below), so its
    cost grows with the number of tenants and never with a ledger. A tenant that posted nothing is
    not behind even though its watermark stands still (the projection is sparse: a quiet day
    writes no row), and a journal on the tenant's current date is not behind (the build settles a
    day when the tenant leaves it). **A cold per-account repair is not a completed build:** the
    operator rebuild of one account of a tenant with no watermark stamps its rows with the
    tenant's earliest journal business date, so the watermark can equal a date only that account
    has projected. A journal on that date, when it is the tenant's earliest, therefore counts as
    unprojected if one of its lines posts to an account with no projection row at all (a completed
    build writes a row for every account that moved). An account that has some row but misses that
    day is the drift proof's to report, not this step's. The tenants themselves are named by
    [`sql/projection-freshness.sql`](sql/projection-freshness.sql), never by the metric.

11. **Balance watch** (#449). The GL accounts tagged `SUSPENSE` or `CLEARING`, in `id` order, a
    window of `max-watched-accounts-per-run` that rotates as the control-account window does. For
    each, the tenant-wide functional balance as of the tenant's business date (the same bounded
    checkpoint-plus-delta read the balance route uses, in one `REPEATABLE_READ` read-only
    transaction) is compared with the tenant's **approved** threshold for that kind; strictly above
    is counted. An account whose tenant has no approved threshold for its kind is not counted. One
    account's failed read is counted in `balanceWatchFailed` and does not stop the rest.

12. **Sub-ledger positions** (#557). For each control account whose owner answers, the owner's
    `positionViolations`: how many balances it stores that its own movements contradict. The
    reconciliation reads the movements, so it cannot see one. Shares is the first owner: an
    account's balance against its movements, and a currency's total, which the ownership cap is
    judged on, against the balances.

Each `WARN` names the tenant and entry numbers, never an amount (the year-close `WARN` names the
year, never an account balance). These six are reported beside the header proof, not as part of
its outcome: a tenant whose numbering is broken but whose journals balance is counted
`journalOrganisationsSound`. A failure of any of the seven reads fails the tenant's whole transaction
and counts it in `journalProofsFailed`.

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
| `numberingCounterUnsound`, `numberingGapOrganisations`, `numberingGaps` | > 0: **critical** (alert A3). A tenant's journal counter disagrees with its numbers, or its newest numbers are not consecutive; nothing in the posting path or the application role's privileges does either |
| `realisedFxOrganisations`, `realisedFxViolations` | > 0 (alert W14). A journal's realised-FX line is not what its restated lines declare; the engine derives the line, so a writer bypassed it |
| `interBranchOrganisations`, `interBranchViolations` | > 0 (#519): a posting across branches does not net to zero on `INTER_BRANCH`; reverse the group, never edit a journal |
| `moduleLedgerOrganisations`, `moduleLedgerViolations` | > 0 (#573): a module's records disagree with the ledger; for payments, [`sql/payments-clearing.sql`](sql/payments-clearing.sql) names the receipts, branches and accounts. Undo through the module, never edit a journal |
| `yearCloseOrganisations`, `yearCloseViolations` | > 0: a closed year still holds an income or expense balance (alert W14): a stale close or a backdated journal; reopen and re-close the final period, never edit a journal |
| `yearCloseYears` | informational: how many tenants had a closed year to prove |
| `projectionLaggingOrganisations`, `projectionMaxLagDays` | > 0 for two sweeps (alert W12): a settled day was not projected; `projectionMaxLagDays` is days, not a count |
| `projectionOrganisations` | the run measured none while tenants with a business date exist (the step is not running) |
| `projectionFreshnessFailed` | > 0: the freshness read threw; it is counted, and attention-worthy, because nothing was measured |
| `balanceWatchAccounts` | the run read none while tagged accounts with an approved threshold exist (the step is not running) |
| `suspenseOverThreshold`, `clearingOverThreshold` | > 0 for two sweeps (alert W13): a tagged account's balance is above its approved threshold; an account count, no tenant or amount |
| `balanceWatchFailed` | > 0: a watched account's balance read threw; nothing was measured for it |
| `subledgerPositionsUnsound`, `subledgerPositionViolations` | > 0 (#557): a sub-ledger stores a balance its own movements contradict; for shares, [`sql/share-capital-positions.sql`](sql/share-capital-positions.sql) names the rows, for tills [`sql/teller-cash.sql`](sql/teller-cash.sql) (#574), and for deposits and savings [`sql/deposit-positions.sql`](sql/deposit-positions.sql) (#591), for loans [`sql/loan-positions.sql`](sql/loan-positions.sql) (#609). Correct the balance from the movements, never the movements |
| `postingRuleWindowOrganisations`, `postingRuleWindowViolations` | > 0: warning (alert W11). A rule version's window moved under a posting already made |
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
- **Numbering and rule windows.** The counter proof is two index probes whatever the ledger's
  size. The gap proof reads at most `numbering-window-entries` numbers (default 100,000) per
  tenant and the rule-window proof one date range of the journals, per tenant, inside the tenant
  transaction above, so the tenant bound `max-organisations-per-run` bounds them too.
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
| `finaxis.accounting.proof-sweep.max-watched-accounts-per-run` | `1000` | Tagged suspense and clearing accounts whose balance one run reads (`FINAXIS_ACCOUNTING_PROOF_SWEEP_MAX_WATCHED_ACCOUNTS`) |
| `finaxis.accounting.proof-sweep.numbering-window-entries` | `100000` | Newest entry numbers per tenant the gap proof reads (1-1,000,000; `FINAXIS_ACCOUNTING_PROOF_SWEEP_NUMBERING_WINDOW_ENTRIES`) |
| `finaxis.accounting.proof-sweep.projection-lag-days` | `1` | Days the earliest settled, unprojected journal may trail a tenant's business date before the tenant counts as behind (0-366; `FINAXIS_ACCOUNTING_PROOF_SWEEP_PROJECTION_LAG_DAYS`) |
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
provider's own aggregate, its position check (#557), one evidence row). Where no product module
provides a sub-ledger yet (every class but `SHARE_CAPITAL`), each account costs the two proofs and nothing else, and is counted
`noProvider`: no evidence row is written and nothing is audited. The proofs still pay for
themselves there, since they are what finds a drifting projection. It is left on: it takes no
lock, so a posting never waits for it, and turning it off when no providers exist would also stop
the projection proofs. A deployment that wants it off sets `enabled: false`; the cost of that is
that nothing proves the projection unless a person asks.

## What the numbering and rule-window proofs cost (#450)

The issue assumed the operator queries were cheap enough to schedule and asked for a measurement
first. Measured on PostgreSQL 18.4 (the test image), all `V1`-`V55` migrations applied, shared
buffers 256 MB, a warm cache, after `VACUUM ANALYZE`, on 4 vCPU: 101 tenants and 2,000,000
journals with their postings (one tenant of 1,000,000 journals spread over three years, a hundred
of 10,000), 20 rule versions each. `EXPLAIN (ANALYZE)` execution times:

| Query | Shape | Result |
| --- | --- | --- |
| Counter, operator file as written (`count(*)`, `max()`, counter) | 1,000,000-journal tenant | 66 ms, parallel index-only scan: grows with the tenant's journals |
| Counter, the sweep's form (highest number, counter row) | 1,000,000-journal tenant | 0.06 ms, backward index probe |
| Gaps, whole sequence | 1,000,000-journal tenant | 510-630 ms, index-only scan of every number |
| Gaps, newest 10,000 numbers | 1,000,000-journal tenant | 5 ms |
| Gaps, newest 10,000 numbers | 10,000-journal tenant | 5.9 ms |
| Rule window, operator file as written, 31 days | 1,000,000-journal tenant | 228 ms, **parallel sequential scan of all of `posting_request`**: no index leads with the date |
| Rule window, the sweep's form, 31 days | 1,000,000-journal tenant (28,000 postings) | 37 ms |
| Rule window, the sweep's form, 31 days | 10,000-journal tenant (284 postings) | 1.0 ms |

An unvacuumed table was slower still (the visibility map is empty, so the index-only scans fetch
heap pages: the whole-sequence gap proof took 1.05 s and the counter proof 285 ms), which is a
reason to read the ratios, not the milliseconds. The conclusion: **the operator queries as written
are not all cheap enough for a nightly sweep over a thousand tenants** (the counter's `count(*)`
and the rule-window's `posting_request` scan both grow with a tenant's whole history, and the
latter reads every tenant's table), so the sweep bounds them: the counter proof drops the
whole-sequence count (the gap proof covers the newest numbers), the gaps proof reads a window of
`numbering-window-entries` numbers, and the rule-window proof is driven by the journal's date
index. A typical tenant costs about 7 ms for the three together; the heaviest measured tenant about
45 ms. A run over the default 1,000 tenants adds under ten seconds, inside the existing
transactions' budget. No migration was needed: adding an index on `posting_request` for the
operator form is a possible later change if someone wants the whole-history query scheduled. The
numbers are of one machine; re-measure on a production-sized copy before raising the defaults.

## What the projection-freshness aggregate costs (#451)

Measured as above (PostgreSQL 18.4, `VACUUM ANALYZE`d, warm), on 100,001 tenants each with a
business date, ten journals of two lines and up to ten projection rows (5% of the tenants behind,
1% of them a cold single-account repair): the aggregate took **about 2.0 s** (1.9 to 2.1 s over
four runs; **19 microseconds a tenant**), every probe an index-only scan (`Heap Fetches: 0`), so a
million tenants would take about 20 s. Without the cold-repair check the same statement took
0.44 to 0.57 s (the first design's figure): the check is the other three quarters of the cost, one
bounded probe of a tenant's lines on its watermark date, and it is kept because without it a
repaired account hides a missing tenant build. The cost is linear in tenants and independent of
ledger size, once a day. It is therefore one statement over every
tenant, not a rotation window: the gauge is the real count, not a window's. The assumption that an
aggregate gauge is enough for operators holds if the on-call can run
[`sql/projection-freshness.sql`](sql/projection-freshness.sql) for the names; the file is the same
predicate, tested against the sweep's statement (`ProjectionFreshnessIntegrationTests`).

## What the balance watch costs (#449)

One windowed statement joins the tagged accounts to the tenant's approved threshold and business
date (`gl_account` is a small configuration table, and a tenant holds a handful of tagged
accounts), then each account is one as-of balance read: the existing checkpoint plus a bounded
journal delta, whose cost is that of the balance route, not of a ledger. The join itself was not
measured separately on a production-sized copy; the window bounds a run at
`max-watched-accounts-per-run` such reads, and a failed read is counted, never fatal.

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
- **A number missing older than the newest `numbering-window-entries`**, and the whole-sequence
  identity `count(journals) = max(entry_number)`. A rotation that reaches a tenant daily sees a gap
  formed since its last visit as long as the tenant posts fewer numbers than the window in a day
  (100,000 by default); the operator proof reads the whole sequence.
- **A posting whose journal was posted before the window**, as for the journal proof.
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
