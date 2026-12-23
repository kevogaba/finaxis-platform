# ADR 0059: The Year-End Close After Foreign Currency, Revaluation And Period Close Requests

## Status

**Accepted with the recommended options** (2026-12-17, #370, tracker #356, epic #55), and
realised by `V58` and the change that carries it. It **refreshes
[ADR 0049](0049-year-end-close-and-retained-earnings.md)**, which moves with it (the owner accepted
ADR 0049's recommended answers on 2026-12-09). Where this record is silent, ADR 0049 stands; where
they differ, this record is the decision and says why. Option B of "Alternatives" (a stored
fiscal-year status machine) is not built.

Built as written, with the deviations in "Implementation notes" at the end of this record.

Date: 2026-12-16

Builds on:

- [ADR 0049](0049-year-end-close-and-retained-earnings.md), the close of the final period as the
  year-end close, the `RETAINED_EARNINGS` designation, the `CLOSING` journal and its reopen rule;
- [ADR 0022](0022-accounting-date-and-fiscal-period-concurrency.md) and
  [ADR 0048](0048-period-close-request-and-approval.md), the period lock protocol and the close
  request and approval (`V47`);
- [ADR 0050](0050-per-account-currency-and-declared-exchange-rates.md), which made every `INCOME`
  and `EXPENSE` account functional "because a year-end close could not clear a foreign one"
  (decision 10), and the `designation` column;
- [ADR 0053](0053-balances-in-each-accounts-own-currency.md) and
  [ADR 0055](0055-period-end-fx-revaluation.md), the own-currency balance and the revaluation whose
  readiness guard and `REVALUATION` exemptions the close reuses;
- [ADR 0047](0047-commit-time-journal-balance-trigger.md), a journal whole at commit.

## Context

#370 is deferred until the first production fiscal year-end, with the owner's rule that the work
starts no later than three months before the earliest one. Its scope names closing entries to
retained earnings, **a fiscal-year close FSM with maker-checker**, reopen semantics, opening-balance
carry-forward and the statement changes. ADR 0049 answered all of it before the foreign-currency
work, so what has to be checked is what moved underneath it:

| Since ADR 0049 | Effect on the year-end close |
| --- | --- |
| ADR 0050 decision 10, `V48`: an `INCOME` or `EXPENSE` account is always functional | Every account a close clears is in the functional currency, so ADR 0049's "one journal per branch scope **and currency**" has one currency to split by. Decision 2 simplifies it |
| ADR 0055, `V54`: `REVALUATION` journals, the `FX_REVALUATION` income or expense account, `fx_revaluation_current` in `FiscalPeriodCloseReadinessPolicy` | A final-period close already refuses a stale revaluation, and the account a close must clear already exists and already admits `CLOSING` in the policy's doc (`GlAccountPostingPolicy`) |
| `PostingEngine` already has a `REVALUATION`-only exemption from the backdate break-glass, from the session-branch match and from branch postability | ADR 0049's decision 3a ("three stated exceptions") is mostly built. Decision 4 extends the existing flags |
| `LegConversionPolicy.boundsFxRoundingLine` and `DeclaredRatePolicy.checksDeclaredRates` name every `JournalEntryType` with no `else`, and their KDoc already says `CLOSING` answers `false` | The type cannot be added without answering both: the exemptions ADR 0049 left implicit are compile-time facts |
| `V47`, ADR 0048: a close may be a request and a second person's approval | The year-end close inherits it: no new permission, no second state machine (decision 1) |
| `designation` holds `FX_ROUNDING` and `FX_REVALUATION` (and #489's design adds `FX_REALISED`) | The `RETAINED_EARNINGS` value widens the same CHECK; whichever migration lands first widens it |
| `JournalEntryType` is `STANDARD`, `MANUAL`, `REVERSAL`, `REVALUATION` | ADR 0049's four-value `chk_journal_entry_type` is stale: the widened set is five values |

The balance sheet's *current earnings* is still profit since inception
(`FinancialStatementModels.kt`, `accounting-foundation.md` "Unclosed earnings"), and the readiness
report still lists the year-end close among the deferred work.

## Decision

### 1. The state machine: the final period's close, with no stored year status

The issue asks for a fiscal-year close FSM with maker-checker. The machine exists, in two parts,
and this record adds one guard set to it rather than a second machine. CLAUDE.md's rule that a
year's closure is **derived** from its periods, never stored, is the reason: an FSM stores a state,
and a stored year status could disagree with its periods, which is the defect the derivation
removes. Owner question 1 puts the alternative.

| Machine | States | Transitions | Guarded by |
| --- | --- | --- | --- |
| Fiscal period (`FiscalPeriodLifecycle`) | `FUTURE`, `OPEN`, `CLOSED`, `LOCKED` | `OPEN`, `CLOSE`, `REOPEN`, `LOCK` | `FiscalPeriodCloseReadinessPolicy` under the period's exclusive lock; `fiscal_period.close`, `fiscal_period.reopen`, `fiscal_period.lock` |
| Close request (`V47`) | `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN` | request, approve (which **is** the close), reject, withdraw | the requester never approves or rejects, only the requester withdraws; `fiscal_period.close` |
| Fiscal year (derived) | `OPEN` until fully divided and every period `CLOSED` or `LOCKED`, then closed | none: derived by `FiscalYearStatus.derive` | none |

The **year-end close is the `CLOSE` of the period whose end date is the year's end date.** In one
transaction, under that period's exclusive lock, it runs the readiness rules (decisions 5 and 6),
posts the closing journals (decisions 2 and 4), then makes the `CLOSE` transition and writes its
log row. With `require_maker_checker_for_period_close` on, the approver's act is that transaction,
exactly as ADR 0048 defines approval. The permission is `fiscal_period.close`, `CRITICAL`, already
catalogued with its `kind`, `grant_scope` and view requirements. **No permission code, no table and
no administrator grant (V23's rule) is added**, so the migration of decision 11 has none of them.

ADR 0049 rejected a year FSM on the same grounds. What is added here is the table above: the
transition list the issue asked for, stated against the machines that exist.

### 2. Closing journals: one per branch scope, all in the functional currency

At the final period's close, for each **branch scope** (`branch_key`) holding a non-zero `INCOME`
or `EXPENSE` balance at the year's end date `E`, the close posts one `CLOSING` journal dated `E`
with:

- one line per `INCOME` or `EXPENSE` account with a non-zero signed functional balance at `E` in
  that scope, on the opposite side, in the functional currency at par (`exchange_rate = 1`);
- one balancing line on the designated retained-earnings account (decision 3), **only when the
  scope's net earnings are not zero** (a zero line is refused by `chk_journal_line_amount`, as it
  is for any foreign-amount-free line);
- no journal for a scope with nothing to clear.

This **supersedes ADR 0049 owner decision 2** (one journal per branch scope and transaction
currency). It was written for a world where income and expense accounts could be foreign.
ADR 0050 closed that door (`accounting.profit_and_loss_account_currency_not_functional`), so a
tenant has one currency here and the own-currency and functional balances of every account being
cleared are equal (`V51`'s identity CHECK), so one functional line zeroes both. Owner question 2
puts the case for lifting ADR 0050's rule instead.

Balances are read as of `E` through `LedgerBalanceSnapshot`, once per branch, and the head-office
series is the tenant total less the branches: the method `FxRevaluationPlanner` documents, so the
checkpoint-plus-delta rule keeps its one implementation. The accounts the close clears include
`FX_ROUNDING`, `FX_REVALUATION` and (if #489 lands) `FX_REALISED`: they are income or expense
accounts, and decision 4 admits a `CLOSING` line on each.

The account set is whatever holds a balance at `E`, `ACTIVE` or `INACTIVE` (ADR 0049 decision 3a:
deactivation reads today's balance, not the year-end one). A re-close after a reopen zeroes the
balance *as it then stands*, so it posts only the difference (decision 7).

**The size of a journal is not bounded by the engine as far as this record could find**, and a
tenant's journal has one line per account with a balance. The manual-journal DTO's 200-line cap
(`MANUAL_JOURNAL_MAX_LINES`) is the API's, not the engine's. Owner question 5 chooses what the
close does when a scope is large.

Source reference: `fiscal-year-close:<year id>:<branch key>:<n>`, where `n` counts that year's
closes (ADR 0049's `:<currency>` segment goes), so `uq_posting_request_source` keeps its
idempotency. The poster is the actor whose act is the close (the requester's approver, or the
closer), never the system actor.

### 3. One designated retained-earnings account

As ADR 0049 decision 2, with one addition. `gl_account.designation` gains `RETAINED_EARNINGS`, on an
`EQUITY` account that is postable, not contra, not a control account, with the shape CHECK, the
partial unique index `uq_gl_account_designation` (already built by `V48`) and the rules that it is
set on a `DRAFT`, approved with the account, fixed once `ACTIVE`, and never deactivated
(`accounting.retained_earnings_account_in_use`). **New: it must be functional** (the chart
service's check, as for the other designations), because the closing line is functional; a foreign
equity account could not carry it. Unlike `FX_REVALUATION` it keeps `manual_posting_allowed`, since
dividends and appropriations are ordinary manual journals out of it (ADR 0049 owner decision 6).
Moving retained earnings to another account stays deferred (owner decision 5).

> **Dated note, 2026-12-22 (ADR 0061, A7).** From #524, manual journals may no longer post to
> `RETAINED_EARNINGS`. Appropriations use the `APPROPRIATION` journal.

### 4. `CLOSING` enters the engine by the flags `REVALUATION` already uses

`JournalEntryType` gains `CLOSING`. Everything ADR 0049 decision 3a asked for exists for
`REVALUATION`, and the change is to extend those conditions to `CLOSING` and to name no new door
beyond the one caller:

| Condition | Today (`PostingEngine`) | For `CLOSING` |
| --- | --- | --- |
| Break-glass `journal.post_prior_period` for a date before the business date | `priorPeriodAuthorisedByCaller` is set for `REVALUATION` alone | Also set for `CLOSING`: the authority is `fiscal_period.close` plus the readiness policy (ADR 0049 owner decision 7) |
| The journal's branch must be the session's | waived for `REVALUATION` | Waived: one close posts a journal into every branch scope |
| The branch must be postable | waived for `REVALUATION` | Waived: a suspended or closed branch can hold earnings |
| FX-rounding bound (`boundsFxRoundingLine`) | `false` for `REVERSAL`, `REVALUATION` | `false` (the KDoc already says so): the close clears the rounding account's whole year with no foreign line |
| Declared-rate check (`checksDeclaredRates`) | `false` for `REVERSAL`, `REVALUATION` | `false`: every line is at par |
| Posting on `FX_REVALUATION` (`GlAccountPostingPolicy`) | `REVALUATION`, `REVERSAL` | Also `CLOSING` (the policy's own comment names #370) |
| `journal.reverse` | allowed | refused for a `CLOSING` journal (`accounting.closing_journal_not_reversible`) |

Only `FiscalPeriodLifecycleService`'s final-period close may enter with `CLOSING`, and an
architecture rule in the shape of `ScheduledProofRuleTests` says so. A `CLOSING` journal requires
`source_module = 'accounting'` (a CHECK), so a product module cannot write one. Zero-amount lines
are never needed: the close writes functional lines of positive amount only.

### 5. Readiness for a final period, and the revaluation guard

`FiscalPeriodCloseReadinessPolicy` adds, for a final period only and under the exclusive lock, the
two rules of ADR 0049 decision 4: every other period of the year is `CLOSED` or `LOCKED`
(`accounting.fiscal_year_has_open_period`), and an `ACTIVE` designated retained-earnings account
exists (`accounting.retained_earnings_account_missing`). Close-of-business readiness keeps the
`WARN` check `retained_earnings_account_designated` from 60 days before the year end.

**The revaluation guard and the closing journals do not interact in a way that needs a new rule,
and the order matters.** `fx_revaluation_current` recomputes the revaluation plan against the
ledger under the period's lock and refuses a close with a non-zero adjustment. The closing journals
touch only `INCOME`, `EXPENSE` and the equity retained-earnings account, none of which is a
monetary foreign account, so they cannot change `F` or `Φ` and cannot make a passing guard stale.
The sequence inside the close is therefore: structural guards, `fx_revaluation_current`, the year
rules, then the closing journals, then the `CLOSE` transition, all in one transaction. A run for the
final period posts its journals dated `E`, the last day, so they are in the balances the closing
journals clear. A final period that has foreign monetary positions and no approved `CLOSING` rate
dated `E` is refused by the existing guard before any closing journal is built.

The proof recorded on the `CLOSE` transition-log row gains the closing journal ids and the count of
accounts cleared per journal; amounts are in the journals, never in `audit_event`.

### 6. Maker-checker

The year-end close is a close, so it is a request and an approval when the tenant's switch says so,
and one person's act otherwise (ADR 0048, unchanged). Two things are added so that the second
person approves what they can see:

- a read, `GET /api/v1/accounting/fiscal-years/{id}/close-preview` (`@GatedRead`, behind
  `fiscal_period.view`), computing the journals decision 2 would post for the final period **as the
  ledger stands**: per branch scope, the number of accounts and the net earnings. It posts nothing
  and writes no row, and its figures are indicative, because the close recomputes under the lock;
- the request and approval routes stay the period's (`/fiscal-periods/{id}/close-requests`); a
  request on a final period carries a response flag `year_end` so a client can show the preview.

The residual stated in ADR 0048 stays: a tenant whose switch is off lets one holder of
`fiscal_period.close` post a year's closing journals alone, with a reason, a person and an audit
row. Owner question 3 puts a floor under the final period.

### 7. Reopen

ADR 0049 decision 5 stands: a non-final period of a year whose final period is `CLOSED` or `LOCKED`
cannot be reopened (`accounting.fiscal_year_closed`); reopening the final period reverses nothing;
the re-close posts only what is left, and posts nothing when nothing moved. Three consequences are
spelled out here because revaluation now exists:

- A reopen is break-glass and two-actor as today (`fiscal_period.reopen`), and a final period that
  is `LOCKED` is reopened only through the existing lock rules.
- After a reopen, an adjustment may leave `fx_revaluation_current` failing; the repeat run
  (roll-forward, ADR 0055) books the difference, then the re-close clears the earnings movement of
  both. The re-close's closing journal for a scope is `P&L balance now → 0`, the retained-earnings
  line the difference, so an adjustment and its revaluation are cleared by one journal per scope.
- **New: a final period cannot be reopened while a later fiscal year has a `CLOSED` or `LOCKED`
  period** (`accounting.fiscal_year_followed_by_closed_year`). Retained earnings carry forward by
  ledger continuity, so the arithmetic would survive, but between the reopen and the re-close the
  later year's closed balances and its close proof would be wrong, and the proof of decision 9
  would fail in the interval. Reopening years in reverse order is the safe path. Owner question 4.

### 8. Opening balances and the daily-balance projection

No opening journal is posted (ADR 0049 decision 7): balances are continuous from inception
(`V14`), so a balance-sheet account's opening balance is the previous year's closing balance and an
income or expense account opens at zero. The projection needs no change: the closing journals are
ordinary lines on ordinary accounts, written by the engine, and every consumer sums
`functional_amount`. A close that runs weeks after the year end posts backdated lines; the
projection's checkpoint rule is defined to distrust exactly what the build re-reads and to handle
a backdated posting (ADR 0027), but **this record has not run a close far past its year end** and
the first pull request that posts one must add the test (a balance as of `E` and the rebuild proof
after a close dated months back).

### 9. Reporting

- **Balance sheet: no code change.** `currentEarnings` becomes the earnings since the last close,
  as `BalanceSheet`'s KDoc says, and a branch-scoped sheet is right because the close is per branch
  scope.
- **Income statement: excludes `CLOSING` journals** in its window, by reading the closing lines
  from `journal_line` joined to `journal_entry` and subtracting them from the projection-backed
  movements (ADR 0049 decision 6): few lines per close, no `entry_type` on the projection.
- **Trial balance: post-closing by default**, with `exclude_closing_journals` for the pre-closing
  view an auditor asks for (ADR 0049 owner decision 3), reusing the same subtraction.
- **Roll-up and account ledger** show a closing line like any line, with its entry type.

### 10. A detector

`accounting-proof-sweep` gains one proof (ADR 0049 decision 8): **every year whose final period is
`CLOSED` or `LOCKED` has zero income and expense balances at its end date, per branch scope**. The
application makes it true by decisions 2 and 7; the proof detects what the owner role can write
past it, as #361's does for the commit-time check. It is a sweep step with its own counts and
window, like `proveProjection`.

### 11. One migration

The next free number (**`V58`**: `V57` is #489's realised-FX migration, which this one extends; both widen
`chk_gl_account_designation`, so the later one extends the earlier's set rather than replacing it). Non-transactional, as ADR 0049 decision 9 explains
(`V<N>__….sql.conf` with `executeInTransaction=false`, one statement per commit, each guarded
so a failed run is re-run), carrying:

1. on `gl_account`: `RETAINED_EARNINGS` in the widened `chk_gl_account_designation`, its shape CHECK
   (`EQUITY`, postable, not contra, not control) and nothing else, since `uq_gl_account_designation`
   exists. The functional-currency rule is the application's, because the functional currency is
   on the organisation, not the row;
2. on `journal_entry`: `chk_journal_entry_type` widened to `('STANDARD', 'MANUAL', 'REVERSAL',
   'REVALUATION', 'CLOSING')` and `chk_journal_entry_closing_source`, each `NOT VALID` then
   `VALIDATE`d after a commit, under `SHARE UPDATE EXCLUSIVE` (the `V25` to `V28` convention for a
   hot table, and the reason `V54`'s transactional form is not copied: it held `ACCESS EXCLUSIVE` to
   commit).

It adds **no table, no permission and no grant**, so no V23 step, no catalogue change and no
`ApplicationRolePrivilegesTests` change; no trigger, so ADR 0024 does not apply. It asserts its
pre- and post-conditions in-file. A test fixture that inserts a `gl_account` already sets
`currency_code` and `is_monetary`; none new is added.

## Owner questions

1. **A year-close state machine.**
   - **A. No stored status: the final period's close is the year-end close (recommended).**
     Decision 1. The machines that exist cover every transition the issue lists, CLAUDE.md derives
     closure, ADR 0049 rejected the alternative and the owner accepted that on 2026-12-09, and no
     permission code or migration table is needed.
   - B. An explicit year-close aggregate, `fiscal_year_close`, with its own transition log and
     states `PENDING`, `CLOSED`, `REJECTED`, `WITHDRAWN`, `REOPENED`, requested by one person and
     approved by another. It would add three permissions in the accounting block (next free ids
     `…036` to `…038` if #489 adds none): `fiscal_year.view` (`VIEW`, `TENANT`, `LOW`),
     `fiscal_year.close` (`MUTATION`, `TENANT`, `HIGH`, requires `fiscal_year.view`,
     `fiscal_period.view`, `gl_account.view` and `journal.view`) and `fiscal_year.reopen`
     (`MUTATION`, `TENANT`, `HIGH`, break-glass, requires `fiscal_year.view`), each with its
     `kind`, `grant_scope` and view requirements in the migration or
     `PermissionCatalogueMetadataTests` fails. V23's rule applies: `PLATFORM_SUPER_ADMIN`, every
     tenant's `TENANT_ADMIN` and `local-admin` get all three; `ACCOUNTING_APPROVER` gets the view
     and `fiscal_year.close`; `fiscal_year.reopen` goes in `AccountingPermissions.BREAK_GLASS` and
     no non-admin bundle; and `HighRiskOperationAuditCoverageTests` needs an audit call site for
     each. It also needs a second lock ordered against the period's (ADR 0049's objection) and a
     stored status that must agree with the derived one. This is a larger design, not rejected on
     its merits, only on cost.
2. **Foreign income and expense accounts.**
   - **A. Keep ADR 0050's functional-only rule: one functional journal per branch scope
     (recommended).** Decision 2.
   - B. Lift the rule (ADR 0055 decision 8 left this to #370): one journal per scope and currency
     as ADR 0049 owner decision 2 designed, and revaluation of income and expense would still be
     refused. Reopens `V48`, the planner's account filter and every report's own-currency column
     for income and expense.
3. **Maker-checker for the final period.**
   - **A. The tenant's switch decides, as for every close (recommended).** ADR 0048 unchanged.
   - B. The final period always needs a request and approval whatever the switch says. A stronger
     control for the act with the largest ledger effect, at the price of a second rule beside
     ADR 0048's and a tenant with one accounting user being unable to close a year.
4. **Reopening a final period while a later year has a closed period.**
   - **A. Refuse; reopen in reverse order (recommended).** Decision 7.
   - B. Allow, accepting the interval in which the later year's proof is wrong.
5. **A scope too large for one journal.**
   - **A. Refuse the close, naming the scope and the line count, until the engine's limit is
     measured (recommended).** `accounting.year_end_close_scope_too_large`; nothing posts.
   - B. Split a scope into several journals by account range. The close then cannot claim "one
     journal per scope" and idempotency needs a chunk number.
6. **The start date** (ADR 0049 owner decision 1, still open). Unchanged: three months before the
   earliest production fiscal year end. This record changes no sizing.

## Assumptions

- Every `INCOME` and `EXPENSE` account of every tenant is functional (`V48`'s application rule and
  the chart service's), so a close never meets a foreign one.
- A tenant adopts a `RETAINED_EARNINGS` account before its first year end, helped by the `WARN`
  check; a tenant that does not is blocked at the close, which is the point (ADR 0049 owner
  decision 4).
- Year-end is a rare act: a close that holds the final period's exclusive lock for the length of
  the journals' posting is acceptable if that length is seconds, which is **not measured here**.
- The close is a `SERIALIZABLE` idempotent route like every accounting write
  (`@IdempotentMutation`), and an exhausted retry is the existing 409.

## What could not be verified

This record was written from the code and documents, with no database run:

- the engine's limit on lines per journal (decision 2); none was found, and the API's 200 is for
  manual journals only;
- the time the final period's exclusive lock is held for a large tenant, and any cross-tenant
  `SIREAD` effect of the all-accounts balance read (it is the planner's read pattern, run once a
  year); the measurement belongs to the pull request that builds the close and uses the #119
  harness's warm-ledger shape;
- the projection behaviour of a journal posted far behind the business date (decision 8);
- that `FiscalPeriodLifecycleService` can post through the engine from inside the close with the
  period lock held exclusively and the engine's own shared lock on it (the same transaction holds
  both, which PostgreSQL allows, and `FxRevaluationService` does the shared half today), and that
  the lock order of ADR 0022 is respected by the extra reads.

## The pull requests

1. **This record and the ERD refresh.** No code.
2. **The migration and the type.** The migration of decision 11, `JournalEntryType.CLOSING` with
   every `when` that must answer it (the two policies, the engine's entry kind, the posting-policy
   admission), the `RETAINED_EARNINGS` designation on the chart service and API, and the fixtures.
3. **The close.** Decisions 2, 4 to 7: the closing-journal provider, the readiness rules, the
   reopen rules, the preview read, the audit counts (a reviewed widening of
   `AccountingAuditCommands`' allow-list, its pinning test and the table in
   `audit-logging.md`), and the atomicity probes (`FinancialTransactionAtomicityFixture`: journals,
   transition row and audit commit or roll back together; `assertDuplicateAppliesOnce`).
4. **Reporting and the proof.** Decisions 9 and 10: the income statement and trial balance, and the
   sweep step.
5. **The measurement and Accepted.** The held-lock time and the far-backdated close recorded here;
   ADR 0049 moves to Accepted with this record.

## Consequences

- *Current earnings* is the earnings since the last close, and retained earnings has an account.
- A tenant designates one retained-earnings account before its first year end.
- The year-end close is the final period's close, so a person approving a December close approves
  the year's closing journals too: the preview read exists for that reason.
- The engine's `CLOSING` handling is the `REVALUATION` handling with the same flags, so there is no
  new door beyond one caller.
- A final period cannot be reopened while a later year has a closed period.
- No new permission, table or grant: the migration is two CHECKs and a designation.

## Implementation notes

What the change that realised this record did differently from what it wrote, and what it left:

- **`chk_journal_entry_closing_source` is not built.** `journal_entry` has no `source_module`
  column (`V7` keeps it on `posting_request` and `journal_line`), so no declarative CHECK can read
  it. The rule is the engine's (`PostingEngine.requireClosingFromAccounting`: a `CLOSING` request
  whose source module is not `accounting` is refused `accounting.context_mismatch`) and
  `YearEndCloseRuleTests` keeps `YearEndCloseService` to one caller. A trigger or a new column was
  not added for it (ADR 0024).
- `V58` is the migration number (the ADR said `V56` or `V57`). It is non-transactional
  (`V58__accounting_year_end_close.sql.conf`).
- The final period never accepts `close_before_period_end`: its close posts journals dated the
  year's last day, which the business date has to have passed.
- A `CLOSING` line may name an `INACTIVE` account (a balance on one still has to be cleared); the
  retained-earnings account itself must be `ACTIVE`.
- One journal clears at most 2,000 accounts (`YearEndCloseService.MAX_ACCOUNTS_PER_SCOPE`,
  `accounting.year_end_close_scope_too_large`): owner question 5, option A, with the engine's own
  limit unmeasured (#119).
- The sibling-period reads of the year rules are plain reads: the close routes are `SERIALIZABLE`,
  where a sibling that changed under the read is a serialization failure and not a stale answer.
- `exclude_closing_journals` is a parameter of the JSON trial balance only, not of its CSV export.
- Built afterwards (the sweep follow-up): the close-of-business `WARN` check
  `retained_earnings_account_designated` (from 60 days before the year end, as decision 5 says),
  and the sweep step for the zero-balance proof, which reads each tenant's **newest** closed year
  only (decision 10 said every year: the proof reads the tenant's income and expense lines to the
  year's end, so it is bounded by one year per tenant per run, and an older year is the operator
  query's, `docs/operations/sql/fiscal-year-close-zero-pnl.sql`).
- Not built, by owner decision: a `year_end` flag on the close request's response (until a client
  needs it), and a change to the 2,000-account closing-journal limit. The limit stays; measuring
  the engine's own limit, and the lock time, belongs to #119.
