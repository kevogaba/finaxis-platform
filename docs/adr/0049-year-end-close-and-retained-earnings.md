# ADR 0049: Closing The Final Period Of A Fiscal Year Moves Its Earnings Into Retained Earnings

## Status

**Accepted** (2026-12-17), realised by `V58` and the change that carries it, as refreshed by
[ADR 0059](0059-year-end-close-and-retained-earnings.md), which is the decision where the two
differ. On 2026-12-09 the owner accepted the recommended answer to every design question (see
"Owner decisions"); only the start date stayed open, and it is a scheduling question, not a design
one. Its `chk_journal_entry_closing_source` is not built (`journal_entry` has no `source_module`
column): ADR 0059's "Implementation notes" say what holds the rule instead.

Date: 2026-12-09

Refreshed for the foreign-currency work that followed it by
[ADR 0059](0059-year-end-close-and-retained-earnings.md) (Proposed), which supersedes decision 3a's
three exceptions (mostly built for `REVALUATION`), owner decision 2 (income and expense accounts are
functional since `V48`) and decision 9's CHECK list.

Builds on:

- [ADR 0022](0022-accounting-date-and-fiscal-period-concurrency.md), the period lock protocol;
- [ADR 0047](0047-commit-time-journal-balance-trigger.md), a journal whole at commit;
- [ADR 0048](0048-period-close-request-and-approval.md), the close request and its approval;
- #363's `FiscalPeriodCloseReadinessPolicy` and the fiscal-year layouts;
- the derived-closure rule: a fiscal year carries no status of its own (`V6`, CLAUDE.md).

Trigger to implement (owner decision on #356, recorded on #370): start the implementation **no
later than three months before the earliest fiscal year-end of any production tenant**.

> **Dated note, 2026-12-22 (ADR 0061, A7).** Owner decision 6 under "Owner decisions" is
> superseded in part. Manual journals may no longer post to `RETAINED_EARNINGS`: from #524 the
> account admits only `CLOSING`, `APPROPRIATION`, `OPENING` and `REVERSAL`. Statutory
> appropriations move through the `APPROPRIATION` journal. The heading "### 6. Reporting" is a
> different decision and is unchanged.

## Context

Income and expense accounts accumulate from a tenant's first posting and are never cleared.
The balance sheet stays balanced anyway, because it shows `currentEarnings = income - expenses`
inside equity (`FinancialStatementModels.kt`, `accounting-foundation.md`, "Unclosed earnings").
That is correct arithmetic. After a year-end it is misleading in three ways:

1. *Current earnings* is profit since inception, not profit for the current year.
2. No account holds the retained earnings of closed years, so the reserve a regulator, an auditor
   or a dividend decision reads is not visible on its own.
3. A trial balance taken after a year-end still shows last year's income and expense balances.

The pieces a close needs already exist:

| Already in place | Where |
| --- | --- |
| Periods close in order: the previous period must be `CLOSED` (locked `FOR SHARE` after the period's own lock) | `FiscalPeriodCloseReadinessPolicy` |
| Nothing posts into a `CLOSED` or `LOCKED` period, not even with break-glass | `PostingPeriodResolver.requireOpen` |
| Every journal goes through one engine and balances at commit | `PostingEngine`, `V46` |
| Balances carry forward continuously from inception, with no per-year reset | `gl_account_daily_balance` (`V14`) |
| A year is derived as closed when every period is closed | `FiscalYearStatus.derive` |
| A close may be a request and a second person's approval | `V47`, ADR 0048 |

Three things are missing:

- an account that holds retained earnings;
- a journal that moves the year's earnings into it;
- a rule for what a reopen does to that journal.

There is no system-actor posting path, and none is wanted (`AccountingControls` refuses the
sentinels).

## Decision

### 1. A year-end close is the close of the year's final period, not a separate act

Closing the period whose `end_date` is the fiscal year's `end_date` **is** the year-end close. In
the same transaction, under the same exclusive period lock, it:

1. checks the readiness rules (decision 4);
2. posts the closing journals (decision 3);
3. runs the `CLOSE` transition.

The year still carries no status. "Closed" stays derived from its periods, as `V6` and CLAUDE.md
require. A year-end close has no state machine of its own, so there is no second lock protocol to
keep in step with the period's.

It reuses `fiscal_period.close`. With
`require_maker_checker_for_period_close` on, the year-end close inherits ADR 0048 unchanged: the
approver's `CLOSE` posts the closing journals. No new permission code is added.

*Rejected:* a fiscal-year FSM with its own `close` and `reopen`. It would store a status that
CLAUDE.md says is derived. It would also need a second lock that has to be ordered against the
period lock. And it adds a fifth act for administrators to learn without controlling anything the
final period's close does not already control.

### 2. One designated retained-earnings account per tenant, on the account itself

`gl_account` gains `designation TEXT NULL` with the following constraints. The column is shared
with [ADR 0050](0050-per-account-currency-and-declared-exchange-rates.md)'s `FX_ROUNDING`, and
was named `equity_designation` here until ADR 0050 proposed a second value:

- `CHECK (designation IN ('RETAINED_EARNINGS', 'FX_ROUNDING'))`, or this ADR's value alone if
  it migrates first;
- a CHECK that a `RETAINED_EARNINGS` account has `account_class = 'EQUITY'`,
  `account_usage = 'POSTABLE'`, `is_contra_account = FALSE` and `is_control_account = FALSE`. `V9` does not stop an equity
  account from being a control account, and a control-account leg needs a sub-ledger position
  (`PostingLegsPolicy.requireSubledgerPosition`), which the closing journal's leg does not carry.
  Manual reserve transfers are refused on a control account as well. `ChartOfAccountsService`
  refuses the combination first, so a designation that could never be posted to is never
  approved;
- a partial unique index `(organisation_id, designation) WHERE designation IS NOT NULL AND
  status <> 'CANCELLED'`.

This copies the `V11` precedent: one control account per class.

The designation is set on a `DRAFT` and approved with the account, through the GL account's
existing maker-checker. Once the account is `ACTIVE`, the designation cannot change. Deactivating
the designated account is refused (`accounting.retained_earnings_account_in_use`). Moving retained
earnings to another account is rare and needs its own design. It is deferred (owner decision 5).

*Options considered:*

| Option | For | Against |
| --- | --- | --- |
| **A. A column on `gl_account` (recommended)** | Has a foreign-key home. Unique per tenant in the database. Approved by the account's own maker-checker. | One migration on a small configuration table |
| B. A tenant setting naming an account code | No schema change | Tenant settings are single-step (no second actor). No foreign key, so a code can name a cancelled or deactivated account. |
| C. Reuse `control_subledger_kind` | No new column | A control account refuses manual journals and is reconciled against a sub-ledger, and retained earnings is neither. Dividends and statutory appropriations are manual journals into it. |

### 3. The closing journal is a real journal of a new type, `CLOSING`

`chk_journal_entry_type` widens to `('STANDARD', 'MANUAL', 'REVERSAL', 'CLOSING')`. A new CHECK
requires `entry_type <> 'CLOSING' OR source_module = 'accounting'`.

The closing journal has these properties:

- **Posting date:** the year's `end_date`.
- **Period:** the final period, while it is still `OPEN` and under its exclusive lock.
- **Posting path:** it goes through `PostingEngine` with a `LegProvider` that reads, as of
  `end_date`, the signed functional balance of every `INCOME` and `EXPENSE` account. How the
  closing journal gets past the engine's caller-facing gates is decision 3a.
  - Each non-zero balance gets one line on the opposite side.
  - One balancing line goes to the designated retained-earnings account, **only when the scope's
    net earnings are not zero**. In a break-even year the clearing lines already balance, and a
    zero line is refused by `MoneyPolicy.requireSettled` and `chk_journal_line_amount`.
  - A scope with no non-zero income or expense balance gets no journal.
- **Number of journals:** one per branch scope (`branch_key`) **and transaction currency** (owner
  decision 2), so each branch's ledger stays balanced, a branch-scoped balance sheet stays right,
  and both `amount` and `functional_amount` of every income and expense account reach zero.
- **Source reference:** `fiscal-year-close:<year id>:<branch key>:<currency>:<n>`, where `n`
  counts that year's closes. Its idempotency comes from `uq_posting_request_source`.
- **Who posts it:** the actor who closes the final period (or the approver, decision 1). It is
  never the system actor.

Because each closing journal zeroes the balance *as it then stands*, a re-close after a reopen
posts only the difference. If nothing changed, it posts no journal (decision 5).

`journal.reverse` refuses a `CLOSING` journal (`accounting.closing_journal_not_reversible`). Only
the year-end close writes them.

*Options considered:*

| Option | For | Against |
| --- | --- | --- |
| **A. Real `CLOSING` journals (recommended)** | The general ledger shows the close. The trial balance and the daily-balance projection need no special case. An auditor can trace the reserve to a journal. | Widening a CHECK on `journal_entry`, a hot table, needs `NOT VALID` then `VALIDATE` |
| B. A virtual close: reporting derives retained earnings as the earnings before the current year's start, and posts nothing | No journal, no migration on `journal_entry` | The general ledger and the trial balance never show the close. Every reader of balances has to repeat the derivation. Under C below, a regulator's general-ledger extract would not tie to the balance sheet. |
| C. A `STANDARD` journal told apart by its source reference | No CHECK change | Reporting would identify closing journals by parsing a string, which is exactly the kind of classification CLAUDE.md asks to keep in the schema |

### 3a. Closing journals enter the engine by one internal path, with three stated exceptions

Three of the engine's gates protect a caller posting on its own behalf. A year-end close is not
such a caller, and each gate would refuse an ordinary close:

| Gate | Why it would refuse a year-end close |
| --- | --- |
| `PostingPeriodResolver.lockAndValidate` requires the break-glass `journal.post_prior_period` for a posting date before the business date | A close normally runs after the year-end, so `end_date` is before the business date. The default `ACCOUNTING_APPROVER` holds `fiscal_period.close` but deliberately not the break-glass code |
| `PostingEngine.reconcileContext` refuses a claimed branch other than the request's selected branch | One close posts a journal into every branch scope that has earnings |
| `requireTenantPostable` refuses a branch that is not postable | A suspended or closed branch can still hold earnings for the year, and they must be cleared |

**Decision:** a single accounting-internal entry, `YearEndClosePosting`, posts the closing
journals. Only `FiscalPeriodLifecycleService`'s final-period close may call it, enforced by an
architecture rule in the shape of `ScheduledProofRuleTests`. It goes through the same engine, with
three exceptions and nothing else:

1. **The period.** The final period is the one the close already holds `FOR UPDATE` and has found
   `OPEN`. The close supplies it, and the resolver's backdate check is not asked. The authority is
   `fiscal_period.close` plus the readiness policy (and ADR 0048's second person when the switch
   is on). This changes the permission contract, explicitly: **`fiscal_period.close` on a final
   period authorises that year's closing journals, and nothing else dated before the business
   date.** `journal.post_prior_period` is unchanged for every other posting.
2. **The branch.** The branch of each journal comes from the ledger (the scopes with earnings),
   not from a caller's claim. `reconcileContext` still checks the tenant and the actor against the
   ambient request; only its branch rule is not applied. The composite foreign keys keep every
   branch inside the tenant.
3. **Branch postability.** It is not asked for a `CLOSING` journal. Organisation postability is
   still asked.

Account eligibility (#357) is relaxed in the same way for the clearing lines only: an income or
expense account that is `INACTIVE` at close time but had a balance at `end_date` (deactivation
reads today's balance, not the year-end one) is still cleared. The retained-earnings line requires
the designated account to be `ACTIVE` (decision 4).

*Options considered:*

| Option | For | Against |
| --- | --- | --- |
| **A. One internal entry with three stated exceptions (recommended)** | Ordinary postings keep every gate. The exceptions are written down, tested and reachable from one caller. | A second door into the engine, which the architecture rule must keep to one caller |
| B. Require `journal.post_prior_period` for a year-end close | No engine change | It turns the routine annual close into a break-glass act. No non-admin role may hold the code, so a tenant's accountant could never close a year. It does not solve the branch gates either. |
| C. Date the closing journals on the business date, in the next open period | No backdate exception | The close would land in the wrong year: the closed year's income and expense accounts would never reach zero at its own `end_date` |

### 4. Readiness for a final period adds two blocking rules

`FiscalPeriodCloseReadinessPolicy` adds two rules for a final period only. Both are read under the
period's exclusive lock:

- **Every other period of the year is `CLOSED` or `LOCKED`.** Not only the previous one: a
  reopened period in the middle of the year would otherwise let earnings move after the close. The
  final period itself is still `OPEN` while readiness runs, before the `CLOSE` transition. `LOCKED`
  counts as closed, as it does in `FiscalYearStatus` and `requirePreviousClosed`.
  The refusal is `accounting.fiscal_year_has_open_period`.
- **An `ACTIVE` designated retained-earnings account exists.** The refusal is
  `accounting.retained_earnings_account_missing`.

So that the second rule is not first met at the year-end, close-of-business readiness gains a
`WARN` check, `retained_earnings_account_designated`, from 60 days before the end of a tenant's
current fiscal year until it has an `ACTIVE` designated account (owner decision 4). A tenant with
no fiscal year is exempt from this check (`next_business_date_period_open` exempts only one
with no approved GL account either, #437).

The proof computed under the lock records, on the `CLOSE` transition-log row as `closeProof`
already does:

- the closing journal ids;
- the number of income and expense accounts each journal zeroed.

It records no amounts in `audit_event`, whose allow-list forbids them. The amounts are in the
journals.

### 5. Reopen: the final period first, and no reversal

Two rules make a stale closing journal impossible without hand-written SQL:

- **A non-final period of a year whose final period is `CLOSED` or `LOCKED` cannot be reopened**
  (`accounting.fiscal_year_closed`). Reopen the final period first. Today a reopen does not look
  at later periods. This is the one new restriction on it.
- **Reopening the final period reverses nothing.** The retained-earnings account keeps the earlier
  close. Adjustments posted while the period is open appear as *current earnings* on the balance
  sheet, which is what they are. The next close of the final period posts only the remaining
  balance (decision 3).

Not reversing on reopen means a reopen and re-close with no adjustment between them leaves the
ledger exactly as it was. It also means a reopen, which is a break-glass act, posts no journal.

*Rejected:* reversing the closing journals on reopen and posting fresh ones on re-close. It
doubles the journals for every reopen, and the reversal would need its own exception to
`journal.reverse`'s separation of duties.

### 6. Reporting

- **Balance sheet: no code change.** `currentEarnings` becomes earnings since the last close,
  exactly as the `BalanceSheet` KDoc predicted, because the income and expense accounts are zero
  at each closed year-end.
- **Income statement: excludes `CLOSING` journals** from its movements. Otherwise the statement of
  a final period, or of a whole year, would show nil earnings. The closing lines in a window are
  few (one journal per branch scope and currency per close). The reporting port reads them from
  `journal_line` joined to `journal_entry` and subtracts them from the projection-backed movements.
  There is no `entry_type` column on `gl_account_daily_balance`, and none is added.
- **Trial balance: post-closing by default.** It reads balances, and the balances include the
  close. A pre-closing trial balance is an option on the same query (owner decision 3).

### 7. Opening balances carry forward with no opening journal

Balances are continuous from inception (`V14`):

- After a close, a balance-sheet account's balance on the first day of the next year is its
  balance on the last day of the previous one.
- An income or expense account's balance on that day is zero.

An opening-balance journal would be a second record of the same number, so none is posted. This
covers carrying balances forward between years. A tenant migrating from another ledger still
loads its opening position by manual journal, as today.

### 8. A detector for what the schema cannot refuse

The nightly `accounting-proof-sweep` gains a proof: **every year whose final period is `CLOSED`
or `LOCKED` has zero income and expense balances at its `end_date`**, per branch scope. Decision 5
makes this true through the application. The proof detects what the owner role can write past it,
as #361's journal proof does for the commit-time check.

### 9. One migration

When implemented, one migration (the next free number) carries:

- `gl_account.designation` (or, if #122's migration created it first, the `RETAINED_EARNINGS`
  value and its shape CHECK), its CHECKs and its partial unique index (`gl_account` is a
  small configuration table, built in a transaction under a 5 s lock timeout, the `V45`
  precedent);
- the widened `chk_journal_entry_type` and the new `CLOSING` source-module CHECK on
  `journal_entry`, each added `NOT VALID` and then `VALIDATE`d.

The weaker lock only helps if a **commit separates the two steps**. `ALTER TABLE ... ADD
CONSTRAINT` takes `ACCESS EXCLUSIVE`, and PostgreSQL holds it until the transaction ends, so a
`VALIDATE` in the same transaction scans under it anyway. That is the lock retention `V40`'s "How
it runs" section documents. The migration is therefore **non-transactional**: a
`V<N>__….sql.conf` holding `executeInTransaction=false`, the `V25`-`V28` convention. Each
statement commits on its own:

1. one `ALTER TABLE public.gl_account` carrying the column and both CHECKs, under a 5 s lock
   timeout;
2. the partial unique index on `gl_account`;
3. one `ALTER TABLE public.journal_entry` that drops the old type CHECK and adds the two new ones
   `NOT VALID`. `ACCESS EXCLUSIVE` is held only for the catalogue change, under a 5 s lock timeout;
4. `VALIDATE CONSTRAINT` for each, under `SHARE UPDATE EXCLUSIVE`, which does not block reads or
   postings.

Every step is guarded (`IF NOT EXISTS`, or a catalogue check in a `DO` block), so a migration
that fails part-way is re-run rather than repaired by hand. Between steps 3 and 4 new rows are
already checked, because a `NOT VALID` constraint applies to every new row. Splitting the work
into two migrations would also put a commit between the steps, but #370 allows at most one.

It adds no table, no trigger, no permission and no grant. `gl_account` already grants the
application role `UPDATE`, and `journal_entry` stays `SELECT, INSERT`.

## Owner decisions

The owner answered on 2026-12-09, choosing the recommended option each time.

1. **Start date: open.** The first production tenant and its fiscal year-end month set the latest
   start (three months before). Still unanswered on #370; it schedules the work and changes no
   decision here.
2. **Foreign-currency income and expense lines: A.** One closing journal per branch scope **and
   transaction currency**, so both `amount` and `functional_amount` of every income and expense
   account reach zero (`V40` required every line of a journal to carry its header's currency; ADR
   0050 lifted that in `V48`, and the split stands as decided).
   Rejected: B, functional currency only, which would leave foreign-currency amounts on closed
   accounts. A tenant with no foreign-currency account (ADR 0050, #122) still has one currency and
   one journal per branch scope.
3. **A pre-closing trial balance: A.** The trial-balance query gains `exclude_closing_journals`,
   reusing the income statement's subtraction (decision 6). Post-closing stays the default.
   Auditors usually ask for both at a year-end.
4. **Tenants with no designated account when this ships: A.** Decision 4 blocks their final-period
   close, and a `WARN` readiness check reports the missing designation from 60 days before the
   year-end. Rejected: a property that turns the close off, which lets a tenant reach a second
   year with earnings still unclosed. Shipping three months ahead is what makes A safe.
5. **Moving retained earnings to another account: deferred** (decision 2). It is needed only if a
   tenant restructures its chart of accounts after its first close.
6. **Statutory appropriations** (a reserve transfer, dividends): **out of scope for #370.** They
   are ordinary manual journals out of retained earnings in the new year.
7. **The permission contract of decision 3a: A.** `fiscal_period.close` on a final period
   authorises that year's closing journals, which are dated before the business date, without
   `journal.post_prior_period`. The readiness policy and ADR 0048's second person still apply.
   Rejected: requiring the break-glass code, which no non-admin role may hold and which would make
   every year-end close an administrator act.

## Consequences

- *Current earnings* means earnings since the last close, and retained earnings has an account a
  report and an auditor can read.
- A tenant must designate one retained-earnings account before its first year-end.
- A mid-year reopen of a closed year must start from the final period. Today it can start
  anywhere.
- The income statement reads one more small query: the closing lines in its window.
- One non-transactional migration, on a small table and a hot one. The hot one is changed
  without an `ACCESS EXCLUSIVE` scan.
- The engine gains one internal entry, with three exceptions to its caller-facing gates (the
  backdate permission, the branch claim and branch postability), reachable only from the
  final-period close. `fiscal_period.close` on a final period authorises that year's closing
  journals.
- The proof sweep gains one proof.
