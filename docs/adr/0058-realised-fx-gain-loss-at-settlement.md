# ADR 0058: Realised FX Gain Or Loss At Settlement

## Status

**Accepted** with every option marked recommended (2026-12-17, #489, the follow-up ADR 0055
decision 9 deferred; under epic #55). The migration is `V57` (the first draft said `V56`, which
the balance-watch migration took). The engine, the chart, the rule and manual-journal flags and
the operator proof query `docs/operations/sql/journal-realised-fx.sql` are built, and the sweep
step for the proof (owner question 7, option A) followed in the sweep follow-up. Still open, by
this record's own staging: the decision 10 measurement against #119 and the plan test, which gate
raising the posting rate for tenants with foreign accounts.

Amended: `GET /manual-journals/{id}/preview` (`ManualJournalPreviewService`) shows a draft's carried
value and realised line before it is approved, through the same `SettlementCarrying`, read as the
books stand and without a lock.

Date: 2026-12-16

Builds on:

- [ADR 0055](0055-period-end-fx-revaluation.md), decision 9 (this record), decision 1 (the
  roll-forward whose `Φ` this record leaves alone) and owner question 5 (one net `FX_REVALUATION`
  account);
- [ADR 0050](0050-per-account-currency-and-declared-exchange-rates.md), a leg in its account's
  currency, the declared rate and functional amount (decisions 3 and 4), the header currency of a
  mixed journal (decision 7), the reversal mirroring the conversion (decision 9);
- [ADR 0053](0053-balances-in-each-accounts-own-currency.md), the own-currency balance `F` and the
  functional balance `Φ` kept side by side, per account and branch;
- [ADR 0054](0054-reference-exchange-rates-and-tolerance.md), the check of a declared rate against
  the approved reference, which keeps judging the **market** rate;
- [ADR 0057](0057-posting-rules-that-exchange-between-currencies.md), the derived rounding leg,
  the precedent for a line the engine writes and the caller never does;
- [ADR 0023](0023-posting-idempotency-and-account-locking.md),
  [ADR 0025](0025-serializable-posting-and-the-covering-period-lock.md) and
  [ADR 0052](0052-journal-line-count-constraint-replaces-append-guard.md), the lock protocol, the
  retry boundary and the cross-tenant serialization evidence this record must not worsen.

## Context

A foreign monetary account holds `F` (own currency) and `Φ` (the functional value of its lines).
Its **carrying rate** is `c = Φ / F`. When a settlement reduces the balance by `a` units of the
foreign currency at a market rate `m`, three amounts exist: what was received or paid
`M = round(a × m)`, the value being removed from the books `C`, and their difference, the gain or
loss.

Today a settlement posts the receivable at `M` (the declared rate is the market rate, ADR 0050), so
`Φ` falls by `M` rather than by `C`. The difference stays in `Φ` and the next period-end run books
it, labelled `FX_REVALUATION` with every other movement of that period (ADR 0055 decision 9, whose
recommendation was to ship revaluation and open this issue). Nothing is lost. What is missing is
the split: no figure says "this settlement realised KES 400", and the income statement cannot tell a
realised result from a paper one.

A worked case, used throughout. A USD receivable of 1,000 is booked at 129.50, so `F = 1,000` and
`Φ = 129,500`. At a period end the approved `CLOSING` rate is 131.00 and the run books +1,500, so
`Φ = 131,000` and `c = 131.00`. In the next period 400 are collected at a market rate of 132.00:

| | Today | With this record |
| --- | --- | --- |
| Cash debited | 52,800 | 52,800 |
| Receivable credited | 52,800 | 52,400 (`C = round(400 × 131.00)`) |
| Realised gain credited | none | 400 (`M - C`) |
| `F` after / `Φ` after | 600 / 78,200 | 600 / 78,600 |
| At closing 132.50, target `round(600 × 132.50)` | 79,500 | 79,500 |
| Next run's adjustment (all `FX_REVALUATION`) | +1,300 | +900 |

The total is +1,300 either way. With the split the gain on the 400 settled is 400, realised the day
it happened, and the run books only the 900 that remains on the 600 still held.

## Decision

### 1. The basis of "realised" is the carrying rate, so it does not recycle

Realised gain or loss is `M - C` for an asset line (and `C - M` for a liability line): the market
value against the value the books carry **after prior revaluations**, because `Φ` already contains
them (ADR 0055 decision 1 is a roll-forward, not a reverse-and-rebook). It is the movement since
the last revaluation, or since booking where there has been none.

**This is not the historical-rate result some regimes report.** A gain accrued in an earlier period
and booked then as `FX_REVALUATION` stays there; settlement does not move it to the realised
account. IAS 21's total in profit or loss is the same either way (the table above totals +1,300
in both), only the split differs. Recycling would need either lot tracking or the reverse-and-rebook
method ADR 0055 rejected, and neither exists. Owner question 1 puts the choice.

### 2. Which lines are restated: a settlement that reduces a foreign monetary balance

A line is restated at carrying when its caller marks it **`settles_at_carrying`** (a manual
journal's line, decision 5) or its rule leg is marked (decision 6), and, at posting, all of these
hold:

- the account is foreign, `ACTIVE` or `INACTIVE`, and `is_monetary` (ADR 0055 decision 2);
- the line moves the account's signed own-currency balance toward zero within the journal's branch
  scope: a credit against a debit balance, or a debit against a credit balance;
- `a` does not exceed the absolute own-currency balance (`|F|`) at that scope.

A flagged line that fails a condition is refused, 422 `accounting.settlement_not_reducing`, naming
no amount. A settlement that over-settles (a customer overpays) is two lines: the settled part
flagged, the excess an ordinary line at its declared rate, which opens the opposite position at
market. Owner question 5.

At most **one** flagged line per account and branch scope per journal (422
`accounting.settlement_lines_not_combined`; the caller sums them): after one proportional
reduction `Φ / F` shifts by the rounding, so a second line in the same journal would read a
carrying rate the first changed.

A line that is not flagged is exactly what it is today. A product that never flags sees no change,
and nothing is restated implicitly: posting to a foreign account at a different rate is not a
settlement unless the caller says so.

### 3. The carrying value, and the clearing of a residue

For a flagged line, `F` and `Φ` are the signed balances of the line's `(account, branch scope)`
**as of the journal's posting date**, in the engine's transaction, before the journal's own lines:

```
C = |Φ|                                                when a = |F|  (the position closes)
C = round(a × |Φ| / |F|, functional minor unit, HALF_EVEN)   otherwise
realised = M - C      (a credit line, an asset)        positive is a gain
realised = C - M      (a debit line, a liability)
```

`F` and `Φ` are signed in the ledger's convention (debit positive, ADR 0053), so a liability's are
negative. **`C` is always unsigned**: it is a line's `functional_amount`, which `V7`'s
`chk_journal_line_functional_amount` requires to be positive, and the line's direction carries the
sign. When the position closes, `C` is the whole `|Φ|`, so no residue is stranded by rounding.

Worked liability. A USD payable of 100 booked at 130.00 has `F = -100` and `Φ = -13,000`. Paying
all 100 at a market rate of 132.00 gives `M = 13,200` and `C = |Φ| = 13,000`. The journal debits
the payable by 13,000 (a debit line reduces a credit balance), credits cash by 13,200 and debits
the realised account by `C - M`'s magnitude, 200 (a loss): debits 13,200 equal credits 13,200. A
signed `Φ` in the formula would give a negative `C` and a realised figure of 26,200, which is why
the formula takes `|Φ|`.

**A carrying value that rounds to zero is refused.** A partial settlement of a position whose `Φ` is
tiny against `F` (`F = 100`, `Φ = 0.01`, `a = 1` in a two-decimal currency gives `C = 0.00`), and a
full settlement of a position with `F != 0` and `Φ = 0`, cannot be a restated line, because a line
may not carry a zero functional amount and the schema keeps it so. The flagged line is refused,
422 `accounting.settlement_carrying_value_zero`, naming no amount; the caller posts it as an
ordinary line at its declared rate, and the next run clears the position's residue (ADR 0055
decision 8). Admitting a zero would need `chk_journal_line_functional_amount` relaxed for a
restated line and every reader of `functional_amount > 0` (`V46`, the proofs, a reversal's mirror)
re-checked, in the one migration, for a case that arises only from an already-degenerate position.
Owner question 9.

`Φ` and `F` are read with the same checkpoint-plus-delta composition every balance uses (ADR 0053
decision 4), as a **series-keyed** read of one account and one branch scope: the projection's checkpoint row
for the series (`DailyBalanceStore.latestRowAsOf(BalanceKey, checkpointDate)`) plus the journal's
delta for that series (`signedBalanceBefore(BalanceKey, ...)`, which carries both currencies). In a
`BalanceKey` a null branch is **head office, not a wildcard**. This is deliberately not
`DailyBalanceReader.balancesAsOf(organisationId, accountId, branchId, ...)`: there a null `branchId`
applies no branch predicate (`DailyBalanceStore.seriesOf` and `signedMovement` omit it), so for a
branchless settlement it would answer **every** branch together, and both the carrying value and the
over-settlement limit would be tenant-wide. Nor is it `LedgerBalanceSnapshot.balancesAsOf`, which
answers every account of a tenant, and whose head-office series `FxRevaluationPlanner` derives as
the tenant total less every branch because it has the whole chart to read anyway; that costs a read
per branch and is the wrong shape for one line. The engine pull request adds a per-series reader
over these two series-keyed ports (or extends `AccountBalanceQuery` to take a `BalanceKey`), with a
test that a head-office settlement ignores a branch's balance and the reverse. The branchless
series (`branch_key` all zero, `V40`) is the one `branch_id IS NULL` selects.

Why the posting date and not "now": it matches the planner's as-of semantics, so a settlement
backdated into an open period before a revaluation run reads the carrying value as it stood that
day. The run's adjustment dated later is then stale by exactly the new difference, and
`fx_revaluation_current` blocks the close until a repeat run books it (decision 8). The ledger's
final `Φ` is what the next run drives to `round(F × r)` whatever order settlements arrived in, so
an order effect can move a figure between realised and unrealised but never change the total.

An `F` of zero with a non-zero `Φ` gives no carrying rate and refuses the flagged line: there is
nothing to settle (the next run clears such a residue, ADR 0055 decision 8).

### 4. Where the read happens, and under which lock

**Inside the posting transaction, after the `gl_account` rows are locked and before the journal
number is allocated.** `PostingEngine`'s documented order is unchanged: tenant-currency advisory
lock (shared), `organisation` (`FOR SHARE`), the caller's `branch` (`FOR SHARE`), the
`business_date` row or the `iam` grant rows, the covering `accounting_fiscal_period` (`FOR SHARE`),
every `gl_account` row the legs name (`FOR SHARE`, ascending id), then the `reference_sequence` row.
This record adds **no lock and no step** to it: the carrying read is a plain `SELECT` between the
last two. The one addition to an existing step is that the `FX_REALISED` account (decision 7), which
no leg names, joins the set of `gl_account` rows locked in ascending id order, resolved by an
unlocked designation read and re-validated under the lock as every locked account is. A new flow
still has to be checked against the documented order (ADR 0023); this one only appends a read.

**What makes the read correct is not a lock, and the record says so.** The account locks are
`FOR SHARE`: they stop the account being changed or deactivated, not another posting reading and
writing the same series. Two concurrent settlements of one account and branch scope read the same
`(F, Φ)`. Under `SERIALIZABLE` each read takes `SIREAD` locks on the ranges it scanned, each
insert lands in the other's range, and PostgreSQL aborts one of them with `40001`; the retry
re-reads and sees the winner. A stronger row lock would not help: a locking wait does not refresh
the transaction's snapshot, so the waiter would still compute from stale figures and be aborted at
commit. Correctness therefore rests on SSI and the retry boundary (ADR 0025), the same contract as
today's posting, including the retry contract for `accounting.posting_retries_exhausted`.
**Not verified here**: that the checkpoint-plus-delta read pattern surfaces every such conflict. A
two-connection test is a required deliverable of the engine pull request, with the interleaving
that would produce a wrong `C` if a conflict were missed (two settlements of one account, committed
in both orders).

Postings in one tenant already serialise on the `reference_sequence` row (gapless numbers), so for
the same tenant the new read adds little conflict. The concern is **cross-tenant**, where ADR 0052
found that relation-level `SIREAD` locks (a sequential scan of a small table; a read promoted past
`max_pred_locks_per_relation`) make unrelated tenants abort each other. The new read adds `SIREAD`
locks on `gl_account_daily_balance` and on `journal_line`'s account and date index. The delta is
bounded by the projection's trailing window and the backlog since the last advance build
(`daily-balance-trailing-days`), but a tenant whose projection has fallen behind reads a long delta,
which is the promotion scenario ADR 0052 decision 4 recorded as latent for `sumLines`. Decision 10
makes the measurement a gate.

### 5. How a line declares market and carrying rates

**`exchange_rate` stays the market rate the caller declared, and ADR 0054's check keeps judging it
unchanged.** What the line stores as `functional_amount` is the **carried** value `C`, which is
exactly what `Φ` moves by, so the daily-balance projection, the planner, `V46`'s balance check, the
proofs and every report that sums `functional_amount` need no change. The market value is kept
beside it:

- `journal_line.market_functional_amount NUMERIC(23, 6) NULL`: `M`, set only on a restated line.
  `realised = ±(market_functional_amount - functional_amount)`, so no second realised column
  exists to disagree with it;
- a declarative CHECK `chk_journal_line_market_amount`: it is null, or the line is foreign, its
  `amount` is positive, `market_functional_amount > 0`, and `abs(market_functional_amount -
  amount × exchange_rate) <= 0.5 × entry_line_count` (a loose bound, half a unit per line of the
  journal because a residual leg is the rest of the fact's total and carries every other share's
  rounding: exactness at the currency's minor unit is the engine's, because the digits live in a
  lookup, not in the row).

That answers the issue's concern that this "changes what `exchange_rate` on such a line means": it
does not. `chk_journal_line_same_currency_identity` is already relaxed for foreign lines (ADR 0050
decision 4, `V40`'s note), so a foreign line whose `functional_amount` differs from
`round(amount × exchange_rate)` is admitted by the schema; what changes is that the engine admits
that difference **only** where `market_functional_amount` explains it. The rejected alternative,
declaring `exchange_rate = Φ/F`, cannot reproduce `C` in ten fractional digits (`Φ/F` does not
terminate in general), would put a derived number where a declared one is checked, and would make
the reference check judge a rate nobody declared.

What the caller supplies for a flagged line is what it supplies today: the market rate and, for a
manual line, the functional amount at market `M` (recomputed and checked as now). **The draft
balances at market**, so every draft, submission and preview check passes unchanged; at posting the
engine replaces the flagged line's `functional_amount` with `C`, appends the realised line
(decision 7), and the journal still balances because `M - C` is exactly what the new line carries.

Order inside the engine: convert and settle every leg (ADR 0050) → the FX-rounding bound (ADR 0050
decision 6, judged on market-rate legs, so it never sees the realised line) → the ADR 0054
reference check on each declared rate → **restate flagged legs** (decision 3) → append the
derived realised lines → number the lines and set the header's `line_count` and each line's
`entry_line_count` (`V50`) from the final list. The fingerprint (ADR 0023) hashes the caller's
asserted inputs, never the resolved legs, so that a retry stays valid after a rule changes or
retires. Therefore **a rule leg's `settles_at_carrying` stays out of the fingerprint**: it is rule
configuration, resolved after the claim, like the rest of the rule. Only a flag the caller itself
supplies joins the digest, which is the flag on an explicit-leg request such as a manual journal's
line (a retry with a changed flag is then a different request, as a changed rate is). Either way a
replay returns the stored journal: the carrying value is a function of the ledger and is never
re-derived on replay.

The realised line makes a journal mixed. A USD-only settlement (USD cash against a USD receivable)
gains a functional-currency line and becomes, by ADR 0050 decision 7, a journal under the
functional header currency. The rule selector read the header currency before the line existed, and
a derived line is appended after it, so rule selection is unaffected. **Not verified**: the header
totals and the verification read for a journal whose request was single-foreign-currency and whose
stored form is mixed; the engine pull request owns that test.

### 6. A rule leg: `settles_at_carrying`

`posting_rule_leg.settles_at_carrying BOOLEAN NOT NULL` (backfilled `FALSE`), with a CHECK that a
rounding leg (ADR 0057) is never one. It is configuration of the rule version and is read when the
legs are resolved, so it is not part of the request fingerprint (decision 5). The rule's allocation is unchanged and converts the leg at
the fact's market rate; the engine restates it. The rule service refuses a flagged leg whose
account is not a foreign monetary account (`accounting.posting_rule_legs_invalid`, at submission
and approval, as ADR 0057 refuses a rounding leg without the `FX_ROUNDING` account), and requires
the tenant to hold a live `FX_REALISED` account (decision 7). It also refuses two flagged legs
on one account that draw on one fact (the same code); legs of different facts may sit in different
branches (ADR 0061 R8), and the engine refuses two lines for one account and branch at posting.
The preview shows the leg at market
and says it is restated at posting; it cannot show `C`, which depends on the ledger at posting
time. The request DTO's leg gains `"settles_at_carrying": true`.

### 7. One designated account, derived lines only

`gl_account.designation` gains `FX_REALISED`, an `INCOME` or `EXPENSE` account, postable, not a
control account, **not** `manual_posting_allowed`, functional currency (the chart service's check),
one live holder per tenant (`uq_gl_account_designation`). It is one **net** account: a gain credits
it, a loss debits it, and `M = C` writes no line (as a zero rounding leg writes none). Owner
question 2 puts the choice against sharing `FX_REVALUATION` or splitting gain and loss.

Only the engine's derived realised line, the `REVERSAL` of one, and (once #370 lands) a `CLOSING`
journal may post to it. `GlAccountPostingPolicy.requireAdmitsEntryType` gains the case; a manual
line or a rule leg that names the account is refused (422
`accounting.fx_realised_account_restricted`) at draft, submission, approval and at rule create,
amend, submit and approve, as ADR 0055 does for `FX_REVALUATION`. It is never deactivated while it
holds a line (409 `accounting.fx_realised_account_in_use`), as `FX_REVALUATION` is not. A flagged
line in a tenant with no live `FX_REALISED` account is refused (422
`accounting.fx_realised_account_missing`) at submission and at posting; an unflagged posting is
untouched.

### 8. The next revaluation books only the unrealised remainder

No formula changes. `FxRevaluationPlanner` computes `target = round(F × r)` and
`adjustment = target - Φ` per monetary foreign account and branch from the balances **after** the
settlement: `Φ` fell by `C`, `F` by `a`, so the adjustment is on the units still held, and the
realised line sits on a functional income account, which `is_monetary` excludes, so the planner
never reads it. The close guard `fx_revaluation_current` recomputes the same plan under the
period's exclusive lock and needs no change: a settlement backdated after a run changes `F` and
`Φ`, the recomputed adjustment is non-zero, and the close waits for a repeat run (the existing
staleness rule, ADR 0055 decision 7). The double-count the issue worries about cannot arise,
because realised is measured against `Φ` and the run against `Φ`: the two cannot both claim the
same movement.

What does change is the **test matrix** (the worked case above, a liability, a partial and a full
settlement, a settlement dated before and after a run, a backdated settlement then a repeat run,
and a position closed to zero with a residue) and the documentation, which stops describing the
whole difference as unrealised: the readiness report's and ADR 0055's decision 9 text are amended
when this record is Accepted.

### 9. Reversal, audit and evidence

**Reversal** mirrors the journal as ADR 0050 decision 9 says: the mirrored receivable line carries
`C` and the mirrored realised line reverses `M - C`, so `Φ` and the realised account return
exactly, whatever the ledger holds now. The mirror carries no `market_functional_amount` (it is not
a new settlement and must not be counted as one). The engine's admission for a reversal needs one
case: a mirrored line on the `FX_REALISED` account passes `requireAdmitsEntryType` because its
journal is a `REVERSAL` of a journal that holds one. The reference check and the FX-rounding bound
stay exempt for a reversal, as now.

**Audit** is unchanged in shape: the posting's audit row names identifiers and counts, never an
amount (ADR 0007's amendment, `AccountingAuditCommands`); no new metadata key is needed, and a
count of restated lines would be one more count the allow-list's rule admits if the owner wants it.
The amounts live on the journal's own lines (`market_functional_amount`, the realised line), the
aggregate that owns them.

**Telemetry**: no new meter. The existing posting meters carry the cost; decision 10 reads them.

**Evidence**: there is no new table. The realised figure of a settlement is
`market_functional_amount - functional_amount`, and each journal's realised lines must sum to it: a
read-only proof query (`docs/operations/sql/journal-realised-fx.sql`, tested with an injected
violation as the three journal proofs are) is part of the engine pull request, and wiring it into
`accounting-proof-sweep` is a follow-up in the same family as #450 (owner question 7).

### 10. The cost, and how it is measured

The read adds a bounded as-of query to the posting path of every flagged line, and `SIREAD` locks
that can touch other tenants. The issue's acceptance criterion says the cost is measured against
the #119 harness and recorded here before this record is Accepted. The harness
(`./gradlew postingBenchmark`, `posting-benchmark.md`) has a recorded baseline for a 4-vCPU sandbox
(readiness report, "Known limits": comparable only with the same command on the same machine;
#119's CI publication is still open), so the plan is a **variant**, run against that baseline on
one machine in both orders:

- a `carrying-settlement` variant: a foreign receivable with a history of 1,000 and of 100,000
  lines, posting flagged settlements; single worker, then 8 workers over 8 tenants and over one
  tenant, at 2 and 10 legs, with the projection current and with it lagging by the trailing window;
- the `ssiDiagnostic` task over a flagged posting: **any new relation-level `SIREAD` lock on a
  table another tenant writes** is a failure;
- `EXPLAIN` of the as-of read, pinned in `AccountingQueryPlanTests` (an index-bounded read of the
  one account and branch, not a scan of the tenant's lines: the `sumLines` latent fault of ADR 0052
  decision 4 is exactly what this read must not repeat);
- the exhausted-retries rate per thousand against the baseline's recorded 122 (counter
  seq-scanned) and 0 (counter padded) at 10 legs, 8 workers, 8 tenants, and the single-worker
  latency delta per flagged line.

The proposed acceptance rule, for the owner to set (question 4): no new relation-level lock, no
exhausted-retry rate above the unflagged baseline in the same cell, and the single-worker delta
recorded. **No figure is claimed here**: nothing has been measured for this design.

### 11. One migration

`V57` (`V56` landed first; numbers are assigned at merge; #370's design assumes the
next free number too). It adds `FX_REALISED` to `chk_gl_account_designation` with its shape CHECK;
`journal_line.market_functional_amount` and `chk_journal_line_market_amount`;
`manual_journal_line.settles_at_carrying BOOLEAN NOT NULL` (backfilled `FALSE`);
`posting_rule_leg.settles_at_carrying BOOLEAN NOT NULL` (backfilled `FALSE`) and its
not-a-rounding-leg CHECK. **No new permission** (a settlement is posted under the permissions that
post it today, and the account is an ordinary chart account), so no V23 step and no catalogue
change; **no new table**, so `ApplicationRolePrivilegesTests` is unaffected, and the application
role's `INSERT` on `journal_line` already covers the new column. It asserts its pre- and
post-conditions in-file, and is not idempotent, as `V48`, `V50` and `V54` are.

`ADD COLUMN ... NULL` with no default is a metadata-only change on `journal_line`, and the CHECK is
added `NOT VALID` then validated (`V54`'s form, which still holds the lock to commit inside Flyway's
transaction), so the lock should be short, but it is **not measured here**; a ledger large enough
to matter needs `V50`'s caution about `ACCESS EXCLUSIVE` under a 5 s `lock_timeout`.

## Owner questions

1. **The basis of "realised".**
   - **A. The carrying rate: realised is `M - C`, no recycling (recommended).** Decision 1. It is
     what the issue's `Φ/F` asks for, needs no lot tracking, and the total is IAS 21's.
   - B. The historical rate, recycling the accrued unrealised amount on settlement. Needs lots or
     reverse-and-rebook; a larger design and a second migration.
2. **The designation.**
   - **A. One net `FX_REALISED` account (recommended).** The split the issue asks for is by account,
     and the income statement shows two net FX lines.
   - B. Share the net `FX_REVALUATION` account. No new designation, and the split is lost, which
     is the issue's problem.
   - C. A gain account and a loss account. Two designations, and nothing in the derived line needs
     the distinction; ADR 0055 chose net for the same reason.
3. **Who writes the realised line.**
   - **A. The engine derives it at posting (recommended).** The carrying value depends on the ledger
     at posting, which a maker's draft cannot know; the draft balances at market and posting
     restates it.
   - B. The caller declares it. Stale the moment another posting lands; refusals at approval.
4. **The acceptance rule for the cost (decision 10).**
   - **A. The proposed rule: no new relation lock, no exhaustion above the unflagged baseline,
     delta recorded (recommended).**
   - B. A numeric budget in milliseconds or postings per second, set by the owner after seeing a
     measurement on production-like hardware.
   - C. Accept the cost without a gate. Not recommended: ADR 0052 is the evidence for why.
5. **Over-settlement.**
   - **A. Refuse a flagged line larger than the balance; the caller splits it (recommended).**
   - B. Split automatically into a settled part and an opening part. Hides a decision (the rate of
     the excess) the caller should make.
6. **What a restatement does to settlements already posted.**
   - **A. Nothing: they stay in the next run's `FX_REVALUATION` (recommended).** No backfill, no
     rewrite of a ledger the proofs hold immutable.
   - B. A one-off reclassification journal per closed period. An accounting decision per tenant.
7. **A scheduled proof for the realised lines.**
   - **A. The proof query ships with the engine; the sweep step follows (recommended).**
   - B. The sweep step in the same change. Larger, and `accounting-proof-sweep` is a hosted job
     with its own window and counts.
8. **First delivery.**
   - **A. Rules and manual journals together (recommended).** Both reach the one engine path; manual
     adds a column and a DTO field.
   - B. Rules only first. Smaller, but a manual correction of a foreign receivable then cannot
     realise.

9. **A carrying value that rounds to zero.**
   - **A. Refuse the flagged line with a named error; the caller posts it ordinarily
     (recommended).** Decision 3. No schema change for a degenerate position.
   - B. Admit a zero functional amount on a restated line. Relaxes
     `chk_journal_line_functional_amount` in the one migration and needs `V46`, the proofs and the
     reversal mirror re-checked.

## Assumptions

- A tenant that posts no foreign currency, or posts and never flags a line, sees no change: no
  restatement, no new read, no new account required.
- Product slices (member, savings, loans) flag their settlement legs; the platform does not guess
  which postings are settlements.
- The per-account reader's as-of read is index-bounded for one account and one branch scope; this is
  what the plan test pins and it has **not** been run for this record.
- `Φ` and `F` as read include every line dated up to the posting date, including revaluation lines
  (ADR 0055), because they are ordinary journal lines.
- Rounding is `HALF_EVEN` at the functional minor unit, as everywhere (ADR 0019).
- A branch that is not postable cannot settle (the engine's ordinary rule), and a closed branch's
  residue is cleared by the next run, as ADR 0055 provides.

## What could not be verified

This record was written from the code and documents, with no database run:

- that SSI surfaces every conflict between concurrent settlements for the checkpoint-plus-delta read
  (decision 4);
- the cost of the read and any cross-tenant `SIREAD` effect (decision 10): no number is claimed;
- the header and verification-read behaviour of a journal whose request is single-currency and
  whose stored form is mixed (decision 5);
- that `ManualJournalService`'s approval maps its draft lines to the engine's legs one for one, so
  a derived trailing line breaks nothing that reads the posted journal back by line number;
- the lock time of the migration on a large ledger (decision 11).

## The pull requests

1. **This record and the ERD.** No code.
2. **The migration (`V57`) and the chart.** Decision 7's designation on the chart service and API,
   the restriction (`requireAdmitsEntryType`, the rule refusal), the new columns on the manual line
   and the rule leg with their DTO fields and refusals; the fixtures that insert these rows.
3. **The engine.** Decisions 2-5, 8 and 9: the carrying read, the restatement and the derived line,
   the reversal case, the fingerprint, the two-connection test, the worked-case and
   `FxRevaluationPlanner` tests, the proof query, `FinancialTransactionAtomicityFixture` probes
   (the realised line is a durable effect of the same transaction), `assertDuplicateAppliesOnce`.
4. **The measurement and Accepted.** Decision 10's variant, plan test and diagnostic run, the
   recorded figures in this record, the amended ADR 0055 decision 9 and readiness-report text.

## Consequences

- The income statement shows realised and unrealised FX as two net lines.
- `functional_amount` keeps meaning "the amount that moved `Φ`", so no balance reader changes.
- A restated journal has one more line than the caller wrote, and is mixed-currency by construction.
- Posting a flagged settlement costs one bounded read and carries the cross-tenant risk ADR 0052
  documents; it is paid only by flagged lines.
- The realised figure is relative to the carrying rate, not the booking rate: a reader expecting the
  historical-rate figure must be told (owner question 1).
