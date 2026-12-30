# Accounting module boundary

> The `accounting` module owns the general ledger. Product modules reach it only through the
> posting API, and accounting never reaches back into identity or lifecycle. See
> [ADR 0020](../adr/0020-immutable-ledger-and-reversal-only-correction.md) and
> [the accounting foundation](accounting-foundation.md).

At this stage the module is **contracts, the fiscal calendar, the chart of accounts with their
lifecycles and maker-checker controls, the journal schema, and the synchronous posting engine
behind `PostingService`**. Posting rules (#44, #45) resolve a product module's intent to legs, so the public API
posts end to end for any event a tenant has configured a rule for. The boundary existed before any table, deliberately,
so later work cannot accidentally couple a product module to ledger persistence.

## What this module owns

- The general ledger: chart of accounts, fiscal calendar, posting requests, journals and journal
  lines — all designed in [the accounting schema](../database/accounting-erd.md). Every table that
  document designs now exists: `V6` created the fiscal calendar and the chart of accounts, `V7` the
  journal tables (`posting_request`, `journal_entry`, `journal_line`), `V8` the posting-rule tables,
  `V9` control accounts and their reconciliation evidence, `V10` manual-journal drafts, `V11`–`V13`
  their hardening (one control account per class, the manual-journal external reference, the
  journal-line append guard, replaced by `V50`'s line-count key), `V14` the daily-balance projection
  and `V15` the branch trial-balance index. `V16` carries no schema change, only a corrected column
  comment, and `V17` admits a `CANCELLED` posting-rule version.
- The public posting API product modules consume.
- The narrow ports foundation modules implement on accounting's behalf.

It does **not** own product subsidiary ledgers. A savings position belongs to `savings`, a loan
position to `loans`. Accounting holds no foreign key into a product-owned table.

## What crosses the boundary

Three named interfaces and the module's root package, each exposed **as a whole package**. Spring
Modulith exposes every public type of a package that carries `@NamedInterface`, and every public
type of the root package to a module that lists plain `accounting`; it does not look at what the
type is. The surface is therefore as wide as these four packages, not as narrow as the four
types the posting API happens to speak in.

| Surface | Package | Reachable by |
| --- | --- | --- |
| `accounting::posting` | `accounting.application.posting` | a module that lists it |
| `accounting::domain` | `accounting.domain` | a module that lists it |
| `accounting::statements` | `accounting.application.subledger` | a module that lists it |
| `accounting` | `accounting` (the root) | `iam` and `lifecycle`, which list it |

- **posting** (13 types): `PostingService`, the `PostingTransactions` bean a product module runs
  its own unit of work through, `PostingUnitOfWork`, the two commands, `FinancialFact`,
  `PostingIntent`, `PostingReceipt` with its `ReceiptJournal` (one per branch written, #519),
  `PostingErrorCodes`, `AccountMappingSets` (#518), and `ExchangeRateReference` with its
  `ReferenceExchangeRate` (#444, ADR 0054 decision 5): the read port a product declares a
  foreign-currency leg's rate from, answering the engine's own lookup of the approved reference.
- **domain** (63 top-level types): the value objects the posting API speaks in (`MonetaryAmount`,
  `PostingSide`, `AccountingContext`, `AccountingSourceReference`, `AccountingDates`), and also the
  permission catalogue and audit vocabulary (`AccountingPermissions`, `AccountingAuditActions`),
  the chart, calendar, manual-journal and posting-rule models with their status graphs and
  lifecycles, and the pure policies (`MoneyPolicy`, `PostingDatePolicy`, `ChartHierarchyPolicy`,
  `PostingRulePolicy`). None holds a framework or persistence type. Three are Kotlin file
  facades (`FiscalCalendarPlannerKt`, `GlAccountModelKt`, `PostingRuleModelKt`), which expose
  those files' top-level functions.
- **statements** (8 types, #439): `SubledgerStatementReader`, the bean a module serves a statement
  of its own positions through, with the request, the statement and the window policy, and the
  assembler and page-token types it is made of.
- **root** (22 types): the ports of the next section and the snapshots they exchange.

`AccountingExposedSurfaceTests` pins each set. Adding a public top-level type to one of the four
packages fails it until the set there and this list both name the type, so widening the surface is
a decision. To take something back out, move it to a package nothing exposes.

A consuming module declares both interfaces:

```java
allowedDependencies = { "accounting::posting", "accounting::domain", ... }
```

`accounting.application.port.outbound`, `accounting.adapter..` and `accounting.config` carry **no**
`@NamedInterface` and are therefore module-internal. `AccountingBoundaryRuleTests` enforces that.

Accounting depends on `regulatory::policy` for one read (#522): the adapter
`adapter/outbound/regulatory/RegulatoryStatutoryFiscalYear` implements the accounting port
`StatutoryFiscalYear` over `RegulatoryPolicy`, for the statutory start of a new fiscal year.
`regulatory` depends only on `common` and jOOQ, so there is no cycle, and accounting names no pack
or country code.

`adapter/outbound/regulatory/RegulatoryReportingPackPolicy` implements the accounting port
`ReportingPackPolicy` (#521) the same way: the tenant's pack and the classification schemes it
requires. A tenant with no binding has no pack, and a version without the parameter requires none.

## Ports accounting declares and other modules implement

This is the repository's established inversion: the **consumer** declares the port, the **provider**
ships the adapter and lists the consumer in its own `allowedDependencies`. It is why `iam` depends
on `lifecycle` and no module depends on `iam`.

| Port (declared in `accounting`) | Implemented by | Adapter |
| --- | --- | --- |
| `AccountingPermissionGuard` | `iam` | `iam.adapter.outbound.authorization.AccountingPermissionGuardAdapter` |
| `AccountingBusinessDateLookup` | `lifecycle` | `lifecycle.adapter.outbound.accounting.LifecycleAccountingBusinessDateAdapter` |
| `AccountingTenantLookup` | `lifecycle` | `lifecycle.adapter.outbound.accounting.LifecycleAccountingTenantAdapter` |
| `AccountingCloseControls` | `lifecycle` | `lifecycle.adapter.outbound.accounting.LifecycleAccountingCloseControlsAdapter` |
| `SubledgerProofProvider` | `shares` (`SHARE_CAPITAL`, #557), `deposits` (`MEMBER_DEPOSITS` and `SAVINGS_DEPOSITS`, #591), then each product module | `shares.adapter.outbound.persistence.JooqShareCapitalProof` |
| `OpeningSubledgerDetail` (#520, ADR 0061 B5) | `shares` (`SHARE_CAPITAL`, #557), `deposits` (`MEMBER_DEPOSITS` and `SAVINGS_DEPOSITS`, #591), then each product module, one per control class | `shares.application.account.ShareOpeningDetail`, `deposits.application.opening.DepositOpeningDetail` |
| `SubledgerStatementProvider` | future product modules | `accounting.adapter.outbound.persistence.JooqGeneralLedgerPositionStatements` implements it for the **general ledger's own** view of a position, which is the reconciliation drill-down and the contract's proof of implementability - never a substitute for the owning module's own statement |

`AccountingTenantLookup` also answers the tenant's **functional currency**, read from
`organisation.base_currency_code`. That column, not the `base_currency` tenant setting, is the
currency of record for the ledger: it is set at provisioning, carries the ISO 4217 check, and can
only be amended while the organisation is a draft, so it is fixed before a journal can exist. The
port answers it two ways, deliberately: `functionalCurrencyOf` is a plain read, for the callers that
only report or resolve against the currency, and `functionalCurrencyForPosting` is a locking read of
the same column - the only one a posting may decide its currency from once it holds the
tenant-currency lock. The paragraph below says why the distinction exists.

Three ports run the other way, all declared in the accounting root package and implemented inside
accounting. Lifecycle already depends on `accounting` for the ports above, so none creates a
module edge.

`AccountingDayRollover` is the one of them that lifecycle calls. It lets lifecycle tell accounting
that a tenant's business date has moved on, so accounting can settle the derived balances for the
day just left. **This is the shape it is because of rule 4 below.** The natural implementation would
have accounting consume the `BusinessDateAdvanced` event with its own listener and hand off to a
JobRunr job; accounting may do neither, and no other module may write `gl_account_daily_balance`
either. So lifecycle — which already holds `common::jobs` — enqueues the job inside the advance's
transaction and calls this port from it after that transaction commits, outside the
`business_date` row lock every current-dated posting queues behind. The ban stays absolute rather
than being narrowed for a special case. See
[ADR 0027](../adr/0027-derived-balance-projection-and-its-build-trigger.md).

`AccountingCloseReadiness` is the read lifecycle makes before an operator starts close-of-business
(#168): `snapshot(organisationId)` returns four counts (manual journals pending approval, manual
journals in draft, control accounts whose latest reconciliation run in any scope is a break, and
those whose latest run only the policy tolerance made `MATCHED`), read by an
accounting jOOQ adapter, so lifecycle reads no accounting table and accounting reads nothing of
lifecycle's. It is advice and takes no lock; `startCob` does not consult it. See
[ADR 0038](../adr/0038-cob-readiness-and-approval-counts.md).

The same port answers two more questions (#363), both read-only, non-locking and tenant-scoped.
`postingPeriodAvailability(organisationId, date)` tells lifecycle whether a posting dated `date`
would find an `OPEN`, not-yet-opened, closed or missing fiscal period (or whether the tenant has
no fiscal calendar at all, which is not a gap), collapsing accounting's status vocabulary to five
answers; the readiness check and the scheduled advance read it so a
business date is not moved onto a day nothing can post on. `periodCloseSnapshot` is accounting's
own: the manual journals awaiting approval that would post into a period, and the latest breaks,
read by `FiscalPeriodCloseReadinessPolicy` while the close holds the period's lock.

`AccountingCloseControls` answers one question for a period close (#379, ADR 0048):
`periodCloseRequiresSecondActor(organisationId)`, whether the tenant's
`require_maker_checker_for_period_close` setting is on. Lifecycle owns tenant settings, so it
implements the port. It reads the setting under the organisation row's `FOR SHARE` lock, taken
inside the close's transaction after the period's lock, so the setting's writer, which locks the
organisation row exclusively, cannot change the answer while the close is still deciding.

`AccountingLedgerActivity` is kept with no production caller: lifecycle no longer asks whether a
tenant has posted, because the `base_currency` setting is a read-only mirror of the organisation
column. See [accounting foundation](accounting-foundation.md), "The functional currency is frozen
once the tenant has posted".

The same port's `lockFunctionalCurrencyForChange` is the change-side half of that serialisation:
a currency change takes it before asking, and a posting takes the same tenant-scoped lock shared as
the first thing `postNew` does. No production path takes it today, because no route changes the
currency while a tenant can post. The serialisation stays accounting's, on accounting's side of the
port.

Raising the posting path to `SERIALIZABLE` does **not** make that advisory lock redundant, and it
is the one conclusion a reader is most likely to draw. An advisory lock does not participate in
MVCC, so it brings neither an `EvalPlanQual` re-read nor a `40001` with it: measured, a serializable
posting that takes the shared lock and then plainly re-reads the currency gets its own snapshot's
stale value and commits. The lock is what makes the two sides serialise; the isolation level is
what made the engine's post-lock *comparison* of the currency stop firing.

That regression is **closed**, in the same change that caused it, by the second method on this port.
`functionalCurrencyForPosting` is a `SELECT base_currency_code … FOR SHARE` on the organisation row,
taken in the statement immediately after the advisory lock, and measured to raise `40001` in exactly
the interleaving a plain re-read commits through. The two mechanisms close different halves and
neither replaces the other: the row lock closes the *posting's* read of the currency, the advisory
lock closes the *change's* read of *"has this tenant posted"*. The measurements are in
[ADR 0025](../adr/0025-serializable-posting-and-the-covering-period-lock.md); the lock chain the new
class joins, and why it introduces no cycle, are in
[ADR 0023](../adr/0023-posting-idempotency-and-account-locking.md). Issue #121 holds the original
analysis and is the useful pointer to it; it is not an outstanding gap.

Both provider modules gained `"accounting"` in their `allowedDependencies`. The resulting module
graph stays acyclic: `iam → lifecycle`, `iam → accounting`, `lifecycle → accounting`,
`lifecycle → notifications`, everything → `common`, persistence → `jooq`.

The ports are deliberately narrow. `AccountingTenantLookup` returns booleans rather than lifecycle
state enums, and `AccountingBusinessDateLookup` returns a `postingAllowed` flag rather than a status
string, so a new lifecycle state cannot silently change accounting behaviour — it is denied until
someone decides otherwise in the adapter.

**`AccountingBusinessDateLookup` answers two ways for the same reason `AccountingTenantLookup`
does.** `currentBusinessDate` is a plain read, for read-side callers and for the pre-claim read the
idempotency fingerprint is computed from; `currentBusinessDateForPosting` is the same select with
`FOR SHARE`, and it is the only one a posting may decide close-of-business eligibility from once it
holds its claim. Only a *current-dated* posting calls it: a backdated correction stays legal while
the day is closing, so it neither needs the row nor may hold it, since holding it would make
close-of-business queue behind exactly the corrections it must not deadlock. Two methods rather than
a boolean parameter, because the two have different
preconditions — the second requires an active transaction and leaves a lock behind — and a flag
would let a read-side caller take that lock by accident.

That distinction is not cosmetic. Until issue #125 there was only the plain read, and the posting
path decided the close-of-business gate from a snapshot pinned before a concurrent `startCob` could
be seen, so a current-dated journal committed into a closing day. `SERIALIZABLE` catches nothing
there — one rw-dependency edge, no cycle — and the shared row lock is the entire guarantee, exactly
as it is for the covering period and the functional currency. The operational consequence is that
every mutation of `business_date` now waits for in-flight postings and is bounded by
`finaxis.lifecycle.business-date-lock-timeout`. See
[ADR 0026](../adr/0026-real-time-gates-on-the-serializable-posting-path.md).

**`AccountingPermissionGuard.requireBreakGlassPermission` had the same defect and is repaired the
same way.** It resolved through `iam`'s cache-first `EffectivePermissionResolver` from inside the
posting transaction, so a revocation was either answered from a stale cache entry or — after the
eviction a revocation performs — from a stale snapshot. It now answers from a locking, cache-free
read of the one code. The port's signature is unchanged; only what `iam` does behind it changed.

### The opening sub-ledger detail seam (#520)

A control account's opening line must agree with the owning product's ledger, which the product
alone can state. `OpeningSubledgerDetail` is the port a product implements for its control class:
`totals(organisationId, batchId)` answers, per branch and currency of that class, which name one
control account, the signed debit-positive amounts in the account and functional currencies and the sub-ledger item count. The
answer is read from the batch's own rows, because the owner is not yet in trading.
`OpeningDetailRegistry` admits exactly one provider per `ControlSubledgerKind`, and
`OpeningDetailCheck` refuses a batch that names a class with no provider
(`accounting.opening_subledger_detail_unavailable`) or whose lines differ from the owner's totals
(`accounting.opening_subledger_detail_mismatch`). Once the engine has posted, the batch's own
transaction calls every owner's `posted`, and a reversal its `reversed`, with the journal of each
branch: the owner opens or takes back its positions there, or throws and the act rolls back (#557,
ADR 0064 S7). An owner's detail belongs to a draft that accounting holds, so it asks
`OpeningBatchDrafts` (implemented by accounting) to lock the draft and authorise the change. Until a
product provides one, no control account of its class can open, which is ADR 0061 B5's rule. A product epic implements the port in its
own module and lists `accounting` in its `allowedDependencies`; accounting never reads the product's
persistence.

### Surplus appropriation (#524)

`application/appropriation` owns the appropriation and is the only caller of the engine with
`APPROPRIATION` (`AppropriationPostingRuleTests`). It reads the statutory minimum through its
`ReserveMinimumPolicy` port, implemented over `regulatory::policy`; every refusal of the policy
propagates, so no code invents a percentage.

## Business date access

Accounting needs the tenant business date, and before this module there was **no cross-module way
to read it**: `BusinessDateStore` lives in `lifecycle.application` and was called only by
`BusinessDateService`. Three options were considered.

**Chosen — accounting declares the port, lifecycle ships the adapter.** Matches the repository's
inversion convention, and points the arrow the way the future needs it: close-of-business (issue
#39) will want lifecycle to ask accounting whether every period is closed. With
`accounting → lifecycle` that later need would be a hard cycle.

**Rejected — a new `lifecycle::businessdate` named interface with accounting depending on
lifecycle.** Reverses the convention and creates exactly the cycle above.

**Rejected — moving business date into `common`.** It would drag the store, its jOOQ adapter, its
history store, its permission checks and its close-of-business state machine into a package with no
`@ApplicationModule` and no authorization. Business date is an organisation lifecycle concern with
its own state machine.

One wrinkle worth knowing: `BusinessDateService` keeps its `OPEN` constant private, so
`LifecycleAccountingBusinessDateAdapter` duplicates the literal.
`LifecycleAccountingAdapterIntegrationTests` drives a real business date through close-of-business
and asserts the adapter follows, so the duplication cannot drift undetected.

## Clock and identifier generation

Accounting takes **no port** for either, and this was decided rather than overlooked.

`java.time.Clock` *is* the platform abstraction: a JDK type, injected as the single bean from
`config.ApplicationConfiguration`, substitutable in tests with `Clock.fixed(...)`. `uuidV7()` from
`common.id` is already the only permitted generator, guarded by `IdentifierGenerationRuleTests`.
Wrapping either in an accounting-owned port would add indirection with no boundary benefit.

## Architecture tests guarding this boundary

`AccountingBoundaryRuleTests`:

1. Nothing outside accounting depends on its adapters, config or outbound ports.
2. Only accounting persistence adapters may touch generated accounting jOOQ tables — written now,
   against a reserved type-name set, so it starts guarding the moment issue #36 creates the first
   table.
3. Accounting does not depend on `iam`, `lifecycle` or `notifications`.
4. Accounting does not depend on AMQP, the outbox or JobRunr — no broker and no background job may
   sit in the posting critical path.
5. Accounting `domain` stays free of framework and persistence types.

`ModuleDependencyRuleTests` holds one more repository-wide rule: no production code depends on a
message broker's client (ADR 0063).

## Adding a product module that posts

1. Declare `"accounting::posting"` and `"accounting::domain"` in the module's `allowedDependencies`.
2. Call `PostingService.post(...)` from the application service that owns the business transaction,
   inside the same `@Transactional` boundary as the source mutation.
3. Express **posting intent** — `PostingIntent.Facts` where possible — never GL account ids.
   If the module's own balances move with its journals, declare a `JournalReversalOwner` (base
   package `accounting`), so that no accountant reverses one of them alone.
4. Register the new durable effects as probes in `FinancialTransactionAtomicityFixture` and prove
   they commit or roll back together. See
   [financial transaction atomicity](financial-transaction-atomicity.md).
5. Add the module's BIAN mapping line and landscape section, per
   [the BIAN service landscape](bian-service-landscape.md).

## Not yet implemented

| Missing | Issue |
| --- | --- |
| The remaining accounting REST adapter (the bounded trial-balance export) | #52 |

The chart-of-accounts routes (`/api/v1/accounting/gl-accounts`) and the fiscal-calendar and
period-close routes (`/api/v1/accounting/fiscal-years`, `/fiscal-periods` and
`/fiscal-period-close-requests`, ADR 0051) have shipped as the first two of the #52 stack; the
posting-rule routes (`/api/v1/accounting/posting-rules` and `/posting-rule-versions`, ADR 0051)
are the third, the manual-journal routes (`/api/v1/accounting/manual-journals`) the fourth and the
posted-journal routes (`/api/v1/accounting/journals`: search, detail, by number, lineage and
reversal) the fifth and the reconciliation routes (`/api/v1/accounting/control-accounts/{id}
/reconciliation-runs`, `/reconciliation-runs/{id}/resolve`, `/daily-balance-rebuilds` and the
`control=true` filter on the chart list) the sixth and the report routes
(`/api/v1/accounting/reports`: trial balance, account ledger, roll-up, balance sheet, income
statement) the seventh; the rest follows in the stack. The run route
calls `ControlAccountReconciliationService.run`, whose `REPEATABLE_READ` joins the boundary's
`SERIALIZABLE` transaction (`PostgresProofSnapshot` accepts the stronger level and exports the
snapshot), takes no tolerance field (ADR 0046) and is tenant-wide. The journal reads are
branch-aware through `JournalAccess` and the port's
`AccountingPermissionGuard.branchVisibility` (ADR 0051 decision 9), and the reversal route calls
`PostingService.reverseInTransaction` inside the idempotency executor's `SERIALIZABLE`
transaction. The report reads are branch-aware too: `LedgerReportingService` and
`FinancialStatementService` ask `accounting_report.view` through `requireReportView`
(`requireBranchPermission` with a `branch_id`, the tenant check without), so the seeded
`BRANCH_MANAGER`'s branch-scoped grant is effective for its own branch, and the ledger page's
sealed cursor is bound to the caller. The sub-ledger statement page token is bound to the caller
as well (`SubledgerStatementScope.actorId`).

Every other item this table used to list has shipped: the fiscal-calendar and chart-of-accounts
schema (#36), the accounting permission catalogue (#34) and the fiscal-period concurrency
semantics (#35), the GL-account domain (#37), the chart-of-accounts FSM (#38) and the
fiscal-period lifecycle (#39) in Phases A and B; the daily-balance projection (#47) and the trial
balance, GL ledger and financial-statement read models (#49, #50, #51) in Phase E.

One consequence of that state is worth stating plainly: `HexagonalArchitectureTest`'s web-adapter
allow-list will need extending when the first accounting controller lands in #52 — there is no
accounting web adapter today, so no edit was needed here.

> **Dated note, 2026-12-22 (ADR 0061, A1, B1 and B2).** A posting may now span branches as
> linked journals in one transaction, one journal per branch, balanced through `INTER_BRANCH`.
> A fact names its branch, and `PostingReceipt` lists every journal of the request. The section
> below describes the single-branch path, which is unchanged.
>
> A product names a fact's branch with `FinancialFact.branchId` (null is the posting's own branch).
> It never writes another branch's journal itself: the engine splits the request. A counterpart
> branch that is not the tenant's, or is not postable, refuses the posting (409
> `accounting.branch_not_postable`). A counterpart needs no permission of its own: the origin's
> `journal.post_inter_branch` governs the posting.

## The posting engine

`PostingEngine` lives in `accounting.application.ledger`, which carries no `@NamedInterface` and is
therefore module-internal: product modules reach it only through `PostingService`, and accounting's
own callers - reversal (#43) and manual journals (#48) - call it directly. There is exactly one
place a `journal_entry` row is created, which is what *"the same PostingEngine"* means mechanically.

It runs inside the **caller's** transaction (`Propagation.MANDATORY` on the public service) and in
this order: reconcile the caller's `AccountingContext` against the ambient one; check the
organisation and branch are postable and read the functional currency; resolve the dates and lock
the fiscal period through `PostingPeriodResolver`; ask the `LegProvider` for the legs, now that the
posting date - and so the rule version - is known; settle every leg through `MoneyPolicy`, check
every account through `GlAccountPostingPolicy`, refuse a leg in a currency other than its account's,
and convert it to the functional currency (a caller's declared rate and functional amount are
recomputed for a manual journal, a rule's allocated conversion is taken as allocated, a reversal's
is mirrored; ADR 0050); bound the FX-rounding line; prove the set balances in memory on its
functional amounts; claim the source reference with `INSERT … ON CONFLICT DO NOTHING` and answer
a duplicate from the locked existing row; allocate the gapless number from `reference_sequence`;
write the header and the lines; **re-read the lines and compare them with the header** - the two
totals, the line count, and each line's denormalised branch, fiscal period,
posting date and currency codes (a header in a foreign currency holds only lines in it; one in the
functional currency admits any mix) - the `INV-4` enforcement point; mark the request `POSTED`.

Every failure before the claim leaves nothing behind. Every failure after it rolls the claim back
with the caller's transaction, so a rejected request never occupies its source reference.

**The schema's bounds are named refusals** (PST-18, PST-22, #398). `PostingRequestBounds`
transcribes `V7`'s `CHECK`s exactly - the source module (`^[a-z][a-z0-9_]{0,63}$`), the source type
and event code (`^[A-Z][A-Z0-9_]{0,63}$`), the reference (1-200 code points, not only spaces, as
`btrim` reads it) and the narrative (500 code points) - and refuses a breach with 400
`accounting.posting_request_field_invalid`, naming the field and its rule, never the value. The
request's fields are checked in the engine **before the claim**, so a breach never occupies its
reference and a faithful replay is never refused (a value that breaches a column can never have
posted). A leg's narrative, and the header total, are checked in `PostingLegsPolicy` where the legs
exist, which is after the claim for **every** posting, explicit legs included: the legs are
produced inside the claim, and a replay must not be re-validated against the rules in force now
(ADR 0023). Both run before any journal row; the claim is itself a write, so a refusal rolls it
back with the caller's transaction like every post-claim refusal. `MoneyPolicy.requireStorable`
bounds each leg to the 17 integer digits of `NUMERIC(23, 6)`, and a balanced set with a journal
whose total would not fit the header's column is refused with 422
`accounting.journal_total_too_large` instead of failing on insert. The bound is per journal, one per
branch (ADR 0061 D3), not over the request. The idempotency key gets no shape rule beyond the
column's: the contract has always admitted any 1-200 character non-blank key. The `accounting`
source module stays reserved to the module's own reversals (`accounting.source_module_reserved`).

**A product module enters through `PostingTransactions`, not through a transaction of its
own.** It lives in `accounting.application.posting` - the module's only non-domain
`@NamedInterface` package, so calling it is legal under Modulith verification where calling
anything in `application.ledger` is not - and it is lambda-shaped:
`postingTransactions.execute("...") { productMutation(); postingService.post(cmd) }`. It opens
nothing itself; it delegates to the module-internal `PostingTransactionBoundary`, and one call
later `SerializablePostingTransaction` opens the single
`@Transactional(isolation = SERIALIZABLE)` on any write path in the repository, and an ArchUnit
rule keeps it the only one. `PostingEngine.post` then refuses any transaction weaker than
`SERIALIZABLE` with `accounting.snapshot_isolation_unavailable`, because `post` is
`Propagation.MANDATORY` and a joining method has no isolation of its own to declare - Spring drops
a declared isolation silently on a joined transaction, so the guard is the only enforcement that
path has. The boundary also refuses outright to run inside an already-open transaction, because a
transaction it did not open is not one it can re-run - joining would drop `SERIALIZABLE` silently
and put the retry inside the very transaction it retries. See
[ADR 0025](../adr/0025-serializable-posting-and-the-covering-period-lock.md).

**Everything inside the boundary lambda must be replayable**, because a serialization failure is
re-run by re-running the lambda. No `REQUIRES_NEW`, no JobRunr enqueue, no broker publish, no
`registerSynchronization`: each of those either escapes the transaction being retried or fires once
per attempt for a unit of work that happened once. The product module's own mutation belongs
*inside* the lambda, which is what keeps `INV-12` true - the journal and the mutation it accounts
for commit or roll back together, and the retry re-runs both. The transaction rolls back for any
throwable, a checked exception included (#357).

**A client retry is a new unit of work, and the product's mutation must be conditional for it**
(#357). A lost response, a JobRunr retry or an outbox redelivery runs the lambda again after the
first transaction committed: the posting replays, and an unconditional product mutation applies a
second time. The mutation is therefore conditional on the product's own durable source reference,
or on `PostingReceipt.replayed`; `FinancialTransactionAtomicityFixture.assertDuplicateAppliesOnce`
is the scenario every product module's suite inherits. A product that reverses its own posting
calls `PostingService.reverseInTransaction`, which joins the lambda's transaction; `reverse` opens
one of its own and is refused inside it. `PostingService.post` refuses
`source_module = 'accounting'` (`accounting.source_module_reserved`): that namespace holds
accounting's reversal and manual-journal keys.

> **Dated note, 2026-12-22 (ADR 0061, D2 and A6).** A rule leg may name an account role. The
> posting then names an approved mapping set, which resolves each role to one account. A
> fixed-account leg works as described below.

## Posting rules

`PostingRuleService` owns the configuration that turns a product module's intent into legs, and
`RuleBackedPostingLegResolver` is the engine's `PostingLegResolver`. One resolution path, per
ADR 0020: the candidates are the `posting_rule`s for the event **that have an approved version
whose window covers the posting date** (#365: a rule with no version in force resolves nothing, so a
specific rule created beside a generic one, or retired, cannot shadow it); the winner is the most
specific selector match on product class and currency - the currency the facts share, or the
functional one when they are mixed (ADR 0050 decision 7) - with a tie failing fast as
`accounting.posting_rule_ambiguous`; the version is the one approved `posting_rule_version` whose
window covers the **posting date**, which `ex_posting_rule_version_no_overlap` guarantees is at most
one; and `PostingRulePolicy.allocate` turns the facts into legs - each leg its percentage of its
fact, rounded `HALF_EVEN` at the minor unit, the residual leg absorbing the remainder (`INV-2`),
and, when the fact declares a rate, each share converted at it with the residual taking the side's
converted total less the others (ADR 0050 decision 4).
The engine records the version on `posting_request.posting_rule_version_id`.

The version lifecycle is the chart-of-accounts control applied to configuration: `DRAFT →
PENDING_APPROVAL → ACTIVE`, rejection back to `DRAFT` with a reason, approval by an actor who is not
the most recent submitter resolved from `posting_rule_version_transition_log` under the rule's row
lock, and `posting_rule.create`, `posting_rule.create_version` and `posting_rule.approve` audited.
Activation supersedes the rule's current head by closing its window the day before the successor
takes effect, in the same transaction. The successor is compared against every window
`ex_posting_rule_version_no_overlap` covers - `ACTIVE`, `SUPERSEDED` and `RETIRED` alike - rather
than against an `ACTIVE` head alone, so a successor reaching back into a window the rule has already
governed is refused by name with `POSTING_RULE_WINDOW_INVALID` instead of arriving as an exclusion
violation and a 500. Only an open-ended head can be closed to make room for a successor; a window
already closed by an earlier supersession or by retirement is settled history. Legs and
`effective_from` are editable in `DRAFT` only.

**Approval no longer rewrites settled dates** (#365, RUL-01). A successor whose `effective_from` is
not **strictly after** the tenant's business date is refused with `POSTING_RULE_WINDOW_INVALID`, the
code retirement already used, because closing the head the day before would hand dates already
posted under it to the successor while their `posting_request` rows still name the head. The
boundary is retirement's - the version it closes keeps the business date - so a successor goes live
the next business day at the earliest. The date is read under the shared lock retirement takes, and
the approval's `CRITICAL` audit row carries `effectiveFrom`, `postingRuleId` and `versionNumber`,
so an auditor sees when it takes effect without reading a transition log. A version that closes no
head (a first version, or one after a retired head) is refused only when it would take over dates
before the business date that another rule of the same event has already governed: with nothing
else governing the event a first version may still start in the past. The detector for the
invariant is `posting-rule-version-window.sql`
([runbook](../operations/journal-integrity-proofs.md)).

**Approval refuses what can never work or would be ambiguous** (#365, RUL-03, RUL-13, RUL-14):

| Refusal | Code | When |
| --- | --- | --- |
| Another rule of the event, at the same specificity and able to match the same intent, is in force on a date this version would be | `accounting.posting_rule_selector_overlap` (409) | approval; rules of the event are locked in id order first |
| Legs that can balance for no input (every fact nets the same way) | `accounting.posting_rule_legs_never_balance` | submission, approval, `previewVersion` |
| Legs of one fact on accounts of two currencies (ADR 0057) | `accounting.posting_rule_fact_currency_conflict` | submission, approval |
| Submission without sample facts to preview | `accounting.posting_rule_preview_required` | submission |
| A line on a control account with no sub-ledger reference | `accounting.control_account_reference_required` | every posting, `dryRun` and the preview at submission |

`submit` takes sample facts and **runs the preview itself**: the same allocation and the same
`PostingLegsPolicy` pass a posting runs, in the submitting transaction, so it cannot be skipped or
asserted and nothing about it is stored. That is also where a control-account leg is proved: the
reference is a property of the fact, so approval cannot see it and `PostingLegsPolicy` - the one
validator the engine, `dryRun` and the preview share - refuses the line instead (a reversal is
exempt). **There is no rule-level disable**: a rule has no status, so disabling one is retiring its
head version, and a rule with no version in force is inert.

`PostingRuleService.dryRun` resolves an intent through the same resolver **and judges the legs
through the same `PostingLegsPolicy` the engine uses**, in a read-only transaction, so an
administrator can test a configuration without a journal and get the answer a posting would give.
It used to stop at resolution, which made the method's name a half-truth: facts denominated in a
currency the tenant does not post in, or a rule naming an account deactivated since its version was
approved, dry-ran clean and posted red (issue #95). `PostingLegsPolicy` is a pure object - no store,
no lock, no bean - holding the minimum-leg count and, per leg, amount settlement, account
postability, the leg's currency against its account's and its conversion, then the FX-rounding rule
and the functional balance, in that order (ADR 0050); the engine hands it the accounts it has
already locked, the dry run hands it an unlocked read memoised per account id.

**This is a behaviour change.** `dryRun` can now raise `accounting.currency_not_supported`
(since #122, `accounting.leg_currency_not_account_currency` and the conversion codes in its place),
`accounting.account_not_postable` and `accounting.unbalanced_posting` where it previously returned
legs, so any caller that read a green dry run as "the configuration resolves" will see new failures.
No API contract moved when it landed; since #52 the dry-run and preview REST routes
(`POST /posting-rules/dry-run`, `POST /posting-rule-versions/{id}/preview`) publish this
eligibility behaviour and `mode`. `PostingRuleDryRunCommand.mode` chooses how a defect is
delivered -
`STRICT` (the default) throws exactly what the posting would throw, `REPORT_PROBLEM` returns it on
`PostingRuleDryRunResult.problem` instead. Lenient reports the **first** problem, not all of them:
there is one validator and it stops at the first defect, which is the price of the dry run and the
posting sharing a single validation path. It covers the eligibility pass only - a rule that does not
resolve, or resolves ambiguously, still throws in either mode, because there is then no version and
no legs for a result to carry.

What the dry run deliberately does **not** judge is where and when the posting would happen. Tenant
and branch postability, fiscal-period status and posting-date admissibility stay with the engine,
because each of them would refuse a preview an administrator is entitled to take: a tenant is not
yet `ACTIVE` while its accounting is being configured, a period's status is decided only under the
posting lock, and a rule taking effect tomorrow - or a preview at close of business - would be
refused on its posting date. Those are properties of a posting, not of the configuration under test.

`PostingRuleService.previewVersion` is the second half of issue #95 and a **separate operation, not
a flag on `dryRun`**. The two ask different questions. `dryRun` asks *what is in force*: it selects
the rule from the intent's event code and product class and the version from the posting date, so
by construction only an approved version can answer it - `PostingRuleVersion.governs` requires
`isApproved`, which is right, because a posting must never reach a version nobody approved. That
left the configuration a checker most wants to test unreachable: a `DRAFT` or `PENDING_APPROVAL`
version could not be exercised at all, and a checker approved on the legs and percentages alone.
`previewVersion` asks *what would this named version do*: the caller names a version id, and the
legs are allocated directly, bypassing selection. One operation with a flag would have returned one
type whose meaning depended on an argument, and a reader of the result could no longer tell which
question had been asked; two operations keep "in force" and "under test" distinguishable, which is
what the issue asks for.

It takes **facts, not an intent**. The event code and product class of a `PostingIntent.Facts` are
consumed only by `PostingRulePolicy.select` and the posting date only by `governs`, both of which
preview bypasses, while `PostingRulePolicy.allocate` takes legs and facts and nothing else.
Accepting them would let a caller describe an event the named version's rule does not answer and
receive a confident reply about a fiction; they are read from the version's own rule and reported
back on `PostingRuleVersionPreview.rule` instead. **Every status is previewable** - `DRAFT` and
`PENDING_APPROVAL` for the checker, `ACTIVE` without asserting a posting date, and `SUPERSEDED` or
`RETIRED` forensically - and the whole `PostingRuleVersion` comes back rather than its id, so a
closed version's legs always arrive beside the status and window that say they are not current.

Bypassing selection costs the diagnostics selection performs, and one of them matters enough to be
a field. The currency dimension of a selector is matched against the facts' currency (the
functional currency when they are mixed), so a rule pinned to `USD` previewed against `KES` facts is
well formed, allocates perfectly and **would never fire for them**; `dryRun` catches that only by
accident, as `POSTING_RULE_NOT_FOUND` from finding no rule at all.
`PostingRuleVersionPreview.selectorMatchesFactsCurrency` says it on purpose. Read the
name literally: it judges the selector's currency dimension and nothing else, so it stays `true`
for a rule `select` would refuse as `accounting.posting_rule_ambiguous`, for an event code no
product module emits, and for a window covering no postable date. `false` means the version can
never be selected for facts in that currency; `true` means only that this one way of never being
selected does not apply. It is not a reachability verdict, and an earlier name that read like one
was changed for saying more than it knew.

The legs are judged by the same pass, plus one check `dryRun` has no reason to run:
`PostingRulePolicy.requireWellFormed` first - the same check `approve` runs - so a half-finished
draft gives the checker the answer submission would rather than partial legs, and then
`PostingLegsPolicy` under the same `PostingRuleDryRunMode` - **defaulted the other way**, to
`REPORT_PROBLEM`. `dryRun` mimics a posting, so throwing what the posting would throw is its honest
default; a named `DRAFT` version cannot post at all, so preview has no posting to mimic, and its
caller is a checker deciding whether to approve. Throwing would hand them an exception and no legs,
hiding the very thing they opened the preview to look at. `STRICT` is one argument away for a caller
that wants the posting's own refusal. The consequence of `requireWellFormed` is worth stating too:
preview is not a live editing companion, because a version whose legs are not yet well formed is
refused rather than previewed. Well-formedness and allocation throw in both modes, as they do for
`dryRun`, since a version with no allocatable legs has nothing for a result to carry a problem
about. The read is `REPEATABLE READ` and asserts it through `SnapshotIsolationGuard`, for the reason
`ManualJournalService.get` does: the version, its rule, its legs and its accounts are four
statements, and under `READ COMMITTED` an amendment committing between them would pair one version's
metadata with another version's legs. **No lock is taken**, deliberately - an account reported
postable can be deactivated a moment later, which is why `approve` revalidates every account under
`lockForPosting`. A preview is evidence for an approver, never a guarantee to build an approval gate
on. It is gated by `posting_rule.view`, checked before any store read, and reads the version
tenant-scoped, so an id from another tenant is refused exactly as one that never existed.

**Account roles and mapping sets (#518, ADR 0061 D2).** A leg may name an account role instead of an
account. A posting names an approved `gl_account_mapping_set`, which resolves each role of its rule
to one account: `PostingRuleLeg` holds a sealed `LegAccount` (`Fixed` or `Role`), and
`AccountMappingResolver` replaces every role before allocation. The set is part of the request's
fingerprint and is recorded on the claim, so a retry under another set, or none, is a posting
conflict. A set's submission and approval check it against the approved rules that still govern
today or later (R2); preview, dry run and posting only resolve through it, and rule approval
refuses a rule that a live set cannot post through, naming the set. A set is the one role indirection: product modules name roles, and
accounting names no product. **Deploy:** an instance older than this release cannot read a `ROLE`
leg, so approve no role rule until the rollout is complete.

## Control accounts and reconciliation

A control account **is** a GL account (ADR 0020): `gl_account.is_control_account` and
`control_subledger_kind`, with `V9`'s `CHECK`s making a control account postable, single-kind and
closed to manual posting. `ChartOfAccountsService` refuses the same combinations first, by name, and
`GlAccountPostingPolicy.requireManualPostingAllowed` refuses a control account outright - a
hand-written line into one breaks its reconciliation by definition.

`ControlAccountReconciliationService` is the detective control of `INV-14`. A run reads the GL side
through `LedgerBalanceQuery` - the signed functional balance of the account as of a date, optionally
within a branch - asks the one `SubledgerProofProvider` that supports the account's kind for the
sub-ledger aggregate in the same sign convention, and writes a `control_account_reconciliation_run`
row: `MATCHED` within the run's tolerance, otherwise `BREAK`. **The tolerance is the deployment's
policy and never a caller's input** (zero by default, capped at 1; #362): see [the
ERD](../database/accounting-erd.md#exact-equality-is-the-default-a-tolerance-is-policy-and-never-input-and-the-run-records-both).

**The GL side is a checkpoint plus a delta, not a journal sum** (RUL-11; this document used to say
`SUM(signed_functional_amount)` over the account's lines). `DailyBalanceReader` takes the closing
balances of the daily-balance projection at the latest date no unprojected line can reach, and adds
the journal lines after it, which is exact and bounded. The projection is derived and never
authoritative, so the evidence row records which day of it the balance leaned on
(`glCheckpointDate`, `glProjectionWatermark`), and the scheduled sweep proves the projection against
the journal before it reconciles (below).

**Scheduled, not only on demand** (#362, RUL-12, BAL-06). Nothing used to call the proof. The
recurring job `accounting-proof-sweep` (hosted by lifecycle, since accounting may not use JobRunr)
proves a bounded window of control accounts a day: the projection's drift proof and opening-chain
proof over the last 31 days, then, only if both are clean, the reconciliation, recorded as the
system. See [the sweep's runbook](../operations/accounting-proof-sweep.md). It never reaches into a
product module's persistence and never touches a journal; a break is corrected by a reversal or a
fresh posting and a later run proves it. `resolve` signs a break off, `CRITICAL`, with a reason, by
an actor other than the runner, and is audited (the reason is kept on the run row; the audit row
names the run and the reason's length, see [audit rows hold no free
text](#audit-rows-hold-no-free-text-366)).

The provider port is the seam a future savings, loans or shares module implements: *"what did your
ledger total in this scope as of this date"*, one aggregate back, nothing else crossing. A kind with
no provider is reported as `accounting.subledger_provider_missing` rather than silently matched.

The provider's drill-down `detail` is bounded and checked before it is stored (#366): references,
counts, flags and dates only, at most 16 entries, refused with
`accounting.subledger_detail_invalid` rather than trimmed. The contract is in
[`subledger_detail_jsonb`](../database/accounting-erd.md#subledger_detail_jsonb-what-a-provider-may-put-in-it-366).
End-of-day and period-close orchestration hooks in by calling `run`; nothing here schedules it.

Three properties of that port are contract rather than convention, and each closes a way a proof
could record a verdict that means nothing:

- **One snapshot, both sides.** `run` is `REPEATABLE READ`, and `SubledgerProofQuery.snapshotId`
  carries a PostgreSQL exported snapshot the provider is obliged to read from — automatically if it
  reads on accounting's transaction, by `SET TRANSACTION SNAPSHOT` if it reads on a connection of
  its own. Under `READ COMMITTED` the two aggregates are separate snapshots, and a posting landing
  between them invents a `BREAK` or, worse, offsets a real one into a `MATCHED`. `ProofSnapshot`
  asks the database what isolation is actually in force rather than trusting the annotation, which
  Spring drops silently when the method joins a transaction already open.
- **The name is checked at startup.** `SubledgerProofProvider.PROVIDER_NAME_PATTERN` is
  `chk_control_account_reconciliation_run_provider` verbatim, and
  `SubledgerProofProviderRegistry` refuses a malformed name — or two providers claiming one
  class — when the context builds. A provider called `Savings Ledger` otherwise starts, answers
  both reads and fails at the insert.
- **The scope is validated before either read.** An unknown branch is
  `accounting.branch_not_in_organisation` up front, through
  `AccountingTenantLookup.branchBelongsTo`. Existence, not postability: a proof is of a date that
  has happened, so a branch closed since then is a legitimate subject of one.

> **Dated note, 2026-12-22 (ADR 0061, A7).** A manual journal may not post to `INTER_BRANCH`
> (from #519), or to `RETAINED_EARNINGS` or `STATUTORY_RESERVE` (from #524). The restriction is
> by entry type. A reversal of a manual journal posted earlier stays allowed.

## Manual journals

`ManualJournalService` is the one legitimate way to name general-ledger accounts by hand, and the
one that offers no way around the engine. A `manual_journal` draft carries explicit debit and credit
lines, a mandatory reason and its own transition log (`V10`); nothing about it touches
`posting_request`, `journal_entry` or `journal_line`. `DRAFT → PENDING_APPROVAL → POSTED`, rejection
back to `DRAFT` with a reason, cancellation from `DRAFT`. **Approval is the posting**: `APPROVE`
runs the `PostingEngine` with the lines as legs, `entry_type = 'MANUAL'`, the draft's id as the
durable source, and writes the produced journal's id onto the draft in the same compare-and-set that
moves it to `POSTED` - so the draft, its log, the `journal.approve` audit event and the ledger rows
commit together or not at all. The client never sets `POSTED` and never supplies the journal
identity.

Controls: `journal.create_manual` (`HIGH`, audited) to draft, `journal.submit` to submit,
`journal.approve` (`CRITICAL`, audited) to approve or reject; the approver is not the most recent
submitter, resolved from `manual_journal_transition_log` under the header's row lock; and every
line's account has opted into manual posting and is not a control account, which
`GlAccountPostingPolicy.requireManualPostingAllowed` enforces and `V9`'s `CHECK` backs. With this
the `HighRiskOperationAuditCoverageTests` ratchet reaches zero: every `HIGH` and `CRITICAL`
accounting permission has a real audit call site.

Three properties of the draft aggregate are contract rather than convention (issue #92), and each
closes a way a draft could be changed or reviewed on a footing the actor did not have:

- **An amendment carries the row version it was prepared on.**
  `AmendManualJournalCommand.expectedRowVersion` is required, and is compared against the header
  under its row lock. The earlier check read the locked row's version and compared it against
  itself, which is always equal: two makers editing from one view merely serialised, and the second
  silently overwrote the first's whole header and line set while `MANUAL_JOURNAL_STALE` advertised a
  protection that could not fire. The comparison runs before any line is touched, so a refused
  amendment leaves the draft and its `row_version` untouched. An amendment that lands is audited as
  `journal.amend_manual` (`HIGH`), naming the version it was prepared from: it is the one
  manual-journal operation that leaves no `manual_journal_transition_log` row, and it can rewrite
  every amount, every account and the external reference the draft carries.
- **`get` reads header and lines from one snapshot.** It is `REPEATABLE READ`, guarded by
  `SnapshotIsolationGuard`, because it is the representation a checker reviews before approving.
  Under `READ COMMITTED` an amendment committing between the two statements pairs an old header —
  old title, old narrative, old version — with a new line set, so a checker could approve amounts
  they never saw beside a reason that no longer describes them. The guard asks the database what
  isolation is in force rather than trusting the annotation, which Spring drops silently when the
  read joins a transaction that is already open.
- **A document number has a column.** `manual_journal.external_reference` (`V12`) is one bounded,
  non-blank, optional field, so the memo number or bank advice an adjustment answers to can be
  searched and reported on instead of being buried in the narrative. It is not copied onto
  `journal_entry` — that table has no such column and `V7` is frozen — so the posted journal stays
  answerable through the draft it came from. It is not copied into `audit_event` either (#366): the
  audit rows carry `externalReferenceLength`, and an investigator starting from the audit trail
  reaches the reference through the row's `entity_id`, the draft. Bounded in **characters**, not
  UTF-16 units, on both sides: `chk_manual_journal_external_reference` counts with `char_length`
  and `ManualJournalPolicy` with `codePointCount`, so the contract the maker reads is the one the
  column enforces. The constraint's non-blank half is `~ '[^[:space:]]'` rather than
  `btrim(...) <> ''`, because `btrim` strips spaces only and a tab-only reference would otherwise
  pass the column while the service refused it.

The rules that need nothing but the draft — the version comparison, the reference bound, the line
count, contiguity, settled amounts, balance — live in `ManualJournalPolicy` beside the service
rather than inside it, for the reason `PostingRulePolicy` and `GlAccountPostingPolicy` do: a rule
about money whose only exercise costs a Spring context, a container start and a permission grant is
a rule whose edges do not get tested. `ManualJournalService` keeps what needs a collaborator — that
an account exists and accepts manual posting, who the maker was, what the FSM permits.

## Reversal

`JournalReversalService`, reached through `PostingService.reverse` (an accountant, own transaction)
or `PostingService.reverseInTransaction` (a product, inside its unit of work), is the only
correction of posted history (ADR 0020, `INV-6`). It writes a **new** journal with
`entry_type = 'REVERSAL'`, lines that mirror the original's with the side flipped and the same
positive amounts, and `reverses_journal_entry_id` pointing at the original - through the same engine
as every other journal, so the period lock, account eligibility, balance check, idempotency claim,
gapless number and verification read all apply. The original row is never touched.

The controls it adds over an ordinary posting, in order: `journal.reverse` (`CRITICAL`); a
mandatory reason; a per-journal advisory lock in `AdvisoryLockNamespace.ACCOUNTING_JOURNAL_REVERSAL`
- a row lock on `journal_entry` needs the `UPDATE` privilege issue #54 revokes; under that lock, the
original exists, is not itself a reversal and has no reversal yet; and the reversing actor is not
the actor who posted the original, resolved from `journal_entry.created_by` - the same
maker-from-the-record shape the fiscal-period and GL-account services use, because the catalogue
has no `journal.reverse_request` code to build a submit/approve pair from. `uq_journal_entry_reversal_once`
is the database backstop for the concurrent case, and every reversal writes a `journal.reverse`
audit event in the same transaction as the journal. The event names both journals and the length of
the reason; the reason itself is the reversal journal's narrative, which `journal.view` reads, and
is not copied into `audit_event` (#366).

Two further rules (#357): a reversal is never dated before its original
(`accounting.reversal_date_before_original`), and its legs may name an account deactivated since the
original was posted, which no other posting may (`GlAccountPostingPolicy.requireReversible`).

A reversal cannot be reversed. Undoing one is a fresh posting that names the original request in
`corrects_posting_request_id`, which keeps the correction lineage on the mutable request and *"has
this journal been reversed"* a one-index answer.

A retried reversal gets its receipt back (PST-20, #398). Under the advisory lock the service finds
the existing reversal and hands the same request to the engine, whose claim answers it by
fingerprint (ADR 0023): the same reversal - the same original, the same asserted dates - returns the
original receipt with `replayed = true` and writes nothing to the ledger; a different one (another
posting date, say) conflicts and is refused `journal_already_reversed` (409), as before. The reason
is the reversal's narrative and is not in the fingerprint, so a retry with a reworded reason, or by
another permitted actor, is the same reversal and replays. A retry by the actor who made the
reversal writes no audit row; a replay for **another** actor writes one, `journal.reverse_replayed`
(`HIGH`, identifiers only, in the caller's transaction, #405), because the fingerprint excludes the
actor and the second person would otherwise leave no trace (`ReversalReplayAuditIntegrationTests`).
Two identical reversals racing produce one journal and the same receipt
(`JournalReversalAtMostOnceIntegrationTests`).

## Idempotency and lineage

There is exactly one idempotency mechanism at the domain layer:
`UNIQUE (organisation_id, source_module, source_reference)` on `posting_request` (`INV-7`), claimed
with `INSERT … ON CONFLICT DO NOTHING`. The database is the authority; no in-memory lock or cache
takes part. Under a concurrent duplicate the second insert waits on the first's uncommitted row and
then sees one of three outcomes. The first rolled back, so the second proceeds as the only
claimant. The first committed *before* this transaction's snapshot, so the existing row is locked
`FOR UPDATE` and answered from - the ordinary replay. Or the first committed *after* it, which at
`SERIALIZABLE` - where the posting path now runs - raises `40001` at the insert rather than quietly
doing nothing, so the follow-up locking read never runs at all. The third outcome is not a defect
and not a lost replay: the retry re-opens the transaction with a fresh snapshot that includes the
winner, and the replay happens there. `INV-7` is what survives either way, because at most one
journal is ever committed for a source reference.

The replay case is proved against PostgreSQL by `PostingIdempotencyIntegrationTests`, sequentially
and under two racing callers. The rolled-back case rests on the semantics of `ON CONFLICT DO
NOTHING` against an uncommitted row and is **not** covered by a test yet: proving it needs the
first transaction held open until the second is demonstrably blocked, which the current latch does
not guarantee.

A duplicate is answered by comparing `request_fingerprint` - a SHA-256 over the caller's asserted
inputs (the source triple, the event, the entry type, the branch, the correction and reversal
targets, the asserted dates, the functional currency, the product class and the sorted financial
facts, each fact's declared rate included when it has one; ADR 0023 and ADR 0050 decision 11),
never the resolved legs and never the raw payload:

| Same reference and … | Outcome |
| --- | --- |
| Same fingerprint, request `POSTED` | The existing receipt is returned; nothing is written |
| Different fingerprint | `accounting.posting_request_conflict`; nothing is written |
| Request not `POSTED` | `IllegalStateException` - unrepresentable, because the status flips in the same transaction as the journal |

The HTTP `Idempotency-Key` handled by `api_idempotency_record` is a different layer with a different
key, and the two are never conflated. An accounting route (#52) declares
`@IdempotentMutation(transaction = IdempotencyTransactionMode.SERIALIZABLE)` (#358): accounting's
`PostingIdempotencyTransactionBoundary` implements `common`'s `IdempotencyTransactionBoundary` SPI
over `PostingTransactionBoundary`, so the order is boundary (retry, then `SERIALIZABLE`) ->
idempotency executor joins and acquires the key -> controller body, and the key's row commits with
the journal. The body must call the joining entries - `PostingService.post`,
`PostingService.reverseInTransaction`, `ManualJournalService.approveInTransaction`,
`ControlAccountReconciliationService.run` - never a self-opening one. The replay is what answers a
lost approval response with the original result instead of a state refusal; a lost reversal response
is answered with its receipt by the service itself (PST-20) as well. See ADR 0025 (amendment #358).

Lineage is queryable through `PostingLineageService`, gated on `journal.view`: from a source
module's reference or business entity to the request, journal and lines it produced; from a journal
back to the request that caused it; and from a request to the one it corrects, and forward (PST-21,
#398): `PostingLineage` carries `reversedByJournalEntryId` (the journal that reversed this one's)
and `correctedByPostingRequestId` (the request that names this one in
`corrects_posting_request_id`). Both are batch reads of the **backward** columns, one per page,
answered by probes of the unique partial indexes `uq_journal_entry_reversal_once` and
`uq_posting_request_corrects` (`AccountingQueryPlanTests`), so no new column or index was needed.
The by-entity listing still shows the requests a product recorded, not the reversal request
accounting owns under its reserved source module; the forward pointer is how a reader reaches it.
The entity listing is keyset paginated over the time-ordered request id and capped at the platform
page-size ceiling. Every answer stops at the descriptive `source_entity_id`: accounting holds no
foreign key into a product module (`INV-16`), so the last hop into the product's own records is the
product module's to make.

## Audit rows hold no free text (#366)

`audit_event` is append-only, kept for at least 2,555 days (`V36`, ADR 0042; the retention job is
off by default) and read by every `audit.view` holder, including `IAM_ADMIN` and `PLATFORM_SUPPORT`,
who hold no accounting permission. Whatever lands in it cannot be redacted afterwards and is visible
to people who may not read the ledger. Accounting therefore writes identifiers, enumerations, dates,
counts and lengths into it, and never a narrative, a reason, an external reference, an amount or a
provider's detail. The text stays where accounting permissions gate it: the draft
(`manual_journal`), the reversal journal's narrative, the transition logs, the period's
`status_reason`, and `control_account_reconciliation_run.resolution_reason`.

One class enforces it: every accounting audit command is built by `AccountingAuditCommands`, which
has no `reason`, `before` or `after` parameter and refuses a metadata key outside its allow-list
(`AccountingAuditCommands.ALLOWED_FACT_KEYS`). `AccountingAuditFreeTextRuleTests` fails the build if
any other accounting class constructs an `AuditCommand` or calls an `AuditService` convenience
writer. The allow-list, the per-action rows and the reasoning against ADR 0007 are in
[audit logging](audit-logging.md#accounting-audit-rows-366).

## Related documents

- [Accounting foundation](accounting-foundation.md)
- [Accounting schema](../database/accounting-erd.md)
- [Financial transaction atomicity](financial-transaction-atomicity.md)
- [BIAN service landscape](bian-service-landscape.md)
