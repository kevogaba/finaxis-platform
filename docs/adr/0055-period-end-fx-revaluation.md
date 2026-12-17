# ADR 0055: Period-End Revaluation Of Foreign Monetary Balances

## Status

**Accepted in part** (2026-12-15, #445, step 3 of 5 of #122's follow-ups, under epic #55). The
migration is `V54` and is delivered with the pieces that make it live: decisions 2 and 4's chart
half (the flag and the designation on the chart service and API, the posting-rule refusal), 3 (the
relaxed CHECK and the engine's zero-amount path for a `REVALUATION` journal and its reversal), 5's
tables and 10. The run computation, the run service, the close readiness check and the REST routes
(decisions 1, 5's services, 6-8) are delivered by the third pull request with no migration;
decision 9 (realised gain or loss at settlement) remains design only. "Owner questions" lists what
the code cannot settle, each with a recommendation. One part of the issue, realised gain or loss at
settlement, is **not** designed to completion here, and decision 9 says why.

Amendments made by the migration (the record above them is unchanged):

- **`V54`, not `V53`:** `V53` is #444's.
- **`fx_revaluation.run` is `MEDIUM`, not `HIGH`.** `HighRiskOperationAuditCoverageTests` fails the
  build for a `HIGH` permission with no audit call site, and the call site is the run service. The
  run service now has its call site (`fx_revaluation.run`), so it can become `HIGH` by a forward
  migration if the owner wants the stronger class (left `MEDIUM` in the third pull request, an owner
  question): nothing reads the risk level to authorise.
- **A daily-balance row may carry a zero own-currency movement for a foreign account.** Decision 3
  names `chk_journal_line_amount`, but `V51`'s
  `chk_gl_account_daily_balance_account_currency_movement` (`debit_account_currency > 0 OR
  credit_account_currency > 0`) would refuse the projection of a
  day that holds only a revaluation line. `V54` relaxes it to
  `... OR account_currency_code <> currency_code`; a functional account still cannot, and
  `chk_gl_account_daily_balance_same_currency_identity` still equates its two sets of figures.
- **The source-module CHECKs are patterns, not lists,** so nothing widened there: a revaluation is
  `source_module = 'accounting'`, the namespace accounting reserves.
- **`NOT VALID` then `VALIDATE` does not shorten the lock inside one Flyway transaction:** the
  `ACCESS EXCLUSIVE` the `DROP`/`ADD` takes is held to commit. It stays because it is the form a
  non-transactional migration would need, and the tables are small (V40/V48/V50's precedent).

Amendments made by the run (third pull request):

- **The prior-period waiver is a flag on `PostingPeriodResolver.lockAndValidate`,** set by the engine
  for the `REVALUATION` entry type alone. A backdated posting still locks the period `FOR SHARE` and
  needs it `OPEN`; only the break-glass gate and its audit row are skipped. A `REVALUATION` journal
  may also name a branch other than the session's, because one run posts a journal per branch scope.
- **Positions are read through `LedgerBalanceSnapshot`,** one read per branch and the head-office
  series as the tenant total less the branches, so the checkpoint-plus-delta rule keeps its one
  implementation. The rate is read through `ExchangeRateStore.approvedOn` (exact date, `CLOSING`,
  `APPROVED`, no lock); the close readiness check and the run share `FxRevaluationPlanner`.
- **The run row is inserted first,** so its generated id can be the source of its journals, and the
  counts it records come from the plan. A repeat over an unchanged ledger writes an evidence row with
  zero adjustments and no journal.
- **A branch that is not postable** (suspended or closed) holding a foreign position is still
  revalued: the engine takes the branch's shared lock as for any posting but a `REVALUATION` journal
  alone is admitted whatever the branch state (review of #486; the first draft refused the run and
  blocked the close with no way out). Every other entry type still needs an `ACTIVE` branch.
- **A deactivated account is still revalued.** The run and the close check read `ACTIVE` and
  `INACTIVE` monetary foreign accounts, and a `REVALUATION` journal may name an `INACTIVE` account
  (`requireReversible`'s rule: it restates a balance the account already holds). Deactivation checks
  the balance as of every line, not per unclosed period end, so an account settled and deactivated
  after a period ended but before it closed would otherwise drop out of the run and the check and
  leave that period unrevalued. Refusing the deactivation instead would need a per-period-end
  position read on a path that holds the account lock; admitting the account costs one filter and
  one eligibility rule, and a later run still clears its residue (target zero) so nothing is stranded.
- **A revaluation line on a control account carries no sub-ledger reference.** The line has a zero
  own-currency amount, so it moves no sub-ledger position, and the reconciliation reads a control
  account in its own currency (ADR 0056 decision 3); the reference requirement is waived for a leg
  with a zero foreign amount in a `REVALUATION` journal and stays for every other control-account
  line.
- **A period whose last day is after the business date cannot be revalued** (409
  `accounting.fx_revaluation_period_not_ended`), so an early close with foreign positions is blocked.

Date: 2026-12-15

Builds on:

- [ADR 0050](0050-per-account-currency-and-declared-exchange-rates.md), one currency per account,
  and decision 10, which deferred revaluation, foreign income and expense accounts, and deactivating
  an account with a functional residue;
- [ADR 0053](0053-balances-in-each-accounts-own-currency.md), the own-currency balance this record
  reads (`account_currency_*`);
- [ADR 0054](0054-reference-exchange-rates-and-tolerance.md), the approved `CLOSING` rate;
- [ADR 0049](0049-year-end-close-and-retained-earnings.md), the designation column and the
  closing-journal entry path;
- [ADR 0022](0022-accounting-date-and-fiscal-period-concurrency.md) and [ADR
  0048](0048-period-close-request-and-approval.md), the period lock and the close readiness.

## Context

A foreign-currency account holds two balances since #443: `F`, in its own currency, and `Φ`, the
functional value of every line at the rate it was declared at. After a rate moves, `Φ` is stale: a
USD 1,000 receivable booked at 129.5 reads KES 129,500 when it is worth KES 131,000. Nothing
corrects it, so the balance sheet misstates every foreign monetary position, and three rules that
ADR 0050 put in place to hide the problem stay:

- an income or expense account must be functional, because its two balances can diverge and "no
  closing line can clear that" (decision 10);
- a foreign account with a functional residue cannot be deactivated;
- there is no FX gain or loss anywhere in the chart.

IAS 21 treats monetary items (cash, receivables, payables, deposits, loans) as retranslated at the
closing rate each period, with the difference in profit or loss, and non-monetary items (equity,
fixed assets) as left at their historical rate. This record is the first, applied to the ledger.

A schema fact constrains the whole design. A revaluation changes `Φ` and leaves `F` alone, so its
line on a foreign account has a **foreign amount of zero** and a positive functional amount. `V7`'s
`chk_journal_line_amount CHECK (amount > 0)` refuses that, and so does `PostingLegsPolicy` through
`MoneyPolicy.requireSettled`. Decision 3 settles it.

## Decision

### 1. Revalue by roll-forward, at the approved closing rate

At a period's end date `P`, for each foreign monetary account and branch with a position, with `F`
and `Φ` the signed closing balances as of `P` (debit positive, [ADR
0053](0053-balances-in-each-accounts-own-currency.md)) and `r` the approved `CLOSING` rate for the
account's currency dated exactly `P` (ADR 0054):

```
target     = round(F × r, functional minor unit, HALF_EVEN)
adjustment = target − Φ
```

A positive adjustment debits the account, a negative one credits it. The counter-line is one line to
the designated revaluation account (decision 4), debit or credit by the sum's sign. The account's
side needs no class logic: an asset with a rising rate debits itself and credits a gain, a liability
with a rising rate credits itself and debits a loss, and both fall out of the sign of `F`.

It is a **roll-forward**: `Φ` already contains last period's revaluation, so this period's
adjustment is the new difference only, and no reversing journal is needed. After a run,
`Φ = round(F × r)`, so the account's carrying rate is the closing rate, as IAS 21 wants.

Rejected: reverse-and-rebook (post the adjustment, reverse it on the first day of the next period).
It needs the next period to exist and be open at close, which `AccountingCloseReadiness`
(`NEXT_PERIOD_MISSING`, `NEXT_PERIOD_NOT_YET_OPEN`) exists to say it may not be, and it doubles the
journals for no information.

### 2. Which accounts: an explicit monetary flag

`gl_account.is_monetary` (`BOOLEAN NOT NULL`, no default; the application fills it): `true` for a
foreign `ASSET` or `LIABILITY` that is retranslated, `false` otherwise. A CHECK keeps it from being
`true` on `EQUITY`, `INCOME` or `EXPENSE`: equity stays at its historical rate, and the
profit-and-loss accounts are functional-only (decision 8). The migration backfills `true` for
`ASSET`/`LIABILITY` accounts and `false` for the rest. Only a foreign account is ever revalued: a
functional account has `F = Φ` at par and nothing to do.

The backfill cannot tell a foreign fixed asset from a foreign receivable, so it is a **default to
review, not a verdict**: an existing foreign `ASSET` is backfilled `true` and listed by an operator
query (documented beside the migration, as `docs/operations/` does for other backfills) that a
reviewer reads before the first run. Until that account's first revaluation line exists, its flag
may be corrected on the account, once or more, by the holder of `gl_account.update` through the
audited amend path (an identifier and the new value, never text). After its first line the flag is
fixed, because changing it would rewrite what a closed period was revalued on.

A foreign fixed asset is `ASSET`, and revaluing it would be wrong. That is why a flag exists rather
than "every foreign asset or liability". A new account's flag is set on its `DRAFT`; once the
account is `ACTIVE` it follows the correction rule above, unlike its currency and designation,
which are fixed at activation.

### 3. A revaluation line has a foreign amount of zero

`chk_journal_line_amount` is replaced by `CHECK (amount > 0 OR (amount = 0 AND currency_code <>
functional_currency_code))`: a zero foreign amount is admitted for a line whose account is foreign,
never for a functional one, and `chk_journal_line_functional_amount` still requires
`functional_amount > 0`. The line declares its rate as the closing rate. Nothing else on the row
changes meaning.

The database allows a zero foreign amount; **the engine still refuses it** everywhere except two
cases: a `REVALUATION` journal, and the `REVERSAL` of one. `PostingLegsPolicy` takes the same
`LegConversion` mode ADR 0050 already passes and adds `REVALUATION`, which admits `amount = 0`. A
reversal of a revaluation journal (decision 7's correction path) mirrors its lines, zero amounts
included, so `settleReversal` admits a zero amount on a mirrored line **only when the line it
mirrors is zero** and the original is a `REVALUATION` journal: a reversal of any other journal never
gains a zero. A test reverses a revaluation journal and asserts the mirror posts, the daily balance
returns to its prior functional figure, and a reversal of an ordinary journal still refuses a zero.
The CHECK is a relaxation, so every existing row satisfies it: the migration adds it `NOT VALID`,
then `VALIDATE`s it, which holds `SHARE UPDATE EXCLUSIVE` rather than the `ACCESS EXCLUSIVE` that
`V40`, `V48` and `V50` took on this hot table.

Each consumer of the line is checked, because a zero is new to them:

- `gl_account_daily_balance` (`V51`): a zero-amount line moves functional and not own-currency, so
  the row's `account_currency` columns are unchanged and its functional columns move. The build,
  rebuild and both proofs already sum each column independently. A new test pins it.
- `V46`'s commit-time check and `V50`'s line-count key sum or count `functional_amount` and line
  numbers, so they are unchanged.
- Reports show a revaluation line with a zero own-currency debit or credit and a functional
  movement. The line's journal is typed `REVALUATION`, so a reader can tell why.

### 4. One designated account, and the entry path

`gl_account.designation` gains `FX_REVALUATION` (ADR 0050 decision 6 and ADR 0049 decision 2 share
the column, and whichever migrates first widens it). Its shape CHECK requires an `INCOME` or
`EXPENSE` account, postable, not a control account, **not** `manual_posting_allowed`, and in the
functional currency (the application's check). One live account per tenant, by
`uq_gl_account_designation`. It is a single net account: a gain debits nothing and credits it, a
loss does the reverse, and the income statement shows the net.

`manual_posting_allowed = false` stops a person's manual journal, but it does not stop a posting
rule: `PostingRuleService.requirePostableAccounts` and the engine's ordinary settlement check only
that the account is postable. So the restriction is explicit and is not left to that flag: an
admission check in `GlAccountPostingPolicy`, given the journal's entry type, refuses a line on the
`FX_REVALUATION` account unless the type is `REVALUATION`, the `REVERSAL` of a revaluation journal,
or `CLOSING` (ADR 0049's close clears the account like any income or expense). It runs at posting
and at posting-rule submission (a rule that names the account is refused with
`accounting.fx_revaluation_account_restricted`, 422), so no approved rule can book into it. A test
submits a rule naming the account and posts an ordinary journal to it; both are refused.

Only a revaluation can post to it. The revaluation journal enters the engine by the same internal
path ADR 0049 decision 3a gives closing journals, with the same stated exceptions (no
`journal.post_prior_period`, decision 6; no `SubledgerProof` interaction, since a zero foreign
amount changes no sub-ledger balance).

`JournalEntryType` gains `REVALUATION`. `chk_journal_entry_type` and the source-module CHECK widen
as #370's migration widens them for `CLOSING`: whichever migrates first widens, the other extends.
`LegConversionPolicy.boundsFxRoundingLine`'s `when` lists every entry type with no `else`, so the
new type does not compile until it answers (`false`: a revaluation is exempt from the FX-rounding
rules). The ADR 0054 rate check is exempt for the same reason: the rate is the approved closing rate
itself.

### 5. A run is evidence, and a journal per branch

A journal has one branch (`branch_key`), and balances are per branch, so a run posts **one journal
per branch scope that has an adjustment**. Mixed currencies are fine in one journal (ADR 0050
decision 7). The counter-line makes each journal balance in functional, as `V46` requires.

`fx_revaluation_run` (one per fiscal period and run) and `fx_revaluation_line` (one per account and
branch it considered, including those with a zero adjustment) record the evidence: `F`, `Φ`, the
closing rate and the rate's row id, the target and the adjustment, and the journal each posted to.
Amounts live here, on an aggregate, and not in `audit_event`, whose allow-list forbids them. The
audit row names the run, the period and counts. Both tables grant the application `SELECT, INSERT`
only (`V43`'s pattern), and are listed in `ApplicationRolePrivilegesTests`' map.

A run is **not** maker-checker. Every input is determined: the balances are the ledger's, the rate
is an approved reference (ADR 0054, itself two-person), and no caller supplies a number (ADR 0046's
principle). A second person on a calculation with no discretion adds a step and no control. The act
is permissioned (`fx_revaluation.run`), audited and reversible (decision 7).

### 6. Posting date, permission and the period

The journals are dated `P`, the period's end date. A run is for a period that is `OPEN` and not yet
past its close, and typically runs after the date has moved on, so it posts to a prior period of the
business date. `fx_revaluation.run` therefore authorises posting the run's journals to that period
**without** `journal.post_prior_period`, which no non-admin role may hold, exactly as ADR 0049 owner
decision 7 does for closing journals. A `CLOSED` or `LOCKED` period is refused, and the period lock
protocol is unchanged: the run takes the period's lock `FOR SHARE`, and a close takes it
exclusively, so a run and a close serialise (ADR 0022).

### 7. Readiness is the proof that a run is current

`FiscalPeriodCloseReadinessPolicy` gains a `BLOCKING` check, `fx_revaluation_current`. Under the
period's exclusive lock, against the snapshot read under it, it **recomputes decision 1 for every
monetary foreign account and branch and requires every adjustment to be zero**, and requires an
approved `CLOSING` rate for each foreign currency with a position. It is not applicable to a tenant
with no monetary foreign account holding a position.

This is the whole staleness rule. A posting backdated into the period after a run moves `F` or `Φ`,
makes an adjustment non-zero, and blocks the close until a run is repeated. A repeat posts only the
new difference (roll-forward), so no run has to be reversed first. The check reads before no lock,
as CLAUDE.md requires a close condition to.

An erroneous run is corrected by an ordinary reversal of its journals (ADR 0020), while the period
is open, followed by a new run. The close proof recorded on the `CLOSE` transition-log row gains a
count of accounts revalued.

### 8. What this lifts, and what it does not

- **Deactivation of a foreign account with a functional residue**: resolved with no rule change.
  When `F = 0` the target is zero, so the next run clears `Φ`, after which the account's position is
  zero and it may be deactivated. `accounting.gl_account_has_open_position`'s message points at the
  revaluation.
- **Foreign income and expense accounts stay refused.** Revaluation does not touch them (IAS 21
  translates income and expense at the transaction rate), so their `F` and `Φ` still diverge. What
  changes is that a closing line with a zero foreign amount now exists (decision 3), which is the
  piece ADR 0050 said was missing. Lifting the rule belongs with #370, whose closing journal would
  use it, not with this record. It is a one-line change to `GlAccountCurrencyPolicy` plus ADR 0049
  decision 2's per-currency split.
- **`FX_ROUNDING`** is unchanged and separate: rounding from converting several foreign lines
  against a caller's declared rates, not revaluation.

### 9. Realised gain or loss at settlement: not decided here

The issue asks for it. Doing it exactly needs a carrying rate at the instant of settlement, `Φ/F`,
read inside the posting transaction under the account lock, with the settlement line declared at the
carrying rate and the market rate declared separately for ADR 0054's check. That puts a bounded
as-of read on the posting path of every foreign monetary line that reduces a balance, changes what
`exchange_rate` on such a line means, and needs a rule-leg or manual-line construct to carry the
realised amount. Each of those is a decision with a measured cost, and the measure is the #119
harness, which does not publish a baseline yet.

**Recommendation: ship revaluation without it, and open its own issue.** Roll-forward already books
the whole difference between what a settlement posted and the closing rate, in the next run, so
nothing is lost, only labelled `FX_REVALUATION` rather than split into realised and unrealised. The
universal migration rule (one migration per issue; a second need becomes its own issue) points the
same way, since the realised design needs a column or a CHECK this migration does not carry.

The design is now [ADR 0058](0058-realised-fx-gain-loss-at-settlement.md) (Accepted, #489,
delivered by `V57`).

### 10. One migration

`V54` (`V53` is #444's): `gl_account.is_monetary` and its CHECK
and backfill, the widened designation CHECK and the `FX_REVALUATION` shape CHECK, the relaxed
`chk_journal_line_amount`, the widened entry-type and source-module CHECKs, the two evidence tables
with their grants, and `fx_revaluation.view` and `fx_revaluation.run` with their `kind`,
`grant_scope` and view requirement (`fx_revaluation.run` requires `fx_revaluation.view`,
`gl_account.view` and `journal.view`). Seeded to `PLATFORM_SUPER_ADMIN`, every `TENANT_ADMIN` and
`local-admin`; the default `ACCOUNTING_APPROVER` gets both, and no other bundle. It asserts its pre-
and post-conditions in-file and is not idempotent, as `V43` and `V47` are.

## Owner questions

1. **Method.**
   - **A. Roll-forward (recommended).** Decision 1. No reversing journal, no dependence on the next
     period, and the carrying rate is the closing rate.
   - B. Reverse-and-rebook. Rejected above.
2. **Which accounts are revalued.**
   - **A. An explicit `is_monetary` flag (recommended).** Decision 2.
   - B. Every foreign asset and liability. No new column, and wrong for a foreign fixed asset.
3. **A run's approval.**
   - **A. One person with `fx_revaluation.run` (recommended).** Decision 5: every input is approved
     or derived.
   - B. Request and approval like a period close. A second person re-reading a computation.
4. **Realised gain or loss.**
   - **A. Defer to its own issue after the posting benchmark has a baseline (recommended).**
     Decision 9.
   - B. Build it here. Larger, touches the posting path, needs a second migration.
5. **The designation.**
   - **A. One net `FX_REVALUATION` account (recommended).** The income statement shows the net, as
     most charts of accounts do.
   - B. A gain account and a loss account. Two designations and two accounts, and a split a single
     revaluation line cannot choose between without class logic.
6. **Prior-period posting.**
   - **A. `fx_revaluation.run` carries it (recommended).** Decision 6, as ADR 0049 does.
   - B. Require `journal.post_prior_period`, which makes every revaluation an administrator act.

## Assumptions

- Closing rates are entered and approved before a period closes. A missing one blocks the close,
  which is the intent.
- A branch's `Φ` and `F` are tracked per branch already (`gl_account_daily_balance` is
  branch-keyed).
- A tenant that posts no foreign currency sees no change: the check is not applicable and no table
  or permission is touched.
- #370's `CLOSING` and this record's `REVALUATION` are independent and widen the same two CHECKs.

## The pull requests

1. **This record and the ERD.** No code.
2. **The migration (`V54`).** Decisions 2-5 and 10, the store and the evidence services, with the
   flag live on the chart.
3. **The engine and the readiness check.** Decisions 1, 3's engine half, 4-8: the computation, the
   `REVALUATION` mode, the run service and its REST routes (preview as a gated read, run as an
   idempotent `SERIALIZABLE` mutation), and tests at a rate rise and fall, for an asset and a
   liability, across a partial settlement, with a posting backdated after a run, and for a position
   closed to zero. `FinancialTransactionAtomicityFixture` gains the run's probes.

## Consequences

- The balance sheet carries foreign monetary positions at the closing rate.
- The income statement shows FX gain or loss as one net line, mixed realised and unrealised until
  decision 9 is delivered.
- A close is blocked until the period's revaluation is current, and an operator can see why.
- A zero foreign amount exists in the ledger for the first time, on `REVALUATION` journals only.
- A tenant with foreign positions now has a recurring period-end task and a dependency on approved
  closing rates.
