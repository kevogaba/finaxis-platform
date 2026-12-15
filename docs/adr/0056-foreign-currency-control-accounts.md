# ADR 0056: Foreign-Currency Control Accounts And A Sub-Ledger Proof In Their Currency

## Status

**Proposed** (2026-12-15, #446, step 4 of 5 of #122's follow-ups, under epic #55). Design only: no
migration and no code. Moves to Accepted with the migration that transcribes it. "Owner questions"
lists what the code cannot settle, each with a recommendation.

Date: 2026-12-15

Builds on:

- [ADR 0050](0050-per-account-currency-and-declared-exchange-rates.md) decision 10, which kept a
  control account functional and deferred this record;
- [ADR 0053](0053-balances-in-each-accounts-own-currency.md), which made an account's own-currency
  balance a bounded read (`gl_account_daily_balance.account_currency_*`, `V51`), the one thing this
  record was waiting for;
- [ADR 0046](0046-reconciliation-tolerance-is-policy-and-the-proofs-are-scheduled.md), the tolerance
  as policy and the scheduled proof sweep;
- `V9` and `V11`, the control classification and its one-per-class uniqueness.

Amends ADR 0050 decision 10's "Control accounts" bullet and `V11`'s uniqueness key.

## Context

A control account stands for the aggregate position of one sub-ledger class (`INV-14`). Two rules
today keep it functional:

- `GlAccountCurrencyPolicy` refuses a control account outside the functional currency
  (`accounting.control_account_currency_not_functional`);
- `uq_gl_account_control_kind` allows one control account per class per tenant, so
  `SubledgerProofQuery`, which names a class and no account, has exactly one account to compare
  with.

A USD loan book or a USD wallet therefore cannot have a control account, and a tenant holding both a
KES and a USD loan book cannot have two. What was missing for a foreign proof, the GL side in the
account's own currency, exists since `V51`. The port is nearly ready too: `SubledgerProofQuery`
already carries `currencyCode`, and the service already refuses a provider that answers in another
one (`ControlAccountReconciliationService`, `accounting.currency_not_supported`). Today that code is
always the functional currency.

A fact bounds the schema work: `control_account_reconciliation_run.currency_code` has only a shape
CHECK (`^[A-Z]{3}$`) and its comment says "the functional currency both sides are in". The evidence
row can already hold a foreign currency. Only its description is wrong.

## Decision

### 1. A control account may be in any settlement currency

The refusal in `GlAccountCurrencyPolicy` is lifted. An account's currency is the currency it
controls (ADR 0050 decision 1: frozen once a line references it). A control account is still never
an `INCOME` or `EXPENSE` account in a foreign currency (ADR 0050 decision 10), and still not
`manual_posting_allowed`, so a hand-written entry cannot break the proof.

`accounting.control_account_currency_not_functional` is removed with the refusal, from the code, the
tests that pin it and the error documentation.

### 2. One control account per class and per currency

`uq_gl_account_control_kind` is rebuilt over `(organisation_id, control_subledger_kind,
currency_code) WHERE is_control_account`. `V11`'s reason for uniqueness holds one level down: the
proof names a class **and a currency**, so a provider asked about `LOAN_PRINCIPAL` in USD answers
for the USD book, and there must be exactly one account for that pair to be compared with. A tenant
with one currency has the same constraint it had.

Rejected: adding an account or partition key to `SubledgerProofQuery`. `V11` and the port's own KDoc
say a port is easier to widen later than to narrow, and nothing here needs more than the currency,
which the query already holds.

The `CONTROL_ACCOUNT_HAS_HISTORY` rule is unchanged: a classification is released only from an
account that never carried a line.

Two readers resolved "the control account of this class" and are keyed again:

- the chart's duplicate check (`ChartOfAccountsService.requireControlClassUnclaimed`) refuses a
  second control account of one class **and currency**, and `CONTROL_ACCOUNT_DUPLICATE`'s detail
  names both;
- the position statement (`JooqGeneralLedgerPositionStatements`) resolves the **functional** control
  account of the position's class, exactly as before. Its lines and running balance are functional
  amounts (ADR 0053 put the own-currency figure on the account ledger and the balance route, not on
  this contract), so a statement of a foreign position would mislead until #439 gives
  `SubledgerPosition` a currency. That is a stated limit of this record, not an accident.

### 3. The proof compares in the account's currency

For a control account in currency `C`, the proof asks the provider for its aggregate **in `C`** and
reads the GL side **in `C`**:

- the GL side is the account's signed own-currency balance as of the date, from the same projection
  checkpoint plus bounded delta the functional proof uses, taking the `account_currency_*` columns
  that `V51` added. It goes through `LedgerBalanceSnapshot` and `ProjectionCheckpointRule`, not a
  second implementation: a build rule admits two callers of the journal-side read and fails on a
  third, and only the oracle tests would catch a hand-written copy;
- the provider's `SubledgerAggregate` carries `currencyCode = C`, and the service's existing
  comparison refuses any other;
- the run's `gl_balance`, `subledger_balance`, `difference` and `tolerance` are all in `C`, and the
  row's `currency_code` **is** the evidence of which currency was proven. A foreign control account
  is proven in `C` only: its functional value `Φ` is revalued ([ADR
  0055](0055-period-end-fx-revaluation.md)) with no counterpart in a sub-ledger that holds `C`, so a
  functional comparison would report every rate movement as a break.

### 4. The provider contract is stated, and tested

`SubledgerProofQuery.currencyCode` is documented as **the currency the aggregate is denominated
in**. A provider answers for the positions it holds in that currency and for no others, and a
provider with no position in it answers a zero balance with a zero count, in that currency.
`SubledgerProofContract` gains a foreign-currency case, and the scratch provider gains a USD book,
so a provider that ignores the currency and answers a functional total fails the conformance suite
instead of producing a permanent break or a false match. `ScratchSubledgerProofContractTests` proves
`MATCHED` and `BREAK` in a foreign currency, as the issue asks.

### 5. The tolerance is the same policy, read in the proven currency

`ReconciliationTolerancePolicy.current(currency)` already reads the deployment's single value in the
run's currency (#392, ADR 0046): truncated to that currency's minor unit and capped at 100 minor
units, so one reviewed value cannot forgive a thousand minor units of a three-decimal currency. A
foreign proof passes the account's currency instead of the functional one, so the policy needs no
change. The row's `tolerance` column and the `toleranceSource` detail key record it, in the row's
currency, as they do now.

A tenant that wants one tolerance for a high-value and a low-value currency has no way to say so. A
per-currency tolerance would be ADR 0054's lifecycle applied to reconciliation, and ADR 0046 defers
it for the same reason it did before.

### 6. The sweep and the detail policy cover it with no change of shape

`ControlAccountProofSweep` already walks a window of control accounts and runs the proof for each.
Its query now takes the account's currency. A foreign control account is **also** a foreign account,
so the sweep's separate foreign window (`proveForeignWindow`, bounded by
`finaxis.accounting.proof-sweep.max-foreign-accounts-per-run`) proves its own-currency projection
against the journal as it does any foreign account's (#443). The two steps do different work and
neither replaces the other. `SubledgerDetailPolicy` bounds the detail by shape and size, not by
currency, and is unchanged.

### 7. REST and reports

`POST /api/v1/accounting/control-accounts/{id}/reconciliation-runs` names a control account, and the
run's currency is the account's, never the request's. The run's DTO already carries `currency_code`
(`ReconciliationApiDtos`) and keeps its shape. Its documentation now says that field is the currency
proven. The chart's `control_account` filter is unchanged. The ledger and the account balance route
already show the own-currency figure (ADR 0053), which is the figure a reconciler compares.

### 8. One migration

`V54` (the next free number on `main`): drop `uq_gl_account_control_kind` and create it again over
the three columns (`gl_account` is a small configuration table, built in-transaction under `SET
LOCAL lock_timeout = '5s'`, `V45`'s precedent), restate the index comment and
`control_account_reconciliation_run.currency_code`'s comment (`V16`'s precedent for a comment-only
restatement), and assert in-file that no tenant holds two control accounts of one class and one
currency, which the old index already guarantees. No table, no data and no grant. It is not
idempotent, as `V43`'s, `V47`'s and `V49`'s are not.

## Owner questions

1. **Uniqueness key.**
   - **A. Class and currency (recommended).** Decision 2. Uses a field the port already has.
   - B. Class only, so one foreign sub-ledger per class. Smaller, and rules out the tenant that
     holds a KES and a USD loan book.
2. **Tolerance in a foreign currency.**
   - **A. The same policy, read in the proven currency (recommended).** Decision 5: the issue asks
     for it, and the policy already does it.
   - B. Scaled by the declared or reference rate to a functional equivalent. More faithful for a
     volatile currency, and it ties a reconciliation to ADR 0054's rate table.
3. **A provider with no position in a currency.**
   - **A. Answers zero in that currency, and the contract test enforces it (recommended).**
   - B. A new explicit outcome, `accounting.subledger_currency_unsupported`. Clearer, and a new
     refusal and port surface for a case a zero answers correctly.
4. **Delivery order.**
   - **A. Ship this before ADR 0055 and 0057 (recommended).** It depends only on `V51`, which
     exists, it is the smallest of the four, and it unblocks a USD sub-ledger on its own.
   - B. Keep the issue order. Nothing is blocked, and a USD loan book waits.

## Assumptions

- No product module owns a foreign-currency sub-ledger yet, so the conformance suite and the scratch
  provider are the only callers that exercise the foreign path.
- A tenant's functional-currency control accounts behave exactly as now: same index, same proof.
- ADR 0055's revaluation does not touch a sub-ledger balance (its foreign amount is zero), so the
  own-currency proof is unaffected by it.

## The pull requests

1. **This record and the ERD.** No code.
2. **The migration (`V54`) and the proof.** Decisions 1-3, 5, 6 and 8, with the lifted refusal, the
   own-currency GL read, the account-currency query, the evidence comment and the sweep, so the
   index change and the code that relies on it land together.
3. **The contract and the REST documentation.** Decisions 4 and 7: the foreign-currency conformance
   case, the scratch USD book, `MATCHED` and `BREAK` tests in a foreign currency, the chart and run
   documentation, and `accounting-proof-sweep.md`.

## Consequences

- A USD loan book or wallet can have its own control account and a proof the reader can verify in
  USD.
- A tenant may hold one control account per class and currency, and no more.
- A foreign control account is proven in its own currency only, so rate movements never show as
  breaks.
- A provider written for a functional currency continues to work unchanged for a functional account,
  and must be extended before it is asked about a foreign one.
