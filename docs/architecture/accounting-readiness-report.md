# Accounting production-readiness report

Two gates are recorded here: E1, core accounting completion (#527), first, and below it the
foundation gate (#54), kept as it was written.

## E1: decision (#527, 2026-12-23)

**GO for product work.** Membership and product slices (E2 onward) may build on the accounting core
that E1 completed: role legs and mapping sets, linked inter-branch journals, opening batches,
classifications and chart templates, the fiscal calendar that follows the pack, the year-end close,
surplus appropriation, and the cash flow statement and statement of changes in equity
([ADR 0061](../adr/0061-core-accounting-completion.md), Accepted by the owner on 2026-12-23).

**E0's gate is GO** as of the same day ([regulatory readiness](regulatory-readiness-report.md)),
with its own go-live conditions among those below.

**This is not a go-live approval.** No environment is approved to serve members by this report. The
go-live conditions below are open. No evidence about any running environment was available to the
gate, so it asserts nothing about one.

- [ ] Owner sign-off of epic #516, on the pull request that adds this part.

## E1: go-live conditions

| # | Condition | State |
| --- | --- | --- |
| G1 | **The first platform administrator (#719).** A new database has none. A start-up setting creates it (owner, 2026-12-23; [production hardening](../security/production-hardening.md), "First platform administrators"). A new environment follows [the runbook](../operations/country-deployments.md), section 7, and its evidence is part of G2 | Closed by #719 (code) |
| G2 | **Bootstrap identities (#477's evidence).** For each environment that will be exposed: a recorded query showing no `ACTIVE` membership of `local.admin` or `local.checker` and the state of both Keycloak accounts, or a signed waiver. #477 is closed with its start-up check built; this evidence was not recorded and stays required here | Open |
| G3 | **A pack version with `required_classification_schemes` and a legally verified statutory reserve minimum**, for Tanzania and Kenya (#733). The two first platform administrators publish it. It starts after 2027-01-01 and after each bound tenant's business date ([the runbook](../operations/publish-classification-schemes.md)). Go-live is about 2027-02-16. Until then no scheme is required at account approval and every appropriation is refused | Open |
| G4 | **An `OpeningSubledgerDetail` provider for each control kind a tenant opens with a balance** (ADR 0061 D5, B5). E1 ships none; #557 ships `SHARE_CAPITAL`, #591 `MEMBER_DEPOSITS` and `SAVINGS_DEPOSITS` | Open for the other kinds |
| G5 | **The four chart templates** are approved as provisional only (owner, 2026-12-23): replace them with official charts, or accept them for go-live. A correction does not reach a tenant that has already adopted one (#735) | Open |
| G6 | A product slice retries `409 accounting.posting_retries_exhausted` (condition 2 of #54) | Open until each slice does |
| G7 | Every live tenant is bound to a pack and `finaxis.deployment.binding-check` is `FAIL` ([regulatory readiness](regulatory-readiness-report.md)) | Open |
| G8 | The tenant-segregation report of a run on `main` is filed (E0 condition 5) | Open |
| G9 | The operational facts of [the deployment runbook](../operations/country-deployments.md) still marked "owner to confirm" are recorded (#514 O9; carried to go-live by the owner, 2026-12-23) | Open |
| G10 | The attestation that GN 675 and LN 82 are unamended for the seeded figures and that LN 82 had commenced by 2026-01-01 is checked and attested. Nobody has checked (#511 O5; carried to go-live by the owner, 2026-12-23) | Open |

## E1: verified at

| | |
| --- | --- |
| `main` | `4aa8064a` (#740). Its tree, `a743e6f8`, is identical to the head of pull request #740 (`057679e`), whose CI `Quality Gate`, `Static Analysis` and three test shards passed. The owner accepted tree equality with a green pull-request head as gate evidence: CI does not run on a push to `main` |
| #526 | Merged as `6dd99220` (pull request #741). It adds no migration. Its tree is identical to the head `fd22e352`, whose `Quality Gate`, `Static Analysis` and three test shards passed; shard 1/3 passed on a re-run after its first run exceeded the 30-minute job limit during artifact upload, with every test passing |
| Also on `main` before #741 merged | #712, #714, #720, #722, #724, #726 and #732 (the member module, raw request bodies, document storage). None is accounting, and nothing below was re-verified against them beyond #741's CI run |
| Since E1's work | `main` also took #721, #717, #716, #730 and #740: events are dispatched inside the application and RabbitMQ is removed (ADR 0063), external calls are retried by kind of failure, the job worker is supervised and switched per container, and permission eviction changed. This gate did not review those changes. The #54 part below, which names RabbitMQ, is as written on 2026-12-14 |
| Migrations | `V1`-`V75`; E1 added `V69`-`V75` |
| This change | Documentation and four regulatory test-source files. Only the affected tests, the architecture and rule tests and the segregation suite were run locally, an exception allowed for E1 alone (#739); CI runs the full gate on the pull request |
| Performance | **Not re-measured.** The posting figures below are #54's (`V51`), and E1 changed the posting engine. #119 and ADR 0058 decision 10 stay open (owner, 2026-12-23) |

The evidence is the named test classes and the code, read at the commits above. No scenario was run
by hand against a deployed instance.

## E1: completion criteria of #516

| Criterion | Evidence (test classes) | Result |
| --- | --- | --- |
| A product posts by role through a mapping set, without naming accounts | `AccountMappingPostingIntegrationTests` (with `assertDuplicateAppliesOnce`), `AccountMappingSetsIntegrationTests`, `AccountMappingCompatibilityIntegrationTests`, `AccountMappingSetLifecycleIntegrationTests`, `AccountMappingSetApiIntegrationTests`, `ProductPostingContractIntegrationTests`, `AccountingExposedSurfaceTests` | **Met.** No product exists yet, so `AccountMappingSets.requireCovers` has no production caller |
| A cross-branch transaction posts as linked journals, and `INTER_BRANCH` is proven to net to zero | `InterBranchPosting`, `InterBranchReversal`, `InterBranchProof`, `InterBranchWindowProof`, `InterBranchCases` and `InterBranchSchema` integration tests; the `InterBranchCloseCheck`, `InterBranchGate`, `InterBranchSplit` and `InterBranchLockOrder` tests; [the query](../operations/sql/inter-branch-net-zero.sql) | **Met**, with the limit on old imbalances below |
| A new tenant opens its books from an approved batch | The `OpeningBalancePosting`, `OpeningBalanceApprovalAtomicity`, `OpeningBalanceControlSubledger`, `OpeningBatchLifecycle`, `OpeningBalanceApi` and `OpeningBalanceSchema` integration tests; `OpeningBalancePostingRuleTests`; `ChartTemplateSeedPostingIntegrationTests` | **Met in code; blocked in production** for a tenant with a control-account balance: no `OpeningSubledgerDetail` exists in production code, so it cannot open until the owning product exists (G4) |
| A tenant adopts its pack's chart, and every postable account is classified in every required scheme | `ChartTemplateSeedAdoptionIntegrationTests`, the `ChartTemplateSeed` definition, migration and documentation tests, `ChartTemplateAdoptionIntegrationTests`, `GlAccountClassificationIntegrationTests`, `ClassificationRequirementsTests` | **Met in code; blocked in production** for the requirement: no pack version requires a scheme yet, and publishing one needs two platform people (G3). Statements refuse an unclassified account anyway. `RETURN_LINE` has no lines (E8). The charts are provisional (G5) |
| A Tanzanian tenant cannot create a fiscal year outside January to December | `FiscalYearStatutoryStartIntegrationTests` (over HTTP on the seeded pack), `StatutoryFiscalYearPolicyTests`, `RegulatoryStatutoryFiscalYearTests` | **Met.** A Kenyan or unbound tenant may use any layout, existing years are not re-judged and a short transition year is allowed |
| The final-period close posts closing journals, and the year-end proof passes | `YearEndCloseIntegrationTests`, `JournalIntegrityProofSweepTests`, `ChartTemplateSeedPostingIntegrationTests`; [the query](../operations/sql/fiscal-year-close-zero-pnl.sql) | **Met.** The sweep reads each tenant's newest closed year only |
| An appropriation below the statutory minimum is refused | `SurplusAppropriationIntegrationTests` (one minor unit short is refused, the exact amount passes, judged again at approval) and its guard, atomicity, API and schema tests; `AppropriationPostingRuleTests` | **Met in code; blocked in production:** no pack version holds the percentage, so production refuses every appropriation, lawful ones included, with `regulatory.parameter_missing` (G3) |
| Cash flow and changes in equity reconcile to the balance sheet, with comparatives | `CashFlowStatementIntegrationTests`, `ChangesInEquityIntegrationTests`, `ClassifiedStatementServiceTests`, `CashFlowPolicyTests`, `ChangesInEquityPolicyTests`, `StatementQueryPlanTests`, `ReportApiIntegrationTests`, `ChartTemplateSeedPostingIntegrationTests` | **Met (#526, merged as `6dd99220`).** The layout follows no statutory instrument, and IAS 1 and IAS 7 were not read |
| #477 is closed, and `qualityGate` passes on `main` | `BootstrapIdentityStartupCheckTests` and its integration tests; "Verified at" above | **Met in letter only.** `qualityGate` was not run on `main` itself (tree equality, see "Verified at"). #477 closed when #703 merged, although that pull request says it does not close it: its per-environment evidence was never recorded (G2) |

## E1: epic #516 checklist

**The owner closes #516 once #719 has merged and its boxes are ticked.** The boxes below are ticked where the
work is merged; the rest are ticked as they merge.

Sub-issues:

- [x] #517 E1 ADR and ERD additions: closed, pull request #702
- [x] #477 Bootstrap identities: closed, pull request #703 (per-environment evidence owed, G2)
- [x] #518 Account roles and mapping sets: closed, #705
- [x] #519 Inter-branch posting groups: closed, #708
- [x] #520 Opening-balance batches: closed, #709
- [x] #521 Classification schemes and reporting lines: closed, #713
- [x] #522 Fiscal calendar follows the pack: closed, #711
- [x] #370 Year-end close and retained earnings: closed, #529
- [x] #523 Chart templates and tenant adoption: closed, #718
- [x] #524 Surplus appropriation and statutory reserve: closed, #723
- [x] #525 Seed chart templates and reporting lines: closed, #727
- [x] #526 Cash flow and changes in equity: merged as `6dd99220` (#741)
- [x] #527 E1 readiness gate: merged as `a8259573` (#744)
- [x] #719 Provision the first platform administrators: built (added to the epic; done last)

Completion criteria (evidence and limits in the matrix above):

- [x] Post by role through a mapping set: **met** (no product calls it yet)
- [x] Linked inter-branch journals, `INTER_BRANCH` nets to zero: **met**
- [x] Open the books from an approved batch: **met in code; blocked in production** with
      control-account balances (G4)
- [x] Adopt the pack's chart, every postable account classified in every required scheme: **met in
      code; blocked in production**, no pack version requires a scheme (G3)
- [x] No Tanzanian fiscal year outside January to December: **met**
- [x] Final-period close posts closing journals and the year-end proof passes: **met**
- [x] Appropriation below the statutory minimum refused: **met in code; blocked in production**,
      every appropriation is refused (G3)
- [x] Cash flow and changes in equity reconcile, with comparatives: met (#526)
- [ ] #477 closed and `qualityGate` passes on `main`: **met in letter only** (G2; `main` shown by
      tree equality)

## E1: design records re-read

ADR 0061 and `accounting-erd.md` were read against `V69`-`V75`. No schema difference of substance
was found. `V75` is data: `ChartTemplateSeedMigrationIntegrationTests` holds it to the seed
definition and `ChartTemplateSeedDocumentationTests` holds the ERD's tables to the same
definition. Corrected: the ERD's migration table (it stopped at `V51`), the four
`opening_balance` permission ids (they did not match `V71`), sections that still said designed, not
migrated or Proposed, ADR 0061's status and the epics that own each sub-ledger (B5), the atomicity
document's suite and probe tables, and two statements that the sweep steps were still open.
One code gap was found and not fixed here: `TelemetryVocabulary` does not map
`CLOSING_JOURNAL_NOT_REVERSIBLE` to a refused reversal (#737).

## E1: known limits

1. **Inter-branch proofs.** The sweep proves the requests in its window; the close guard proves the
   whole balance. Two offsetting old imbalances are seen by neither.
2. **Accumulated losses.** A profitable year after accumulated losses cannot be appropriated. The
   refusal stays until there is legal advice (#734).
3. **No prior-period restatement** of retained earnings (ADR 0061 A7). A manual journal posted to it
   before A7 can still be reversed (#736).
4. **An opening batch takes no amount limit** (B4); an appropriation does. An opening rate far from
   the reference rate has no test of its own.
5. **The appropriation pre-deploy query** does not report a rule that reaches retained earnings
   through a mapping set (#738).
6. **Surplus appropriation for years before the fiscal calendar.** The appropriation's gap refusal
   uses a twelve-month rule, so two 52-week year ends 364 days apart are refused.
7. **Reporting lines have no write route.** A change is a migration, and a tenant that changes pack
   is refused the classified statements until it reclassifies.
8. **Legal values are unverified.** The reserve percentages (#733). No issue is filed for the
   rest: the Kenyan financial-year start, later amendments to GN 675 and LN 82, the 2022 revision of
   LN 95, and IAS 1 and IAS 7, which were not read.
9. **The charts** (#735): TCDC codes come from an unofficial copy (101008 is duplicated, and the
   revaluation account takes an inferred 101009); Kenyan codes are placeholders; Swahili labels are
   not reviewed; inferred codes, monetary flags and cash-flow lines are not verified; eight unused
   accounts allow manual journals, with a risk of double counting.
10. The limits of #54 below still hold, among them the cross-tenant posting conflicts.
11. **First platform administrators** (#719): once the first is `ACTIVE`, neither the setting nor
    the API can stop a wrong second subject from being used (owner SQL), no route replaces a departed administrator (#748), and the
    accounts keep a placeholder email
    ([production hardening](../security/production-hardening.md), "First platform administrators").

## E1: open items and follow-ups

#748 replacing a departed platform administrator, #733 pack values, #734 accumulated losses,
#735 provisional charts and Swahili, #736 prior-period restatement, #737 telemetry mapping, #738 pre-deploy query, #739 the
scoped-test exception. Still open from before: #119 (the
posting benchmark in CI) and #528 (export, outside E1). #444-#447 and #449-#451, listed under
"Deferred" below, are closed.

Open with no issue filed: the legal checks of known limit 8 other than the reserve percentages; G8
to G10; and ADR 0056, whose status still reads Proposed although `V52` built it. Of the known
limits, 1, 4, 6, 7 and 10 are recorded here only.

## E1: acceptance criteria of #527

- [x] Every epic completion criterion is ticked with evidence (the matrix above, with each limit).
- [ ] `./gradlew qualityGate` passes on `main`: shown for `a8259573` by tree equality with the
      head of #744; #719 rests on its own CI run.
- [ ] The owner signs off the epic.

## The foundation gate (#54), 2026-12-14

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
sub-ledger statements over REST (#439, since built for share accounts), journal-numbering and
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
