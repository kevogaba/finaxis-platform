# Accounting foundation

> Accounting is decided once, before any table exists. This document is the canonical design
> record for the Finaxis ledger: money, dates, the ledger model, the invariants, the posting
> lifecycle and the query patterns. It was written before any table existed and creates no schema
> and no code itself; the issues that followed implemented it, and the sections that describe
> shipped behaviour (the journal line-count key, the daily-balance projection, the reports) say so.
> Implementations follow it rather than re-derive it.

Sources verified on: 2026-08-31.

## What This Document Freezes

- How money, currency and exchange rates are represented, rounded and allocated.
- Which date or timestamp answers which accounting question, and which one selects a period.
- What the general ledger is, what a subsidiary ledger is, and which module owns which rows.
- Sixteen numbered invariants, `INV-1` … `INV-16`, that later issues cite by number.
- The posting lifecycle, reversal, fiscal periods, concurrency and maker-checker.
- The seven query patterns, the indexes that serve them, the single projection, the pagination
  contract, and the measured thresholds at which any of it is revisited.

This is the architectural half of a pair. The physical half — tables, columns, constraints and
identifier conventions — is [the accounting schema](../database/accounting-erd.md). The two must
agree; where the schema is more specific about a column or a constraint, the schema is the
authority and this document defers to it.

| Record | Covers |
| --- | --- |
| [ADR 0018](../adr/0018-financial-transaction-atomicity-invariant.md) | One PostgreSQL transaction for every financial effect |
| [ADR 0019](../adr/0019-accounting-money-representation-and-rounding.md) | Money representation, rounding, direction, currency |
| [ADR 0020](../adr/0020-immutable-ledger-and-reversal-only-correction.md) | Immutable journals, reversal-only correction, ledger architecture |
| [ADR 0017](../adr/0017-bian-semantic-reference-architecture.md) | BIAN as semantic reference, not deployment blueprint |
| [ADR 0024](../adr/0024-journal-line-append-guard-and-trigger-policy.md) | The journal-line append guard, and when a database trigger is justified |
| [ADR 0025](../adr/0025-serializable-posting-and-the-covering-period-lock.md) | Serializable posting, and the covering-period lock |
| [Accounting schema](../database/accounting-erd.md) | Tables, columns, constraints, indexes |

## Scope And Non-Goals

### What This Document Decides

- The representation and arithmetic rules for every monetary amount in the platform.
- The date semantics: which column drives accounting and which columns are descriptive.
- The ledger architecture: authoritative rows, derived rows, and ownership boundaries.
- The invariants that make a posting correct, and how each is enforced.
- The performance envelope, the query patterns, the indexing strategy and the evidence
  thresholds that would justify changing any of it.

### What This Document Does Not Decide

- **It creates no schema.** No table, no column, no migration, no jOOQ, no Kotlin. Accounting
  migrations are written by #36, #40, #44, #46 and #47 against the schema document.
- It does not specify REST paths, DTO shapes or OpenAPI documents; those are #52's, governed by
  [API governance](api-governance.md) and [API versioning](api-versioning.md).
- It does not define product semantics. What a savings deposit *means* belongs to the savings
  module; this document defines only how its financial consequence reaches the ledger.
- It does not choose a chart of accounts. The account catalogue is tenant data, not design.
- It does not enumerate permission codes. Those are seeded by #34 following the existing
  `<entity>.<action>` convention.

## Benchmark Matrix

Four reference points are used throughout: **BIAN** v14.0.0 (a semantic reference architecture
with no physical model), **Martin Fowler's** accounting patterns, **Apache Fineract** (a
production core-banking schema for exactly this domain) and **Apache OFBiz** (a mature
general-ledger data model). Each row states what each reference does and what Finaxis decided.

Fineract cells are read from the published SchemaSpy documentation of `fineract_default`; OFBiz
cells from the `trunk` entity model. Both are cited under [Benchmark Sources](#benchmark-sources)
with the exact URLs and the claims that could not be verified.

| Design question | BIAN | Fowler | Fineract | OFBiz | Finaxis decision and rationale |
| --- | --- | --- | --- | --- | --- |
| Money representation | Silent on physical representation; semantic APIs only | Explicit `Money` value object, no binary floating point; scale not fixed | `acc_gl_journal_entry.amount DECIMAL(19,6)` | `currency-amount` → `NUMERIC(18,2)`, `currency-precise` → `NUMERIC(18,3)`, `fixed-point` → `NUMERIC(18,6)`, all `java.math.BigDecimal` | `NUMERIC(23, 6)` → `BigDecimal`; rates `NUMERIC(20, 10)` with `CHECK (exchange_rate > 0)`. Six fractional digits cover every ISO 4217 exponent (maximum 4) plus accrual headroom; 17 integer digits survive any SACCO aggregate. Float banned and enforced |
| Sign versus direction | Not addressed | Signed entries of opposite sign that must sum to zero | `type_enum SMALLINT` (debit or credit) with a positive `amount` | `debitCreditFlag` indicator with a positive `amount` | Direction, not sign: `direction TEXT CHECK (direction IN ('DEBIT','CREDIT'))` plus `CHECK (amount > 0)`. **Adopt Fineract and OFBiz over Fowler** — a signed amount makes "debit or credit" depend on the account's normal balance, a derived reading, and makes a zero-value line representable. A STORED generated `signed_functional_amount` serves ad-hoc SQL |
| Multi-currency | Not addressed | `Money` carries a currency; no functional-amount pattern | One `currency_code VARCHAR(3)` and one `amount`; no functional amount, no rate on the entry | `amount`/`currencyUomId` **plus** `origAmount`/`origCurrencyUomId` on `AcctgTransEntry`; no rate column on the line | **Adopt OFBiz's dual-amount shape**, add the rate: five columns always populated. Invariant enforced on `functional_amount` only |
| Transaction container | `FinancialBookingLog` control record with a `LedgerPosting` behaviour qualifier | `Accounting Transaction` links two or more entries; two-legged and multi-legged variants | **None** — headerless; the entry *is* the line, correlated by `transaction_id VARCHAR(50)` | `AcctgTrans` header plus `AcctgTransEntry` lines, composite key `(acctgTransId, acctgTransEntrySeqId)` | **Adopt header plus lines, reject Fineract's headerless model.** Without a header there is nowhere for balanced totals, the entry number, the reversal link or the period binding, and every "show me this journal" becomes a self-join on a correlation column |
| Immutability of posted entries | Not addressed | Entries are immutable; corrections are adjustments | `lastmodified_date` and `lastmodifiedby_id` on the entry; `reversed` flag set in place | `AcctgTrans` carries `lastModifiedDate` and `lastModifiedByUserLogin` alongside `isPosted` | **Adopt Fowler's strict immutability**, and be precise about how far the physical backing reaches. No `updated_at`, no `updated_by`, no `row_version` on `journal_entry` or `journal_line`; `REVOKE UPDATE, DELETE` on a least-privilege role (#54) for the update and delete cases; and `V13`'s statement-level `trg_journal_line_append_guard` for the append case the revoke does not cover, complete only once #54 lands because `line_count` is itself mutable until then. Not *physical* immutability: a new journal can always be inserted, which is what a reversal is |
| Reversal mechanism | Not addressed | Three named adjustments: Replacement, **Reversal**, Difference | `reversed BIT` plus a `reversal_id` self-foreign-key, set by `UPDATE` on the original row | No reversal-link field on `AcctgTrans` in the entity model; reversal is service-level | **Adopt Fowler's Reversal Adjustment, reject Fineract's in-place UPDATE.** A contra-journal with `entry_type='REVERSAL'`, direction flipped, the **same positive amounts**, and `reverses_journal_entry_id` on the new row |
| Fiscal periods | Not addressed | Balances are computed over a time period; no period entity prescribed | `acc_gl_closure` — `office_id`, `closing_date DATE`, `is_deleted BIT`; no status, and journals carry no period reference | `CustomTimePeriod` in `org.apache.ofbiz.common.period` with `parentPeriodId`, `periodTypeId`, `fromDate`, `thruDate` and an `isClosed` indicator | **Reject both.** `accounting_fiscal_year` plus `accounting_fiscal_period` with an explicit FSM. Fineract's closure-date model cannot express `LOCKED` versus reopenable, nor bind a posted journal to a period; OFBiz's is over-general with no accounting FSM |
| Posting-rule indirection | Fact-in, instruction-out; no rule model | **Posting Rule** and **Secondary Posting Rule** patterns, plus "Handling a Rule Change" | Three overlapping mechanisms: `acc_accounting_rule`, `acc_product_mapping`, `acc_gl_financial_activity_account` | Default-account mappings such as `GlAccountTypeDefault` and `PartyGlAccount`, keyed by `glAccountTypeId` | **Adopt Fowler's Posting Rule, reject Fineract's dual mechanism** — a reviewer cannot tell which of the two governs a given posting. One path: `posting_rule` → effective `posting_rule_version` → `posting_rule_leg` → account. **Versioned and effective-dated is a Finaxis addition** neither benchmark has |
| Balance storage | Not addressed | Balance is derived as the sum of the account's entries | `office_running_balance` and `organization_running_balance` stored on **every** journal entry row, with `is_running_balance_calculated BIT` | `GlAccountHistory` stores `openingBalance`, `postedDebits`, `postedCredits`, `endingBalance` per `CustomTimePeriod`; the `AcctgTransEntrySums` view sums lines grouped by account and `debitCreditFlag` | **Adopt Fowler: balances are derived.** Reject a stored balance carried by the account — a per-account write hotspot on every posting and a silent divergence risk. Exactly one projection, `gl_account_daily_balance`, rebuildable and never authoritative. `AcctgTransEntrySums` exists to paper over a header join the denormalised Finaxis line does not have |
| Branch and office dimension | Not addressed | Descriptors on the entry | `office_id` on every journal entry row, foreign key to `m_office`; `acc_gl_account` has no office column | `organizationPartyId` on `AcctgTransEntry` and `GlAccountOrganization`; no branch concept | `branch_id` on both `journal_entry` and `journal_line`. `gl_account` is **tenant-scoped, never branch-scoped** — one chart per tenant, branch is a dimension on the posting |
| Trial balance | Not addressed | Sum entries per account over a period | Computed by application query; the only non-foreign-key index on the journal table is `transaction_date_index` | The `AcctgTransEntrySums` view, joined back to `AcctgTrans` for `isPosted` and `transactionDate` | Aggregate over `journal_line` on a purpose-built composite index (#49); at month and year scale, read `gl_account_daily_balance` (#47) instead of scanning lines |
| Subsidiary-ledger ownership | Position Keeping owns positions; "reconciled financial transactions are subsequently used for posting to the accounting systems" | Accounts are generic containers; no ownership split | Product tables are the subledger, and the GL entry holds hard foreign keys to `m_loan_transaction`, `m_savings_account_transaction`, `m_client_transaction`, `m_share_account_transactions` | `AcctgTrans` holds foreign keys to `Invoice`, `Payment`, `FinAccountTrans`, `Shipment`, `WorkEffort`; `AcctgTransEntry` carries `partyId` and `productId` descriptors | **Product modules own their positions; accounting owns the general ledger and holds no foreign key into a product table.** Reject BIAN's sequencing: the GL journal commits in the same transaction as the position, so there is no reconcile-then-post step |
| Control accounts | "Multiple levels of consolidation (sub-ledgers)" | An account collects entries and provides summarising behaviour | `acc_gl_account.account_usage` (header or detail) with `parent_id` and `hierarchy`; no control-account classification | `GlAccount.parentGlAccountId` and category or group membership; no control flag | A control account **is** a GL account with no independent lifecycle. Classification lives on `gl_account` as `is_control_account` and `control_subledger_kind`. Reconciliation *runs* are separate evidence rows (#46) |
| Idempotency and source lineage | Not addressed | `Event` with "Linking to Events" and "Maintaining the Event Trace" | `transaction_id VARCHAR(50)` correlation plus `entity_type_enum`/`entity_id`, with no uniqueness on the source key | `theirAcctgTransId` on `AcctgTrans` plus the per-source foreign keys above | **Exactly one domain mechanism**: `posting_request.source_reference`, unique per `(organisation_id, source_module, source_reference)`, reusing the proven `identity_dispatch_log.dispatch_key` pattern. `source_entity_type` and `source_entity_id` are descriptive, not keys and not foreign keys |
| Maker-checker on configuration | No maker-checker primitive (deviation `FX-DEV-007`) | Not addressed | `m_permission.can_maker_checker BIT DEFAULT b'1'` across 865 permissions, with `m_portfolio_command_source` carrying `maker_id`, `made_on_date`, `checker_id`, `checked_on_date` and `command_as_json` | No maker-checker construct in the accounting entity model | Privileged accounting operations require a persisted checker distinct from the maker, gated by permission codes, following the platform's existing `user.invite`/`user.approve` split and the `require_maker_checker_*` tenant settings |

### Benchmark Sources

| Source | Fetched | Provides |
| --- | --- | --- |
| `https://fineract.apache.org/docs/database/` | 200 HTML | Table index for the `fineract_default` schema |
| `https://fineract.apache.org/docs/database/tables/acc_gl_journal_entry.html` | 200 | Columns, types and indexes of the journal table |
| `https://fineract.apache.org/docs/database/tables/acc_gl_account.html` | 200 | Chart-of-accounts columns |
| `https://fineract.apache.org/docs/database/tables/acc_gl_closure.html` | 200 | The closure-date period model |
| `https://fineract.apache.org/docs/database/tables/acc_accounting_rule.html` | 200 | Rule table columns |
| `https://fineract.apache.org/docs/database/tables/acc_product_mapping.html` | 200 | Product-mapping columns |
| `https://fineract.apache.org/docs/database/tables/acc_gl_financial_activity_account.html` | 200 | The third mapping mechanism |
| `https://fineract.apache.org/docs/database/tables/m_permission.html` | 200 | `can_maker_checker` |
| `https://fineract.apache.org/docs/database/tables/m_portfolio_command_source.html` | 200 | Maker and checker columns |
| `https://raw.githubusercontent.com/apache/ofbiz-framework/trunk/applications/datamodel/entitydef/accounting-entitymodel.xml` | 200 | `AcctgTrans`, `AcctgTransEntry`, `GlAccount`, `GlAccountHistory`, `AcctgTransEntrySums` |
| `https://raw.githubusercontent.com/apache/ofbiz-framework/trunk/framework/common/entitydef/entitymodel.xml` | 200 | `CustomTimePeriod` |
| `https://raw.githubusercontent.com/apache/ofbiz-framework/trunk/framework/entity/fieldtype/fieldtypepostgres.xml` | 200 | PostgreSQL SQL types for `currency-amount` and friends |
| `https://martinfowler.com/eaaDev/AccountingNarrative.html` | 200 | The narrative and the three adjustment patterns |
| `https://martinfowler.com/eaaDev/AccountingTransaction.html` | 200 | Signed entries summing to zero |
| `https://martinfowler.com/eaaDev/Account.html` | 200 | Balance derived from entries |
| `https://martinfowler.com/apsupp/accounting.pdf` | 200 | Document outline naming Posting Rule and Secondary Posting Rule |
| BIAN v14.0.0 | See [BIAN service landscape](bian-service-landscape.md) | Financial Accounting and Position Keeping semantics |

Three claims are deliberately narrower than they could be, because the primary sources do not
support more:

1. **OFBiz stored balances.** What the `trunk` entity model shows today is `GlAccountHistory`
   with `openingBalance`, `postedDebits`, `postedCredits` and `endingBalance`, keyed by
   `(glAccountId, organizationPartyId, customTimePeriodId)`. A running balance field on the
   `GlAccount` row itself is not present in that file. The Finaxis position is unchanged and
   independent of the naming: **no stored balance is carried by the account**, in any form.
2. **OFBiz reversal.** The entity model carries no reversal-link field on `AcctgTrans`, so
   reversal must be service-level behaviour. The service implementation was not fetched, so no
   claim is made about how OFBiz reverses, only that the *schema* records no link.
3. **OFBiz posting-rule indirection.** `GlAccountTypeDefault` and `PartyGlAccount` were read
   directly; the wider set of OFBiz account-resolution services was not, so the row describes
   the mapping entities rather than the resolution algorithm.

Re-verify these sources when a benchmark publishes a major release, or twelve months from the
"Sources verified on" date above, whichever is first, and bump that date.

## Money And Currency

### Amount Representation

**Every monetary amount is `NUMERIC(23, 6)`, mapped to `java.math.BigDecimal`.** Six fractional
digits cover every ISO 4217 currency exponent — the maximum in use is 4, for CLF and UYW — and
leave two digits of headroom so per-line interest accrual and allocation residue do not accumulate
error at the storage boundary. Seventeen integer digits survive any aggregate a SACCO will
produce, including seven years of consolidated turnover in a minor-unit currency.

**Exchange rates are `NUMERIC(20, 10)` with `CHECK (exchange_rate > 0)`**, deliberately a different
type from an amount. A rate is a ratio, not a quantity of money; giving it the money type invites
it to be summed, averaged into a balance, or added to an amount without a compiler or a reviewer
noticing.

**Binary floating point is banned in accounting schema and code**, and both halves are enforced
rather than reviewed:

- `AccountingBoundaryRuleTests.accounting code never uses binary floating point` forbids `Double`
  and `Float` anywhere under `com.finaxis.platform.accounting..`;
- `FoundationSchemaNumericTypeTests` forbids any `double precision` or `real` column in any
  application table — wider than accounting on purpose, so it is meaningful before the
  accounting tables exist rather than passing vacuously until issue #36.

A rule that is only written down is a rule that is eventually broken by a hurried change. These
two tests are the reason this decision survives contact with the next twenty pull requests.

### Rounding And Allocation

**Rounding is `HALF_EVEN` at the currency's minor unit** for any amount that is presented,
settled or reported. Intermediate computation stays at scale 6 and is rounded once, at the
boundary, never repeatedly.

**`BigDecimal.divide` without an explicit scale and `RoundingMode` is banned.** Its default throws
`ArithmeticException` on a non-terminating decimal expansion, which converts a rounding-policy
question into a production incident on the first third-of-a-shilling split. The constraint feels
pedantic at each call site and is kept for exactly that reason: the failure it prevents is
invisible in tests written with round numbers.

**Allocation residue is assigned, not scattered.** When an amount is split across N legs, the
posting rule marks exactly one leg `is_residual`; that leg receives the difference between the
total and the sum of the other legs. **The total is never re-rounded.** A split is therefore
reproducible from the rule and the input, and the double-entry invariant holds exactly rather
than approximately.

### Currency Policy

Currency is `CHAR(3)` with `CHECK (currency_code ~ '^[A-Z]{3}$')` — the same regex the foundation
schema already applies to `organisation.base_currency_code`.

**There is deliberately no `currency` reference table.** Validation stays where it already lives:
`java.util.Currency`, reached through `MoneyPolicy` - `requireCurrency` where a code merely has to
be known, and `requireSettlementCurrency` where a code is being *chosen* as a unit for future
postings and must therefore also have a minor unit. Both supply points for a tenant's functional
currency use the latter: organisation provisioning (create and amend). The `base_currency` tenant
setting does not supply one: it mirrors the organisation's column and refuses writes. A second
source of truth for currency codes is a bug factory — it has to be seeded, migrated, kept in step
with a standard that already ships with the JDK, and reconciled with the JDK's view every time the
two disagree.

### Multi-Currency Extension Points

**Every money-bearing row carries five columns, always populated:**

| Column | Type | Meaning |
| --- | --- | --- |
| `currency_code` | `CHAR(3)` | The currency the transaction actually happened in |
| `amount` | `NUMERIC(23, 6)` | The amount in that currency, always positive |
| `functional_currency_code` | `CHAR(3)` | The tenant's reporting currency |
| `functional_amount` | `NUMERIC(23, 6)` | The amount in the reporting currency, always positive |
| `exchange_rate` | `NUMERIC(20, 10)` | Transaction to functional, strictly greater than zero |

A single-currency tenant sets the two currencies equal, the two amounts equal, and the rate to
`1`. This is OFBiz's `origAmount`/`origCurrencyUomId` shape, adopted from day one, with the rate
added so the conversion is self-describing rather than inferable.

**The double-entry balance invariant is enforced on `functional_amount` only.** Transaction
amounts in different currencies are not required to balance against each other; requiring it
would make a multi-currency journal inexpressible.

**Why this is not speculative generality.** It is the one place the design pays before the
requirement lands, and the arithmetic is decisive. `journal_line` is immutable and grows at
roughly 200 million rows a year. Adding a functional-currency column later means backfilling data
nobody has: the rate that applied at each historical posting instant is not recoverable after the
fact, because the rate was never recorded. Three columns now, or an unfixable gap in the ledger
later. No speculative behaviour accompanies them — there is no rate table, no revaluation engine,
and no multi-currency reporting until a requirement asks for one.

### Posting Across Currencies

#122 is that requirement for posting, decided in
[ADR 0050](../adr/0050-per-account-currency-and-declared-exchange-rates.md). There is still no rate
table, no revaluation and no transaction-currency reporting; what exists is a posting whose caller
declares the rate.

**An account holds one currency, and a line is in its account's currency.** `gl_account
.currency_code` (`V48`) defaults to the tenant's functional currency and is frozen once a line
references the account, by `fk_journal_line_account_currency`. The engine refuses a leg in any other
currency with `accounting.leg_currency_not_account_currency`, after it has read the account and
before it converts anything. `accounting.currency_not_supported` is left to a sub-ledger provider
that answers in a currency it was not asked for.

**The rate is functional units per one unit of the leg's currency.** `1 USD = 129.5 KES` in a KES
tenant is `129.5`; the Kotlin name, `functionalPerUnitRate`, says so. A rate is valid when it is
greater than zero and has at most ten integer and ten fractional digits once trailing zeros are
stripped (`NUMERIC(20, 10)`); anything else is **refused, not rounded**
(`accounting.exchange_rate_invalid`). It is stored at scale 10. A leg in the functional currency may
omit its rate and functional amount; if it declares them, the rate must be exactly `1` and the
functional amount its amount, and it is stored as `1` either way.

**Three declarations, and any two that disagree are refused.** A foreign leg written by a caller
(a manual journal) carries its amount, its rate and its functional amount, and the engine
recomputes `(amount × rate)` rounded `HALF_EVEN` at the functional minor unit:

| The leg | Refused with |
| --- | --- |
| no rate, or no functional amount | `accounting.exchange_rate_required` |
| a rate outside `NUMERIC(20, 10)`, or not positive | `accounting.exchange_rate_invalid` |
| a recomputation that rounds to zero | `accounting.functional_amount_rounds_to_zero` |
| a functional amount other than the recomputation (an inverted rate lands here) | `accounting.functional_amount_mismatch` |

A **rule-driven** posting declares the rate on the fact (`FinancialFact.functionalPerUnitRate`),
and the allocator converts the legs: each non-residual share is `round(share × rate)`, and the
residual leg takes the side's converted total, `round(fact amount × rate)`, less the other shares,
so both sides of a fact convert to the same total and the journal balances by construction. That
residual can differ from its own `round(amount × rate)`, so an allocated leg is not recomputed: the
engine is told which kind of leg it settles (`LegConversion.ALLOCATED` against `DECLARED`), never
given a tolerance. A **reversal** copies each original line's amount, rate and functional amount,
so it negates the original exactly in both currencies, at the original's rate.

**The balance is decided on functional amounts.** The header's totals are the functional sums, a
manual draft is balanced on functional amounts at submission, and transaction amounts in different
currencies are never compared.

**A rounding residue is an explicit, bounded line.** When a manual journal converts two or more
foreign lines, their rounding can leave it a few minor units out of balance. The caller posts that
residue on the tenant's `FX_ROUNDING` account; the engine never adds a line or moves a residue. Such
a line is allowed once per journal, and only while the journal's other lines balance **before
rounding**: the signed sum of `amount × rate` over them must be less than half a functional minor
unit (`accounting.fx_rounding_line_invalid`). Consistent rates leave that sum at exactly zero, so
the line carries the lines' rounding and nothing else; two lines of one currency at different rates
leave the FX difference itself, which belongs on an ordinary account however small it is. A rule's
leg on the account is held to the same rule. A reversal is exempt, as #370's year-end `CLOSING`
journal will be (`LegConversionPolicy.boundsFxRoundingLine`).

**A declared rate is checked against the approved reference, for a tenant that enforces**
(#444, ADR 0054). A tenant enforces exactly when it has an approved default tolerance
(`exchange_rate_tolerance` with no currency); with none, nothing in this paragraph applies and a
posting is exactly what it was. An enforcing tenant's foreign leg declares a rate `d` that must be
within the band of the reference `r`, the approved `DAILY` `exchange_rate` row with the greatest
rate date on or before the posting date and no more than the currency's `max_rate_age_days` before
it: `|d - r| <= r * bps / 10000`, exact in `BigDecimal`, the edge inclusive. The currency's own
approved tolerance, when it has one, replaces the default's band and age bound. The refusals are

| The leg | Refused with |
| --- | --- |
| a rate outside the band (an inverted rate lands here too) | `accounting.exchange_rate_outside_tolerance` |
| no approved `DAILY` reference within the age bound | `accounting.exchange_rate_reference_missing` |

both 422, naming the currency and the posting date and never a rate or an amount. The engine reads
the references and the tolerance once per journal, inside its `SERIALIZABLE` transaction; the dry
run, a rule's submission preview and a manual journal's submission judge the same snapshot through
the same function (`DeclaredRatePolicy.checkDeclaredRate`), and a manual journal is judged again
at approval, since a reference can be superseded between the two. A `REVERSAL` is exempt
(`DeclaredRatePolicy.checksDeclaredRates`), as it mirrors lines admitted when posted. A product
module reads the reference it should declare from through `ExchangeRateReference.rateFor`, so the
common case never trips the check; a rate outside the band is refused, not queued, because a
product commits its business effect and its journal in one transaction (ADR 0018).

**One journal may hold several currencies.** The header's `currency_code` is the transaction
currency every line shares, or the functional currency when they are mixed. `posting_request
.currency_code` and the rule selector's currency are the same value computed over the facts (the
functional currency when there are none). The verification read and the header-versus-lines proof
hold a header in a foreign currency to lines in that currency only, and admit any mix under a
functional one.

**The rate is in the request fingerprint** when a fact declares one, behind a marker byte of its
own, so a replay at the same rate replays, a retry at another rate is
`accounting.posting_request_conflict`, and no digest written before changes (ADR 0023's amendment).

**Who checks a rate.** A manual journal's checker, who is never its maker; a product module is
accountable for the rate it declares, recorded on every line and in the fingerprint. A tolerance
against a reference rate needs a rate table and is deferred.

**An exchange is one rule over facts in two currencies** (#447,
[ADR 0057](../adr/0057-posting-rules-that-exchange-between-currencies.md)). A member gives USD
100.01 at 129.53 and receives EUR 100.00 at 129.542948 in a KES tenant. The product declares two
facts, each with its own rate, and one approved rule, with its own `event_code` (`FX_EXCHANGE`)
and no `currency_code` selector (a mixed request has the functional currency as its header
currency, so a selector naming it would also match a pure-functional request of that event):

```json
{
  "effective_from": "01-01-2027",
  "legs": [
    {"side": "DEBIT",  "account_id": "<USD cash>", "amount_source": "GIVEN"},
    {"side": "CREDIT", "account_id": "<EUR cash>", "amount_source": "RECEIVED"},
    {"rounding": true, "account_id": "<the FX_ROUNDING account>"}
  ]
}
```

The facts are `GIVEN` (`100.01 USD`, `functional_per_unit_rate` `129.53`) and `RECEIVED`
(`100.00 EUR`, rate `129.542948`). The allocator converts each leg, `round(100.01 x 129.53)` =
`12954.30` debited and `round(100.00 x 129.542948)` = `12954.29` credited, and the rounding leg
is what it derives: the functional difference, `0.01`, as a `CREDIT` to the `FX_ROUNDING` account
in KES. When the sides agree there is **no rounding line at all**. The line is not a plug: the
engine's FX-rounding bound judges it on every posting and dry run, so a gap of half a minor unit
or more is `accounting.fx_rounding_line_invalid`, and a margin is a third functional fact the
product declares, credited to an income account by the rule, never a derived leg (decision 4).

A leg may also settle at carrying value (`settles_at_carrying`, ADR 0058, `V57`): the engine
reads the position of the leg's account and branch scope as of the posting date, restates the
line at `C = |Φ| x a / |F|` (rounded half-even; the whole `|Φ|` when `a = |F|`), keeps the market
value `M` in `journal_line.market_functional_amount` and derives one realised line `|M - C|` on
the tenant's `FX_REALISED` account (the flagged line's side when `M > C`, the other when
`M < C`, none when equal). Only a reduction of a foreign monetary balance qualifies, one flagged
line per account per journal, and a reversal mirrors `C` and the realised line with no market
amount. The realised line makes the journal mixed, so its header is in the functional currency.
The operator proof is `docs/operations/sql/journal-realised-fx.sql`.

The rule is held to four checks. Each fact's legs sit on accounts of one currency
(`accounting.posting_rule_fact_currency_conflict`, at submission and approval). The rounding leg
names the tenant's `FX_ROUNDING` account and no other, and a version holds at most one
(`accounting.posting_rule_legs_invalid`). Each foreign fact's declared rate goes through the
approved reference check of ADR 0054 where the tenant enforces it, while the rounding line, in the
functional currency, is exempt from it (the FX-rounding bound governs it instead). And a retry
replays: the derived rounding line is a resolved leg and is never hashed, so the same facts in any
order are the same fingerprint and return the first journal (`replayed`), while a different rate
on the same source reference is `accounting.posting_request_conflict`. The REST shape is in
`docs/api/foundation-api.md` ("Posting rules").

**What stays functional.** Control accounts and the FX-rounding account are in the functional
currency, and the sub-ledger proof compares functional balances. Journal detail adds each line's
currency, amount and rate. A foreign account is open for deactivation while either its functional
or its own-currency balance is non-zero.

**Balances in each account's own currency** (#443,
[ADR 0053](../adr/0053-balances-in-each-accounts-own-currency.md), Accepted, `V51`).
`gl_account_daily_balance` carries own-currency columns beside the functional ones, built,
rebuilt and proven like them and read through the same checkpoint rule. The account ledger, the
trial balance (with its CSV export), the balance sheet and an account balance route show an
account's own-currency figure beside the functional one: the ledger carries both running
balances, and the trial balance and the balance sheet add an `account_currency_*` figure to each
line, reading `amount` only for the tenant's foreign-currency accounts (the foreign set is derived
inside `LedgerBalanceSnapshot` from the chart's currencies, never named by a caller). Totals stay
functional.

## Accounting Dates And Timestamps

Five temporal columns exist and each answers exactly one question. Confusing them is the most
common way a ledger silently posts into the wrong period.

| Column | Type | Question it answers | Drives accounting? |
| --- | --- | --- | --- |
| `created_at` | `TIMESTAMPTZ` | When did this row physically appear? | **Never** |
| `posted_at` | `TIMESTAMPTZ` | At which instant did the journal become immutable? | Audit and ordering only |
| `posting_date` | `DATE` | Which accounting day does this journal post into? | **Yes — it alone selects the fiscal period** |
| `transaction_date` | `DATE` | When did the source module's event occur? | Descriptive only |
| `value_date` | `DATE` | From when does this affect interest or float? | **Never selects a period** |

`posting_date` is *not* a synonym for the tenant's current business date. It defaults to it, and
for an ordinary same-day posting the two are equal — but a backdated correction posts into an
earlier open period, and there `posting_date < business_date`. Collapsing the two names, as an
earlier draft of this document did, makes backdating inexpressible and puts this document in
direct conflict with ADR 0022, which the posting code implements. The tenant's current day is read
from the `business_date` table; the journal column that selects the period is `posting_date`.

**The business date that `posting_date` defaults to is read from the `business_date` table, never
from a clock.** The platform
already owns a controlled business date per organisation with an FSM (`OPEN`, `CLOSING`,
`CLOSED`, `ADVANCING`) and an append-only `business_date_history`. Accounting consumes it through
an inverted port and has no other source. A posting path that calls `LocalDate.now()` is a defect.

**`posted_at` is a distinct column from `created_at` on purpose.** A `posting_request` may be
created and its journal posted at different instants — a request can be rejected, retried, or
resolved against a rule that must first be looked up — so collapsing the two loses the moment the
journal actually became final.

**`business_date != transaction_date` is normal, not an anomaly.** A Friday-evening teller
transaction may post on Monday's business date after a weekend close. Both values are retained
and neither is derived from the other: `transaction_date` answers "when did this happen in the
world", `business_date` answers "which day's books does it land in". Reporting that mixes them
produces two different correct answers to two different questions.

**Timezone rule.** All `TIMESTAMPTZ` values are UTC. All `DATE` columns are tenant-local business
dates and are **never** timezone-converted — converting a business date is how a period-end
posting moves into the wrong month.

## Ledger Architecture

### General Ledger

The general ledger is the **append-only system of record**: a posted journal is never updated, never
deleted, and — from `V13` — never gains a line after it commits (`V13`'s trigger, replaced by
`V50`'s declarative line-count key, ADR 0052). New *journals* are always added; a reversal is
exactly that, so "append-only" is the accurate word and "immutable" is not. It consists of
`journal_entry` (a balanced header) and `journal_line` (one debit or credit against one GL account),
with `posting_request` in front of them carrying durable source identity and lineage.

A journal is a header plus lines. The header carries what a line cannot: the balanced totals, the
gapless entry number, the reversal link, the branch, and the fiscal-period binding. Fineract's
headerless model is rejected precisely because those five things have nowhere to live, and every
"show me this journal" degrades into a self-join on a correlation column.

`journal_line` deliberately denormalises `branch_id`, `posting_date`, `fiscal_period_id` and the
currency codes from its header. This is safe **only because** the table is never updated, never
deleted from, and — from `V13`'s trigger, since `V50` the line-count key — never appended to after
its header has committed: the copies cannot drift from their source, and no line arrives after the
verification read that proves they match. It removes a join from every aggregate query in the
section on performance below.

### Subsidiary Ledgers And Positions

A subsidiary ledger — a savings position, a loan position, a share position, a teller
drawer — is owned by the **product module that owns the product**, not by accounting. Accounting
creates no member or product ledger table and holds no foreign key into one.

Those positions nevertheless participate in the **same PostgreSQL transaction** as the GL posting.
That is the atomicity invariant of
[ADR 0018](../adr/0018-financial-transaction-atomicity-invariant.md): the source mutation, the
subsidiary-ledger effect and the general-ledger effect commit together or not at all. There is no
interval in which a position exists that the ledger does not know about, and no reconciliation
step that promotes positions into the ledger.

The link from the ledger back to a position is **soft**: `journal_line` carries `source_module`
and `subledger_reference` as descriptive columns with no foreign key, because the modules they
point at do not exist yet. A speculative foreign key would either constrain a design not yet
written or rot into a dangling reference.

### Control Accounts

A control account **is** a GL account. It has no independent lifecycle, no separate identity and
no separate permissions, so it is a **classification on `gl_account`** — `is_control_account` plus
`control_subledger_kind` — and not a table of its own.

The classification carries an obligation, which is the point of naming it at all: the balance of a
control account must equal the aggregate of the subsidiary ledger it controls, at every business
date, and that equality is *proven* rather than assumed (`INV-14`).

**One control account per class per tenant** (`uq_gl_account_control_kind`, `V11`). A
`SubledgerProofQuery` names the class rather than the account, because choosing general-ledger
accounts is accounting's job and not a product module's (`INV-11`); a second control account of the
same class would therefore be proven against an aggregate that is not its own. The port is widened
with a partition key when a product module genuinely splits one class across accounts — widening a
port later is available in a way narrowing one is not.

A mis-classification is recoverable while it is still cheap: a withdrawn control account that was
never posted to may release its class, and the replacement is then created and approved normally.
Once a line has posted to it the class stays put, because a released account's balance would sit
outside the class while the sub-ledger positions behind it stayed inside the aggregate — a
permanent false `BREAK` on every later proof. See the `uq_gl_account_control_kind` section of
[the accounting ERD](../database/accounting-erd.md).

### Derived Balances And Rollups

Every balance, every rollup, every reporting aggregate is a **projection over immutable journal
lines**. A projection is never a statutory source of truth, never the only place a number exists,
and always accompanied by the deterministic query that rebuilds it from `journal_line`.

When a projection and the journal disagree, **the journal wins** and the projection is rebuilt.
Any design that makes a rollup authoritative is a defect, not a variation.

### Reconciliation Proof Contracts

A reconciliation proof is a repeatable, parameterised query pair that produces two numbers and
asserts they are equal. Three are first-class:

| Proof | Left side | Right side | Owner |
| --- | --- | --- | --- |
| Header versus lines | `journal_entry` stored totals | `SUM` over its `journal_line` rows | #40 |
| Projection versus journal | `gl_account_daily_balance` | The documented rebuild query | #47 |
| Control account versus subledger | Control-account balance from the GL | The owning module's position aggregate | #46 |

Each ships twice: as an integration test that fails the build, and as an operational check that
can be run against a live tenant on demand. A proof that exists only in a test suite cannot answer
the question an auditor actually asks, which is about production data on a specific date.

The header-versus-lines proof is fixed in
[`docs/operations/sql/journal-header-vs-lines.sql`](../operations/sql/journal-header-vs-lines.sql),
because every other accounting issue depends on it, and it is that file — not a copy of it here —
that an operator runs and that `JournalProofQueriesIntegrationTests` executes. Its first revision,
quoted in this document until #360, compared a journal's stored totals with the sum of its lines and
its `line_count` with their number, and returned only those columns; the shipped query also
compares the lines' own debit and credit totals and counts the lines that disagree with their
header on a copied column. **A sound ledger returns zero rows.** The query is bounded by tenant and
by date range on purpose: it must be runnable on a 1.4-billion-row table without being a full scan,
so it is always executed per period, never unbounded.

Two sibling proofs detect what the schema cannot refuse about **gapless numbering**
(`journal-numbering-counter.sql`: `count = max(entry_number) = next_value - 1`;
`journal-numbering-gaps.sql`: where `entry_number - row_number()` changes). All three are described
for operators in [the journal integrity proofs runbook](../operations/journal-integrity-proofs.md),
and each is tested against a tenant with an **injected violation**, because a proof that has only
been run against a clean ledger cannot be told from one that always returns nothing. That is how the
statement above — that each proof ships as a test **and** as an operational check — became true for
this one: until #360 the query existed only as quoted SQL and as a test that asserted an empty
result on a sound ledger.

## Canonical Invariants

Sixteen invariants. Later issues cite them by number; a pull request that weakens one needs an ADR
that supersedes the ADR the invariant comes from, not a code review comment.

| ID | Invariant | Enforced by |
| --- | --- | --- |
| **INV-1** | Monetary amounts are `NUMERIC(23, 6)` mapped to `BigDecimal`; rates are `NUMERIC(20, 10)`, positive, functional units per one unit of the line's currency, and a rate that does not fit is refused, never rounded (ADR 0050). No binary floating point appears in an accounting column or an accounting class | Column types, `CHECK (exchange_rate > 0)`, `LegConversionPolicy.requireRate`, an ArchUnit rule banning `Double`/`Float` under `com.finaxis.platform.accounting..`, and a schema test banning `double precision`/`real` |
| **INV-2** | Rounding is `HALF_EVEN` at the currency's minor unit; intermediates stay at scale 6; `BigDecimal.divide` without an explicit scale and `RoundingMode` is banned; allocation residue goes to the single `is_residual` leg and the total is never re-rounded, in the functional currency as in the transaction one; a conversion is `amount × rate` rounded once at the functional minor unit, and a caller's rounding residue is an explicit, bounded line to the `FX_ROUNDING` account (ADR 0050) | Static analysis, posting-engine unit tests, posting-rule validation, `PostingLegsPolicy`, `LegConversionPolicy` |
| **INV-3** | Direction carries the sign. Every line has `direction IN ('DEBIT','CREDIT')` and `amount > 0`; a zero-amount or negative-amount line cannot exist | Column `CHECK` constraints |
| **INV-4** | For every journal, the sum of `functional_amount` over debit lines equals the sum over credit lines, the total is greater than zero, and there are at least two lines | The posting service, inside the posting transaction, before the entry is visible (see below). Header `CHECK` constraints cover only the header's own columns; since `V46` **PostgreSQL refuses at commit** a new journal whose lines do not number `line_count` or do not sum to its header (`trg_journal_entry_balanced`, #361, ADR 0047). The proof query remains the detector for what the owner can plant past the trigger |
| **INV-5** | A posted `journal_entry` and its `journal_line` rows are never updated and never deleted, and a committed journal never gains a line. Not physical immutability: a **new** `journal_entry` is always insertable, because that is what a reversal is | For update and delete: no `updated_at`/`updated_by`/`row_version` columns to maintain, plus `REVOKE UPDATE, DELETE` on the application role (#54). For append: `V50`'s line-count key (`journal_line.entry_line_count`, the agreement key and a `CHECK` on the line number; `V13`'s statement-level trigger until then, ADR 0052), which holds a journal to at most its header's `line_count` and stops that count being updated under its lines, for the owner too ([ADR 0024](../adr/0024-journal-line-append-guard-and-trigger-policy.md)) |
| **INV-6** | The only correction is a reversal followed by a fresh posting. There is no edit path, no `CORRECTION` entry type, and no negative amount | `entry_type` check, `reverses_journal_entry_id`, a partial unique index giving at most one reversal per journal, `INV-5` |
| **INV-7** | Every journal is traceable to exactly one durable source identity, and re-submitting the same source identity produces no second journal | `posting_request.source_reference` with `UNIQUE (organisation_id, source_module, source_reference)` |
| **INV-8** | Every accounting row is organisation-scoped, every parent reference is a composite foreign key on `(organisation_id, parent_id)`, and every branch-attributable row carries `branch_id` | Composite foreign keys with `uq_<table>_organisation_id` targets, per [the accounting schema](../database/accounting-erd.md) |
| **INV-9** | A journal binds to exactly one fiscal period, selected by its `posting_date` and no other column, and a journal may only be created while that period is open | Period resolution inside the posting transaction; `fiscal_period_id` on entry and line, held equal by `fk_journal_line_entry_agreement` (`V40`); the fiscal-period FSM. That the period's dates contain `posting_date` is the engine's rule, not a constraint |
| **INV-10** | A privileged accounting operation requires a checker whose identity is persisted and who is not the maker | Permission codes (#34), the maker-resolution ports, and different-actor guards each accounting service applies **unconditionally** — no tenant setting switches them off |
| **INV-11** | Product modules never write accounting persistence and never choose GL accounts. They express posting intent; accounting resolves it | Spring Modulith `allowedDependencies`, the `accounting::posting` named interface, ArchUnit hexagonal rules |
| **INV-12** | The source mutation, the subsidiary-ledger effect and the general-ledger effect commit in one PostgreSQL transaction. No `REQUIRES_NEW` and no async step between them, and no outbox **as the handoff between them**. Registering an outbox row for a downstream notification inside that same transaction is permitted and expected — it is transactional, and it carries no financial effect | [ADR 0018](../adr/0018-financial-transaction-atomicity-invariant.md), `FinancialTransactionAtomicityFixture` probes |
| **INV-13** | Every balance and rollup is a projection, rebuildable from `journal_line` by a documented deterministic query, and is never a statutory source of truth | The rebuild query shipped with `gl_account_daily_balance` (#47) and its reconciliation proof |
| **INV-14** | A control account's balance equals the aggregate of the subsidiary ledger it controls, at every business date, and the equality is proven by a reconciliation run | `control_account_reconciliation_run` evidence rows (#46) |
| **INV-15** | Every accounting query is tenant-filtered and bounded — a mandatory date range, a capped window, and a page size ceiling. No unbounded collection is ever returned | The pagination contract below, API governance, query-plan tests |
| **INV-16** | Accounting declares no foreign key into a module that does not exist. Cross-boundary references are soft and descriptive | Schema review; `source_module`/`subledger_reference` carry no foreign key |

> **Dated note, 2026-12-22 (ADR 0061, A1 and B1).** One posting request may now write one
> journal per branch. The unique key of `journal_entry` widens by `branch_key`, and the receipt
> lists every journal of the request. The walkthrough below is a single-branch posting, which
> is unchanged.

## Posting Lifecycle

### Representative Financial Transaction

A member deposits 5,000 KES over the counter at a branch. This is the reference walkthrough; every
other financial transaction is a variation on it.

```mermaid
sequenceDiagram
    autonumber
    participant P as Product module (savings)
    participant A as accounting::posting
    participant R as posting_rule_version
    participant L as Ledger tables
    participant S as Subsidiary position

    P->>P: Validate and mutate its own state
    P->>A: PostFinancialFactsCommand (source ref, business date, branch, money)
    A->>A: Claim posting_request.source_reference (idempotency)
    A->>R: Resolve the version effective on the posting date
    R-->>A: Legs, accounts, amounts, is_residual
    A->>A: Round HALF_EVEN, assign residue, convert to functional
    A->>L: Allocate entry_number, insert journal_entry + journal_line
    A-->>P: PostingResult (journal id, entry number)
    P->>S: Update the product-owned position
    Note over P,S: One PostgreSQL transaction - all of it commits, or none of it
```

Step by step, with the decision each step embodies:

1. **The product module validates and mutates its own state.** It knows what a deposit means; it
   does not know which GL accounts move (`INV-11`).
2. **It calls the accounting public API** with posting intent: `source_module`,
   `source_reference`, the posting date (defaulting to the tenant's `business_date`), `branch_id`,
   `transaction_date`, optional `value_date`, currency and amount, and the fact type. It does not
   pass GL accounts and it does not pass debits and credits.
3. **Accounting claims idempotency first.** The `posting_request` insert is an
   `INSERT … ON CONFLICT DO NOTHING` on `UNIQUE (organisation_id, source_module,
   source_reference)` — never a bare insert whose unique violation would abort the caller's whole
   transaction and the product module's own writes with it. When the claim inserts nothing, the
   existing row is locked `FOR UPDATE` and its `request_fingerprint` compared with the new
   request's:

   - same fingerprint and the existing request is **posted** — return its journal's receipt,
     marked `replayed`, and write nothing (`INV-7`);
   - a **different fingerprint** — the same durable identity is being reused for a materially
     different request, which is a conflict (`accounting.posting_request_conflict`), never a
     second financial effect;
   - the existing request is **in flight** — the lock serialises the second caller, which then
     observes one of the two outcomes above once the first commits, or finds no row and proceeds
     if the first rolled back.

   The fingerprint compared here is computed from the caller's own inputs - the source triple, the
   event, the entry type, the branch, the correction and reversal lineage, the dates **as the
   caller asserted them** (each absent when omitted, so a retry that names no dates still matches
   after the business date has advanced; #357), the functional currency, the product class selector
   and the caller's asserted financial facts (each amount settled to storage scale before hashing) -
   never from the legs steps 4-5 resolve. The product class and financial facts are what still give
   this fingerprint selector- and amount-level discrimination without depending on rule resolution:
   they are the inputs of step 2, known before any rule ever runs. That is what makes claiming
   idempotency come genuinely *first*: nothing about the claim, including telling a retry from a
   conflict, depends on resolving a rule or reading an account. Steps 4 through 7 below therefore
   run only when the claim is genuinely new; a request that replays an already-posted one returns
   from step 3 alone and never reaches them, which is what lets a retry succeed even when the fiscal
   period has since closed, an account has since been deactivated, the posting rule has since
   changed (issue #89, ADR 0023), the business date has since advanced, or close-of-business has
   since started (#357: the open-day gate is asked only of a new posting, after the claim).

   A correction names the request it replaces; a second replacement of the same request is
   refused as `accounting.correction_already_replaced`, sequentially or when two race, while the
   replacement that won still replays (#357).

   There is deliberately **no rejected branch**, and an earlier revision of this step had one. A
   rejected posting throws, and the throw rolls back the transaction that attempted it together
   with the `posting_request` row it had claimed — `INV-12` forbids the `REQUIRES_NEW` write that
   would be needed to keep the row. So nothing is left behind to be *rejected*; a retry after the
   cause is fixed finds no row and posts afresh, which is the outcome the earlier text wanted,
   reached without a second transaction. The status domain is therefore `PENDING` and `POSTED`,
   and no committed row is ever `PENDING`. See
   [the accounting schema](../database/accounting-erd.md#posting_request-has-no-persistable-rejected-state).
4. **Accounting resolves and locks the fiscal period** from the `posting_date` and refuses the
   posting if that period is not open (`INV-9`), taking the shared row lock issue #35 requires
   before anything below reads an account or a rule.
5. **Accounting resolves the posting rule version effective on the `posting_date`** — not on
   today's date. This is what makes a prior-period correction re-post under the rule that was in
   force when the transaction happened.
6. **Accounting computes the legs**: account per leg, amount per leg, `HALF_EVEN` at the minor
   unit, residue to the `is_residual` leg, conversion to the functional currency at the rate the
   fact declares, the residual taking the remainder in both currencies (`INV-2`, ADR 0050).
7. **Accounting locks every distinct account the legs reference**, in ascending id order, before
   validating that each is `ACTIVE` and `POSTABLE` — the posting-time lock issue #90 adds (ADR
   0023), which closes the race between this check and a concurrent deactivation or chart edit.
   > **Dated note, 2026-12-22 (ADR 0061, A1 and B2).** A posting across branches takes its locks
   > in this order: the organisation's functional-currency lock (shared); each branch the request
   > names, the origin and every counterpart, `FOR SHARE`, in ascending id; the fiscal period; then
   > the accounts the legs reference and the tenant's `INTER_BRANCH` account, in ascending id. The
   > structural checks run before the claim and before any lock. The permission
   > `journal.post_inter_branch` is checked after the claim and before any lock, for a new claim
   > only: a replay writes nothing and checks no permission. Each branch's journal is then numbered
   > and written in turn, the origin's first (the primary). A single-branch posting takes the same locks
   > it always did, with one branch in the set.
8. **Accounting allocates the `entry_number`** from the tenant's `JOURNAL` reference sequence and
   writes `journal_entry` with its balanced totals and `line_count`, then the `journal_line` rows
   (`INV-4`).
9. **The product module updates its own position.** Accounting does not touch it, and holds no
   foreign key to it (`INV-16`). That update must be **conditional**, because a client retry runs
   the product's unit of work again in a new transaction: on the product's own durable source
   reference, or on `PostingReceipt.replayed`. The ledger is exactly-once by itself; the product's
   position is exactly-once only if the product makes it so, and
   `FinancialTransactionAtomicityFixture.assertDuplicateAppliesOnce` is the test every product
   module inherits for it (#357).
10. **Everything above commits in one transaction** (`INV-12`), and rolls back together on any
    throwable - a checked exception from the product's unit of work included, which Spring's
    default rule would have committed (#357). The outbox row for any downstream
    notification is registered inside that same transaction and published only after it commits;
    nothing in the critical path is asynchronous.

Journal numbering is worth stating explicitly. It reuses the existing `reference_sequence` table
and its `JOURNAL` code, seeded by `OrganisationBootstrapDefaults.SEQUENCE_CODES` in
`JooqOrganisationBranchProvisioningStore`
(`src/main/kotlin/com/finaxis/platform/lifecycle/adapter/outbound/persistence/`), which declares
`listOf("MEMBER", "TRANSACTION", "JOURNAL")`.

**It is not seeded for every organisation, and the first accounting migration must fix that.**
Those rows are created at organisation-approval time, in application code. `V2` and `V3` insert no
`reference_sequence` rows at all, so the seeded `PLATFORM` and `FINAXIS-LOCAL` organisations have
no `JOURNAL` row for a posting to lock or increment — the first journal for either would fail, or
worse, silently take a different path. The migration that creates the accounting tables owes a
forward backfill inserting the missing `SEQUENCE_CODES` rows for every existing organisation. This
is the same class of gap as the accounting permission bundles, which are also only granted to
tenants approved after the change. The result is `entry_number BIGINT` with
`UNIQUE (organisation_id, entry_number)`.

**It is deliberately not a PostgreSQL sequence.** Auditors require gapless numbering, and a
sequence loses gaplessness on every rollback. The honest cost of the alternative is that the
`UPDATE ... RETURNING next_value` holds a row lock until commit, so journal creation is
**serialised per tenant**. At the design envelope — roughly 50 postings per second at peak against
a ceiling of about 200 per second implied by ~5 ms transactions — that is not the bottleneck.

The threshold to revisit is measured, not argued: **posting p99 above 20 ms *and* time waiting on
the `reference_sequence` row lock above 10% of it.** Both, from production metrics, not one from a
benchmark.

### Journal Entry Types

Every journal carries one of six entry types, and `chk_journal_entry_type` admits exactly these. The
engine decides from the type which checks a posting waives and which it still runs (see
`PostingEngine`, and `DeclaredRatePolicy` for the rates).

| Entry type | Written by | Posts on its own authority | Waives branch postability | Checks declared rates | Undone by |
| --- | --- | --- | --- | --- | --- |
| `STANDARD` | Posting rules, through the public posting port | No | No | Yes | `REVERSAL` |
| `MANUAL` | Approval of a manual journal | No | No | Yes | `REVERSAL` (`journal.reverse`, never its maker) |
| `REVERSAL` | A reversal, the mirror of its original | No | No | No | Refused: `accounting.reversal_not_reversible` |
| `REVALUATION` | Period-end FX revaluation (`fx_revaluation.run`, ADR 0055) | Yes | Yes | No | `REVERSAL` of the revaluation |
| `CLOSING` | The year-end close (ADR 0059), only from `YearEndCloseService` | Yes | Yes | No | Refused: `accounting.closing_journal_not_reversible` |
| `OPENING` | Approval of an opening batch (`OpeningBatchPostingService`, ADR 0061 D5) | Yes | No | No | Refused on its own: `accounting.opening_journal_not_reversible`; undone with its batch, by `REVERSAL` |
| `APPROPRIATION` | Approval of a surplus appropriation (`AppropriationPostingService`, #524) | No | No | No | Refused on its own: `accounting.appropriation_journal_not_reversible`; undone through its appropriation, by `REVERSAL` |
| `ACCRUAL` | What a day that is over earned or cost, from the module that worked it out (`PostingService.accrue`, ADR 0068 N5) | Yes | Yes | Yes | `REVERSAL`, through the module that posted it |

**Posts on its own authority** means the entry type's own permission is the authority: no backdate
break-glass and no session-branch match. `OPENING` keeps the branch-postability check, because a
batch's branches must be open to receive lines (ADR 0061 A8). A reversal of an `OPENING` batch takes
the same waiver as the batch's own posting, and only the batch reversal may use it. No other caller
can post an `OPENING` or a `CLOSING` journal.

**Retained earnings and the statutory reserve** (#524) take no manual journal or posting rule.
Retained earnings is moved only by the year-end close, an appropriation, an opening and a
reversal; the statutory reserve only by an appropriation, an opening and a reversal.

### Reversal

A reversal is a **new journal**, never a mutation.

- A new `journal_entry` with `entry_type = 'REVERSAL'` and `reverses_journal_entry_id` pointing at
  the original.
- Its lines mirror the original's, with `direction` flipped and the **same positive amounts**.
- The original row is never touched. "Has this been reversed?" is derived by looking for a
  reversal, and a partial unique index on `(organisation_id, reverses_journal_entry_id)` both
  enforces at most one reversal per journal and serves that lookup.

```mermaid
sequenceDiagram
    autonumber
    participant C as Accountant or product module
    participant V as JournalReversalService
    participant K as Advisory lock on the original
    participant J as Ledger tables
    participant E as PostingEngine

    C->>V: ReversePostingCommand (original journal, reason, optional date)
    V->>V: Reconcile context, check journal.reverse, require a reason
    V->>K: pg_advisory_xact_lock(original id)
    V->>J: Read the original and its lines (not a reversal), and any reversal of it
    V->>V: Refuse the original's makers, a date before the original, a branch mismatch
    V->>E: post(entry_type REVERSAL, reverses = original, mirrored legs)
    E->>J: Claim the posting_request under source_module accounting
    E->>J: Insert journal_entry + journal_line, flipped direction, same amounts
    E-->>V: PostingReceipt
    V->>J: Audit journal.reverse
    V-->>C: PostingReceipt
    Note over C,J: The original is never touched. A second reversal finds the lock, then the<br/>reversal row, and goes to the engine's claim: the same reversal by fingerprint<br/>gets the original receipt (replayed), a different one is refused as already reversed
```

**Never negative amounts.** Negative-amount storno makes turnover reporting wrong: a reversed
1,000 debit must appear as 1,000 of debit turnover *and* 1,000 of credit turnover, not as zero
turnover. Regulatory and management reporting both ask about gross movement, and storno destroys
the answer.

**A product reverses inside its own transaction.** `PostingService.reverse` is the accountant's
entry and opens its own transaction; `PostingService.reverseInTransaction` is `MANDATORY` and
joins the product's `PostingTransactions.execute` block, so a product's position and the reversal
of its journal commit or roll back together (`INV-12`, #357).

**A product may own its reversals (#554).** A module that declares a `JournalReversalOwner` (base
package) is the only one to reverse its journals: it names itself in
`ReversePostingCommand.sourceModule`, and any other caller, the journal route included, is refused
`accounting.module_journal_not_reversible`. `shares` declares it. `member` does not, so an
accountant still corrects an entrance fee.

**A reversal is never dated before its original.** On the days between, the ledger would hold the
correction without the error it corrects; `accounting.reversal_date_before_original` refuses it,
before the break-glass gate a backdated date also meets. The same date is allowed.

**A reversal may name an account deactivated since.** An account legitimately becomes `INACTIVE`
after it has lines (`V7`), and the reversal only takes back what is already there, so a `REVERSAL`
is held to `GlAccountPostingPolicy.requireReversible` (`ACTIVE` or `INACTIVE`, `POSTABLE`) instead
of `requirePostable`. Every other posting still refuses an inactive account. What deactivation
requires first is #368's, and does not contradict this: no live child, no manual-journal draft that
could still post, no approved posting rule naming the account, and a zero balance in every `(branch,
currency)` series (not merely a zero net), each a named 409 read under the account's lock
(`GlAccountDeactivationPolicy`; see "Deactivation has preconditions" in [the accounting
ERD](../database/accounting-erd.md)). An account whose journals net to zero in every series is
withdrawn with its lines intact, and one of them can still be reversed onto it afterwards.

**Accounting's own source module is reserved.** Reversals and approved manual journals are recorded
under `source_module = 'accounting'`; `PostingService.post` refuses that module from any caller
(`accounting.source_module_reserved`), so a product cannot pre-claim a reversal's key or forge
accounting's lineage (#357).

**Correction is reversal plus re-post.** There is no edit path and no `CORRECTION` entry type; a
correction is two ordinary journals. Correction lineage lives on the *mutable* `posting_request`,
in `corrects_posting_request_id`, which keeps the immutable journal minimal while keeping "what
was this fixing?" answerable without touching posted rows.

This is a deliberate deviation from Fineract, whose `acc_gl_journal_entry` records a reversal by
`UPDATE`-ing `reversed` and `reversal_id` on the original row — an update of posted financial
history, which `INV-5` forbids outright.

The consequence is accepted plainly: the ledger grows on every mistake and never shrinks. In
exchange, an auditor can reconstruct exactly what was believed at every point in time, which a
mutable ledger cannot offer at any price.

## Fiscal Periods And Concurrency

**Periods are explicit entities with a state machine**, not a closure date. `accounting_fiscal_year`
divides into `accounting_fiscal_period`, and each period moves through an FSM built on
`com.finaxis.platform.common.transitions` with its own append-only transition log — the same
machinery the organisation, branch, user and membership lifecycles already use.

The FSM is why the explicit model beats both benchmarks. Fineract's `acc_gl_closure` stores a
`closing_date` per office with an `is_deleted` flag: it cannot distinguish a period that is closed
but reopenable from one that is locked forever, and a posted journal carries no reference to it.
OFBiz's `CustomTimePeriod` is a generic calendar entity in a non-accounting package whose only
state is an `isClosed` indicator.

Rules that follow from the model:

### Enforcing the balance invariant

`INV-4` is the ledger's defining property and the hardest one to enforce, because it is a statement
about a *set of rows*. This deserves stating precisely, because an earlier revision of this document
credited it to "denormalised header totals with `CHECK` constraints" — and a row-level `CHECK` can
only see its own row. It cannot sum children. As written, a posting defect that wrote balanced
header totals but omitted a line, or wrote lines that did not match the header, would satisfy every
constraint; and because `INV-5` forbids updating or deleting a posted journal, the result would be
a permanently unbalanced ledger detectable only after the fact.

What actually enforces it, in order:

1. **The posting service computes the lines and the header totals from one in-memory balanced set**
   and writes both in the same transaction. There is no path that accepts a caller-supplied header.
2. **A verification read inside the posting transaction**, after the lines are written and before
   commit, re-sums `journal_line` for the entry and compares it with the header. A mismatch throws
   and the transaction rolls back, so the entry never becomes visible. This is the enforcement
   point; issue #41 owns it and must not treat it as optional.

   The same read also proves the four dimensions a line **denormalises** from its header - branch,
   fiscal period, posting date and both currency codes - agree with it (the transaction currency
   only under a header in a foreign currency: a functional-currency header admits a mix, ADR 0050
   decision 7), counted per dimension in
   the same aggregate so a failure names what diverged. Money is not the only thing a line copies:
   the reporting reads filter and group on those columns directly rather than joining the header
   back in, so a line that balanced to the cent but was filed against another period would be wrong
   in every report below. Until `V40` no schema constraint could catch it, because the foreign keys
   tied a line to a *valid* period and branch, never to *its header's*.
   `fk_journal_line_entry_agreement` now refuses it at the insert, over a generated `branch_key` so
   that a line with no branch is held to a header with none; the verification read is the second
   line of defence, and the only one for the dimension counts when that key is bypassed. The
   comparison is `IS DISTINCT FROM`, because `branch_id` is nullable; comparing every line against
   one header value also detects lines that disagree with *each other*.
3. **The header `CHECK` constraints** cover what a single row can: totals greater than zero, and
   debit total equal to credit total. `V40` adds `chk_journal_line_same_currency_identity` on the
   line: a line in the functional currency has `amount = functional_amount` and `exchange_rate = 1`,
   so the column the balance is over cannot silently differ from the amount the caller asked for.
   It binds only a line in the functional currency: a line in another currency carries the rate
   its caller declared and the functional amount the engine checked against it (#122, ADR 0050),
   which no constraint recomputes.
4. **The header-versus-lines proof query**
   ([`journal-header-vs-lines.sql`](../operations/sql/journal-header-vs-lines.sql)) is a *detector*
   for operational assurance and for tests — it runs after commit and therefore cannot prevent
   anything. It is the only thing that sees a journal whose lines do not sum to its header, or one
   holding fewer lines than it declares, once it has committed.

A deferred `CONSTRAINT TRIGGER` is still rejected, but on **cost**, not on principle. It fires at
`COMMIT` rather than at the offending statement, so it reports a defect after the work that caused
it has finished and far from the statement responsible; and every fixture that builds a journal row
by row — `JournalSchemaFixture.insertBalancedJournal` and the suites that go through it — writes the
header and each line as its own auto-commit statement, each its own transaction, so the first line
would meet a commit-time equality check against a header declaring two and fail. The cost of
rejecting it is that step 2 stays application-level, so it must be covered by a test that fails when
the verification read is removed.

The categorical half of that old rejection — *"this repository has zero triggers"* — no longer
holds. `V13` added `trg_journal_line_append_guard` (dropped by `V50`, ADR 0052: the same rule is a
declarative key now, because the trigger's read of `journal_entry` made tenants abort each other
under `SERIALIZABLE`), an `AFTER INSERT … FOR EACH STATEMENT` trigger on
`journal_line` that refuses a statement leaving any journal holding **more** lines than its header's
`line_count` declares. See
[ADR 0024](../adr/0024-journal-line-append-guard-and-trigger-policy.md) for when a trigger is
justified in this repository and when it is not. It does not replace step 2 and is not a second
enforcement of `INV-4`: `<=` is not `=`, so the trigger bounds the count from above and the
verification read remains the only thing that proves equality.

- **`posting_date` alone selects the period** (`INV-9`). Not `business_date`, not
`transaction_date`, not `value_date`,
  not `posted_at`, not the wall clock.
- **Period ranges within a fiscal year neither overlap nor gap**, so resolution from a business
  date to a period is total and deterministic. The two halves are enforced differently, and an
  earlier revision of this line assigned both to #36's schema, which is not achievable.
  **Overlap** is declarative: #36 ships `ex_accounting_fiscal_period_no_overlap`, a tenant-scoped
  `EXCLUDE USING gist` constraint. **Gaplessness** is not expressible as a row constraint — it is
  a property of a whole calendar, and no table constraint can see the neighbouring rows it would
  need — so it is enforced by #39's `FiscalCalendarService`, the only path that creates a year or
  a period, which builds a year as one contiguous set (from a calendar-month, week-pattern or
  validated explicit layout) or appends to it one contiguous period at a time (#363). A gap arising
  any other way is not silent corruption: a posting into it is rejected with
  `accounting.fiscal_period_not_found`.
- **A journal may only be created while its period is open.** The check happens inside the posting
  transaction, against the period row, not against a cached value.
- **A closed period may be reopened; a locked period may not.** Reopening is a privileged
  operation under maker-checker (`INV-10`), and it is a transition on the FSM with a log row, not
  a column update.

**Concurrency between posting and closing.** Period close must not race in-flight postings. The
posting transaction takes a shared lock on the period row when it validates the period; the close
transition takes an exclusive lock on the same row. A close therefore waits for in-flight postings
into that period to commit, and a posting that arrives after the close has committed fails the
open-period check. The two outcomes are the only two that exist: the posting is inside the period,
or it is rejected. There is no third state in which a journal lands in a period that has already
been reported.

**Concurrency between postings.** Two postings into the same tenant serialise on the
`reference_sequence` row for the `JOURNAL` code, as described above. Postings into *different*
tenants contend on the row lock never, because the sequence row is organisation-scoped, but they
can still abort each other under `SERIALIZABLE` while `reference_sequence` is a few pages: the
planner reads it with a sequential scan, a relation-wide `SIREAD` lock (ADR 0052, decision 2 and its
#472 amendment). The cost is availability, a 409 `accounting.posting_retries_exhausted` that rolls
back whole and leaves the key free, so a product slice retries it.

**Interaction with close-of-business.** The business date and the fiscal period are separate
controls with separate FSMs. Advancing the business date does not close a fiscal period, and
closing a fiscal period does not advance the business date. Conflating them would make a
month-end close block the next day's trading.

## Reporting lines and classification

Statements and returns group accounts through one mechanism (#521, ADR 0061 D6, D7, B6). A pack's
**reporting lines** (`reporting_line`, `V72`) are global reference data: each has a scheme, a
statement or return code, a line code, a parent, a sign, labels and an effective window. They are
keyed to the pack, not the pack version, and are seeded by migration; there is no write route.
`V75` seeds the cash-flow and equity-component lines and a starting chart template for each of the
four packs (provisional, `docs/database/accounting-erd.md`, "As built (#525)"); no pack has a
return line yet.

A tenant **classifies** an account to lines (`gl_account_classification`), one row per scheme and
form, with no effective dates; its history is `configuration_change`. Which classes each scheme
takes is `ClassificationScheme.appliesTo`: `CASH_FLOW` takes assets, liabilities and equity,
`EQUITY_COMPONENT` equity, `RETURN_LINE` all five, and an equity account never takes a
`CASH_FLOW` line of section `CASH` (#526). Only postable accounts are classified. A line
must be of the tenant's pack in force on its business date. A line that is later replaced (the
same pack, scheme, statement code and line code) needs no write: the classification is read as its
replacement. A migration that changes or merges line codes repoints the classifications itself.

- The set is replaced as a whole under the account's row lock. A draft's set is its author's; an
  `ACTIVE` or `INACTIVE` account is reclassified in one step under `gl_account.update` and may not
  lose a required scheme. A caller may name the lines it read (`expected_reporting_line_ids`); the
  set is then refused if they changed.
- The pack's `required_classification_schemes` makes submission and approval refuse an account
  that lacks one (`accounting.gl_account_unclassified`). No binding or no business date means no
  pack: nothing is required and nothing can be classified, though an empty set still clears an
  account's rows. A version without the parameter
  requires nothing. Any other policy refusal propagates.
- `GET /api/v1/accounting/classifications/incomplete` lists the postable live accounts that lack a
  line. After a change of pack, earlier classifications point at the old pack's lines and are
  listed.

## Cash flow and changes in equity

`ClassifiedStatementService` (#526) computes both from the balances a day before the window and at
its end (`LedgerBalanceSnapshot`) and the window's movements in four classes: `OPENING`,
`CLOSING`, `APPROPRIATION` and `REVALUATION`, a `REVERSAL` taking the class of the journal it
reverses. What is left of an account's movement is ordinary, and is what the lines show.

Each class balances on its own, so the statement ties out to the closing cash even when a journal
is in the wrong class or an account on the wrong line. The tie-out check (refused, and recorded as
`cash_flow` or `changes_in_equity`) finds a broken ledger or projection and an unmapped account,
not a wrong split: only tests with literal expected figures do that
(`CashFlowStatementIntegrationTests`, `ChangesInEquityIntegrationTests`).

## Maker-Checker And Privileged Operations

Maker-checker is not new to this platform and accounting does not invent a mechanism for it. The
existing precedent is:

- paired permission codes — `user.invite` for the maker, `user.approve` for the checker;
- per-tenant switches in `TenantSettingCatalog`: `require_maker_checker_for_user_invites` and
  `require_maker_checker_for_branch_creation`;
- application-layer enforcement that the approver is not the inviter, in
  `UserProvisioningService.approveUser`;
- outbound ports that resolve the original maker of a membership or a branch;
- migration `V4`, which seeds a second bootstrap actor precisely because the bootstrapped
  administrator cannot approve their own invitation.

Accounting follows that pattern. These operations are privileged and require a checker whose
identity is persisted and who is **not** the maker (`INV-10`):

| Operation | Why it is privileged |
| --- | --- |
| Create, modify or deactivate a GL account | Changes the shape of every future report |
| Activate a posting-rule version | Silently changes where money lands for every subsequent posting |
| Lock or reopen a fiscal period | Makes a reporting period irreversible, or undoes one that was reported |
| Close a fiscal period | Determines what can still be posted — but see the note below |
| Post a manual journal entry | Bypasses posting-rule resolution by definition |
| Reverse a posted journal | Changes reported figures for a period that may already be closed |
| Change tenant accounting settings, excluding the functional currency¹ | Reinterprets reporting behaviour |

¹ Not yet an operation: no accounting tenant setting and no service to change one exist. The row
states the rule such a setting must follow when it is introduced.

**Accounting has one maker-checker tenant setting, and it only adds a control.** Two of the
`require_maker_checker_*` keys in `TenantSettingCatalog` — `require_maker_checker_for_user_invites`
and `require_maker_checker_for_branch_creation` — are lifecycle concerns and govern nothing here.
The third, `require_maker_checker_for_period_close` (#379, ADR 0048), is read through the
accounting port `AccountingCloseControls`; on, it removes the direct close and leaves only a close
request a second person approves, and off it changes nothing. No switch relaxes an accounting
control. Every accounting operation above enforces its different-actor rule unconditionally, in
`GlAccountLifecycleService`, `FiscalPeriodLifecycleService`, `PostingRuleService`,
`ManualJournalService` and `JournalReversalService`, so no tenant can configure a single principal
into approving their own ledger change. Posting rules and manual journals also restrict amendment and submission to the
draft's own author; see
[accounting authorization](../security/accounting-authorization.md#posting-rules).

**Two actors attach to the step that cannot be undone, not to every step in a reversible pair.**
`INV-10` asks for a checker whose identity is persisted and who is not the maker. For a fiscal
period that requirement is discharged on **lock** and **reopen**, and deliberately not on **close**,
which is why the two are separate rows above. Three things force it.

A transition log records an act *after* it has happened, so it cannot gate the act that creates it.
A different-actor rule between two operations therefore constrains the *second* one; there is no
second actor available for a first close unless the design adds a `fiscal_period.close_request`
permission and models close as submit-then-approve. The catalogue `V5` seeded has no such code and
is frozen.

It does not need one, because a close is **reversible**. A wrongly closed period is reopened — under
`fiscal_period.reopen`, a break-glass code checked with no system-actor exemption, a mandatory
reason, an audit record, and an actor who is not the closer. The step that makes a reporting state
*irreversible* is `LOCKED`, and that carries the same two-actor rule against the latest closer plus
the same no-exemption check. So no single principal can, alone, produce a state that cannot be
undone. That is the property `INV-10` is protecting, and it holds.

This also matches the platform's own precedent rather than departing from it. `user.invite` /
`user.approve` puts maker-checker on the step that *commits* the outcome, not on every step leading
to it, and migration `V4` seeds a second bootstrap actor precisely so the committing step has a
distinct checker.

Since #363 a close is also **guarded on the books**, under the period's lock: the business date must
have passed the period's last day (or the caller overrides, with a reason), the previous period must
be closed, no manual journal awaiting approval may post into it and its journals must balance (see
[the dates and periods guide](accounting-dates-and-periods.md#closing-a-period-363)).

The residual gap is stated rather than hidden: a single actor holding `fiscal_period.close` can stop
posting into a period without a second pair of eyes. Since #364 every close needs a reason and a
person (the system actor is refused), and every close is audited at `CRITICAL` with the actor's
identity. A deployment wanting a checker on the close itself needs a `fiscal_period.close_request`
code, a pending state and a per-tenant switch (ADR 0032's shape); that remains a recommended
follow-up. The lock no longer reuses `fiscal_period.close`: `V41` added `fiscal_period.lock`, a
break-glass code no non-admin default bundle holds, so the default checker may close but not
finalise.

**The functional currency is frozen once the tenant has posted.** It is deliberately absent from
the table above, because maker-checker is the wrong control for it: approval makes a change
*authorised*, not *correct*. Journal lines are immutable (`INV-5`), so changing the functional
currency leaves historical lines denominated in the old unit while later lines use the new one, and
every balance, header total and daily projection then sums incompatible units. No amount of
approval repairs that, and this design ships no revaluation engine.

So the rule is structural rather than procedural: once a tenant can post, its functional currency
cannot change. Two structural facts enforce it, and neither is a check at a settings endpoint. The
only writer of `organisation.base_currency_code` is the draft amendment, which is refused unless the
organisation is a `DRAFT`. A journal can be posted only by an `ACTIVE` organisation, which
`LifecycleAccountingTenantAdapter.isOrganisationPostable` answers. So the column is fixed before a
journal can exist, and no route changes it afterwards.

The `base_currency` tenant setting, which was a second route, is a read-only mirror of that column
and refuses every write before it reaches the column (see
[tenant settings](../operations/tenant-settings.md), "The base currency is a read-only mirror").
Lifecycle therefore no longer asks accounting whether a tenant has posted, and no longer calls
`AccountingLedgerActivity.lockFunctionalCurrencyForChange`.
That port and its lock are unchanged and have no production caller, so the change-side half of the
serialisation is dormant until a route that changes the currency while a tenant can post is added.
A posting still takes the same tenant-scoped lock **shared** as the first thing it does.

That serialisation exists for one race: a currency change and a tenant's first posting must not both
commit, or the tenant would declare a currency its immutable lines were never written under.

**The advisory lock is what makes this correct, and raising the posting path to `SERIALIZABLE` has
not made it redundant.** An advisory lock does not participate in MVCC, so it carries neither an
`EvalPlanQual` re-read nor a serialization failure with it: a serializable posting that takes the
lock and then plainly re-reads the currency was measured returning its own snapshot's stale value
and committing on it. The lock serialises a currency change against a first posting; the isolation
level does not.

The posting's own read of the currency is the other half, and it is **closed** rather than
outstanding. Because the engine re-reads the currency under the lock and compares it with the
pre-claim read the fingerprint was computed from, raising the path to `SERIALIZABLE` would have made
both reads answer from one snapshot and the comparison a tautology. So that re-read is a *locking*
read — `AccountingTenantLookup.functionalCurrencyForPosting`, a `FOR SHARE` on the organisation row,
measured to raise `40001` in exactly the interleaving a plain re-read commits through — and the
posting aborts and is retried against the currency that won. The row lock closes the posting's read;
the advisory lock closes the change's read; both are needed. The measurements are in
[ADR 0025](../adr/0025-serializable-posting-and-the-covering-period-lock.md), which also records why
this landed with the isolation raise instead of after it; issue #121 holds the original analysis and
remains the pointer to it. The window was only ever a tenant's *first* posting, after which the
currency is frozen for good — but the ledger is the one place the platform cannot go back and
repair, which is why "rare" was not treated as "closed". The lock ordering that keeps both classes
deadlock-free, and the argument that the new one adds no cycle, are stated in
`docs/adr/0023-posting-idempotency-and-account-locking.md`.

**Five gates on the posting path are decided from rows the posting locks, never from its
snapshot**: the covering fiscal period, the functional currency (the `organisation` row), the
caller's **branch** (its row, `FOR SHARE`, since #357), the business date for a current-dated
posting, and the break-glass grant for a backdated one. A plain read at `SERIALIZABLE` cannot see a
close, a suspension or a revocation committed after the snapshot, so each is a locking read taken
after the claim; a replay takes none of them. See
[ADR 0026](../adr/0026-real-time-gates-on-the-serializable-posting-path.md).

A tenant that genuinely needs to redenominate needs a versioned conversion and revaluation boundary,
which is a separate design and is explicitly out of scope here — recorded so that a later change
does not mistake silence for permission.

Three consequences are worth stating so nobody re-derives them later:

- **Runtime authorization evaluates permission codes, never role names.** Codes are seeded by #34
  following the existing `<entity>.<action>` convention; this document deliberately does not name
  them, so there is exactly one place they are defined.
- **Every privileged operation is audited** through the common audit service, not through
  bespoke logging in a controller. See [audit logging](audit-logging.md).
- **BIAN offers no maker-checker primitive.** This is recorded as deviation `FX-DEV-007` in
  [the BIAN service landscape](bian-service-landscape.md).

## Performance And Query Patterns

### Target Volume Assumptions

These are **assumptions**, recorded so that every performance decision below can be checked
against them and revised when reality disagrees.

| Assumption | Value |
| --- | --- |
| Tenants on one deployment | 10 |
| Members in the largest tenant | 250,000 |
| Branches in the largest tenant | 40 |
| GL accounts per tenant | 500 – 2,000 |
| Financial transactions per day, largest tenant | 200,000 |
| Journal lines per transaction | ~4 |
| **Journal lines per day** | **~800,000** |
| **Journal lines per year** | **~200,000,000** |
| **Journal lines over 7-year retention** | **~1,400,000,000** |
| Row width, `journal_line` | ~200 bytes |
| Heap growth, `journal_line` | ~40 GB per year, plus indexes |
| Posting rate, average | ~2.3 per second |
| Posting rate, peak | ~50 per second |
| Lines scanned by a monthly trial balance | ~16,000,000 |

Two numbers drive most of what follows. A monthly trial balance scanning ~16 million lines is
**survivable** — on the order of one to three seconds warm, which is acceptable for a report. An
as-of balance computed by scanning 1.4 billion lines is **not**, at any acceptable latency. That
gap, and only that gap, is what justifies a projection.

### The Seven Query Patterns

| # | Pattern | Served by |
| --- | --- | --- |
| **Q1** | GL account ledger between two dates | `idx_journal_line_account_date` on `(organisation_id, gl_account_id, posting_date, id)` with `INCLUDE (direction, functional_amount, branch_id, journal_entry_id)` |
| **Q2** | Member or product statement between two dates | **Not the GL.** The product-owned subsidiary ledger, with its own index. The contract it implements is [subsidiary-ledger statements and balances](subledger-statements-and-balances.md); accounting's own view of a position, for reconciliation drill-down, is served by the Q6 index |
| **Q3** | Opening balance, movements, closing balance for a period | Opening from `gl_account_daily_balance` as of the day before; movements from the Q1 index; closing computed, never stored twice |
| **Q4** | Trial balance by date, period or branch | `idx_journal_line_branch_account_date` on `(organisation_id, branch_id, posting_date, gl_account_id)` with `INCLUDE (direction, functional_amount)` for a day or a short range; `gl_account_daily_balance` for a month or a year |
| **Q5** | GL account drill-down: line to journal to source | `journal_line (organisation_id, journal_entry_id)`, the `journal_entry` primary key, `UNIQUE (organisation_id, entry_number)`, and `posting_request`'s unique source key |
| **Q6** | Control-account reconciliation, GL against subledger | `idx_journal_line_subledger` on `(organisation_id, source_module, subledger_reference, posting_date, id) WHERE subledger_reference IS NOT NULL`, plus the owning module's aggregate |
| **Q7** | High-volume historical statement retrieval | Keyset pagination over the Q1 index, sorted `(posting_date DESC, id DESC)` |

**Q2 is explicitly not served by the general ledger.** A member statement is a subsidiary-ledger
question: it needs product-level detail, running product balances and product-specific narrative
that the GL neither has nor should have. Building it from `journal_line` would force the GL to
carry a member dimension, which would double the width of the largest table in the schema to
answer a question a different module already owns. `journal_line.subledger_reference` exists for
**drill-down and reconciliation only** (Q5 and Q6), never as a statement source.

### Indexing Strategy

The rule inherited from `V1` is unchanged: index every foreign key, index the tenant-scoped
listing paths, and add **no speculative indexes**. Indexes that serve a query introduced by a
later issue are specified in [the accounting schema](../database/accounting-erd.md) but *created*
by that issue, each with an `EXPLAIN (ANALYZE, BUFFERS)` plan in its pull request.

Three properties make the index set small:

- **Tenant first.** Every index leads with `organisation_id`, so every scan is bounded by tenant
  before anything else (`INV-8`, `INV-15`).
- **`posting_date` in the key, not a filter.** Every reporting query carries a date range, so the
  date belongs inside the index key rather than as a post-scan filter.
- **`INCLUDE` rather than wider keys.** `direction` and `functional_amount` are payload, not
  selectivity. Putting them in `INCLUDE` keeps the B-tree key narrow while still allowing
  index-only scans for aggregates.

`id` is the final key column on the read-path indexes for one reason: it makes the sort order
total, which is what makes keyset pagination correct on a day with many postings.

### Rollups And Projections

**Exactly one projection is recommended: `gl_account_daily_balance` (#47).** The justification is
arithmetic, not taste, and it is the two numbers from the volume table: a monthly trial balance
over ~16 million lines is survivable; an as-of balance over 1.4 billion lines is not.

Its rules:

- Keyed by account, branch, **functional** currency and **`posting_date`**. Not the business date:
  `posting_date` is the day the amounts belong to and the only column that selects a period
  (`INV-9`), and a projection keyed on when a posting happened to be *recorded* could not answer an
  as-of question at all. An earlier revision of this list said "business date" and was wrong.
- **Written only for combinations that had movement on that day.** A sparse projection over 40
  branches and 2,000 accounts is small; a dense one is 29 million rows a year of mostly zeros.
- **Carrying a balance forward**, not only the day's movement, so an as-of balance is one backward
  index range scan stopping at the first row rather than a sum over the key's history. This is what
  makes the *"one row read per key"* the schema document promises true, and what gives #50 the
  trusted checkpoint its statement contract is built on.
- **Read behind a watermark, never at the latest projected row.** The projection holds the journals
  recorded up to its watermark and no others, so a checkpoint is only safe strictly before the
  earliest posting date any journal recorded since has touched (and "since" reaches back as far as
  the build's own trailing re-scan, so the read and the build distrust the same business dates;
  one class, `ProjectionCheckpointRule`, decides it for every as-of read). Taking it at the latest
  projected posting date makes a posting backdated onto an already-projected day invisible to the
  checkpoint *and* to the delta, which turns a correct ledger into a reported reconciliation break.
- Built **outside the posting transaction** (`INV-12`) and by an existing pipeline rather than a
  new scheduler: the build is driven by `BusinessDateService.advance`, not by `CobCompleted` — a
  backdated posting is legal while the business date is `CLOSED`, so the set of journals recorded
  on a business date is only closed once the tenant's date has moved off it. It is **not** an
  externalised `BusinessDateAdvanced` consumed by a listener in accounting:
  `AccountingBoundaryRuleTests` forbids AMQP, the outbox and JobRunr anywhere under
  `com.finaxis.platform.accounting..`, so lifecycle
  hosts the trigger and calls accounting through the `AccountingDayRollover` port after the advance
  commits. See ADR 0027.
- **Rebuildable by a documented deterministic query** that ships alongside it (`INV-13`), grouping
  `journal_line` by `(organisation_id, gl_account_id, branch_id, posting_date)` and summing
  `functional_amount` per direction. `functional_currency_code` is deliberately **not** a grouping
  key — it is absent from both the key and the `INCLUDE` list of `idx_journal_line_account_date`,
  so grouping by it would force a heap fetch per line — and is populated instead from the tenant's
  frozen functional currency. The schema document carries the reasoning.
- Reconciled against the journal by a proof contract; when they disagree, the journal wins.

The column, constraint and index definitions, the rebuild query, the drift proof and the
late-arrival rules are in
[the accounting schema](../database/accounting-erd.md#column-definitions-for-the-issue-47-table);
the reasoning behind the three decisions that were open is
[ADR 0027](../adr/0027-derived-balance-projection-and-its-build-trigger.md).

No other projection is approved by this document. A second one needs its own arithmetic showing
that the query it serves is infeasible without it — not that it would be faster.

> **Dated note, 2026-12-22 (ADR 0061, D6).** The rule below no longer covers the cash flow,
> equity and return-line schemes, which read `gl_account_classification` (#521). ADR 0061 does
> not change how the income statement and balance sheet take their sections.

### Financial-Statement Classification

**An account reaches its statement section through its `account_class`, and through nothing else.**
No mapping table, no configured account-number range, and no constant in code naming an account —
which is the only design that survives a tenant numbering its chart however it likes.

| `account_class` | Section | Statement |
| --- | --- | --- |
| `ASSET` | Assets | Balance sheet |
| `LIABILITY` | Liabilities | Balance sheet |
| `EQUITY` | Equity | Balance sheet |
| `INCOME` | Income | Income statement |
| `EXPENSE` | Expenses | Income statement |

The chart's parent hierarchy supplies the nesting *within* a section; the class supplies the
section. A reporting hierarchy that grouped differently would be a second classification of the same
accounts, and the two would eventually disagree.

**Only postable accounts carry a line.** A `HEADER` receives no journal line, so it holds no balance,
and giving it one is how a roll-up comes to double-count. Each line carries its parent and its depth
instead, so a presentation layer nests without any total being restated.

**Unclosed earnings appear in equity, and the balance sheet does not balance without them.** Every
journal balances, so the signed sum over every account is zero:
`assets + liabilities + equity + income + expenses = 0`, which in presentation terms is
`assets = liabilities + equity + (income − expenses)`. Income and expense accounts accumulate until
a year-end close moves them into retained earnings, and this platform has no year-end close — so the
parenthetical is real money and a statement omitting it would be out by the tenant's profit to date.
Since the year-end close (#370, `V58`) the arithmetic is unchanged: the figure is the earnings
since the last close. [ADR 0049](../adr/0049-year-end-close-and-retained-earnings.md) and
[ADR 0059](../adr/0059-year-end-close-and-retained-earnings.md) build that close: closing a
year's final period posts one functional `CLOSING` journal per branch scope, clearing every income
and expense balance at the year's last day into the designated `RETAINED_EARNINGS` account, which
the balance sheet then shows as equity with a zero current-earnings figure. The income statement
leaves the `CLOSING` journals out, so it keeps reporting the year's earnings, and the trial balance
is post-closing unless `exclude_closing_journals` is asked for.

**Open and closed periods are not consulted.** A statement of an `OPEN` period is a report of the
ledger as it stands and changes when someone posts, which is what mid-period means. A statement of a
`CLOSED` period is stable unless break-glass authority reopens it, and then it changes because the
ledger did. What makes a statement trustworthy is being derived from the journal when it is asked
for, not having been taken at a blessed moment.

### Keyset Pagination Contract

Every accounting listing endpoint uses keyset pagination. `OFFSET` is **banned**: at page 5,000 of
a statement, PostgreSQL still reads and discards the preceding 500,000 rows. Per-aggregate histories and
identifier cursors that need no seal are covered by ADR 0051 section 6.

- **Sort key**: `(posting_date DESC, id DESC)`. Total, because `id` is unique.
- **Predicate**: the row comparison `(posting_date, id) < (:cursor_date, :cursor_id)`, not the
  expanded `OR` form. The row comparison lets PostgreSQL do **one backward index range scan**; the
  `OR` form typically degrades into a bitmap or a filter and loses the whole benefit.
- **Cursor**: opaque, base64-encoded. Clients never construct or parse one, so the sort key can
  change without breaking them. **The general-ledger account ledger's cursor is also sealed** (see
  "The account ledger's cursor is sealed and a walk the ledger outran is refused" below).
- **`from` and `to` are mandatory**, with a capped window — default 366 days — so no request can
  ask for the whole ledger (`INV-15`).
- **Page size** is capped by `finaxis.pagination.max-page-size`, the platform-wide ceiling bound in
  `PaginationProperties` and itself bounded by `MAXIMUM_PAGE_SIZE = 100` in
  `src/main/kotlin/com/finaxis/platform/common/web/api/ApiPage.kt`. Accounting reads the
  configured value, never the constant: `common::web-api` is not one of accounting's
  `allowedDependencies` and `MAXIMUM_PAGE_SIZE` is `internal`, so the constant is unreachable from
  this module by design.

#### The account ledger's cursor is sealed and a walk the ledger outran is refused

`LedgerReportingService.accountLedger` pages a GL account **ascending** (a running balance only
means anything read forward from an opening balance), and it carries the running balance from page
to page. Two properties follow, both added for BAL-04:

- **The balance is server-sealed, never client-supplied.** The page cursor is
  `v1.<payload>.<mac>`: the keyset position, **both** running balances after it (functional and
  in the account's own currency, ADR 0053), the snapshot token of
  the page that sealed it and an expiry, bound to the actor, tenant, account, branch and window,
  under an HMAC-SHA256 keyed by `finaxis.accounting.ledger-cursor.secret` (`LedgerPageCursors`). A
  balance a client could write would be added to every row of the page and come back looking
  right, so the query has **no balance field**: the only way to resume is a token this service
  wrote. A token that was altered,
  forged with another key, expired (`finaxis.accounting.ledger-cursor.ttl`, 30 minutes) or offered
  for another actor, account, branch or window is refused with
  `accounting.report_cursor_invalid`. The ledger's format version is its purpose label,
  `finaxis.accounting.ledger-cursor.v2` since the own-currency balance joined the sealed fields: a
  cursor sealed under the `v1` label is refused as invalid (never stale) and the walk restarts. It
  is integrity-protected, **not** confidential. The secret
  has no default in the `production` profile (`FINAXIS_ACCOUNTING_LEDGER_CURSOR_SECRET`; startup
  fails without it). The snapshot lists every transaction in flight in the whole database, so a
  cursor grows with write concurrency: each id is written as its distance from the one before it,
  a token may be 4,096 characters, and sealing a longer one fails on the page that made it instead
  of handing back a cursor the next request would refuse.
- **A walk the ledger outran is refused.** `(posting_date, id)` ascending sorts a line backdated
  onto a day an earlier page already served *before* the cursor, so no later page can reach it and
  the walk would end short with a closing balance that disagrees with a fresh as-of read. **Every
  page seals its own snapshot**: it reads in one `REPEATABLE_READ` transaction, takes that
  transaction's `pg_snapshot` token before it reads, and puts it in the cursor it returns. The
  next page asks whether the ledger holds a line **inside the window**, at or before the cursor's
  own `(posting_date, id)`, that was not visible in the snapshot the cursor carries
  (`LedgerReportingQueries.recordedBehindCursor`), and refuses with
  `accounting.report_cursor_stale` if so: the walk restarts. By construction:
  - a line recorded *after* the cursor is forward progress, served by the page that reaches it;
    that page's own snapshot already shows it, so the page after it does not take it for a missed
    line (carrying the first page's token unchanged for the whole walk did, and refused any walk
    that served a late line on a page that was not the last);
  - a line recorded behind the cursor *between* two pages is invisible to the earlier snapshot and
    visible to the later page, which refuses it;
  - a line committed *while* a page is read is in neither that page nor its token, so the next
    page refuses it (or serves it, if it sorts after the cursor) and never skips it silently. That
    holds only because the token and the page's reads are **one snapshot**: a token minted after
    the reads, in a fresher snapshot, would count the line as already read.

  A running balance sealed by page `k` is the balance of the window's lines up to its cursor as of
  page `k`'s snapshot, or the walk was refused. A line dated before the window is outside what
  the walk reads and does not refuse it, so a walk's closing balance can differ from a fresh as-of
  read by a line recorded before the window mid-walk (the opening was sealed with the first page).
  The test is PostgreSQL's own visibility rule against the stored snapshot, not an ordering of
  `uuidv7()` ids (which follows when an id was generated, not when its row committed), and it is
  **correct at every transaction-id epoch**: `SnapshotRowVisibility` widens a row's 32-bit `xmin`
  to the 64-bit id it had, where the earlier `xmin::text::xid8` cast gave every row epoch 0 and
  failed open once the cluster had used 2^32 transactions (BAL-05; reproduced on PostgreSQL 18.4
  with `pg_resetwal -e`). The same helper serves the sub-ledger statement's stale-cursor check.

  **The sub-ledger statement walk follows the same contract** (#396): its page token is sealed by
  the same code (`LedgerPageCursors`, under its own purpose label, with the same key, lifetime and
  4,096-character cap), carries the balance and the page's own watermark, and is refused when a
  caller rewrites it or presents it for another position or window; the caller's request has no
  balance field. See
  [subsidiary-ledger statements and balances](subledger-statements-and-balances.md) (6a), which
  also records the same accepted window-start limit.

**The application-layer half of this contract already exists**, and a Phase E read model inherits
it rather than inventing one. `ChartOfAccountsService`, `PostingLineageService` and
`ControlAccountReconciliationService` each take an opaque cursor and a page size validated against
`PaginationProperties.maxPageSize`, and none of them uses `OFFSET`.

`ApiPage` today is a page-number contract with a bounded offset helper, which is right for small
administrative listings. The **web** envelope for a keyset page — the cursor's wire form and the
`ApiPage` variant that carries it — is a different thing from the contract above, and belongs with
the adapters that first need one. That is **#52**, which introduces accounting's controllers; a
correction from an earlier revision, which assigned it to #51 and so put a web concern inside a
read-model issue that ships no controller.

### Partitioning Posture And Evidence Threshold

**Do not partition in Phase B.** And be honest about what "partition-friendly" can mean here,
because it is limited by a repository convention, not by taste.

PostgreSQL requires the partition key to appear in **every** unique constraint on a partitioned
table. This repository mandates `id UUID PRIMARY KEY` *and* a **single-column** unique constraint
on `guid` — the latter asserted directly by `FoundationSchemaGuidTests`, which queries `pg_index`
for `indisunique` with `indnatts = 1` on every `guid` column. Neither constraint contains
`posting_date`, so declarative `RANGE` partitioning on `posting_date` is **incompatible with the
conventions as they stand**. Saying the tables are "partition-ready" without saying this would be
a comfortable falsehood.

What Phase B actually delivers, which is the part that matters:

- `posting_date` is `NOT NULL`, immutable, and present on **both** `journal_entry` and
  `journal_line`, so a partition key exists whenever the conventions allow one. An earlier revision
  named `business_date` here, which is wrong twice over: `V7` puts `business_date` on
  `journal_entry` only, and it is the wrong column anyway — `posting_date` is what every reporting
  predicate and every read-path index is keyed on, and what a retention range would be expressed
  in. `business_date` records when a posting was *made*, which is not how anyone slices the ledger.
- Every reporting query already carries a date-range predicate, so query rewriting is not needed.
- No table outside accounting holds a foreign key into `journal_line`, so detaching historical
  data breaks no other module.
- Retention is expressible as a date range, so archival is a `WHERE` clause, not a data model
  change.

**The remedy sequence, in order:**

1. **Archive closed fiscal years into an index-light cold table.** No convention conflict, fully
   reversible, and it removes the majority of the heap from the hot path. Do this first.
2. **Only then**, if archival is insufficient, write an ADR superseding the `guid` convention for
   the two hot tables specifically, and partition. That is a real cost — it makes two tables
   exceptions to a platform-wide rule — and it is only worth paying against measured evidence.

**Evidence threshold — any one of these, measured, not projected:**

- `journal_line` exceeds 500 million rows in one database; or
- the largest tenant's `journal_line` heap plus indexes exceeds 500 GB; or
- autovacuum cannot finish on `journal_line` inside the close-of-business window; or
- Q1 p95 exceeds 500 ms with a warm cache and a confirmed index-only plan.

### EXPLAIN Validation Plan

Index choices are asserted by a test, not by a paragraph. `AccountingQueryPlanTests` is introduced
by #40 and extended by #46, #47 and #49.

**Fixture.** Seed roughly 200,000 journal lines with `generate_series` across 24 months, 40
branches and 500 GL accounts, then `ANALYZE`. Small enough to run in CI on Testcontainers, large
enough that the planner prefers an index over a sequential scan when the index is right — which is
the whole point of the test.

**Per pattern**, run `EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)` and assert:

1. no `Seq Scan` appears on `journal_line` or `journal_entry`;
2. the expected index name appears in the plan;
3. the top node is an index scan, not a sort over a bitmap heap scan;
4. shared-block reads stay under the documented per-pattern budget.

**Do not assert `Heap Fetches = 0`.** It depends on the visibility map, which depends on when
autovacuum last ran, which makes the assertion flaky for a reason that has nothing to do with the
change under review. Index-only-ness is confirmed by the block budget instead.

**Budgets live here, not only in the test**, so a regression is a review conversation rather than
a silently edited constant. They are calibrated on the seeded fixture, not on production.

| Pattern | Shape | Shared-block budget |
| --- | --- | --- |
| Q1 | One account, one month, one page of 100 | 200 |
| Q3 | Opening balance plus one month of movements, one account | 300 |
| Q4 | Trial balance, one branch, one month | 4,000 |
| Q5 | One journal drill-down by entry number | 50 |
| Q6 | Control reconciliation, one control account, one business date | 500 |
| Q7 | Keyset page 50 pages deep in history | 200 |
| Rebuild | The projection's rebuild aggregate, one account, from a date | 300 |
| Foreign rebuild | The same aggregate for an account outside the functional currency, which also sums `amount` (a heap fetch per line, #443) | 300 |
| Own-currency movement | The trial balance's `amount` aggregate for ten named foreign accounts, one month, tenant-wide (a `LATERAL` per account) | 400 |
| Own-currency movement, branch | The same for one branch (grouped; the planner serves it from either report index) | 400 |
| Watermark | The earliest posting date recorded since the projection watermark | 50 |
| Q2 | One position's opening balance, no lower date bound | 900 |

A pull request that raises a budget must say why in the pull request body, and the number here
changes in the same commit as the number in the test.

## Consuming Issues

| Issue | Consumes | Cites |
| --- | --- | --- |
| #31 | Ledger architecture; the `accounting` module boundary and the `accounting::posting` named interface | `INV-11`, `INV-12` |
| #35 | Accounting dates and timestamps; fiscal periods and concurrency | `INV-9` |
| #36 | The fiscal calendar and chart-of-accounts tables | `INV-8`, `INV-9` |
| #40 | `posting_request`, `journal_entry`, `journal_line` and the #40 index set only | `INV-1`, `INV-3`, `INV-4`, `INV-5` |
| #41, #42 | Lineage and idempotency; the posting engine and its atomicity probes | `INV-7`, `INV-12`, `INV-16` |
| #43 | The reversal model | `INV-5`, `INV-6` |
| #44, #45 | Versioned, effective-dated posting rules and deterministic resolution | `INV-2`, `INV-9` |
| #46 | Control accounts and the reconciliation proof contract | `INV-14` |
| #47 | Rollups: `gl_account_daily_balance`, its rebuild query, its build trigger and its drift proof | `INV-13` |
| #49 | Q1, Q3, Q4, Q5 and Q7; the trial balance, the GL ledger and the branch index they need | `INV-15` |
| #50 | Q2 and Q7: the sub-ledger statement contract product modules implement, in [subsidiary-ledger statements and balances](subledger-statements-and-balances.md) | `INV-15` |
| #51 | The balance sheet and income statement over #47 and #49, classified from `account_class`, with their balancing proofs | `INV-4`, `INV-15` |
| #52 | REST contracts for the accounting endpoints | `INV-15` |
| #53 | Observability: [ADR 0052](../adr/0052-accounting-observability.md), alerts and [runbooks](../operations/accounting-observability.md) | `INV-12`, `INV-14` |
| #54 | The `REVOKE UPDATE, DELETE` operational prerequisite and the partitioning threshold | `INV-5` |
| #34 | Accounting permission codes | `INV-10` |

An issue that finds this document wrong changes **this document first**, records why, and only
then writes code. That is the same rule [the accounting schema](../database/accounting-erd.md)
states for tables, and for the same reason: a design record that drifts from the implementation is
worse than no design record at all.

## Related Documents

- [Accounting schema](../database/accounting-erd.md) — the tables, columns and constraints
- [ADR 0018](../adr/0018-financial-transaction-atomicity-invariant.md) — one PostgreSQL
  transaction for every financial effect
- [ADR 0019](../adr/0019-accounting-money-representation-and-rounding.md) — money
  representation, rounding, direction and currency
- [ADR 0020](../adr/0020-immutable-ledger-and-reversal-only-correction.md) — immutable
  journals, reversal-only correction, ledger architecture
- [ADR 0017](../adr/0017-bian-semantic-reference-architecture.md) — BIAN as semantic
  reference architecture
- [ADR 0024](../adr/0024-journal-line-append-guard-and-trigger-policy.md) — the journal-line
  append guard, and the standard a database trigger must meet here
- [ADR 0025](../adr/0025-serializable-posting-and-the-covering-period-lock.md) — serializable
  posting, the covering-period lock, and what the isolation level does not supply
- [ADR 0027](../adr/0027-derived-balance-projection-and-its-build-trigger.md) — the daily-balance
  projection's shape, its build trigger, and how a backdated posting is folded back in
- [Financial transaction atomicity](financial-transaction-atomicity.md) — the implementer's guide
- [BIAN service landscape](bian-service-landscape.md) — module-to-Service-Domain mapping
- [Foundation schema](../database/foundation-schema.md) — the conventions accounting inherits
- [FSM transitions](fsm-transitions.md) — the transition infrastructure fiscal periods use
- [API governance](api-governance.md) and [API versioning](api-versioning.md)
- [Audit logging](audit-logging.md)
