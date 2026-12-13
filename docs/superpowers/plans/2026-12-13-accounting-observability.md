# Accounting Observability, Invariant Monitoring and Alerts (#53) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`)
> syntax for tracking.

**Goal:** Make posting, reversal, reconciliation, projection, period-close and ledger-integrity
health observable through bounded-cardinality metrics, stage traces and structured events, and
document the alert rules and runbooks that read them.

**Architecture:** One accounting-internal class, `AccountingTelemetry`
(`accounting.application.observability`), is the only place in accounting that touches Micrometer.
Its API takes closed enums, never strings or ids, so a high-cardinality tag cannot be written.
Outcome counters and gauges are plain meters; PostingEngine stages use the Micrometer
`ObservationRegistry`, which yields one timer (low-cardinality keys only) and one span from one
call. Operational events are fixed-message structured `ERROR`/`WARN` logs through SLF4J key-values.

**Tech Stack:** Kotlin, Spring Boot 4.2 Actuator + `spring-boot-starter-opentelemetry`, Micrometer
(`MeterRegistry`, `ObservationRegistry`), SLF4J 2 fluent API, JUnit 5, `SimpleMeterRegistry`,
`TestObservationRegistry`, ArchUnit, Testcontainers.

**Spec:** GitHub issue #53 (and the owner-decision comment of 2026-12-09 on it), epic #55;
`docs/architecture/accounting-foundation.md` (the #53 row of the issue table and the
"posting p99 above 20 ms and lock wait above 10%" threshold), ADR 0027 (projection freshness and
build duration are #53 signals), `docs/operations/accounting-proof-sweep.md` (the "What it emits"
alert table), `docs/operations/journal-integrity-proofs.md`.

## Global Constraints

- **ZERO Flyway migrations.** Latest is `V49`; this work adds no table, column or grant.
- Meter names start `finaxis.accounting.` (lifecycle's own: `finaxis.lifecycle.`), lower-case
  dotted, **without a `.total` suffix**. This deliberately departs from `MeteredEmailGateway`'s
  `...attempts.total`: Micrometer's OTLP registry sends names exactly as given (it uses the `dot`
  naming convention), and OpenTelemetry's naming guidance leaves the `_total` suffix to the
  Prometheus translation. The email meters are left as they are.
- **OTLP conformance** (Spring Boot 4.2.0 with Micrometer 1.18.0, read from their sources):
  every accounting meter carries a unit (time meters in seconds; counts and gauges a UCUM
  annotation such as `{posting}`, `{finding}`); counters export as monotonic cumulative sums,
  durations as explicit-bucket histograms, sweep findings as gauges; the resource names
  `service.name` and a per-replica `service.instance.id`; sums stay `cumulative` and histograms
  `explicit-bucket`, both stated in `application.yaml` so the choice is visible.
- **Exemplars** carry only a trace id and a span id (Boot's provider adds no key-values), are
  attached to counters, timers and distribution summaries only (never gauges), and are never a tag,
  so the tag allow-list and the guard are unaffected. They need OTLP metric export, a current
  *sampled* span at the moment of recording, and trace export, or the id points at a trace
  nobody stored.
- Tag keys are limited to: `entry_type`, `outcome`, `reason`, `stage`, `check`, `trigger`,
  `status`, `transition`, `kind` (written by accounting code, each value from a closed Kotlin enum),
  and two FRAMEWORK-ADDED keys: `error` (Micrometer's observation handler; the exception's simple
  class name, `StageFailure`, or `none`, never a message) and `module.identifier` (Spring
  Modulith's observation context; a module name from the closed set of application modules). Every
  key is capped. No organisation, branch, account, journal, member, actor, source-reference or
  amount value is ever a tag. A stage failure reaches its observation as a `StageFailure` stand-in
  (message = the failure's class name, no cause, no stack trace); the real exception is never passed
  to the observation, because the OTel bridge exports an error's message and stack as span data.
- Properties first (CLAUDE.md): histogram and SLO buckets are set under
  `management.metrics.distribution.*` in `application.yaml`, not in builder code.
- Only `com.finaxis.platform.accounting.application.observability` imports `io.micrometer` inside
  accounting; web adapters may not (`HexagonalArchitectureTest` allow-list).
- Logs and span attributes never carry an amount, narrative, account code or the text of an
  exception message (several engine `check(...)` messages embed amounts).
- **Sensitive data and PII, three layers.** (1) By construction: `AccountingTelemetry` accepts only
  closed enums. (2) By a runtime guard: `AccountingObservabilityGuard`, a `MeterFilter` bean, denies
  any `finaxis.accounting.*` or `finaxis.lifecycle.business_date.*` meter that carries a tag key
  outside the allow-list and caps distinct values per key (`MeterFilter.maximumAllowableTags`,
  Micrometer's documented last-resort bound). A bean is justified because no property restricts tag
  keys; its KDoc says so and `docs/development/configuration-properties.md` lists it. (3) By an
  output test: after exercising every scenario with sentinel values (an email in a narrative, an
  account code, an amount, the organisation UUID), the full text of every registered meter is
  searched and must contain none of them and no UUID, e-mail or decimal-amount pattern.
- High-cardinality values (`organisation_id`, `posting_request_id`) are NOT attached to
  observations in this PR. A trace joins a tenant through the log lines' MDC `organisationId` and the
  trace id. If a later change attaches one, it uses `highCardinalityKeyValue` only (never a tag),
  which Micrometer documents as not for recording metrics. Nothing else, and never
  `source_reference`, is added to a span; the only key-values added to a log are those of
  `integrityViolation`.
- **Alert rules are documentation only** (owner decision, 2026-12-13). No Prometheus rules file, no
  Grafana provisioning and no alert configuration is committed here. The observability track
  implements them later as Grafana or Prometheus alerts, depending on the deployment. The meter
  names, tag keys and gauge semantics in the catalogue are therefore the stable contract that track
  reads, and the alert document states them in both the Micrometer form and the Prometheus form.
- Max line length 100; KDoc on every public production class and function; Detekt zero findings.
- One conventional commit per pull request; stack of three PRs, each green on
  `./gradlew qualityGate` on its own base (docker daemon must be running).

## Review Focus

- A serialization retry re-runs the posting: `attempts` counts every run, `committed` counts once.
  Test pins `attempts=2, committed=1` for one `40001` then success.
- An unknown or dynamically built error code must land in `reason=other`, never in a new tag value.
- A refused posting must rethrow the **same** exception instance: `PostingTransactionBoundary`'s
  `@Recover` overloads match on type. Test asserts identity, not just type.
- A disabled sweep (`ProofSweepRun.NONE`) must not refresh the `last_run` gauges, or "the job is
  not running" can never alert.
- The invariant event for a failed header-versus-lines verification contains no amount and not the
  exception message. Test captures the log output and searches for the amounts it posted.
- Two replicas exporting cumulative sums with the same resource overwrite each other's series;
  `service.instance.id` must differ per replica and match across traces, logs and metrics.
- An exemplar must never carry a business value: only the trace id and span id, and none at all for
  a meter recorded with no sampled span current (a gauge, a background job).
- A narrative, account code or amount posted through every entry type (standard, manual, reversal)
  must not appear anywhere in the registered meters' output or in the observations' key-values.
- HTTP server observations may record the request URL. Search routes carry free text (`q`) and
  `actor_subject`; the access log already redacts them (`HttpAccessLogFilter`). Test pins what the
  server observation records for such a request, and fails if the sentinel value appears.

---

## PR A: telemetry core and the posting path

### Task 1: Design record

**Files:**
- Create: `docs/adr/0052-accounting-observability.md`
- Modify: `docs/architecture/accounting-foundation.md` (the #53 row of the issue table)

- [ ] **Step 1:** Write ADR 0052 recording: attempt versus committed semantics; the closed-enum tag
  rule; why outcome counting is at emit points and not in `ApiExceptionHandler` (the handler is
  HTTP-only, would miss in-process product callers, and would tag on a code string it does not
  own); observation-for-stages, counters-for-outcomes; gauges for sweep findings (a counter first
  seen at `n` loses its `0 -> n` step in `increase()`); per-replica, in-memory meters; that
  suspense/clearing thresholds are unsupported because no configuration exists (follow-up issue).
- [ ] **Step 2:** Commit with the PR (docs are part of PR A's single commit).

### Task 2: `AccountingTelemetry` and the closed vocabularies

**Files:**
- Create: `src/main/kotlin/com/finaxis/platform/accounting/application/observability/AccountingTelemetry.kt`
- Create: `.../observability/TelemetryVocabulary.kt` (the enums)
- Test: `src/test/kotlin/com/finaxis/platform/accounting/application/observability/AccountingTelemetryTests.kt`
- Test: `src/test/kotlin/com/finaxis/platform/architecture/AccountingTelemetryRuleTests.kt`

**Interfaces:**
- Produces (enums, `TelemetryVocabulary.kt`):
  `PostingEntryKind {STANDARD, MANUAL, REVERSAL}`;
  `PostingOutcome {POSTED, REPLAYED, REJECTED, ERROR}`;
  `RejectionReason {UNBALANCED, PERIOD_CLOSED, PERIOD_NOT_FOUND, PERIOD_NOT_YET_OPEN,
  PRIOR_PERIOD_DENIED, BUSINESS_DATE_UNAVAILABLE, ACCOUNT_NOT_POSTABLE, RULE_NOT_FOUND,
  RULE_AMBIGUOUS, REQUEST_CONFLICT, REVERSAL_REFUSED, OTHER}` with
  `companion fun of(code: String?): RejectionReason` mapping `PostingErrorCodes` constants and
  returning `OTHER` for anything else;
  `PostingStage {VALIDATE, RESOLVE_RULES, LOCK_ACCOUNTS, SETTLE, NUMBER_ALLOCATION, WRITE_VERIFY}`;
  `IntegrityCheck {JOURNAL_VERIFICATION, TRIAL_BALANCE, BALANCE_SHEET, PERIOD_CLOSE_TRIAL_BALANCE,
  PERSISTED_UNSOUND_JOURNAL, PROJECTION_DRIFT}`.
- Produces (`AccountingTelemetry(registry: MeterRegistry, observations: ObservationRegistry)`):
  - `fun posting(kind: PostingEntryKind, block: () -> PostingReceipt): PostingReceipt`
    (records `finaxis.accounting.posting.attempts{entry_type,outcome}`,
    `finaxis.accounting.posting.rejections{entry_type,reason}` and the timer
    `finaxis.accounting.posting.duration{entry_type,outcome}`; rethrows the same instance)
  - `fun <T> stage(stage: PostingStage, block: () -> T): T`
    (observation `finaxis.accounting.posting.stage`, key `stage`)
  - `fun transaction(outcome: TransactionOutcome)` with
    `TransactionOutcome {ATTEMPT, COMMITTED, REFUSED, RETRIES_EXHAUSTED, ERROR}` ->
    `finaxis.accounting.posting.transactions{outcome}`
  - `fun integrityViolation(check: IntegrityCheck, organisationId: UUID, subjectId: UUID? = null)`
    (counter `finaxis.accounting.integrity.violations{check}` plus the structured `ERROR`)
  - `AccountingTelemetry.disabled()`: a no-op instance for fixtures that build the engine by hand.

- [ ] **Step 1: Write the failing tests** in `AccountingTelemetryTests` (`SimpleMeterRegistry`,
  `TestObservationRegistry`): `posting records posted and the entry type tag`,
  `posting records a rejection reason from the error code`,
  `an unmapped or dynamic error code is reason other`,
  `posting rethrows the identical exception instance`,
  `a replayed receipt records outcome replayed` (`PostingReceipt.replayed = true`),
  `stage records an observation with only the stage key`,
  `integrity violation increments the check counter and logs no message text`.
- [ ] **Step 2:** Write `AccountingTelemetryRuleTests`: (a) a source scan that fails if any file
  under `accounting/` outside `application/observability/` imports `io.micrometer`; (b) a runtime
  test that drives every public method of `AccountingTelemetry` with a `SimpleMeterRegistry` and
  asserts every registered meter's tag keys are in the allow-list above and no tag value matches a
  UUID, a digit-only string or contains `@`.
- [ ] **Step 3:** Run `./gradlew test --tests '*AccountingTelemetry*'`; expect FAIL (types missing).
- [ ] **Step 4:** Implement. Meters are looked up per call (`registry.counter(name, tags)`) as
  `MeteredEmailGateway` does. `RejectionReason.of` is a `when` over `PostingErrorCodes` constants.
  The prior-period reason maps whatever code `AccountingControls.requireBreakGlass` throws: read it
  before writing the `when`. Use `Observation.createNotStarted(...)` with try/finally so the
  observation is stopped on a throw.
- [ ] **Step 5:** Rerun the same tests; expect PASS.

### Task 2b: Sensitive-data guard and exposure audit

**Files:**
- Create: `src/main/kotlin/com/finaxis/platform/accounting/config/AccountingObservabilityGuard.kt`
- Modify: `.../accounting/config/AccountingModuleConfiguration.kt` (register the bean),
  `docs/development/configuration-properties.md` (inventory row)
- Test: `.../config/AccountingObservabilityGuardTests.kt`,
  `src/test/kotlin/com/finaxis/platform/accounting/MetricsExposureIntegrationTests.kt`

**Interfaces:**
- Produces: `class AccountingObservabilityGuard : MeterFilter`. `accept`/`map` leaves other
  meters untouched, denies a guarded meter with a non-allow-listed tag key (one `WARN` per meter
  name, naming the key and never the value), and applies `maximumAllowableTags` per allowed key.

- [ ] **Step 1: Failing tests:** `a guarded meter with an organisation_id tag is denied`,
  `a guarded meter with only allow-listed keys is accepted`,
  `a key with more distinct values than the cap stops registering new meters`,
  `an unrelated meter is never touched`.
- [ ] **Step 2: Failing integration test** (`MetricsExposureIntegrationTests`, Testcontainers): post,
  reverse, reconcile and reject through the real services with sentinel narrative, account code and
  amount; then (a) assert the concatenated meter ids and tags contain no sentinel, UUID, e-mail or
  decimal pattern; (b) record what `GET /actuator/metrics` and a server observation for a
  `q=<sentinel>` request expose, and assert the sentinel is absent.
- [ ] **Step 3:** Run them; expect FAIL. Implement the filter; register it as a bean (Spring Boot
  applies every `MeterFilter` bean to the registry). Rerun; expect PASS.
- [ ] **Step 4 (owner decision, 2026-12-13: remove the pull endpoints):** metrics leave the
  process only by OTLP push, so `metrics` and `prometheus` are removed from
  `management.endpoints.web.exposure.include` in `application.yaml` (with a comment saying why).
  Before the change, any authenticated tenant JWT could read `/actuator/metrics` (only
  `/actuator/health/**` is public) and no Prometheus registry is a dependency, so
  `/actuator/prometheus` served nothing. The integration test asserts an authenticated tenant
  user gets 404 on `/actuator/metrics` and `/actuator/prometheus`. Leave the
  `/actuator/prometheus` rate-limit exclusion alone (harmless, out of scope), and fix any doc
  that tells an operator to scrape or browse either endpoint.

### Task 2c: OTLP conformance and exemplars

**Files:**
- Modify: `src/main/resources/application.yaml`, `AccountingTelemetry.kt` (units)
- Test: `src/test/kotlin/com/finaxis/platform/accounting/OtlpMetricsConformanceIntegrationTests.kt`

- [ ] **Step 1: Failing test.** Boot the context with `management.otlp.metrics.export.enabled=true`
  and `management.tracing.sampling.probability=1.0`, replace the `OtlpMetricsSender` bean (Boot
  registers it `@ConditionalOnMissingBean`) with one that captures the payload, run the Task 3
  scenarios inside a span, call `OtlpMeterRegistry.publish()`, and decode the
  `ExportMetricsServiceRequest`. Assert, for every `finaxis.accounting.*` metric:
  `name_is_lower_dotted_without_total_suffix`, `unit_is_not_empty`,
  `time_metrics_use_unit_s`, `counters_are_monotonic_cumulative_sums`,
  `durations_are_explicit_bucket_histograms`, `attribute_keys_are_in_the_allow_list`; for the
  resource, `service_name_and_service_instance_id_are_present`; and for exemplars,
  `a_posting_inside_a_sampled_span_exports_an_exemplar_with_32_hex_trace_id_and_16_hex_span_id`,
  `exemplars_carry_no_filtered_attributes`, and with
  `management.tracing.exemplars.include=none` `no_exemplar_is_exported`. Confirm the OTLP proto
  classes are on the test classpath before writing the decoder.
- [ ] **Step 2:** Run it; expect FAIL (no unit on counters, no instance id, milliseconds).
- [ ] **Step 3:** Give each meter a unit in `AccountingTelemetry` (a `const val` per unit string).
  In `application.yaml` set, each with a comment saying why:
  `management.opentelemetry.resource-attributes.service.instance.id:
  ${FINAXIS_SERVICE_INSTANCE_ID:${HOSTNAME:local}}` (not `${random.uuid}`, which can resolve to a
  different value for each binding and so differ between signals);
  `management.otlp.metrics.export.aggregation-temporality: cumulative` and `histogram-flavor:
  explicit-bucket-histogram` (Boot's defaults, stated); `management.tracing.exemplars.include:
  sampled-traces` (the default, stated); and, by the owner's decision (2026-12-13),
  `management.otlp.metrics.export.base-time-unit: seconds` (Boot's default is milliseconds;
  seconds is the OpenTelemetry convention and changes the unit of the already-exported
  `http.server.requests` and similar meters, which the observability track must know before
  deploy: say so in the pull-request description and in the runbook).
- [ ] **Step 4:** Rerun; expect PASS.

### Task 3: Wire the engine and the boundary

**Files:**
- Modify: `.../application/ledger/PostingEngine.kt`, `.../application/ledger/PostingTransactionBoundary.kt`
- Modify: `.../accounting/config/AccountingModuleConfiguration.kt` (bean `accountingTelemetry`; pass
  it to `postingEngine`)
- Modify: `src/main/resources/application.yaml`
- Test: `.../application/ledger/PostingEngineTelemetryTests.kt` (new, unit, uses
  `PostingEngineTestFixture`)
- Test: `src/test/kotlin/com/finaxis/platform/accounting/PostingTelemetryIntegrationTests.kt`

**Interfaces:**
- Consumes: Task 2's `AccountingTelemetry`.
- Produces: `PostingEngine(..., telemetry: AccountingTelemetry = AccountingTelemetry.disabled())`
  as the trailing parameter, so the three test construction sites stay valid; the production bean
  passes the real one. `PostingTransactionBoundary(transaction, telemetry)`.

- [ ] **Step 1: Failing unit tests** (`PostingEngineTelemetryTests`):
  `a posted journal records attempt posted`, `a replay records replayed`,
  `an unbalanced package records rejected unbalanced`,
  `a closed period records rejected period_closed`,
  `a missing rule records rejected rule_not_found` and `an ambiguous rule ... rule_ambiguous`,
  `a failed header verification records the integrity counter and rethrows`,
  `each stage of a posted journal records one observation`, and
  `a stage observed through the real meter handler registers with the guard installed`
  (Micrometer's `DefaultMeterObservationHandler` adds `error=none` to every completed observation
  timer, so `error` is an allow-listed framework key; a successful stage must export a series).
- [ ] **Step 2: Failing boundary tests:** `a retried serialization failure counts two attempts and
  one committed`, `an exhausted budget counts retries_exhausted`,
  `a refusal counts refused and the same exception propagates`.
- [ ] **Step 3:** Run them; expect FAIL.
- [ ] **Step 4:** In `PostingEngine.post` wrap the body in `telemetry.posting(kind) { ... }` where
  `kind` derives from `request.entryType`; wrap the existing phases in `telemetry.stage(...)`:
  `VALIDATE` (context through claim), `RESOLVE_RULES` (`legs.legsFor`), `LOCK_ACCOUNTS`,
  `SETTLE`, `NUMBER_ALLOCATION` (`allocateNumber`, the `reference_sequence` lock wait the
  foundation doc's threshold needs), `WRITE_VERIFY`. In `verifyHeaderAgainstLines` call
  `telemetry.integrityViolation(JOURNAL_VERIFICATION, ...)` before the `check` throws; do not pass
  the message. In the boundary: `transaction(ATTEMPT)` at the top of `execute`, `COMMITTED` after
  `transaction.run`, `RETRIES_EXHAUSTED` in `exhausted`, `REFUSED` (an `ApplicationException`) or
  `ERROR` in `propagate`.
- [ ] **Step 5:** Add to `application.yaml`:
  `management.metrics.distribution.percentiles-histogram."finaxis.accounting.posting.duration": true`
  and an `slo` list around the 20 ms threshold in `accounting-foundation.md`.
- [ ] **Step 6:** Rerun; expect PASS.
- [ ] **Step 7: Integration test** (`PostingTelemetryIntegrationTests`, Testcontainers, the real
  `MeterRegistry`): post once, post the same source twice, post into a closed period, post an
  unknown event, and assert the matching counters; assert every `finaxis.accounting.*` meter's
  tags are inside the allow-list.
  Run: `./gradlew test --tests '*PostingTelemetryIntegrationTests'`; expect PASS.

### Task 4: Manual-journal and reversal refusals

**Files:**
- Modify: `.../application/manual/ManualJournalService.kt`, `.../application/ledger/JournalReversalService.kt`
- Test: extend `ManualJournalIntegrationTests` and the reversal integration test.

- [ ] **Step 1: Failing tests:** `an unbalanced manual-journal draft records rejected unbalanced
  with entry_type MANUAL` (the refusal at `ManualJournalPolicy.requireBalanced`, which is thrown
  before the engine is reached); `a self-reversal records rejected reversal_refused`;
  `a reversal records posted with entry_type REVERSAL` and asserts EXACT increments: one posted
  attempt, no rejected attempt and no `reversal_refused` rejection for a successful reversal, and
  one rejected attempt with one `reversal_refused` rejection for a refused one (the double-count
  guard).
- [ ] **Step 2:** Run; expect FAIL.
- [ ] **Step 3:** Record the refusal where the private lines-validation helper in
  `ManualJournalService` (the `requireContiguous`/`requireSettledAmounts` call site) is invoked by
  `create`, `amend` and `submit`; read it first and wrap that one helper rather than three callers.
  Do NOT wrap `JournalReversalService.reverse` in `telemetry.posting(REVERSAL)`: it calls
  `PostingEngine.post` (Task 3) for both a fresh reversal and a replay, so a wrapper would record
  two attempts, two outcomes and two duration samples for one reversal, and an engine refusal
  twice. The
  engine owns attempt, outcome and duration for every entry type, `REVERSAL` included. The service
  records only the refusals it raises BEFORE the engine is reached (`JOURNAL_ALREADY_REVERSED`,
  `JOURNAL_SELF_REVERSAL`, `REVERSAL_NOT_REVERSIBLE`), once each, through
  `telemetry.refused(REVERSAL, REVERSAL_REFUSED)`, which writes one rejected attempt and its
  reason and times nothing, as no posting ran. Constructor gets the same trailing defaulted
  `telemetry` parameter.
- [ ] **Step 4:** Rerun; expect PASS. Run `./gradlew qualityGate`; expect BUILD SUCCESSFUL.
- [ ] **Step 5:** Commit: `feat(accounting): observe the posting path with bounded-cardinality metrics (#53)`.

---

## PR B: integrity, reconciliation, sweep, period and projection

### Task 5: Integrity violations at their throw sites

**Files:**
- Modify: `.../application/reporting/LedgerReportingService.kt` (near the `TRIAL_BALANCE_UNBALANCED`
  throw), `.../application/reporting/FinancialStatementService.kt` (`BALANCE_SHEET_UNBALANCED`),
  `.../application/FiscalPeriodCloseReadinessPolicy.kt` (`PERIOD_TRIAL_BALANCE_UNBALANCED`)
- Test: extend each service's existing unit tests.

- [ ] **Step 1: Failing tests:** `an unbalanced trial balance records integrity check
  trial_balance`, `... balance_sheet`, `a close refused for an unbalanced period records
  period_close_trial_balance`.
- [ ] **Step 2:** Run; expect FAIL.
- [ ] **Step 3:** Call `telemetry.integrityViolation(check, organisationId)` immediately before each
  throw. `FiscalPeriodCloseReadinessPolicy` takes the telemetry as a constructor argument.
- [ ] **Step 4:** Rerun; expect PASS.

### Task 6: Reconciliation, sweep gauges, period transitions, projection builds

**Files:**
- Modify: `.../reconciliation/ControlAccountReconciliationService.kt` (`run`, `runAsSystem`),
  `.../reconciliation/ControlAccountProofSweep.kt` (`run`/`report`),
  `.../application/FiscalPeriodLifecycleService.kt` (`open`, `close`, `approveCloseRequest`,
  `reopen`, `lock`), `.../application/balances/DailyBalanceProjectionService.kt` (`settleDay`, `rebuild`)
- Extend: `AccountingTelemetry` with
  `reconciliationRun(trigger: RunTrigger, status: ReconciliationStatus)`,
  `sweepRun(run: ProofSweepRun)`,
  `periodTransition(transition: FiscalPeriodTransition, outcome: TransitionOutcome, nanos: Long)`,
  `projectionBuild(outcome: BuildOutcome, nanos: Long)`.
- Test: extend `AccountingTelemetryTests`; extend `ControlAccountProofSweepIntegrationTests`.

- [ ] **Step 1: Failing tests:**
  `sweepRun publishes every ProofSweepRun count as a gauge and refreshes last_run`,
  `a disabled sweep does not refresh last_run`, `a break records reconciliation status BREAK with
  trigger scheduled`, `a manual run records trigger manual`,
  `a refused close records transition close outcome refused`, `an unexpected failure records error`,
  `a failed settleDay records projection build failed and rethrows`.
- [ ] **Step 2:** Run; expect FAIL.
- [ ] **Step 3:** Implement. Sweep gauges (names `finaxis.accounting.proof_sweep.findings{kind}` and
  `finaxis.accounting.proof_sweep.last_run_epoch_seconds`) are held in an `AtomicInteger` per
  `kind` (the fields of `ProofSweepRun`) so a gauge is registered once. `periodTransition` is
  recorded in one private wrapper around the five public methods (they already share `apply`).
  Refused = `ApplicationException`; anything else = `error`. `settleDay` records duration with a
  `Timer` (`finaxis.accounting.projection.build.duration`).
- [ ] **Step 4:** Rerun; expect PASS. `./gradlew qualityGate`; expect BUILD SUCCESSFUL.
- [ ] **Step 5:** Commit: `feat(accounting): observe integrity, reconciliation, close and projection (#53)`.

---

## PR C: blocked advance, alerts and runbooks

### Task 7: Blocked business-date advance gauge (owner decision, 2026-12-09)

**Files:**
- Modify: `src/main/kotlin/com/finaxis/platform/lifecycle/application/BusinessDateAutoAdvance.kt`
- Test: extend `BusinessDateAutoAdvanceTests`.

- [ ] **Step 1: Failing test:** `a run that skips on next_period_missing publishes the gauge
  finaxis.lifecycle.business_date.blocked_organisations{outcome=next_period_missing} = 1 and a
  run with none publishes 0`.
  Also: `a non-OFF run publishes advance.last_run_epoch_seconds, an OFF run publishes none` and
  `the gauge is untagged` (the rotation scenario's alert, not a counter, carries the persistence).
- [ ] **Step 2:** Run; expect FAIL.
- [ ] **Step 3:** After each run, set one gauge per `PERIOD_BLOCKS` outcome from `AutoAdvanceRun.skipped`
  (`MeterRegistry` directly; lifecycle has no telemetry class and this is three lines), then set
  `advance.last_run_epoch_seconds` to the run's time. The per-outcome gauge describes the window
  just visited, by design; the alert, not the gauge, bridges rotating windows.
- [ ] **Step 4:** Rerun; expect PASS.

### Task 8: Alerts, runbooks and doc updates

**Files:**
- Create: `docs/operations/accounting-observability.md`
- Modify: `CLAUDE.md` (implementation status, one sentence), `docs/operations/accounting-proof-sweep.md`
  (its "no metrics" sentence), `docs/operations/journal-integrity-proofs.md` ("alerting on them is
  #53's"), `docs/operations/business-date.md`, ADR 0046 note, `docs/architecture/accounting-foundation.md`

- [ ] **Step 1:** Write the catalogue (meter, tags, meaning, attempt-versus-committed note, and each
  meter's name as a Prometheus-compatible backend shows it after OTLP ingestion: metrics leave this
  application by OTLP push only, since no Prometheus registry is a dependency, so the translation
  (dots to underscores, `_total`, unit suffixes) is the backend's and must be re-checked against
  its setting) and the alert table. The rules are tool-neutral specifications for the later
  observability track: each has its condition (an illustrative PromQL expression, not a committed
  rule), a `for` duration, a severity and a runbook section, a column saying which meters can carry
  exemplars (counters and timers, not gauges) and the three conditions for them to resolve to a
  stored trace (metric export on, trace export on, a sampling policy that keeps the traces of
  rare events, which a 10% head sample does not), plus a note that sweep gauges exist
  only on the replica that ran the job (aggregate with `max()`) and reset to zero on restart.
  Severities: **critical (financial integrity):** `integrity.violations` increase
  > 0, `proof_sweep.findings{kind="journal_organisations_unsound"}` > 0,
  `{kind="unsound_journals"}` > 0; **warning:** `breaks` > 0 beyond tolerance, sustained
  `posting.rejections{reason=~"rule_.*"}`, `transactions{outcome="retries_exhausted"}` rate,
  posting p99 above the SLO for 15 minutes, `projection.build` failures, period-close `error`,
  `last_run_epoch_seconds` stale, the sweep's failed-proof gauges (`proof_sweep.findings{kind=
  "failed"}` and `{kind="journal_proofs_failed"}` > 0: a sweep whose every proof throws still
  completes and refreshes its heartbeat), and the blocked advance (warning, no paging, per the
  owner decision). The blocked-advance condition is NOT `min_over_time(...[48h]) > 0`: a window
  that holds no blocked tenant publishes zero, so with more candidates than the per-run cap a
  persistently blocked tenant alternates between positive and zero, and `min_over_time` over a short
  history fires on its first sample. Instead the advance publishes
  `advance.last_run_epoch_seconds`, the alert keeps only the blocked series of the replica whose
  last run is newest (a replica holds its last value), takes `max_over_time` over a rotation span
  set from `ceil(candidates / max-organisations-per-run)` hours, and puts the 48 hours in the
  alert's `for` duration on that current condition. Suspense/clearing: documented as unsupported.
- [ ] **Step 2:** Runbook per alert: what it means, first query, who acts, what never to do (never
  edit a journal; see `journal-integrity-proofs.md`), the structured-event fields to search.
- [ ] **Step 3:** Fix the three stale "no metrics infrastructure is added" / "is #53's" sentences.
- [ ] **Step 4:** `./gradlew qualityGate`; expect BUILD SUCCESSFUL.
- [ ] **Step 5:** Commit: `docs(accounting): alert rules and runbooks for financial observability (#53)`.

## Reference documentation (Spring Boot 4.2.0 and Micrometer)

Context7 holds no 4.2.0 index of Spring Boot, so these are the current reference pages; check each
property name against the 4.2 configuration metadata before relying on it
(`docs/development/configuration-properties.md` explains how).

- Spring Boot, Actuator: metrics, `management.metrics.distribution.*`, common tags
  (`documentation/.../reference/pages/actuator/metrics.adoc`).
- Spring Boot, observability and `@Observed` (`.../actuator/observability.adoc`): annotations need
  `management.observations.annotations.enabled` and AspectJ; annotating an already-instrumented
  method produces duplicate observations.
- Spring Boot, tracing and sampling (`.../actuator/tracing.adoc`): default sampling 10%,
  `management.opentelemetry.tracing.sampler`.
- Spring Boot, endpoints (`.../actuator/endpoints.adoc`): `EndpointRequest` security, sanitising
  of `/env` and `/configprops`.
- Micrometer, high-cardinality tags detector and meter filters
  (`docs/modules/ROOT/pages/concepts/high-cardinality-tags-detector.adoc`).

## Self-Review

- **Coverage:** every issue metric maps to a task: attempts/success/failure/duration (3), replay
  (3), unbalanced (3, 4), closed/prior-period (3), rule resolution (3), reversal (4), control
  mismatch (6), projection drift and build failures (6), period close/reopen (6), trial-balance
  proof (5), suspense (documented unsupported, 8). Logs/traces: stages (3), structured events (2).
- **Known gaps stated:** suspense/clearing thresholds; scheduling the numbering and rule-window
  proofs (operator-run SQL until then); per-tenant projection lag. Each is a follow-up issue
  (owner-accepted deferral, 2026-12-13), not silently dropped: #449 (suspense and clearing
  thresholds), #450 (schedule the numbering and rule-window proofs), #451 (projection freshness).
