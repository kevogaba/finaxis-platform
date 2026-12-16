# ADR 0057: Posting Rules That Exchange Between Two Currencies

## Status

**Accepted in part** (2026-12-16, #447, step 5 of 5 of #122's follow-ups, under epic #55). The
owner questions are settled as recommended (1A, 2A, 3A, 4A). The second pull request has landed
`V55` and the rule model: decisions 2, 3, 8 and 10, with the persistence mapping and the leg
response's `is_rounding`. **Still open** (the third pull request): decisions 1, 5, 6, 7 and 9 as
delivered work, namely the request DTO's `rounding` leg and its 422s, the exchange-rule example in
`docs/architecture/accounting-foundation.md`, and the fingerprint and replay tests. The sample
fact's `functional_per_unit_rate` and the rate check on a rule's legs already exist (ADR 0050 and
ADR 0054), so a preview of an exchange already converts, applies the rounding leg and checks the
rates through the shared settle pass; until the request DTO carries `rounding`, a rounding leg
can be stored only by a caller of the service.

Date: 2026-12-15

Builds on:

- [ADR 0050](0050-per-account-currency-and-declared-exchange-rates.md), a leg in its account's
  currency (decision 2), the declared rate and functional amount (decisions 3 and 4), the
  FX-rounding account and its bound (decision 6) and the header currency of a mixed journal
  (decision 7);
- [ADR 0019](0019-accounting-money-representation-and-rounding.md), the residual leg;
- [ADR 0054](0054-reference-exchange-rates-and-tolerance.md), the check on a declared rate that this
  record leans on to bound each foreign fact;
- `V8` and `PostingRulePolicy`, the rule model and its resolver.

## Context

A product that exchanges currency (a member sells USD for KES, a wallet converts) posts today as a
manual journal, because a rule "balances each fact on its own". The code is more capable than that
sentence. Reading `PostingRulePolicy`:

| Already works | Where |
| --- | --- |
| A request may carry facts in different currencies, each with its own declared rate | `FactAmount.functionalPerUnitRate`, `PostingFingerprint` (ADR 0050 decisions 4 and 11) |
| A fact is converted per side, its residual leg taking the side's converted total | `PostingRulePolicy.allocateSide` |
| A version whose facts lean opposite ways (a KES fact debited only, a USD fact credited only) is approvable | `requireCanBalance` refuses only a version whose facts all lean one way (#365) |
| A mixed request has the functional currency as its header currency, which the rule selector reads | ADR 0050 decision 7 |
| Balance is checked on functional amounts | `PostingLegsPolicy.requireBalanced` (ADR 0050 decision 5) |

So the legs of an exchange can already be written and approved. This record has read that path and
not run it end to end, and the first test of the rule-model PR is an exchange posted with no change
to the engine, which would confirm it. Four things are missing, and each makes a real exchange fail
or an author's mistake surface late:

1. **Balance is no longer by construction.** ADR 0050 decision 4 holds that a rule journal "balances
   by construction", because both sides of one fact convert to the same functional total. An
   exchange spans two facts: the product declares `GIVEN` (USD 100 at 129.5) and `RECEIVED` (KES
   12,950.00), and the two functional totals are two independent numbers. If the product rounds
   differently from the engine by one minor unit, the journal is refused, and a real exchange fails
   on a cent.
2. **A rule cannot carry the rounding line.** ADR 0050 decision 6 lets a rule leg name the
   FX-rounding account, but a leg's amount comes from a fact, so a rule has no way to take a derived
   residue.
3. **A mistake that cannot post is found late.** A fact feeding legs on accounts in two currencies
   can never post, because a leg is in its account's currency (ADR 0050 decision 2). Today the
   author learns that from a preview or the first transaction, not at approval.
4. **The preview and the REST contract have no rate.** A rule's submission preview allocates sample
   facts, and the DTOs for a leg and a sample fact carry no `functional_per_unit_rate` and no
   rounding leg.

## Decision

### 1. An exchange is an ordinary rule over facts in different currencies

No new rule kind and no new selector. An exchange rule has a fact per currency, each consumed on one
side: `RECEIVED` (KES) debited to a KES cash account, `GIVEN` (USD) credited to a USD cash account.
Each fact declares its own rate, which is `1` or absent for the functional one. Versioning,
approval, effective dating and resolution are unchanged, as the issue asks.

A rule for an exchange event should use its own `event_code` (for example `FX_EXCHANGE`) and a null
`currency_code` selector. A mixed request has the functional currency as its header currency (ADR
0050 decision 7), so a selector naming the functional currency would also match a pure-functional
request of the same event. This is a convention, documented with the rule's REST contract, not a new
check.

### 2. A fact feeds legs in one currency, checked at submission

`PostingRulePolicy.requireWellFormed` gains one rule: **every leg that draws on one fact is on an
account in one currency**. A version that breaks it is refused at submission with
`accounting.posting_rule_fact_currency_conflict` (422). It is the same refusal posting would raise
under ADR 0050 decision 2, brought forward to where the author can act on it. The check reads the
accounts' currencies, which a leg already references, so it needs no new column.

`requireCanBalance`'s share arithmetic is unchanged, since it answers "can these legs balance for
some amounts" and an exchange passes it. Whether they balance for **these** amounts is the preview's
job (decision 5).

### 3. The balancing gap is a rounding leg the author declares, and nothing else

Rounding is the only gap the engine may close, and only on the leg an approved rule declares.

A rule leg may be marked **rounding**. It carries no fact and no side, names the tenant's
`FX_ROUNDING` account (checked at approval: that account must be the one with that designation, and
its designation is fixed once `ACTIVE`, so it stays true), and has an amount the engine derives.
After `allocate` has converted every other leg, the rounding leg's functional amount is the
difference between the two sides, on the side that restores balance. If the difference is zero the
leg produces **no line**, so a journal has fewer lines, and `line_count` is taken after allocation
as it is for any rule.

The line then goes through the same admission as a caller's rounding line (ADR 0050 decision 6,
`LegConversionPolicy.boundsFxRoundingLine`): at most one on the journal, and the unrounded
conversions of every other line must balance to less than half a minor unit. A gap that is not
rounding is refused with `accounting.fx_rounding_line_invalid` and the journal is not posted. The
bound is the protection: the author's declaration permits a rounding line, the engine proves it is
one.

This does not reverse ADR 0050's rejection of an *engine-generated* rounding line, which was
rejected because nobody had asked for it. Here the author declared it, a second person approved the
version, and the same hard bound applies. It is the "leg the rule's author marked" precedent (ADR
0050 decision 4's residual) applied to a leg the fact set cannot supply.

### 4. A margin is a fact, never a derived plug

A bureau or a SACCO earns a spread: the member pays KES 13,000 for USD 100 whose reference value is
KES 12,950. The KES 50 is income and the engine does not infer it. The product supplies it as a
third fact, in the functional currency, credited to an income account by the rule: the three facts
balance exactly, and every amount is declared by the product and visible in the request.

Rejected: a derived "balancing" leg that absorbs any difference into a spread account. It is a
silent plug, the thing ADR 0050 rejected, and it would turn a wrong rate into booked income. With
ADR 0054 enforcing, each foreign fact's rate is also held to the reference, so the margin cannot be
anything the product chooses: it is whatever the declared rates and the declared functional amounts
leave.

### 5. The preview and the dry run cover it

A rule version's submission preview allocates sample facts and runs the legs through the posting
policy (`PostingRuleService.previewVersion`). Its sample facts gain the optional
`functional_per_unit_rate`, so the preview of an exchange converts, balances in functional and
applies the rounding leg and the ADR 0054 check exactly as the engine will. The dry run takes the
same path. Dry run, preview and posting share `PostingLegsPolicy.settle`, as ADR 0050 decision 2
requires, so the three cannot disagree.

A submission whose preview does not balance is refused as it is today. An exchange rule's author
therefore proves the rule against realistic amounts before a checker sees it.

### 6. Fingerprint and idempotency are unchanged

Each fact's rate is already in the request fingerprint (ADR 0050 decision 11), so a retry with a
different rate is a different request and is refused as a conflict. The derived rounding line is a
resolved leg and, as ADR 0023 says of every resolved leg, is never hashed. A replay is therefore a
replay and posts nothing twice.

### 7. The reference check applies to every foreign fact

Each foreign leg of a rule-driven journal goes through ADR 0054's check, in the same function and
the same transaction, so a rule-driven exchange cannot carry a rate outside the tenant's band. The
rounding leg is functional and exempt, since decision 3's bound already governs it.

### 8. Schema: one column and its shape

`posting_rule_leg` gains `is_rounding BOOLEAN NOT NULL`, backfilled `FALSE`, and the migration:

- makes `amount_source` and `direction` nullable and adds `chk_posting_rule_leg_rounding_shape CHECK
  ((NOT is_rounding AND amount_source IS NOT NULL AND direction IS NOT NULL) OR (is_rounding AND
  amount_source IS NULL AND direction IS NULL AND NOT is_residual AND amount_percentage = 100))`, so
  a rounding leg has no fact and no side, and an ordinary leg is exactly what it was;
- adds `uq_posting_rule_leg_rounding`, a partial unique index on `(organisation_id,
  posting_rule_version_id) WHERE is_rounding`: at most one rounding leg per version;
- restates `V8`'s comments for the three columns.

`requireWellFormed` ignores a rounding leg when it counts sides, shares and residuals, and still
requires at least one debit and one credit among the others.

No other table changes. `ApplicationRolePrivilegesTests`' map is unaffected (no new table).

### 9. REST

The leg DTO gains `rounding` (default `false`). When `true`, `amount_source` and `side` are absent
and a request carrying either is a 422. A sample fact DTO gains `functional_per_unit_rate`, a
decimal string by ADR 0050's convention, required only for a fact whose account currency is foreign.
The new codes are published in `docs/api` and the error documentation, and
`docs/architecture/accounting-foundation.md` gains the exchange-rule example.

### 10. One migration

`V55` (the next free number on `main`): decision 8 only. It asserts its pre- and post-conditions
in-file (every existing leg keeps a fact and a side, the new index exists, the shape CHECK validates
against every row) and is not idempotent, as `V43`, `V47` and `V49` are not. It takes `lock_timeout`
5 s: `posting_rule_leg` is configuration, not a hot table.

## Owner questions

1. **The rounding gap.**
   - **A. A rounding leg the rule's author declares, derived and bounded by the engine
     (recommended).** Decision 3. A product need not replicate the half-minor-unit rule.
   - B. The product supplies the residue as a fact in the functional currency. No schema change, no
     derived amount, and every product that exchanges must compute the same bound the engine already
     checks. Without a column, this record would have no migration.
2. **A margin or spread.**
   - **A. A functional fact the product supplies, credited by the rule (recommended).** Decision 4.
   - B. A derived spread leg bounded by ADR 0054's tolerance. Convenient, and a silent plug whose
     bound exists only for tenants that enforce.
3. **Which account takes the rounding leg.**
   - **A. Only the tenant's `FX_ROUNDING` account (recommended).** Decision 3: one account, one
     bound.
   - B. Any functional income or expense account the author names. Looser, and the bound would then
     protect nothing in particular.
4. **Fact-currency conflict at submission.**
   - **A. Refuse at submission (recommended).** Decision 2.
   - B. Leave it to the preview and posting. No new code, and an author finds out later.

## Assumptions

- The rule resolver, versioning and approval are right and unchanged. This record adds one leg kind
  and one submission check.
- A product module that exchanges currency declares each foreign fact's rate itself, taking it from
  ADR 0054's read port when a tenant enforces.
- Exchange is a two-currency event in practice. The design does not limit the facts to two, and the
  `FX_ROUNDING` bound is per journal, not per pair.
- No tenant posts exchanges through a rule today, so no existing rule version is affected.

## Interactions

- [ADR 0054](0054-reference-exchange-rates-and-tolerance.md): decision 7. Independent of delivery
  order, since without ADR 0054 the check is simply absent.
- [ADR 0055](0055-period-end-fx-revaluation.md): an exchange posts at the declared rate, so any
  difference to the closing rate is revalued at period end.
- [ADR 0056](0056-foreign-currency-control-accounts.md): an exchange into or out of a foreign
  control account carries a position reference like any other rule leg, so its sub-ledger proof is
  unaffected.

## The pull requests

1. **This record and the ERD.** No code.
2. **The migration (`V55`) and the rule model.** Decisions 2, 3, 8 and 10: the column, the shape
   check, `requireWellFormed`, the derivation in `PostingRulePolicy.allocate`, the persistence
   mapping, and tests (a USD-in KES-out exchange that balances, one that misses by a minor unit and
   is carried by the rounding leg, one that misses by more and is refused, a conflicting fact
   currency, and both rate directions).
3. **The preview, REST and documentation.** Decisions 1, 5, 6, 7 and 9: sample-fact rates, the DTOs,
   the exchange-rule example, and the fingerprint and replay tests.

## Consequences

- A product can post an exchange through one approved, versioned rule instead of a manual journal.
- A one-minor-unit rounding difference no longer fails a real exchange, and a larger gap still does.
- Every amount in an exchange is declared by the product and visible: the engine derives only the
  rounding line, and only within the bound ADR 0050 already set.
- An author is told at submission when a fact's legs cannot share a currency.
- Rule legs gain a third shape, so every reader of `posting_rule_leg` must treat a null fact and a
  null side as a rounding leg.
