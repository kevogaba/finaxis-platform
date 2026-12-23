# Accounting production-readiness report (#54)

The go/no-go gate of the accounting foundation epic (#55). It records what was verified, how, what
is still limited, and the decision. It is verification only: no migration was added and no
accounting behaviour changed to produce it.

## Decision

**GO, with two conditions.** Member, savings, share, loan, teller and other balance-bearing
product slices may treat accounting as a stable platform dependency, provided:

1. **The bootstrap identities are dealt with before any real environment is exposed.** See
   [Waived](#waived-bootstrap-identities). This is a deployment prerequisite, not a code defect.
2. **A product slice treats `409 accounting.posting_retries_exhausted` as retryable.** A posting
   that loses its serialization races is refused with no effect and its idempotency key stays free,
   so retrying the same request is safe. See [Known limits](#known-limits).

No unresolved P0 or P1 financial-correctness defect is known: the gate found none, and the open
accounting issues in the tracker (#439, #444-#447, #449-#451, #119) are scoped follow-ups, not defects.
One availability limit (the cross-tenant conflicts, below) is P2 and is recorded, not waived.

| | |
| --- | --- |
| Verified at | `e4031b5`, this branch's base (the gate ran on it unmodified; this change adds documentation and benchmark instrumentation only) |
| Date | 2026-12-14 |
| Migrations | `V1`-`V51`, none added by the gate |
| `./gradlew qualityGate` | **Passed**, 22 min 54 s: static analysis, `check`, both JaCoCo verifications, `bootJar` |
| Tests | 586 classes, **5,114 tests, 0 failures, 0 errors, 0 skipped** |
| Toolchain | Temurin 25.0.5.1, PostgreSQL 18.4, Testcontainers, 4 vCPU / 15 GB |

## How it was verified

- The whole suite ran against real PostgreSQL, RabbitMQ and Redis through Testcontainers, with the
  application connecting as the non-owner `finaxis_app_login` (`V42`), so privileges are
  production's.
- The performance rows are a recorded benchmark run, not a test:
  [`posting-benchmark.md`](../development/posting-benchmark.md) holds the command, the machine and
  the numbers.
- A row below cites the class that proves it. A claim without one says so.

## Verification matrix

### Transaction and ledger integrity

| Item | Evidence | Result |
| --- | --- | --- |
| Sub-ledger mutation, journal, projections and outbox commit together; rollback on runtime and database failure | `FinancialTransactionAtomicityFixture` (and its tests), `FinancialTransactionAtomicityIntegrationTests`, `ManualJournalApprovalAtomicityIntegrationTests`, `InjectedCommitFailure`, `RollbackObservationArtifactIntegrationTests`; ADR 0018 | Pass |
| Double entry enforced in the application and in PostgreSQL | `PostingEngineIntegrationTests`; `V46`'s commit-time check in `JournalBalancedAtCommitIntegrationTests`; `V50`'s line-count key in `JournalLineCountConstraintIntegrationTests`; `JournalIntegrityAttackTests` | Pass |
| Posted journals are immutable | `LedgerPrivilegeIntegrationTests`, `ApplicationRolePrivilegesTests` (the application role has `SELECT, INSERT` only on the journal tables), `JournalIntegrityAttackTests`, `AccountingLedgerTableAccessRuleTests` | Pass |
| Reversal and correction preserve history | `JournalReversalIntegrationTests`, `JournalReversalAtMostOnceIntegrationTests`, `JournalReversalControlsIntegrationTests`, `ReversalPolicyIntegrationTests`; ADR 0020 | Pass |
| Concurrent duplicate and retried requests have one effect | `PostingIdempotencyIntegrationTests`, `SerializableIdempotentMutationIntegrationTests`, `PostingRetryBoundaryIntegrationTests`, `PostingRetryEffectsIntegrationTests`, `PostingNumberingConcurrencyIntegrationTests`; `assertDuplicateAppliesOnce` in the atomicity fixture | Pass |
| Source, posting request, journal, lines and reversal lineage is complete | `JournalApiIntegrationTests` (lineage), `ProductPostingContractIntegrationTests`, `JournalSchemaIntegrationTests` | Pass |

### Calendar and controls

| Item | Evidence | Result |
| --- | --- | --- |
| Posting against period close is deterministic; closed and prior-period posting restricted under concurrency | `FiscalPeriodCloseRaceIntegrationTests`, `BusinessDateCloseRaceIntegrationTests`, `FiscalPeriodCloseGuardsIntegrationTests`, `GlAccountPostingDeactivationRaceIntegrationTests`, `BranchPostabilityRaceIntegrationTests`; ADRs 0022, 0025 | Pass |
| Maker-checker blocks self-approval on chart, rule, manual-journal and period operations | `ChartOfAccountsSeparationOfDutiesIntegrationTests`, `FiscalPeriodSeparationOfDutiesIntegrationTests`, `AccountingSeparationOfDutiesPolicyTests`, `FiscalPeriodCloseRequestIntegrationTests`, `ManualJournalIntegrationTests`, `PostingRuleLifecycleIntegrationTests` | Pass |
| Permission, tenant and branch isolation across the accounting APIs | `AccountingPermissionEnforcementCoverageTests`, `AccountingMutationViewCouplingIntegrationTests`, `AccountingCallerContextRuleTests`, `AccountingWebAdapterRuleTests`; each `*ApiIntegrationTests` (a foreign tenant's id is a 404, reads are branch-aware) | Pass |

### GL and sub-ledger preparedness

| Item | Evidence | Result |
| --- | --- | --- |
| A representative sub-ledger reconciles to the GL | `ScratchSubledgerProofContractTests`, `SubledgerProofContract`, `ControlAccountReconciliationIntegrationTests`, the statement-contract suites in `accounting/subledger` | Pass |
| A mismatch is detected and cannot rewrite journal data | `ControlAccountReconciliationResolutionIntegrationTests`, `ControlAccountProofSweepIntegrationTests`, `JournalProofQueriesIntegrationTests` (each with an injected violation) | Pass |
| Product modules reach accounting only through the public port | `AccountingBoundaryRuleTests`, `AccountingExposedSurfaceTests`, `AccountingLedgerTableAccessRuleTests`, `ModulithArchitectureTest` | Pass |

### Performance

| Item | Evidence | Result |
| --- | --- | --- |
| Posting throughput and latency baseline at realistic line counts | [Recorded baseline](../development/posting-benchmark.md#recorded-baseline-54): 2, 10 and 50 lines, 1-8 workers | Recorded; see limits |
| Statement and opening-balance strategy at synthetic volume | `AccountingQueryPlanTests` over `LedgerVolumeFixture`; `CheckpointingStatementContractTests`; `LedgerBalanceSnapshotIntegrationTests` | Pass |
| As-of balance and rollup queries bounded | `DailyBalanceProjectionIntegrationTests`, `LedgerReportingBoundsIntegrationTests`, `AccountingQueryPlanTests` | Pass |
| Trial balance and GL ledger plans acceptable | `AccountingQueryPlanTests` (index-only plans asserted); `LedgerAccountPagingIntegrationTests` | Pass |
| Index and write amplification documented | [Write amplification](#write-amplification) | Documented, measured |
| Partitioning decision evidence-based | [Partitioning](#partitioning) | Deferred, thresholds set |

### Reporting and reproducibility

| Item | Evidence | Result |
| --- | --- | --- |
| Trial balance proves debit = credit | `LedgerReportingIntegrationTests`, `TrialBalanceOwnCurrencyIntegrationTests`, `ReportApiIntegrationTests` | Pass |
| Balance sheet and income statement reconcile to the trial balance | `FinancialStatementIntegrationTests`, `FinancialStatementCoverageIntegrationTests` | Pass |
| A historical posting names the exact rule version | `PostingRuleResolutionIntegrationTests`, `PostingRuleWindowIntegrationTests`, `PostingRuleVersionWindowProofIntegrationTests` (the posting request's rule-version reference is recorded and proven) | Pass |
| Projection rebuild reproduces the balances | `DailyBalanceOperatorIntegrationTests`, `DailyBalanceRebuildTargetIntegrationTests`, `ProjectionOutsidePostingPathIntegrationTests`, `LedgerBalanceSnapshotIntegrationTests` (the oracle) | Pass |
| ERD matches the implemented schema | `docs/database/accounting-erd.md` re-read against `V6`-`V51`; its migration table lacked `V48`, `V49` and `V51` and now has them. The `*SchemaIntegrationTests` pin names it cites | Pass after correction |

### Operational readiness

| Item | Evidence | Result |
| --- | --- | --- |
| Integrity metrics and alerts tested | `PostingTelemetryIntegrationTests`, `OtlpMetricsConformanceIntegrationTests`, `MetricsExposureIntegrationTests`, `AccountingTelemetryRuleTests`; rules A1-A2 and W1-W10 in [`accounting-observability.md`](../operations/accounting-observability.md). **No alert-rules file is committed** (see limits) | Pass, with a limit |
| Migrations forward-only and reproducible on a blank database | Every integration context migrates `V1`-`V51` from empty; `AccountCurrencyMigrationIntegrationTests`, `DailyBalanceAccountCurrencyMigrationIntegrationTests` and `JournalLineCountMigrationIntegrationTests` migrate up from the previous version with data | Pass |
| jOOQ sources match Flyway | Generated from the migrations on every build; the gate compiled and ran against them | Pass |
| Architecture and Modulith verification | `ModulithArchitectureTest`, `HexagonalArchitectureTest`, `ModuleDependencyRuleTests` | Pass |
| No sensitive leakage in audit or logs | `AccountingAuditFreeTextIntegrationTests`, `AccountingAuditFreeTextRuleTests`, `AccountingAuditScanCoverageTests`, `HttpAccessLogFilterTests` | Pass |
| Failure and recovery runbooks | [`journal-integrity-proofs.md`](../operations/journal-integrity-proofs.md), [`accounting-proof-sweep.md`](../operations/accounting-proof-sweep.md), the runbooks in [`accounting-observability.md`](../operations/accounting-observability.md) | Documented |
| Bootstrap `local.admin` and `local.checker` rotated or deactivated | None | **Waived**, below |

## Write amplification

What one posting writes, from the schema and the benchmark's `storage_after`:

| Table | Rows a posting | Live indexes a row lands in | Index entries |
| --- | --- | --- | --- |
| `posting_request` | 1 | 5 | 5 |
| `journal_entry` | 1 | 8 | 8 |
| `journal_line` | N (its lines) | 5 | 5 N |
| `reference_sequence` | 1 update | 0 (a non-key update) | 0 |

So a posting makes about **13 + 5 N index entries**: 23 for two lines, 63 for ten, 263 for
fifty. The index lists:

- `posting_request`: primary key, `guid`, `(organisation_id, id)`, source and source entity. The
  corrects and rule-version partial indexes take no entry on a posting that is neither a
  reversal nor rule-driven.
- `journal_entry`: primary key, `guid`, `(organisation_id, id)`, entry number, posting request, the
  line-agreement key, posting date and business date. The reversal-once index is partial.
- `journal_line`: primary key, `guid`, line number within the entry, and the two reporting indexes
  (`idx_journal_line_account_date`, `idx_journal_line_branch_account_date`). The sub-ledger index
  takes an entry only for a line that names a position.

Measured at one worker: **about 3.9 KB of WAL for a two-line posting, 14.5 KB for ten and 52 KB
for fifty** (36, 108 and 371 WAL records): roughly 2 KB fixed and 1 KB a line. After about 14,500
journals and 289,000 lines the indexes on `journal_line` are 129 MB over a 70 MB heap, 1.8 times
the heap: the two reporting indexes are 83 MB of it. That is the price of the read paths that
`AccountingQueryPlanTests` asserts are index-only, and every index answers a documented query
(see `accounting-erd.md`). The projection (`gl_account_daily_balance`) is **not** written on the
posting path (`ProjectionOutsidePostingPathIntegrationTests`): it is built by the business-date
advance, so the amplification above is the whole of a posting's cost.

## Partitioning

**Deferred, on evidence.** The decision, its blocker (`id` and the single-column `guid` unique
constraint omit the partition column) and its thresholds are in
[`accounting-foundation.md`](accounting-foundation.md#partitioning-posture-and-evidence-threshold):
archive closed years first, partition only against a measured 500 million rows, 500 GB, an
autovacuum that cannot finish in the close window, or a warm Q1 p95 above 500 ms. Nothing measured
here approaches any of them (the benchmark ledger is about 14,500 journals), so the decision stands.

## Benchmark and design review

Re-read against the matrix in [`accounting-foundation.md`](accounting-foundation.md#benchmark-matrix)
(fifteen design questions, each with what BIAN, Fowler, Fineract and OFBiz do and what Finaxis
decided) and the BIAN [deviation register](bian-service-landscape.md#deviation-register)
(`FX-DEV-001` to `FX-DEV-007`). The requirement is that the choices are deliberate, documented and
at least as rigorous on the declared invariants, not that parity is claimed. Where the schema went
its own way, it is on the invariants this gate checks:

- **Immutability and reversal.** Fineract flips a `reversed` flag in place on the original row;
  Fowler's reference treats entries as immutable and corrections as adjustments. Finaxis follows
  Fowler, and enforces it with privileges (`SELECT, INSERT` on the journal tables) and keys, so
  immutability does not depend on application code (ADR 0020, `V42`).
- **A transaction container.** Fineract has none; Fowler's *Accounting Transaction* and BIAN's
  booking log do. Finaxis has `posting_request`, which also carries the idempotency key and the
  source lineage (ADR 0023).
- **Balances.** Fineract stores a running balance on every journal row. Finaxis derives balances
  and keeps one rebuildable projection that is never authoritative (ADR 0027), so a rebuild must
  reproduce it, which the suite checks.
- **Periods and posting rules.** Fineract's closure is a date with no status and three overlapping
  mapping mechanisms. Finaxis has a period lifecycle with a recorded close proof and
  maker-checker (ADRs 0022, 0048) and one versioned, effective-dated rule model.
- **Multi-currency.** Fineract carries one currency and no functional amount; Finaxis keeps both
  and a declared rate (ADR 0050).
- **Where Finaxis is deliberately unlike BIAN**: synchronous posting in the source transaction
  (`FX-DEV-001`, the ledger invariant), one deployable (`FX-DEV-002`), tenant-scoped everything
  (`FX-DEV-004`), shares and member equity (`FX-DEV-006`) and maker-checker (`FX-DEV-007`).

The cost of the synchronous design is the one this gate measured: a posting is a `SERIALIZABLE`
transaction, and conflicts are retried and, past five attempts, refused ([Known limits](#known-limits)).

## Known limits

1. **Concurrent postings conflict across tenants while `reference_sequence` is small.** At
   concurrency 4 and 8, postings into *different* tenants still exhaust their retries: 36-108 per
   thousand at two and ten lines and up to 202 at fifty, p99 about 0.7-1 s. With the allocator on
   its index (the padded variant) the same load did **270 postings/s with no exhaustion**, against
   63/s and 122 per thousand. The cause is the allocator's sequential scan, a relation-wide
   `SIREAD` lock, which [ADR 0052](../adr/0052-journal-line-count-constraint-replaces-append-guard.md)
   left to the optimiser as an owner decision. Nothing is wrong when it happens (the posting is
   refused and rolled back whole, `accounting.posting_retries_exhausted`, 409), but a deployment
   with few tenants is exactly where the table is smallest. It is availability, not correctness,
   and a posting is idempotent, so a retry is safe: that is condition 2. **Decided on #472: the
   position stands** (option 1 of three: no planner override, no migration), and the retry contract
   (five attempts, rolled back whole, key stays free, a product slice retries with back-off) is
   recorded in the #472 amendment to
   [ADR 0052](../adr/0052-journal-line-count-constraint-replaces-append-guard.md), with the trigger
   to reopen it.
2. **Throughput is flat with concurrency in a single tenant by design**: journal numbers are
   gapless, so postings to one tenant serialise on one counter. About 100 postings/s at two lines
   and 35/s at fifty on a 4-vCPU machine is a floor, not a capacity figure.
3. **No alert-rules file is committed.** The alerts are specified and their meters tested; wiring
   them is an operator task (`accounting-observability.md`, "Open items").
4. **The baseline is from a small sandbox and an empty ledger.** It is comparable only with the same
   command on the same machine; #119 (a CI workflow publishing it) is still open.

## Deferred

Foreign-currency revaluation and reference rates (#444, #445, #446, #447),
sub-ledger statements over REST once a provider exists (#439), journal-numbering and
posting-rule-window scheduled proofs (#450), projection freshness per tenant (#451), suspense
balance alerts (#449) and the CI baseline (#119). None blocks a product slice; each is its own
issue.

## Waived: bootstrap identities

The gate asks for evidence that `local.admin` and `local.checker` (seeded by `V3` and `V4`, full
tenant administrators since `V23`) are rotated or deactivated in every real environment: a recorded
query result showing no `ACTIVE` membership for either, or a signed waiver.

**It is not satisfied, and it was set aside by the owner's instruction on 2026-12-14.** There is no
query result and no signed waiver, and this report does not claim either. It was not verified
because this session has no access to a real environment. It is carried as an explicit condition of
the GO (condition 1): **no real environment may be exposed while either identity holds an `ACTIVE`
membership** (`docs/security/production-hardening.md`, "Bootstrap identities"). Closing it needs one
recorded query per environment, or a signed waiver from the owner.

**The control now exists (#477).** The `production` profile refuses to start while either identity
holds an `ACTIVE` membership (`finaxis.security.bootstrap-identity-check`, default `FAIL` in
production). That is the code half of the condition. It does not close condition 1: the Keycloak
accounts are outside what the check can see, and the per-environment evidence (name, date, query
result, and the Keycloak state) does not exist yet. Condition 1 stays open until the owner records it.

## Acceptance criteria of #54

- [x] Every verification item has automated evidence or a documented manual result (matrix above;
      the bootstrap item is the documented exception).
- [x] The canonical ERD matches the actual schema (three missing migration rows added).
- [x] No unresolved P0 or P1 financial-correctness defect is known.
- [x] Every migration applies from an empty database and upgrades from the previous version.
- [x] `./gradlew qualityGate` passes.
- [x] This report records the results, limits, deferrals and the decision.
- [x] Zero Flyway migrations were added.
