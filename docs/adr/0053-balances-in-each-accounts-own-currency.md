# ADR 0053: Balances In Each Account's Own Currency

## Status

**Accepted** (2026-12-13) for #443, under epic #55. This record and the ERD section it adds were
the design; the stack in "Implementation PR stack" has landed (`V51`, the build and proofs, the
account ledger and its `v2` cursor, the trial balance and its export, the balance sheet and
`GET /api/v1/accounting/gl-accounts/{id}/balance`). The owner made two decisions before it was
written and settled the six questions it could not settle from the code (see "Owner decisions"
and "Owner questions"): each recommendation was taken.

Date: 2026-12-13

Builds on:

- [ADR 0027](0027-derived-balance-projection-and-its-build-trigger.md), the daily-balance
  projection, its build, its checkpoint rule and its proofs;
- [ADR 0050](0050-per-account-currency-and-declared-exchange-rates.md), one currency per account
  and declared rates;
- [ADR 0051](0051-accounting-rest-api-surface.md), the report API, money on the wire (D5), branch
  authorisation (D9) and the sealed ledger cursor;
- [ADR 0019](0019-accounting-money-representation-and-rounding.md), money and rounding.

Amends ADR 0050 decision 10's "Reports" bullet, which deferred a transaction-currency balance per
account "with revaluation": this record delivers it first, and revaluation (#445) reads it. Amends
ADR 0027's "keyed by functional currency" by adding a second set of amounts to the same key.

## Context

Since #122 an account holds exactly one currency (`gl_account.currency_code`, `V48`), and a line is
in its account's currency (`fk_journal_line_account_currency`). Every balance the ledger serves is
still functional only:

| Read | What it sums today | Where |
| --- | --- | --- |
| The daily-balance build and rebuild | `functional_amount` per direction | `JooqDailyBalanceStore.movementsFrom`, `movementsForAccountFrom` |
| The per-account as-of read | the projection's `closing_signed_functional` plus `signed_functional_amount` | `DailyBalanceReader`, `signedMovement` |
| The tenant-wide as-of read (trial balance, balance sheet) | as above, per account | `LedgerBalanceSnapshot`, `JooqReportingAdapters` |
| The account ledger | each line's functional debit or credit, and a functional running balance in the sealed cursor | `LedgerReportingService.accountLedger`, `LedgerPageCursors` |
| The drift and opening-chain proofs | `functional_amount`, grouped by `functional_currency_code` | `JooqDailyBalanceStore.drift`, `openingChainBreaks` |

Nobody can ask "what does the USD nostro hold in USD?" without summing `journal_line.amount` by
hand. The only code that does is `TransactionCurrencyPositionQuery`, a journal scan asked under the
account's lock at deactivation.

What the code says about the projection, read for this record:

1. **`gl_account_daily_balance.currency_code` holds the functional currency.** The build never reads
   a line's currency: `seriesAffectedBetween`, `journalSeriesOf` and `movementsForAccountFrom` stamp
   the tenant's frozen functional currency, read once per build, onto every key. `V14`'s column
   comment says so ("Never the transaction currency"). The drift proof groups the journal side by
   `functional_currency_code` and joins it to `currency_code`.
2. **One account has rows in one `currency_code` only**, because a tenant has one functional
   currency, frozen at its first posting (#121). Since `V48` an account also has exactly one
   **own** currency, so one account's rows carry one functional and one own currency, and the two
   are equal exactly when the account is in the functional currency.
3. **The build is index-only.** `idx_journal_line_account_date` is `(organisation_id,
   gl_account_id, posting_date, id) INCLUDE (direction, functional_amount, branch_id,
   journal_entry_id)`. `amount` is not in it, so a `SUM(amount)` fetches the heap for every line it
   reads. `AccountingQueryPlanTests` asserts the index-only plan with a block budget.
4. **A functional-currency line converts at par** (`chk_journal_line_same_currency_identity`,
   `V40`): `amount = functional_amount` and `exchange_rate = 1`. So for a functional-currency
   account the own-currency balance **is** the functional balance, line by line.
5. **The scheduled proof sweep proves the projection of control accounts only**
   (`ControlAccountScheduledProof`), and a control account must be in the functional currency
   (ADR 0050 decision 10). As things stand, nothing would ever prove a foreign account's
   own-currency figures on a schedule.
6. **The checkpoint rule is currency-agnostic.** `ProjectionCheckpointRule` places the checkpoint
   by business dates and posting dates; it never reads an amount. An own-currency figure read as
   "checkpoint plus bounded delta" needs no change to the rule, only a second sum on each half.

The issue offered two shapes: a column on the projection, or readers that sum `amount` within the
checkpoint-plus-delta model. The owner chose the column (owner decision 1). Summing `amount` from
the journal alone would put a foreign account's as-of read back on a scan from inception, the cost
ADR 0027 exists to remove, and a checkpoint-plus-delta read of `amount` needs a checkpoint that
carries an `amount` balance, which is the column.

## Decision

### 1. The projection carries a second set of amounts, in the account's own currency

`gl_account_daily_balance` gains six columns. Five mirror the functional ones, with
`_account_currency` where they say `_functional`:

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `account_currency_code` | `CHAR(3)` | no | The account's own currency, `gl_account.currency_code`. Equal to `currency_code` exactly when the account is in the functional currency |
| `opening_signed_account_currency` | `NUMERIC(23, 6)` | no | This key's closing own-currency balance on its previous row, carried forward; `0` when the key has no earlier row |
| `debit_account_currency` | `NUMERIC(23, 6)` | no | Sum of `amount` over the day's `DEBIT` lines |
| `credit_account_currency` | `NUMERIC(23, 6)` | no | Sum of `amount` over the day's `CREDIT` lines |
| `movement_signed_account_currency` | `NUMERIC(23, 6)` | no | **Generated**, `debit_account_currency - credit_account_currency` |
| `closing_signed_account_currency` | `NUMERIC(23, 6)` | no | **Generated**, `opening_signed_account_currency + debit_account_currency - credit_account_currency` |

`NUMERIC(23, 6)`, as `journal_line.amount` and every functional column. The suffix names the
currency, not the account, so `debit_account_currency` reads as "debit, in the account's currency"
and cannot be mistaken for an account id.

**`currency_code` keeps its meaning** (the functional currency) and its place in
`uq_gl_account_daily_balance_key`. Renaming it would rename the grain, every reader and the
operator proof, for no gain. Its comment is restated to name the new column beside it. The key gains
no column: `account_currency_code` is functionally dependent on `gl_account_id`.

**The invariant, stated once:** every row of one account carries one `currency_code` (the tenant's
functional currency) and one `account_currency_code` (the account's), and its own-currency figures
are the sums of its lines' `amount`, as its functional figures are the sums of `functional_amount`.

### 2. A functional-currency account stores its own-currency figures, equal to the functional

Rejected: `NULL` own-currency columns on a functional-currency account, read as "use the functional
ones". Every reader would then carry a branch on the account's currency, and every report would ask
the chart which accounts are functional before it could read a row. A `NULL` would also make the
`NOT NULL` movement check impossible, so a missing own-currency figure would look like a
functional account.

Storing them keeps every reader uniform (`closing_signed_account_currency` is always the answer)
and costs four numbers per row of a table that is sparse by design. The equality is **pinned by the
schema**, not trusted:

- `chk_gl_account_daily_balance_same_currency_identity`:
  `CHECK (account_currency_code <> currency_code OR (opening_signed_account_currency =
  opening_signed_functional AND debit_account_currency = debit_functional AND
  credit_account_currency = credit_functional))`. The projection's mirror of `V40`'s
  `chk_journal_line_same_currency_identity`;
- `fk_gl_account_daily_balance_account_currency`: `FOREIGN KEY (organisation_id, gl_account_id,
  account_currency_code) REFERENCES gl_account (organisation_id, id, currency_code)`, onto `V48`'s
  `uq_gl_account_currency_key`. It **replaces** `fk_gl_account_daily_balance_account`, as `V48`'s
  `fk_journal_line_account_currency` replaced `fk_journal_line_account`: one key says both that the
  account is the tenant's and that the row's own currency is the account's. A projection row exists
  only for an account with lines, whose currency `V48` has already frozen, so the key forbids
  nothing that is allowed today;
- `chk_gl_account_daily_balance_account_currency`: the schema's `^[A-Z]{3}$` regex;
- `chk_gl_account_daily_balance_account_currency_debit` and `..._credit`: `>= 0`, as the
  functional pair (direction carries the sign, `INV-3`);
- `chk_gl_account_daily_balance_account_currency_movement`:
  `CHECK (debit_account_currency > 0 OR credit_account_currency > 0)`, sparseness from the
  own-currency side. Every line has `amount > 0`, so a row with a line moves in both currencies.

The functional currency is the organisation's, which no `CHECK` can read. The identity check
therefore compares the row's two codes, and the build writes `currency_code` from the tenant's
frozen functional currency as it does today.

### 3. The build reads `amount` only for a foreign-currency account

The build and the rebuild recompute a series exactly as ADR 0027 says. The one difference is where
the own-currency sums come from:

- **A functional-currency account** (the overwhelming majority): the build reads the journal as
  today, index-only, and writes each functional figure into both column sets. No new read, no heap
  fetch, and `AccountingQueryPlanTests`' block budget for the build is unchanged. This is exact by
  `chk_journal_line_same_currency_identity`, and the identity CHECK refuses a row where it is not.
- **A foreign-currency account**: the movement read adds `SUM(amount) FILTER (WHERE direction =
  'DEBIT')` and its credit twin. That read fetches the heap for each of the account's lines in the
  rebuilt range, bounded by account and date as every build read is. The opening of a series with no
  previous row (`signedBalanceBefore`) gains the own-currency twin,
  `SUM(CASE WHEN direction = 'DEBIT' THEN amount ELSE -amount END)`; `journal_line` has no generated
  signed amount column, and adding one would rewrite the ledger's largest table.

The build already holds the chart lookup (`GlAccountStore`). `rebuildAccount` reads the account's
currency once per account it rebuilds and picks the read. `BalanceKey` keeps `currencyCode` as the
functional currency. `DailyBalanceRow` and `DailyMovement` gain the account currency and the three
own-currency amounts.

New hand-written SQL qualifies every table with `public.` and every function with `pg_catalog.`
(`V44`, #405).

### 4. Reads stay a checkpoint plus a bounded delta, under the one rule

`ProjectionCheckpointRule` is unchanged and stays the one implementation
(`CheckpointRuleOnceRuleTests`).
An own-currency as-of balance is the checkpoint row's `closing_signed_account_currency` plus the
signed `amount` of the account's lines after it, up to the as-of date. The two halves are disjoint
by the same argument ADR 0027 decision 4 makes, because the checkpoint date does not depend on the
amounts read.

- **The checkpoint half is free.** The `LATERAL` probe and the per-key read already fetch the row
  for `closing_signed_functional`; `closing_signed_account_currency` is on the same tuple.
- **The delta half** of the tenant-wide read touches `amount` for a foreign account only. A
  functional account's own-currency delta is its functional delta (decision 2). The per-account
  read (`DailyBalanceReader`) always sums `amount` in the same scan that sums the functional
  amount, which costs nothing extra for one account and needs no foreign-or-not decision. The
  tenant-wide read (`LedgerBalanceSnapshot`) issues
  its existing index-only delta for the whole chart, plus one bounded read of `amount` restricted to
  the tenant's foreign-currency accounts (`gl_account_id = ANY(...)`), and only when the tenant has
  any. A tenant with none pays nothing.
- `DailyBalanceReader` (the per-account read behind the ledger's opening and the account balance
  route) returns both figures from one checkpoint.

`LedgerBalanceSnapshotIntegrationTests` is the oracle that ties the per-account and the tenant-wide
reads to a sum taken straight off `journal_line`. It gains an own-currency oracle,
`SUM(CASE direction ... amount ...)`, run over every scenario it already has (a posting backdated
onto a projected day, a straggler behind the watermark, branch and head office, late arrivals) for
a foreign account. That is the defence against a second implementation of the composition, as it
is today for the functional one.

### 5. Rounding and scale: there is none to do

Every `amount` was settled at its currency's minor unit when it was posted
(`MoneyPolicy.requireSettled`). A sum of settled amounts is settled, so the projection and every
read add exactly and round nothing: an own-currency balance never passes through a rate. The value
is stored and served at the column's scale 6, like every functional amount (ADR 0051 D5: the read
model's value, `toPlainString()`, never rescaled), so `JPY 1500` reads `"1500.000000"`.

`NUMERIC(23, 6)` holds 17 integer digits. A weak currency's balance is larger in its own units than
in a strong functional currency's, but `10^17` of any currency in circulation is beyond any
account's balance. An overflow is not silent: the build fails with `22003` and leaves the
projection as it was (one transaction per build, ADR 0027).

### 6. The proofs cover the new columns, and the sweep proves foreign accounts

- **The drift proof** (`JooqDailyBalanceStore.drift`) already fetches the heap: it groups by
  `functional_currency_code`. Its journal side adds the two own-currency sums and groups by the
  line's `currency_code`; its stored side adds `account_currency_code` and the two own-currency
  columns; the join adds `account_currency_code = currency_code` (the line's); the disagreement adds
  two disjuncts. A row whose functional figures agree and whose own-currency figures do not is a
  drift row, and so is a line in a currency the row does not name. `ProjectionDrift` gains the
  own-currency pair on both sides.
- **The opening-chain proof** adds the own-currency chain: each row's
  `opening_signed_account_currency` equals the previous row's `closing_signed_account_currency`,
  and the earliest row of a key opens at zero, the anchor ADR 0027 explains. One window function
  over the same rows; no journal access.
- **The operator proof** (`proveAccount`, `proveOpeningChain`, `reconciliation.view`) and the
  operator `rebuild` (`reconciliation.run`) take any account, so they reach the new columns with no
  new entry point.
- **The scheduled sweep** (`accounting-proof-sweep`) gains one step: after the control accounts, it
  runs the drift and opening-chain proofs for every **foreign-currency** account, over the same
  window, with no reconciliation (a foreign account is never a control account). It reports
  `foreignAccounts` and `foreignProjectionUnsound` (with the drift and break counts), and a `WARN`
  names the account. Without it nothing would prove the new figures unless a person asked (context
  point 5). Owner question 3.

### 7. The migration fills the columns in one transaction, from the journal

The next free migration (`V51`, after #419's `V50`; take the next free number when it lands) is
**transactional**, with `SET LOCAL lock_timeout = '5s'`, the `V40`/`V48` precedent:

1. **Preconditions, asserted in-file.** The table exists and none of the six columns does; every
   row's `currency_code` is its organisation's `base_currency_code`.
2. `ADD COLUMN` the four stored columns, nullable.
3. **Backfill.** `account_currency_code` from `gl_account.currency_code`. Then:
   - **a row whose account is in the functional currency** copies its three functional figures.
     Exact, by `chk_journal_line_same_currency_identity`, and true even of a row that has drifted
     from the journal: its functional and own-currency figures are then wrong together, and the
     proof and the rebuild treat them together;
   - **a row of a foreign-currency account** takes its day's debit and credit as the sums of
     `amount` over that key's lines on that `posting_date`, and its opening as the signed sum of
     `amount` over the key's lines dated before it. Exact, because every line of the account is in
     its one currency (`fk_journal_line_account_currency`).
4. **Refuse to backfill a projection that already disagrees with the journal**, for a foreign
   account only: a row whose day the journal holds a different number of lines (`line_count`) or
   different functional debit or credit sums (`debit_functional`, `credit_functional`), or whose
   `opening_signed_functional` differs from the signed functional sum of the key's lines dated
   before it, raises, naming the account, the branch and the date, and saying the remedy: run the
   operator
   rebuild for that account (`reconciliation.run`), then migrate again. A rebuild is the documented
   repair of a derived table, not an accounting decision, but figures derived from the journal
   beside stale functional ones would make a row that is wrong in one currency and right in the
   other. Owner question 6. **The same refusal covers a journal day of a foreign account that lies
   behind a later projected row but has no row of its own** (implementation note, #443): the
   later row's recorded opening would then include that day's movement, so a backfill that
   derives the openings from the journal could not leave the own-currency chain continuous, and
   when the day nets to zero functionally but not in the account's currency the functional
   comparison above cannot see it. The message names the account, branch and date, and the remedy
   is the same rebuild.
5. `SET NOT NULL`; `ADD COLUMN` the two generated columns; the CHECKs and the replacing foreign key
   of decision 2 (which validate every row); the restated comments.
6. **Postconditions, asserted in-file:** no `NULL`; each functional-account row equals its
   functional figures (the CHECK already proves it); each foreign key's own-currency opening chain
   is continuous and its earliest row opens at zero.

Not idempotent: one transaction, applied once (the `V40` precedent).

**Lock profile.** `ADD COLUMN ... GENERATED ALWAYS AS ... STORED` rewrites the table under
`ACCESS EXCLUSIVE`, and the backfill writes every row. The table is a projection, not on the
posting path: while the migration runs, reports, reconciliation runs, the as-of reads and the build
wait, and postings do not. It is not the `V25`-`V28` case: no index is added (the key is unchanged
and no read needs a new one), so the `CONCURRENTLY` convention does not apply. Today the table is
small: foreign-currency postings exist only since #122's engine change, and production has no
tenant. At the design envelope it grows to millions of rows, and the rewrite would then block
reports for minutes, which is why, like `V48`, this should land before the first production tenant.
If it does not, the migration PR switches to nullable columns, a batched backfill and `NOT VALID`
checks validated in a later non-transactional migration, and records why.

Rejected: **backfill by rebuild.** The operator rebuild runs in the application, per account, needs
an actor and a reason and writes an evidence row each time. Until every account had been rebuilt,
the columns would be `NULL` and every reader would need the branch decision 2 rejects. A migration
fills them atomically and leaves no window.

**Privileges are unchanged.** `gl_account_daily_balance` is written by the build through the
application role, which holds `SELECT, INSERT, UPDATE, DELETE` on it from `V42`'s default privileges
(it is in `ApplicationRolePrivilegesTests`' map with that set, and not in
`NarrowedTablePrivileges`).
Table-level grants cover added columns, and a generated column cannot be written by anyone. The
test's entry does not change; the migration asserts the grant is unchanged.

**Rolling deploy.** An instance of the previous release builds rows without the new columns, so
its insert fails `NOT NULL` (`23502`) after the migration. The build is one transaction, so the
failure leaves the projection as it was; JobRunr retries it, and an instance of the new release
picks it up, or the next build's trailing re-scan covers the day. Reads by an old instance are
unaffected (they select only functional columns). Owner question 5.

### 8. The API adds own-currency figures beside the functional ones

Every field is **additive**: nothing is renamed or removed, and an existing client sees the same
values. Money follows ADR 0051 D5 as that change settled it: **flat per-line string fields** beside
a currency code, `toPlainString()` of the read model's value, typed `string` in OpenAPI, and not a
nested `MoneyDto` (a nested object would repeat the currency on every field or hide which currency
a total is in). Every `*_signed` field is debit positive, as today.

**Every report names its functional currency.** The trial balance, the account ledger page and the
balance sheet gain a report-level `functional_currency_code`, and the description of every existing
amount and total says "in the functional currency". Totals stay functional only: a sum across
accounts in different currencies adds incompatible units, so no own-currency total exists anywhere.

**Every line carries its account's currency, functional accounts included** (owner question 2).
`account_currency_code` is always present, and for a functional-currency account the own-currency
fields equal the functional ones. A client then never needs the chart or the tenant's functional
currency to read a line, and never meets a `null` that might mean "zero" or "not applicable".

| Where | New fields |
| --- | --- |
| Account ledger page (`AccountLedgerPageResponse`) | `functional_currency_code`, `account_currency_code`, `account_currency_opening_signed`, `account_currency_closing_signed` |
| Account ledger line (`LedgerMovementResponse`) | `account_currency_debit`, `account_currency_credit` (the line's `amount` on its side, `"0"` on the other, as `debit`/`credit` are today), `account_currency_running_balance_signed` |
| Trial-balance report (`TrialBalanceResponse`) | `functional_currency_code` |
| Trial-balance line (`TrialBalanceLineResponse`) | `account_currency_code`, `account_currency_opening_signed`, `account_currency_debit_movement`, `account_currency_credit_movement`, `account_currency_closing_signed` |
| Balance sheet (`BalanceSheetResponse`) | `functional_currency_code` |
| Balance-sheet line (`FinancialStatementLineResponse`, balance sheet only) | `account_currency_code`, `account_currency_signed_amount`, `account_currency_amount` (as the statement presents it, the sign rule of `amount`) |
| Account balance (new, decision 9) | `account_id`, `branch_id`, `as_of_date`, `functional_currency_code`, `balance_signed`, `account_currency_code`, `account_currency_balance_signed` |

**What a line is shown for.** Two report filters read a zero functional figure as "nothing to show",
and a foreign account can hold its own currency at a zero functional balance (bought at one rate and
partly sold at another: the residue is unrealised FX, ADR 0050 decision 10). So:

- a trial-balance line is dormant only when **both** openings are zero and it did not move (a line
  that moves in one currency moves in both, since every line has `amount > 0` and
  `functional_amount > 0`);
- a balance-sheet line is shown when **either** balance is non-zero.

Such a line adds zero to the functional totals, so neither change can unbalance a report or its
proof.

**Not changed.** The income statement: every income and expense account is in the functional
currency (ADR 0050 decision 10), so it has no foreign line; #445, which lifts that rule, revisits
it. The roll-up: a subtree total across currencies has no own-currency meaning. Journal detail:
it already shows each line's currency, amount and rate (#122).

### 9. The account's own balance is a report read beside its detail

The owner asked for the current own-currency balance on the GL account detail. `GET
/api/v1/accounting/gl-accounts/{id}` is a configuration read gated by `gl_account.view`, and a
balance is a report figure: putting it on that response would let every `gl_account.view` holder
read balances that `accounting_report.view` withholds, and would make a chart read branch-aware.
This record therefore serves it as the account detail's report sub-resource (owner question 1):

`GET /api/v1/accounting/gl-accounts/{id}/balance`, with an optional `branch_id`.

- **Authorisation**: `accounting_report.view`, branch-aware exactly as the reports (ADR 0051 D9:
  `requireBranchPermission` with a `branch_id`, the tenant check without one, before the branch is
  validated), then the account lookup, answered as the account ledger answers it today (404
  `accounting.gl_account_not_found`). A `@GatedRead` method on `LedgerReportingService`, no
  `@PreAuthorize` view gate.
- **As of the tenant's business date**, read through the existing `AccountingBusinessDateLookup`,
  at the close of that date: postings dated today are in it. No `as_of` parameter: the account
  ledger already answers a balance at any date in a window, and a parameter can be added later.
- **Both figures from one read**: `DailyBalanceReader`'s checkpoint plus delta, in one
  `REPEATABLE_READ` transaction (the trial balance's reason).
- **Rate limit**: `tenant-read`, as the single-row journal reads are (ADR 0051 D12's amendment);
  it is not under `/reports/**`.

### 10. The sealed ledger cursor carries the own-currency running balance

A page's own-currency running balance is the previous page's own-currency closing, exactly as the
functional one, and for the same reason (BAL-04) the client never supplies it. The cursor carries
both, sealed:

- `LedgerPageResume` gains `accountCurrencyRunningBalance`; the sealed field list gains it after
  the functional balance (ten fields).
- **The format version changes where the format is the ledger's**: the purpose label becomes
  `finaxis.accounting.ledger-cursor.v2`. The envelope prefix (`v1.<payload>.<mac>`) stays, because
  `sealFields` and `openFields` are shared with the sub-ledger statement cursor, whose format does
  not change; bumping the prefix would refuse every statement cursor for nothing.
- **An old cursor is refused as invalid, not stale.** Its MAC was computed under the `v1` label, so
  it does not verify under `v2`, and its field count is wrong too. It is answered 422
  `accounting.report_cursor_invalid` with the existing fixed message ("restart from the first
  page"). Stale means the ledger outran a genuine walk, which is not what happened. Cursors live 30
  minutes (`finaxis.accounting.ledger-cursor.ttl`), so only walks in flight across the deploy are
  affected, once. During a rolling deploy an old instance refuses a `v2` cursor the same way.
- The stale-cursor check is unchanged: it compares positions and snapshots, not amounts.
- One more decimal field adds about 30 characters; `MAXIMUM_TOKEN_LENGTH` (4096) is unchanged and
  its KDoc's "about 420 characters of fixed fields" becomes about 450.

### 11. Permissions: no new code

| Read | Permission | Unchanged? |
| --- | --- | --- |
| Account ledger, trial balance, balance sheet | `accounting_report.view`, branch-aware (ADR 0051 D9) | yes |
| Trial-balance CSV | `accounting_report.export` | yes |
| Account balance (decision 9) | `accounting_report.view`, branch-aware | new route, existing code |
| Operator proof, rebuild history | `reconciliation.view` | yes |
| Operator rebuild | `reconciliation.run` | yes |

No permission migration, so `V22`/`V23`'s obligations do not arise. An own-currency figure is
derived from the same lines, in the same scope, as the functional figure beside it: whoever may
read one may read the other.

### 12. Branch-scoped reads are unchanged

ADR 0051 D9 applies as it stands. The own-currency figures are computed in the request's scope
(the whole tenant, or one branch, whose projection series is that branch's) by the same reads, after
the same check and before nothing else. A branch-scoped reader's refusals are the same identical
403s. The projection's `NULL` branch still means head office, and the reader's `NULL` still means
every branch (ADR 0027's consequence).

### 13. The trial-balance CSV gains the own-currency columns, appended

The export's contract is "the JSON report's columns, in its order" (`TrialBalanceCsv`), so it
follows decision 8. The five line columns (`account_currency_code`,
`account_currency_opening_signed`, `account_currency_debit_movement`,
`account_currency_credit_movement`, `account_currency_closing_signed`) are **appended after
`closing_credit`**, not interleaved: a consumer that reads by header name sees new columns, and one
that reads by position keeps its first ten. The row cap
(`finaxis.accounting.report-export-max-rows`) is unchanged, since a row is still one account, and so
is the audit row's allow-list. The CSV carries no report-level fields today, so
`functional_currency_code` is not added to it; the JSON report states it.

## Consequences

- "What does the USD nostro hold in USD" is one read, exact, at any date, and as cheap as its
  functional twin plus the account's own lines in the delta.
- The projection stores four more numbers per row, two of them generated. For a functional account
  they duplicate the functional ones; the schema pins the duplication, so it cannot drift.
- The build's plan for a functional-currency account is unchanged. A foreign account's build and
  delta read the heap for that account's lines. If a foreign account's volume makes that costly, the
  remedy is a covering index for foreign lines (owner question 4), measured first.
- A walk in flight across the deploy restarts once, refused as invalid.
- #446 (foreign-currency control accounts) can read the GL side of a sub-ledger proof in the
  account's own currency from this projection, which ADR 0050 decision 10 said the projection could
  not serve. #445 (revaluation) reads the own-currency balance it revalues from here.
- `TransactionCurrencyPositionQuery` (deactivation) stays a journal scan: it is rare, asked under
  the account's lock, and correct. Moving it onto the projection is a later simplification, not part
  of this stack.

## Implementation PR stack

Each PR is one conventional commit on its base, green on its own base (`./gradlew qualityGate`).

0. **`docs(accounting)`: this record, the ERD's proposed section, and ADR 0050's deferred list
   linked to its issues.** No code.
1. **The migration, the build, the rebuild and the proofs** (decisions 1-3, 6 and 7).
   `V51` (or the next free number), the store and the ports, the build's per-account read choice,
   the drift and opening-chain proofs, the sweep's foreign-account step and its counts, the
   operator SQL in the ERD, and `CLAUDE.md`'s migration list. Tests: a schema test naming every new
   constraint (`GlAccountDailyBalanceSchemaIntegrationTests`), a migration test over a ledger with a
   functional and a foreign account and one over a drifted foreign row
   (refused), `DailyBalanceProjectionIntegrationTests` for a foreign account (build, backdated
   rebuild, reversal, corruption caught and repaired), the proof sweep
   (`ControlAccountProofSweepIntegrationTests`), `AccountingQueryPlanTests` (the functional build
   still index-only within its budget; the foreign read bounded by the account), and
   `RawSqlSchemaQualificationIntegrationTests`. No new financial write path:
   `ProjectionOutsidePostingPathIntegrationTests` stands and `FinancialTransactionAtomicityFixture`
   gains no probe.
2. **The per-account read, the account ledger and the cursor** (decisions 4, 8 and 10).
   `DailyBalanceReader`'s own-currency figure, the ledger page's fields, the `v2` cursor. Tests: the
   own-currency oracle in `LedgerBalanceSnapshotIntegrationTests` (per-account half),
   `LedgerReportingIntegrationTests` walking a foreign account across pages with a backdated line,
   a `LedgerPageCursors` test refusing a `v1` token as invalid, and a contract test (JSON and
   OpenAPI `type: string`).
3. **The trial balance and its export** (decisions 4, 8 and 13). `LedgerBalanceSnapshot`'s
   own-currency half for foreign accounts, the dormancy rule, the CSV columns. Tests: the oracle's
   tenant-wide half, branch and head office; a foreign line with a zero functional balance shown;
   totals unchanged; the CSV header and an appended record; contract test.
4. **The balance sheet and the account balance route** (decisions 8, 9 and 12). Tests: a foreign
   line beside its functional amount, a zero-functional line shown, totals and proof unchanged; the
   route's permission matrix down to a seeded `BRANCH_MANAGER` (ADR 0051 D9), a 404 and the
   identical 403s; contract test; `docs/api/foundation-api.md`.

PRs 2-4 each update `docs/api/foundation-api.md` for their routes and the #443 checklist. ADR 0053
moved to Accepted with the last of them.

## Owner decisions

Made before this record was written (2026-12-13):

1. **Store the own-currency balance as new columns on `gl_account_daily_balance`**, mirroring the
   functional ones with generated movement and closing columns, built, rebuilt and proven like them;
   reads stay a checkpoint plus a bounded delta (decisions 1-7).
2. **Expose it on all four**: the account ledger with the running balance in the sealed cursor, the
   trial balance per line with functional-only totals, the balance sheet beside the functional
   figure with functional totals, and the account's current balance (decisions 8-10, 13).

## Owner questions

Settled by the owner on 2026-12-13: the recommendation was taken on each, (a) throughout.
Questions 1, 2, 3 and 5 were answered explicitly; 4 and 6 follow their recommendation.

1. **Where the account's current balance is served.**
   - (a) A sub-resource, `GET /gl-accounts/{id}/balance`, under `accounting_report.view`,
     branch-aware. **Recommended** (decision 9): the balance is a report figure, and the detail
     stays a configuration read.
   - (b) A `balance` object on `GET /gl-accounts/{id}`, filled only when the caller also holds
     `accounting_report.view` tenant-wide, `null` otherwise. One call, but a response whose shape
     depends on the caller's grants, and a service that must ask a second permission without
     refusing.
   - (c) A `balance` object on `GET /gl-accounts/{id}` under `gl_account.view` alone. Rejected: it
     widens a configuration permission into a balance read.
2. **Own-currency fields on a functional-currency account's lines.**
   - (a) Always present, equal to the functional figures. **Recommended** (decision 8): one shape,
     no `null` to interpret, and a client needs no chart lookup.
   - (b) Present only on a foreign account's line, `null` (or absent) otherwise. Smaller payloads,
     closer to the letter of owner decision 2, but every client branches on the currency.
3. **Whether the scheduled sweep proves foreign accounts' projection.**
   - (a) Yes, a projection-only step for every foreign-currency account, with its own counts.
     **Recommended** (decision 6): otherwise the new figures are proven only when someone asks,
     the gap #362 closed for control accounts.
   - (b) No: the operator proof and the oracle tests only.
4. **A covering index for foreign lines.**
   - (a) None now; measure in PR 1's `AccountingQueryPlanTests` and add one only on evidence.
     **Recommended**: foreign accounts are few, and every index on `journal_line` is paid on every
     posting.
   - (b) A partial index on `journal_line (organisation_id, gl_account_id, posting_date, id)
     INCLUDE (direction, amount, branch_id) WHERE currency_code <> functional_currency_code` now,
     under the `V25`-`V28` convention (`CONCURRENTLY`, one index, non-transactional).
5. **Rolling deploy.**
   - (a) Accept that an old instance's build fails `23502` until it is replaced; the build is
     atomic and retried. **Recommended** (decision 7).
   - (b) The `V38` rule: deploy the migration only once no older instance runs.
6. **A foreign account's projection that already drifts at migration time.**
   - (a) Refuse, naming the row, until the operator rebuilds that account. **Recommended**
     (decision 7): no row leaves the migration right in one currency and wrong in the other.
   - (b) Backfill from the journal regardless and let the proof report the functional drift.

## Not covered

- Revaluation of foreign balances and FX gain or loss (#445), which read these figures.
- Foreign-currency control accounts and their sub-ledger proof in their currency (#446).
- Reference rates and a declared-rate tolerance (#444), and rule-driven exchange (#447).
- An own-currency figure on the income statement or the roll-up (decision 8).
- An `as_of` parameter on the account balance route.
- Moving deactivation's `TransactionCurrencyPositionQuery` onto the projection.
- Totals in any currency but the functional one.
