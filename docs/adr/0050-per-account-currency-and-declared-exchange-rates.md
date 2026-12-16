# ADR 0050: An Account Holds One Currency, And A Posting Across Currencies Declares Its Rate

## Status

**Accepted** (2026-12-12, #122). The owner chose the recommended option on each question on
2026-12-12 (see "Owner decisions"). It was delivered as one stack of three pull requests: this
record and the ERD, then `V48`, which transcribes it, then the engine change that makes a
foreign-currency posting possible, with which it was accepted. "Implementation notes" records what
the third pull request settled that the decisions below leave open.

Date: 2026-12-12

Builds on:

- [ADR 0019](0019-accounting-money-representation-and-rounding.md), money and rounding;
- [ADR 0023](0023-posting-idempotency-and-account-locking.md), the request fingerprint;
- [ADR 0024](0024-journal-line-append-guard-and-trigger-policy.md), what may be a trigger;
- [ADR 0047](0047-commit-time-journal-balance-trigger.md), a journal balanced at commit;
- [ADR 0049](0049-year-end-close-and-retained-earnings.md), whose designation column this ADR
  shares (decision 6);
- `V40`, the line-to-header agreement key.

Amends ADR 0019's consequence that there is "no multi-currency" posting, and ADR 0049 decision 2's
column name.

## Context

The ledger is single-currency by policy. `PostingLegsPolicy.requireFunctionalCurrency` refuses any
leg not in the tenant's functional currency with `accounting.currency_not_supported`, and
`PostingEngine` writes `exchange_rate = 1` on every line. The schema was built for more:

| Already in place | Where |
| --- | --- |
| Every line carries the transaction pair (`currency_code`, `amount`), the functional pair and `exchange_rate NUMERIC(20, 10) > 0` | `V7` |
| `INV-4` is checked on `functional_amount`, at commit | `V46`, the engine's verification read |
| A functional-currency line converts at par | `V40`'s `chk_journal_line_same_currency_identity` |
| ISO 4217 validation and each currency's minor unit | `MoneyPolicy` |
| The functional currency cannot change once a journal exists | #121, structurally (`accounting-foundation.md`) |

Four things stand in the way. The code map behind this ADR found the fourth; the issue did not
list it:

1. **An account has no currency.** `gl_account` has no currency column, so nothing says which
   currency an account's balance is in.
2. **The balance check sums the wrong column.** `PostingLegsPolicy.requireBalanced` sums
   `leg.amount.amount`, the transaction amount, and feeds the header's functional totals from it.
   That is right today only because every leg is functional.
3. **Nothing carries a rate.** `PostingLeg`, `FinancialFact` and `ManualJournalLine` hold an
   amount and a currency and nothing else.
4. **One journal holds one transaction currency.** `V40`'s `fk_journal_line_entry_agreement`
   includes `currency_code`, so every line must carry its header's. A transfer from a USD account
   to a KES account cannot be one journal.

Out of scope, as the issue says: fetching rates, rate tables, revaluation of open positions and
FX gain or loss recognition. Each is its own issue.

## Decision

### 1. An account holds exactly one currency, and it is frozen once a line references it

`gl_account` gains `currency_code CHAR(3) NOT NULL` with the schema's regex CHECK. The migration
backfills every account from its organisation's `base_currency_code`. It sets no column default,
because a default cannot read another table: `ChartOfAccountsService.create` fills an omitted
currency with the tenant's functional currency, so the common case needs no decision. An explicit
currency must pass `MoneyPolicy.requireSettlementCurrency`, which also refuses `XXX` and the metals.

The currency is editable only while the account is `DRAFT`, where `requireAmendable` already allows
every field. Once a line references the account, the database refuses any change:

- `uq_gl_account_currency_key UNIQUE (organisation_id, id, currency_code)` on `gl_account`;
- `fk_journal_line_account_currency FOREIGN KEY (organisation_id, gl_account_id, currency_code)`
  on `journal_line`, referencing that key. It **replaces** `V7`'s `fk_journal_line_account`.

The foreign key does two jobs with no trigger: a line's currency is its account's currency, and
an `UPDATE` of a referenced account's currency fails with `23503`. This is `V40`'s technique, a
composite key over a column both sides carry. `manual_journal_line` keeps its two-column key. A
draft is checked by the application (decision 8), and a draft naming an account must not freeze
the account's currency.

Rejected: a transition guard alone. That is the rule the application already keeps, and the
issue asks for the freeze to be enforced.

### 2. A leg's currency is its account's currency

The engine refuses a leg whose currency differs from its account's with a new code,
`accounting.leg_currency_not_account_currency`. That replaces today's rule that a leg is in the
functional currency. An operator can now tell two problems apart:

- *this account does not hold that currency*: the new code;
- *the tenant does not post in that currency*: `accounting.currency_not_supported`. After this
  change only one refusal still uses it: a sub-ledger provider answering in another currency than
  the proof asked for. An account that must be in the functional currency and is not has a code of
  its own (decision 10).

In `PostingLegsPolicy.settleLeg` the currency check moves after the account lookup, because it
needs the account. The new order is: settled amount, narrative, account, eligibility, leg currency
against account currency, conversion (decision 4), control reference. Dry run, preview and posting
still share that one function.

### 3. The rate is functional units per one unit of the leg's currency

`1 USD = 129.5 KES` in a KES tenant is the rate `129.5`. The convention is in the name:

- Kotlin: `functionalPerUnitRate`;
- JSON (for #52's DTO, the first web adapter for accounting writes): `functional_per_unit_rate`;
- stored in `journal_line.exchange_rate`, whose comment the migration restates to say the same.

A rate must be `> 0` and must fit `NUMERIC(20, 10)`: at most ten integer digits and ten fractional
digits after trailing zeros are stripped. A rate outside that is **refused, not rounded**
(`accounting.exchange_rate_invalid`), as `MoneyPolicy.requireSettled` refuses an amount finer than
the minor unit. A leg in the functional currency may omit its rate. If it declares one, the rate
must be exactly `1`. The stored rate is `1` either way.

Tests cover both directions: a weaker foreign currency (KES per USD, a rate above 1) and a stronger
one (a rate below 1, such as JPY into a KES or USD tenant). They prove that an inverted rate is
refused through decision 4, not stored.

### 4. Three declarations, and the engine refuses any two that disagree

For a leg the caller writes (manual journals now; reversal mirrors the original, see decision 9),
the leg carries the amount, the rate and the functional amount. The engine computes

```
expected = (amount × functionalPerUnitRate).setScale(functional minor unit, HALF_EVEN)
```

and refuses the leg unless `functionalAmount` equals `expected`
(`accounting.functional_amount_mismatch`). The multiplication is exact in `BigDecimal`, and only
the rounding to the minor unit is a policy choice, which ADR 0019 already makes. If `expected` is
zero, the leg is refused with `accounting.functional_amount_rounds_to_zero` before
`CHECK (functional_amount > 0)` can fail it as a `23514`. A foreign leg with no rate is refused
with `accounting.exchange_rate_required`. A foreign leg with no functional amount is refused with
the same code, because a functional amount the engine invented would be a silent rate.

A **rule-driven** posting declares the rate on the fact: `FinancialFact` gains
`functionalPerUnitRate`, required when the fact's currency is not the functional currency and
otherwise absent or `1`. The caller never sees the legs, so `PostingRulePolicy.allocate` converts
them. Each non-residual share's functional amount is `round(share × rate)`. The residual leg takes
the side's converted total, `round(fact amount × rate)`, less the other shares. That is ADR 0019's
rule ("the residual leg receives the difference") applied to the second currency. Both sides of a
fact therefore sum to the same functional total, and a rule-driven journal balances by
construction. The rounding goes to the leg the rule's author marked as residual, not to whichever
leg happens to round last. The one consequence: a residual leg's functional amount can differ from
`round(amount × rate)` by the rounding of its side's other shares. The conversion proof in the
third PR allows that difference on rule legs and no others.

### 5. The balance is checked on functional amounts

`PostingLegsPolicy.requireBalanced` sums each leg's settled functional amount, and the header's
`total_debit_functional` and `total_credit_functional` come from those sums.
`ManualJournalPolicy.requireBalanced` does the same at submission, so a draft is never submitted
only to fail at approval. Transaction amounts in different currencies are never required to
balance, as `V7` has always said. `V46` and the verification read already sum
`functional_amount`. They need no change.

### 6. A rounding residue is an explicit line to one designated account, and it is bounded

When a caller writes two or more lines in foreign currencies, the converted lines can miss balance
by a few minor units. The caller posts that residue as **an explicit line** to the tenant's
**FX-rounding account**. The engine never adds a line, and it never moves the residue onto
another line.

The account is marked on the account itself. ADR 0049 proposed
`gl_account.equity_designation` for its retained-earnings account. Two single-value columns would
need two shape CHECKs and two unique indexes. Instead, the two ADRs share one column:

- `gl_account.designation TEXT NULL`, a closed set: `FX_ROUNDING` from this ADR, and
  `RETAINED_EARNINGS` added by #370's migration when it widens the CHECK. Whichever migrates first
  creates the column;
- a shape CHECK per value. `FX_ROUNDING` requires `account_class IN ('INCOME', 'EXPENSE')`,
  `account_usage = 'POSTABLE'`, `NOT is_control_account` and `manual_posting_allowed`. The
  application also requires the account to be in the functional currency, which no CHECK can read;
- `uq_gl_account_designation`, a partial unique index on `(organisation_id, designation)
  WHERE designation IS NOT NULL AND status <> 'CANCELLED'`: one account per designation per tenant,
  and a cancelled draft frees it (the `V11` and `V45` precedents).

The designation is set on a `DRAFT`, approved with the account, and fixed once `ACTIVE`, as ADR
0049 decision 2 says for its own value. Deactivating the designated account is refused
(`accounting.fx_rounding_account_in_use`).

The engine admits a line on the FX-rounding account only when the residue it carries is
rounding:

- at most one line per journal on the FX-rounding account;
- the journal's **unrounded** conversions balance. `U` is the signed sum, over every other line,
  of `amount × functionalPerUnitRate` before rounding, with a functional-currency line at rate `1`.
  `|U|` must be less than half a minor unit of the functional currency.

When the declared rates are consistent, `U` is exactly zero, and the only imbalance left is
the rounding of the converted lines, which the rounding line carries. When two lines of one
currency are converted at different rates, `U` is the FX difference itself. For example, EUR 1 at
`1` and EUR 1 at `1.01` in a USD tenant give `U = -0.01`, a whole minor unit, so the line is
refused, however small the difference. An exchange through two foreign currencies can leave a
`U` smaller than half a minor unit. That residue cannot be told apart from rounding, and it is not
material, so it is accepted. With `|U|` under half a minor unit, the rounding line can never exceed
half a minor unit per converted line plus that half. A journal with one foreign line never needs
the account: its imbalance rounds to zero.

A breach is refused with `accounting.fx_rounding_line_invalid`. An FX difference must go to an
ordinary account, and FX gain or loss stays the out-of-scope issue it is.

These rules apply to every posting except two:

- **A reversal**, which mirrors a line that was admitted when it was posted (decision 9).
- **A year-end `CLOSING` journal** (ADR 0049). The FX-rounding account is an income or expense
  account, so the close must clear its whole year's balance. That balance is many journals'
  rounding, and it sits in a journal with no foreign line.

A rule-driven journal never needs the account (decision 4), and a rule leg naming it is held to
the same rules.

### 7. One journal may hold several currencies

The migration rebuilds `V40`'s agreement key **without `currency_code`**:

- `uq_journal_entry_line_agreement` over `(organisation_id, id, fiscal_period_id, posting_date,
  functional_currency_code, branch_key)`;
- `fk_journal_line_entry_agreement` over the same six columns.

Both keep their names. A line still agrees with its header on period, date, branch and
**functional** currency, and `chk_journal_line_same_currency_identity` is unchanged.

The header's `currency_code` keeps a meaning that can be computed: **the transaction currency
every line shares, or the functional currency when the lines are mixed**. `posting_request
.currency_code` follows the same rule over the request's facts, and is the functional currency
when there are none (a manual journal, a reversal). The rule selector uses the same value.
The verification read and the header-versus-lines proof check it: a header in a foreign
currency requires every line to be in it, and a functional-currency header allows any mix.

Rejected:

- keeping one currency per journal. A transfer between a USD and a KES account is the ordinary case
  the issue names, and every residue line is in the functional currency;
- a nullable or sentinel header currency. `V7`'s `NOT NULL CHAR(3)` is frozen, and `MIX` is not
  ISO 4217.

### 8. Manual journals carry the conversion on the line

`manual_journal_line` gains `exchange_rate NUMERIC(20, 10) NULL` and
`functional_amount NUMERIC(23, 6) NULL`, plus three CHECKs: both are present or neither is, the
rate is `> 0`, and the functional amount is `> 0`. The migration backfills both columns on
existing draft lines in the functional currency, with `1` and the amount. A line in another
currency stays `NULL` and must be completed before submission. That keeps one representation.

At create and amend, `ManualJournalService` refuses a line whose currency is not its account's
(the decision 2 code), so the mistake surfaces on the draft rather than at approval. At submission
it applies decision 4 to every line, decision 6 to the rounding line, and decision 5 to the whole
journal. Approval passes the three declarations to the engine, which checks them again. Revision
rows record both new values in `lines_jsonb` as decimal strings (`exchangeRate`,
`functionalAmount`). Rows written earlier lack the keys.

### 9. A reversal mirrors the original conversion

`JournalReversalService.mirror` copies the original line's amount, rate and functional amount, so
the reversal negates the original exactly in both currencies, at the rate the original was posted
at, not at today's rate. `JournalLineView` gains `exchangeRate`. `settleReversal` does not apply
decision 4 again: the three values come from a posted line, not from a caller, and a rule's
residual leg (decision 4) would fail a recomputation it never had to pass. It still checks that
the leg's currency is its account's (decision 2), and decision 5 still holds the reversal to
balance.

### 10. What stays functional in this change

- **Control accounts.** A control account must be in the functional currency
  (`accounting.control_account_currency_not_functional`, refused when the classification is set and
  when the currency is changed on a classified draft). `SubledgerProofQuery` keeps comparing in the
  functional currency. A foreign-currency sub-ledger needs the GL side read in transaction currency,
  which the daily-balance projection cannot serve. It is deferred.
- **Reports.** The trial balance, ledger, statements and `gl_account_daily_balance` stay in
  functional amounts, keyed by the functional currency. Journal detail (`linesOf`) adds the line's
  currency, amount and rate, because a reader of a cross-currency journal needs them. A
  transaction-currency balance per account is deferred, with revaluation.
- **Income and expense accounts** must be in the functional currency
  (`accounting.profit_and_loss_account_currency_not_functional`). If an income or expense account
  receives lines at different rates, its transaction and functional balances can diverge. One can
  be zero while the other is not, or they can have opposite signs. No closing line can clear that,
  because a line on a USD account needs a positive USD amount. Only revaluation or FX gain and
  loss recognition could, and both are out of scope. So a foreign-currency transaction is recorded
  on balance-sheet accounts. Its income or expense effect is posted in the functional currency
  through a manual journal, or through a rule once rule-driven exchange exists. This rule is
  lifted with revaluation.
- **Deactivation.** A foreign-currency account's open position is non-zero if either its
  transaction-currency or its functional position is. A functional residue left after the
  transaction balance reaches zero is unrealised FX. Only revaluation clears it, and revaluation is
  out of scope. Until then such an account stays `ACTIVE`, which is honest.

### 11. The rate is part of the request fingerprint, without changing any existing digest

`PostingFingerprint` feeds each fact's `functionalPerUnitRate`, scaled to 10 places, **only when
the fact carries one**, after the fact's other fields, behind a marker byte `2`. Every existing
field starts with marker `0` or `1`, so the encoding stays injective. A fact with no rate adds
nothing, so every request fingerprinted before this change keeps its digest, and a replay across
the upgrade is still a replay. A retry that declares a different rate is a different posting and is
refused as `accounting.posting_request_conflict`. Manual journals and reversals carry no facts, as
today. Their legs are fixed by the draft or the original journal that the source reference names.

ADR 0023 deliberately has no version marker. The marker byte above is the smallest change that
keeps that true.

### 12. Who checks a rate

- **A manual journal** with a foreign line is maker-checker already (submit, then a different
  actor approves, `MANUAL_JOURNAL_SELF_APPROVAL`). Its approval is the human check of the rate. No
  further gate is added.
- **A product-module posting** declares its rate with no human, or no product could settle a
  foreign-currency transaction. The product module is accountable for the rate it declares. The
  rate is recorded on every line and in the fingerprint, so it cannot be changed or replayed
  differently.
- **A tolerance against a reference rate** needs a reference rate, which means a rate table, which
  is out of scope. It is deferred. ADR 0046 defers a per-tenant tolerance for the same reason:
  tenant settings are single-step today.

## Interactions

- **#370, year-end close.** Every income and expense account is in the functional currency
  (decision 10), so every closing line is a functional-currency line at rate `1`. The closing
  journal needs no rate and no exemption from decision 4. Two consequences for ADR 0049. Its
  decision 2 (one journal per transaction currency) yields one journal per branch scope until
  foreign income and expense accounts exist. And the closing journal is exempt from decision 6's
  rounding-line rules, so it can clear the FX-rounding account. ADR 0049's stated reason for
  decision 2, that `V40` requires one currency per journal, no longer holds after `V48`.
- **#52, the accounting API.** The money DTO stays `{amount, currency_code}`. A leg or fact DTO
  adds `functional_per_unit_rate` and, for a leg, `functional_amount`, both decimal strings. The
  change is additive, as #122's amendment asked.

## The three pull requests

1. **This record and the ERD.** The ERD gains a "Proposed for issue #122" section. The #370
   proposal moves to the shared `designation` column. No code.
2. **The migration (`V48`).** Decisions 1, 6 (the column, its CHECKs and its index), 7 (the
   rebuilt agreement key) and 8 (the two manual-journal columns and the backfill), with the
   `exchange_rate` comment restated. The application role's privileges are unchanged and pinned by
   `ApplicationRolePrivilegesTests`. The account-currency read and the chart write paths ship with
   it, so the backfilled column is live.
3. **The engine.** Decisions 2-5, 6's engine rules, 7's header and request currency, 8's service
   checks, and 9-12. New error codes are documented. `accounting-foundation.md` gets the
   convention, the journal proofs are adjusted, `FinancialTransactionAtomicityFixture` is
   extended, and tests run in both rate directions. One test posts a two-currency journal whose
   sub-ledger proof still reconciles.

## Implementation notes

What the engine change settled that the decisions leave open, each the narrower reading:

- **Which legs are recomputed.** Decision 4's recomputation applies to every leg the caller wrote
  (a `MANUAL` journal), and to none of a `STANDARD` journal's legs, which the rule allocator wrote
  (`LegConversion.ALLOCATED` against `DECLARED`, applied by `LegConversionPolicy`, which
  `PostingLegsPolicy.settle` runs for every leg). An allocated leg is still refused if it is
  missing a rate or functional amount, or if its functional amount is not positive. Decision 4
  allows the difference "on rule legs", and a non-residual rule leg is `round(share × rate)` by
  construction, so no check is lost. The two modes are separate enum values passed into the call,
  never a tolerance.
- **The FX-rounding rule** (decision 6) applies to `MANUAL` and `STANDARD` journals alike, and is
  computed on the converted legs: `U` takes each other leg's declared amount and rate, unrounded,
  debits positive. A manual draft is held to it at submission, when every line is converted. The
  two exemptions go through one function, `LegConversionPolicy.boundsFxRoundingLine(entryType)`,
  which the engine passes to `PostingLegsPolicy.settle`: `REVERSAL` answers `false`, and its
  `when` lists every entry type with no `else`, so #370's change that adds `CLOSING` does not
  compile until it answers for it. No `CLOSING` type is invented here.
- **A rate is stored at scale 10** (`NUMERIC(20, 10)`), so `129.5` is read back as
  `129.5000000000`. A functional-currency leg stores `1` whatever it declared.
- **The fingerprint** hashes a fact's rate whenever one is declared, including `1` on a fact in the
  functional currency. A caller that starts or stops declaring `1` on a functional fact is a
  different request. Normalising `1` away would make two different declarations hash alike, so the
  digest takes the literal reading of decision 11.
- **A draft line** may leave both its rate and its functional amount empty until submission. A draft
  line that declares only one of the two is refused with `accounting.exchange_rate_required` at
  create or amend, because `chk_manual_journal_line_conversion_pair` would refuse the row anyway.
  A draft's balance is checked at create and amend only once every line has a functional amount;
  submission always checks it.
- **Deactivation** (decision 10) reads the transaction-currency position from `journal_line` alone
  (`TransactionCurrencyPositionQuery`), for an account outside the functional currency only. The
  projection carries functional amounts and cannot serve it. The read is bounded by the account's
  foreign lines.
- **`FinancialTransactionAtomicityFixture`** needs no new probe. The conversion is a set of columns
  on rows the manual-journal approval already probes. A two-currency approval is proved to roll back
  as a whole (`ManualJournalApprovalAtomicityIntegrationTests`).
- **`accounting.currency_not_supported`** is raised only where decision 2 leaves it: a sub-ledger
  provider answering in a currency other than the one the proof asked for. No leg and no chart
  write uses it.

## Owner decisions

The owner answered on 2026-12-12, choosing the recommended option each time.

1. **Scope: the full build, stacked** (the three pull requests above).
2. **Rate direction: functional per one foreign unit** (decision 3). Rejected: foreign per one
   functional unit, which inverts the multiplication every reader expects.
3. **Rounding: the caller posts it** (decisions 4 and 6). Rejected: an engine-generated rounding
   line, which is a silent line, and putting the residue on the last line, which is the accident
   the issue warns against.
4. **Checker: manual journals only** (decision 12). Rejected for now: a tolerance gate, which needs
   a reference rate.

## Deferred, each its own issue

- Transaction-currency balances and reporting per account: #443. Delivered by
  [ADR 0053](0053-balances-in-each-accounts-own-currency.md) (Accepted), which adds own-currency
  columns to `gl_account_daily_balance` and amends decision 10's "Reports" bullet.
- Rate tables and a reference-rate tolerance gate (decision 12): #444, designed in
  [ADR 0054](0054-reference-exchange-rates-and-tolerance.md) (Proposed).
- Revaluation and FX gain or loss (the issue's own out-of-scope list, and decision 10's income,
  expense and deactivation limits): #445, designed in
  [ADR 0055](0055-period-end-fx-revaluation.md) (Proposed).
- Foreign-currency control accounts and their sub-ledger proof (decision 10): #446, designed in
  [ADR 0056](0056-foreign-currency-control-accounts.md) (Proposed).
- Rule-driven exchange between currencies: a rule whose sides are funded by facts in two
  currencies. `PostingRulePolicy` balances each fact on its own today. A product that needs this
  posts the exchange as a manual journal until then: #447, designed in
  [ADR 0057](0057-posting-rules-that-exchange-between-currencies.md) (Accepted in part; `V55`).

## Consequences

- An account's balance means one currency, and the database refuses a line that disagrees with it.
- `exchange_rate` holds what the caller declared. It is `1` only where the leg really is in the
  functional currency.
- A tenant that posts more than one foreign line in one manual journal needs an FX-rounding account
  for the residue.
- One journal can move value between currencies. Its header currency is the shared currency or the
  functional one.
- No existing fingerprint changes. A replay across the upgrade is still a replay.
- `V48` rebuilds a foreign key and the agreement key on `journal_line`, a hot table. That is safe
  before the first production tenant and costly after, which is a reason not to let this stack
  wait.
- Rule-driven currency exchange, foreign control accounts and transaction-currency reporting
  remain open.
