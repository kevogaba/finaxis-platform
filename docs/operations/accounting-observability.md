# Accounting observability: meters, alerts and runbooks (#53)

This document is the contract the observability track reads. It catalogues every accounting and
business-date meter, states each alert rule as a specification, and gives each alert its runbook.
It documents and does not deploy: no Prometheus rules file, Grafana provisioning or alert
configuration is committed (owner decision, 2026-12-13; ADR 0052, decision 10). The design is
[ADR 0052](../adr/0052-accounting-observability.md). This file states what an operator needs and
changes none of its decisions.

The expressions below are illustrative. They show the condition, not a committed rule. The
Micrometer name is the one the code registers; the Prometheus name is what an OTLP-to-Prometheus
translation is expected to produce, and the translation belongs to the backend, so re-check it
against that backend's setting before writing a rule.

## Rulings

Read these before any number. Each is checked against ADR 0052 and the code.

- **R1. Names have no `.total`.** Every meter name starts `finaxis.accounting.` (or
  `finaxis.lifecycle.business_date.`) and is lower-case and dotted. A counter gains `_total` only
  in the Prometheus translation (ADR 0052, decision 11).
- **R2. Time is exported in seconds.** `management.otlp.metrics.export.base-time-unit` is `seconds`,
  so timers export with the unit label `seconds` (Micrometer's `TimeUnit` name), not the UCUM `s`.
  The same setting changes the unit of every time meter already exported, such as
  `http.server.requests`; dashboards must read seconds from this release.
- **R3. Exemplars need three things.** A counter or timer sample links to a trace only when (a)
  OTLP metric export is on, (b) trace export is on, and (c) the sample was recorded under a sampled
  span, with a sampling policy that keeps the traces of rare events. The default head sample is 10%
  (`FINAXIS_TRACING_SAMPLING_PROBABILITY=0.10`); it drops most traces of a rare event, so a rare
  event's exemplar may point at no stored trace. An exemplar carries only a trace id and a span id.
  Gauges carry none, and no meter recorded with no sampled span current carries one.
- **R4. Each replica has its own identity.** `service.instance.id` is
  `${FINAXIS_SERVICE_INSTANCE_ID:${HOSTNAME:local}}`. Set `FINAXIS_SERVICE_INSTANCE_ID` for each
  replica wherever `HOSTNAME` is not set by the platform. Otherwise every replica falls back to
  `local`, and two replicas exporting cumulative series under one resource overwrite each other.
- **R5. Attempts are not errors.** `posting.attempts{outcome="error"}` counts every run the
  transaction boundary retries after a serialization failure (`40001`), so it is non-zero under
  normal contention. Alert on `posting.transactions{outcome="retries_exhausted"}` and on
  `posting.rejections`, never on `attempts{error}` as an error rate. A run that fails at commit
  after its body returned is counted `posted` in `attempts`, and its retry counts again, so
  `attempts` can exceed the number of postings. `transactions{committed}` counts each commit once.
- **R6. Period, reconciliation and projection meters can be retried.** They record inside a body the
  idempotency layer may re-run after `40001`. `refused` is the refusal signal. `error` also counts
  each serialization failure a retry recovers from. `succeeded` means the body returned, not that
  the commit landed, so a commit-time retry can count `succeeded` twice.
- **R7. The proof sweep runs on one replica per tick.** It is a recurring JobRunr job, daily by
  `finaxis.accounting.proof-sweep.schedule` (default `0 15 3 * * *`). Its gauges exist only on the
  replica that ran it, reset on restart, and publish only the counts of that run's rotation window.
  Reduce across replicas to the latest run (`max`, or `max_over_time` over a window at least as long
  as the rotation). Use `absent_over_time` to detect a missing last-run series.
- **R8. A disabled sweep publishes nothing.** With `finaxis.accounting.proof-sweep.enabled=false`,
  no findings gauge and no last-run gauge moves or appears. A stopped sweep is therefore detected by
  the absence or the age of `last_run_epoch_seconds`, never by a zero.
- **R9. The blocked business-date advance is a warning.** Owner decision: warning, no paging. The
  two advance gauges (`blocked_organisations` and `advance.last_run_epoch_seconds`) are absent while
  `finaxis.lifecycle.business-date.auto-advance.mode` is `OFF` (the default). `DRY_RUN` publishes
  them. After a restart they are absent until the first non-`OFF` run.
- **R10. Some things are not measured yet.** Suspense and clearing balances are read against
  the tenant's approved threshold (#449, W13). The numbering and posting-rule window proofs are
  scheduled and emitted (#450), and so is projection freshness, as an aggregate with no tenant
  label (#451): the tenant list is the operator SQL
  [`projection-freshness.sql`](sql/projection-freshness.sql).
- **R11. A counter records a detection even when the operation rolls back.** A detection is counted
  in process, outside the database transaction. A refused posting that rolls back still leaves its
  integrity counter increased, so the counter counts detections and not committed ledger state.
- **R12. Metrics leave the process by OTLP push only.** The `metrics` and `prometheus` actuator
  endpoints are not exposed, so no scrape endpoint exists on any replica (ADR 0052, decision 8).
- **R13. Counters start on their first event.** `AccountingTelemetry` registers a counter on its
  first increment, not at zero, and each replica's counts restart on a process start. The first
  event of a series therefore creates it at 1. `increase()` and `rate()` need an earlier sample to
  subtract, so over a window holding only that first sample they can read 0. A rare event, such as
  the first `integrity.violations` after a start, can be missed by an increase rule (A1 is the most
  exposed). ADR 0052, decision 5, chose gauges for the sweep findings for the same reason. We could
  not verify the backend's behaviour. Mitigations to evaluate in the chosen backend, none decided:
  (a) the backend's handling of the start time of OTLP cumulative sums; (b) a presence test on the
  raw counter for rare events (`finaxis_accounting_integrity_violations_total > 0`), which reads the
  value and not its change, and so latches until a restart clears the series; (c) pre-registering
  zero-valued series in code, a design change for the owner. Re-check against the backend.
- **R14. The blocked-advance readings are windowed and per replica.** Each hourly run considers at
  most `max-organisations-per-run` opted-in tenants (default `500`), the next window of them each
  hour (`BoundedRotation`), and publishes that window's count only. A blocked tenant therefore
  reads positive only in the hours its window comes round. A replica also keeps exporting its last
  value until a newer run replaces it. W8 reads the blocked gauges of the replica whose
  `advance.last_run_epoch_seconds` is greatest, and takes the maximum over a span of rotation
  hours. The span must cover every window, which needs
  `ceil(opted-in candidates / max-organisations-per-run)` hours, plus a margin.
  The count is not an identity: a positive reading means some organisation was blocked, and the
  `WARN` line names which one. W9 and W10 apply the same replica selection to the sweep's
  `failed` and `journal_proofs_failed` findings, against the sweep's own last-run gauge.

## Export configuration

Nothing in this document reaches a backend unless the export is on. The defaults are:

| Setting | Default | Effect |
| --- | --- | --- |
| `FINAXIS_OTEL_ENABLED` | `true` | the OpenTelemetry starter |
| `FINAXIS_OTEL_METRICS_ENABLED` | `false` | metric export; off means no meter leaves the process |
| `FINAXIS_OTEL_TRACES_ENABLED` | `false` | trace export; off means exemplars link to nothing |
| `FINAXIS_TRACING_SAMPLING_PROBABILITY` | `0.10` | head sample rate (R3) |
| `FINAXIS_OTEL_METRICS_STEP` | `30s` | export interval |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | `http://localhost:4318` | the shared OTLP endpoint |
| `FINAXIS_SERVICE_INSTANCE_ID` | unset (falls back to `HOSTNAME`) | per-replica identity (R4) |
| `OTEL_SERVICE_NAME` | `finaxis-platform` | `service.name` |

Fixed in `application.yaml` and stated there so the choice is visible: sums are `cumulative`,
histograms are `explicit-bucket`, and time is in `seconds` (R2). Histogram boundaries are set under
`management.metrics.distribution`, not in code: the posting duration timer has a percentile
histogram and SLO boundaries of 5 ms, 10 ms, 20 ms, 50 ms, 100 ms, 250 ms and 1 s, so the 20 ms
threshold of `docs/architecture/accounting-foundation.md` is a bucket boundary.

The `error` tag is added by Micrometer's observation handler, and `module.identifier` by Spring
Modulith's observation context. Neither is written by accounting code.

## Meter catalogue

Every tag value is a constant of a closed enum in `TelemetryVocabulary.kt` (value = constant name in
lower case). "Exemplar" says whether the meter can carry an exemplar (R3): counters and timers yes,
gauges no.

### Posting

**`finaxis.accounting.posting.attempts`** (counter, unit `{posting}`). Exemplar: yes.
- Tags: `entry_type` = `standard`, `manual`, `reversal`, `revaluation`; `outcome` = `posted`,
  `replayed`, `rejected`, `error`.
- Meaning: one increment for each run of a posting through the engine (R5), and one for each
  refusal the caller makes before the engine is reached (recorded with outcome `rejected`).
- Prometheus: `finaxis_accounting_posting_attempts_total`.

**`finaxis.accounting.posting.rejections`** (counter, unit `{posting}`). Exemplar: yes.
- Tags: `entry_type` (as above); `reason` = `unbalanced`, `period_closed`, `period_not_found`,
  `period_not_yet_open`, `prior_period_denied`, `business_date_unavailable`,
  `account_not_postable`, `rule_not_found`, `rule_ambiguous`, `request_conflict`,
  `reversal_refused`, `other`.
- Meaning: one increment for each posting refused with an accounting error. An error code the enum
  does not name is `other`; no code becomes a new tag value.
- Prometheus: `finaxis_accounting_posting_rejections_total`.

**`finaxis.accounting.posting.duration`** (timer, unit `seconds`). Exemplar: yes.
- Tags: `entry_type`, `outcome` (`posted`, `replayed`, `rejected`, `error`).
- Meaning: the time of one engine run, from call to return or refusal. A retried posting is timed
  once per run. It has SLO boundaries (see Export configuration).
- Prometheus: `finaxis_accounting_posting_duration_seconds_bucket`, `_sum` and `_count`.

**`finaxis.accounting.posting.stage`** (observation, exported as a timer, unit `seconds`).
Exemplar: yes.
- Tags: `stage` = `validate`, `resolve_rules`, `lock_accounts`, `settle`, `number_allocation`,
  `write_verify`; plus the framework tags `error` (`StageFailure` or `none`, never a message) and
  `module.identifier`.
- Meaning: the time of one engine stage. One call yields one timer and one span with the `stage` key
  only. `number_allocation` includes the wait on the `reference_sequence` row lock, so it is an
  upper bound on that wait and not a measurement of it (see the lock-wait note under W4).
  The stage observation also exports `finaxis.accounting.posting.stage.active`, an in-progress
  long-task timer, because `management.metrics.observations.include-active-long-task-timer` is
  `true`. Its tags are not catalogued here, and no alert reads it.
- Prometheus: `finaxis_accounting_posting_stage_seconds_*`.

**`finaxis.accounting.posting.transactions`** (counter, unit `{transaction}`). Exemplar: yes.
- Tags: `outcome` = `attempt`, `committed`, `refused`, `retries_exhausted`, `error`.
- Meaning: `attempt` counts every run of the SERIALIZABLE transaction body, including each retry.
  `committed` counts a run once, after its commit. `refused` is an accounting refusal that rolled
  back, `retries_exhausted` a posting that lost a serialization race on every attempt (the caller
  receives `accounting.posting_retries_exhausted`, and nothing was recorded), and `error` any other
  failure. A serialization retry that then succeeds shows as `attempt` twice and `committed` once.
- Prometheus: `finaxis_accounting_posting_transactions_total`.

### Integrity

**`finaxis.accounting.integrity.violations`** (counter, unit `{violation}`). Exemplar: yes.
- Tags: `check` = `journal_verification`, `trial_balance`, `balance_sheet`,
  `period_close_trial_balance`, `cash_flow`, `changes_in_equity`.
- Meaning: one increment for each failed invariant check (R11): `journal_verification` (the
  posting engine's header-versus-lines verification), `trial_balance` and `balance_sheet` (report
  imbalance), `period_close_trial_balance` (a close refused by the trial balance), `cash_flow`
  and `changes_in_equity` (a statement refused because its figures do not tie out). A persisted
  journal or projection defect found by the scheduled sweep is not a violation event: it appears
  only in the `proof_sweep.findings` gauges (alerts A2 and the sweep warnings).
- Prometheus: `finaxis_accounting_integrity_violations_total`.

Each emitted detection also writes one fixed-message `ERROR` log, `accounting integrity violation`,
with the key-values `check`, `organisation_id` and `subject_id`. `subject_id` is the journal id
for `journal_verification`, the fiscal period id for `period_close_trial_balance`, and absent for
`trial_balance`, `balance_sheet`, `cash_flow` and `changes_in_equity`. It holds no amount and no
exception message.

### Reconciliation

**`finaxis.accounting.reconciliation.runs`** (counter, unit `{run}`). Exemplar: yes.
- Tags: `trigger` = `manual` (a person with `reconciliation.run`), `scheduled` (the proof sweep);
  `status` = `matched`, `break`, `resolved`. `resolved` is in the closed set, but no current code
  path emits it: both call sites record a freshly proved run, which is `matched` or `break`. No rule
  should rely on it.
- Meaning: one increment for each completed run. A refused request ends before a run exists and is
  not counted. Under R6 a commit-time retry can count one run twice.
- Prometheus: `finaxis_accounting_reconciliation_runs_total`.

### Proof sweep (gauges, one replica per tick, R7 and R8)

**`finaxis.accounting.proof_sweep.findings`** (gauge, unit `{finding}`). Exemplar: no.
- Tags: `kind` = `control_accounts`, `matched`, `tolerance_matched`, `breaks`,
  `projection_unsound`, `no_provider`, `not_eligible`, `failed`, `drift_rows`,
  `opening_chain_breaks`, `projection_not_built`, `journal_organisations`,
  `journal_organisations_sound`, `journal_organisations_unsound`,
  `journal_organisations_not_eligible`, `journal_proofs_failed`, `unsound_journals`,
  `foreign_accounts`, `foreign_projection_sound`, `foreign_projection_unsound`,
  `foreign_not_eligible`, `foreign_proofs_failed`, `foreign_drift_rows`,
  `foreign_opening_chain_breaks`, `foreign_projection_not_built` (the foreign-currency half, #443),
  `numbering_counter_unsound`, `numbering_gap_organisations`, `numbering_gaps`,
  `posting_rule_window_organisations`, `posting_rule_window_violations` (the numbering and
  posting-rule window proofs, #450; tenants and counts, never a tenant label),
  `realised_fx_organisations`, `realised_fx_violations` (#489), `year_close_years`,
  `year_close_organisations`, `year_close_violations` (#370),
  `inter_branch_organisations`, `inter_branch_violations` (#519: the request proof of
  `sql/inter-branch-net-zero.sql`, by tenant and count, never a tenant label),
  `module_ledger_organisations`, `module_ledger_violations` (#573: what other modules proved of their
  own use of the ledger; for payments, `sql/payments-clearing.sql`),
  `projection_organisations`, `projection_lagging_organisations`, `projection_max_lag_days`,
  `projection_freshness_failed` (the daily-balance projection's freshness, #451),
  `subledger_positions_unsound`, `subledger_position_violations` (control accounts whose
  sub-ledger's stored positions disagree with its movements, and those positions, #557).
  `projection_max_lag_days` is a number of days, not a count of findings, and the one kind that is.
- Meaning: the count of that kind in the latest sweep this replica ran. It is a gauge, not a
  counter, so the value is the count itself. A rotation window publishes only that window's counts.
- Prometheus: `finaxis_accounting_proof_sweep_findings` (no suffix; the annotation is not exported).

**`finaxis.accounting.proof_sweep.last_run_epoch_seconds`** (gauge, unit `s` as set in code). No
tags. Exemplar: no.
- Meaning: the epoch time of the latest sweep this replica ran. Written only by a sweep that ran; a
  disabled sweep leaves it untouched (R8).
- Prometheus: `finaxis_accounting_proof_sweep_last_run_epoch_seconds`. The translator appends the
  unit only when the name does not already carry it; re-check.

### Fiscal periods

**`finaxis.accounting.period.transitions`** (counter, unit `{transition}`). Exemplar: yes.
- Tags: `transition` = `open`, `close`, `approve_close`, `reopen`, `lock`; `outcome` = `succeeded`,
  `refused`, `error`.
- Meaning: `succeeded` when the body returned, `refused` for an accounting refusal, `error` for any
  other failure. Read R6 before using `error`.
- Prometheus: `finaxis_accounting_period_transitions_total`.

**`finaxis.accounting.period.transition.duration`** (timer, unit `seconds`). Exemplar: yes.
- Tags: `transition`, `outcome`. Meaning: the time of the transition body.
- Prometheus: `finaxis_accounting_period_transition_duration_seconds_*`.

### Projection builds

**`finaxis.accounting.projection.builds`** (counter, unit `{build}`). Exemplar: yes.
- Tags: `kind` = `settle_day` (the business-date rollover settling one day), `rebuild` (an
  operator's repair); `outcome` = `succeeded`, `refused`, `failed`.
- Meaning: `refused` appears only for `rebuild` (an operator's request refused before any row was
  touched). A `settle_day` that throws, refusal included, is `failed`.
- Prometheus: `finaxis_accounting_projection_builds_total`.

**`finaxis.accounting.projection.build.duration`** (timer, unit `seconds`). Exemplar: yes.
- Tags: `kind`, `outcome`. Meaning: the time of the build.
- Prometheus: `finaxis_accounting_projection_build_duration_seconds_*`.

### Exchange-rate checks

**`finaxis.accounting.exchange_rate.checks`** (counter, unit `{check}`). Exemplar: yes.
- Tags: `outcome` = `within`, `outside`, `missing`, `not_enforced`. No tag for a currency, a rate or
  an account (ADR 0054, decision 7).
- Meaning: one increment per foreign-currency leg whose declared rate was checked against the
  approved reference (#444). `outside` and `missing` are the two refusals
  (`accounting.exchange_rate_outside_tolerance`, `accounting.exchange_rate_reference_missing`, both
  422); `not_enforced` is a leg of a tenant with no approved default tolerance, so a rise in it
  shows tenants that post foreign currency without the control. A leg is counted by every path that
  reads the same snapshot through the same function: a posting, a dry run, a rule's submission
  preview and a manual journal's submission, so a dry run counts too. A journal with no foreign leg
  and a `REVERSAL` count nothing. A retry after a serialization failure counts again (R6), and a
  posting refused on a leg is rolled back after the count. Read `outside` and `missing` as a rate
  of refusals, never as an error rate.
- Prometheus: `finaxis_accounting_exchange_rate_checks_total`.

### FX revaluation runs

**`finaxis.accounting.fx_revaluation.runs`** (counter, unit `{run}`). Exemplar: no.
- Tags: `outcome` = `adjusted` (the run posted at least one journal), `current` (nothing needed
  adjusting). No tag for a currency, account, rate or amount (ADR 0055).
- Meaning: one increment per period-end revaluation run, as its last act (#445). A refused run
  (missing rate, closed period) is not counted; a retry after a serialization failure counts again.
  A run that is `current` straight after an `adjusted` one is the normal repeat; a run that is
  always `adjusted` on the same period means postings keep landing behind the run.
- Prometheus: `finaxis_accounting_fx_revaluation_runs_total`.

### Business date (lifecycle)

**`finaxis.lifecycle.business_date.blocked_organisations`** (gauge, unit `{organisation}`).
Exemplar: no.
- Tags: `outcome` = `next_period_missing`, `next_period_not_yet_open`, `next_period_closed`.
- Meaning: how many organisations the latest non-`OFF` hourly advance skipped for that outcome. Zero
  for an outcome that was not skipped in that run, so a cleared block reads zero again. The gauge is
  absent in `OFF` mode, and after a restart until the first non-`OFF` run (R9). A `DRY_RUN` run
  publishes it. The gauge is windowed (R14): it is a count for one hourly window of at most
  `max-organisations-per-run` tenants, so it cannot show every blocked tenant in one reading.
- Prometheus: `finaxis_lifecycle_business_date_blocked_organisations`.

**`finaxis.lifecycle.business_date.advance.last_run_epoch_seconds`** (gauge, unit `s`, as set in
code). No tags. Exemplar: no.
- Meaning: the epoch second of the latest non-`OFF` run this replica made, a dry run included. It is
  set before its gauge is registered, so the first export never reads a placeholder zero. It is
  absent in `OFF` mode, and after a restart until the first non-`OFF` run (R9). W8 uses it to
  choose the replica whose readings are current (R14).
- Prometheus: `finaxis_lifecycle_business_date_advance_last_run_epoch_seconds`. The translator
  appends the unit only when the name does not already carry it; re-check, as for the sweep.

## Alert rules

Severities are the owner's. `critical` is financial integrity. `warning` does not page (W8 is a
warning with no paging, per the owner decision). Each rule
names its runbook. A "for" duration is the time the condition must hold before the rule fires; the
values are illustrative, to be set by the observability track.

| ID | Alert | Severity | Condition (Micrometer names) | For |
| --- | --- | --- | --- | --- |
| A1 | Integrity violation | critical | `integrity.violations` increase > 0 | 0m |
| A2 | Unsound journals | critical | `journal_organisations_unsound`, `unsound_journals` > 0 | 0m |
| A3 | Journal numbering broken | critical | `numbering_counter_unsound`, `numbering_gap_organisations`, `numbering_gaps` > 0 | 0m |
| W1 | Reconciliation break | warning | findings `breaks` > 0, beyond tolerance | 0m |
| W2 | Posting rule rejections | warning | `posting.rejections`, reason `rule_*`, sustained | 15m |
| W3 | Posting retries exhausted | warning | `transactions` `retries_exhausted` rate > 0 | 15m |
| W4 | Posting p99 above SLO | warning | `posting.duration` p99 (posted, replayed) > 20 ms | 15m |
| W5 | Projection build failed | warning | `projection.builds`, `failed`, increase > 0 | 0m |
| W6 | Period-close error | warning | `period.transitions`, `error`, increase > 0 | 15m |
| W7 | Proof sweep stale | warning | last-run age > 26h, or no sample in 26h | 0m |
| W8 | Business-date advance blocked | warning | `blocked_organisations` > 0, latest replica | 48h |
| W9 | Sweep proofs failed | warning | `failed` or `foreign_proofs_failed`, latest replica | 26h |
| W10 | Journal proofs failed | warning | sweep `journal_proofs_failed` > 0, latest replica | 26h |
| W11 | Posting outside its rule window | warning | `posting_rule_window_organisations`, `posting_rule_window_violations` > 0 | 0m |
| W12 | Projection behind | warning | `projection_lagging_organisations` > 0, latest replica | 26h |
| W13 | Suspense or clearing over threshold | warning | `suspense_over_threshold` or `clearing_over_threshold` > 0, latest replica | 26h |
| W14 | Realised FX or year close unsound | warning | `realised_fx_organisations` or `year_close_organisations` > 0, latest replica | 26h |

The exemplar column is in the catalogue: A1, W2 to W6 read counters or timers and can carry an
exemplar under R3. A2, A3, W1 and W7 to W14 read gauges and cannot.

Not alerted here: the lock-wait
share of the revisit threshold (see W4 for why).

### A1. Integrity violation (critical)

```
sum by (check) (increase(finaxis_accounting_integrity_violations_total[5m])) > 0
```

R13 applies to this expression: the first violation of a series after a start can be missed.

- **What it means.** An invariant the ledger must hold failed in the running application. The
  posting path refused a journal whose header disagrees with its lines (rolled back, nothing
  committed), or a report or close found an imbalance. A detection is counted even though its
  transaction rolled back (R11).
- **First query.** The `check` label of the firing series. Then search the logs for the message
  `accounting integrity violation` with `check` set to that value.
- **Structured fields to search.** Message `accounting integrity violation`; key-values `check`,
  `organisation_id`, `subject_id` (the journal id for `journal_verification`); the log prefix's
  `traceId` and `spanId`; the MDC `organisationId` on the same line. The trace id joins the line to
  its stored trace when trace export is on (R3). The log holds no amount by design: get the numbers
  from the journal, read-only.
- **Who acts.** The on-call engineer triages. Any repair is an accounting decision for the
  accounting owner.
- **Never.** Edit, insert or delete a journal, journal line or balance row. Disable
  `trg_journal_entry_balanced` or the append guard. Run a repair, or set `session_replication_role`,
  to make a proof pass. Re-post a journal to clear the count. Follow
  [journal-integrity-proofs.md](journal-integrity-proofs.md).

### A2. Unsound journals in the sweep (critical)

```
max_over_time(max(finaxis_accounting_proof_sweep_findings{
  kind=~"journal_organisations_unsound|unsound_journals"})[8d:1h]) > 0
```

The window is the sweep's rotation length plus a day (`8d` is illustrative). The value is held
until a later window is proven clean. The two kinds are named exactly. `projection_unsound` is a
different finding and deliberately has no severity here (see the open items).

- **What it means.** The scheduled header-versus-lines proof found a persisted journal that
  disagrees with its lines. The application cannot commit one (the trigger, the constraints and
  the engine's check all refuse it), so a writer bypassed the application role: the owner, a
  superuser, a restore, or a session with `session_replication_role = replica` or the trigger
  disabled. Treat it as an incident, not as a posting defect.
- **First query.** The sweep's one summary line, which holds counts and no journal ids. Then the
  read-only proof `docs/operations/sql/journal-header-vs-lines.sql`, as
  [journal-integrity-proofs.md](journal-integrity-proofs.md) describes, to name the journals.
- **Structured fields to search.** The sweep's summary line; for each journal the query's own
  output. No amount is in the metric.
- **Who acts.** The incident lead, with the accounting owner for any correction and a database
  administrator to find the writing session.
- **Never.** The same as A1. Do not re-run the sweep until the count clears to make the alert
  go away: a clean run over another window does not prove the journal fine.

### A3. Journal numbering broken (critical)

```
max_over_time(max(finaxis_accounting_proof_sweep_findings{
  kind=~"numbering_counter_unsound|numbering_gap_organisations|numbering_gaps"})[8d:1h]) > 0
```

The window is as A2's. The three kinds are named exactly.

- **What it means.** The scheduled numbering proof (#450) found a tenant whose `JOURNAL` counter
  disagrees with its highest entry number (or has no counter row), or whose newest
  `numbering-window-entries` entry numbers are not consecutive. The posting path allocates a number
  gaplessly under the counter's row lock and the application role cannot delete a journal, so a
  writer bypassed the application role or a restore, a repair or a rollback of only part of a
  database lost one. A counter behind the numbers in use makes the next posting collide; a counter
  ahead, or a gap, breaks the gapless rule. Treat it as an incident, as A2.
- **First query.** The sweep's summary line (`numbering: counter unsound`, `gap tenant(s)`) for the
  counts, and its `WARN` lines, which name the tenant, the counter and the highest number, or the
  first entry numbers after a gap. Then the read-only operator proofs
  [`journal-numbering-counter.sql`](sql/journal-numbering-counter.sql) and
  [`journal-numbering-gaps.sql`](sql/journal-numbering-gaps.sql) for that tenant
  ([journal-integrity-proofs.md](journal-integrity-proofs.md)).
- **Structured fields to search.** The sweep's summary line and the two `WARN` messages above. No
  amount and no tenant label is in the metric: the tenant is in the log line's organisation id.
- **Who acts.** The incident lead with the accounting owner and a database administrator.
- **Never.** Edit the counter or renumber a journal to make the proof pass, or re-run the sweep to
  clear the count. A repair is an accounting decision.

### W1. Reconciliation break (warning)

```
max_over_time(max(finaxis_accounting_proof_sweep_findings{kind="breaks"})[8d:1h]) > 0
```

- **What it means.** A control account's sub-ledger and general ledger disagree by more than the
  reconciliation tolerance. Tolerance is policy: it defaults to `0` and is capped at `1`.
- **First query.** The reconciliation runs and breaks for the account, through the accounting
  reconciliation API (`reconciliation.view`). The gauge counts only the sweep's window, so a break
  outside that day's window is not in it.
- **Structured fields to search.** `reconciliation.runs{trigger="scheduled",status="break"}` for
  the trend; the run's evidence row for the account and the projection checkpoint it used.
- **Who acts.** The reconciliation owner. A break is resolved by a person other than the one who
  ran the reconciliation.
- **Never.** Resolve a break to clear the alert without finding its cause. Never change the
  tolerance to make a break match: that is a policy change, not a fix.

### W2. Posting rule rejections (warning)

R13 applies to this expression: the first rejection of a series after a start can be missed.

```
sum by (entry_type, reason) (rate(finaxis_accounting_posting_rejections_total{
  reason=~"rule_.*"}[15m])) > 0
```

- **What it means.** Postings are refused because no posting rule resolves for their facts
  (`rule_not_found`), or because more than one does (`rule_ambiguous`). Each refusal is correct; a
  sustained rate means a rule is missing or overlaps, usually after a new product event.
- **First query.** The rate by `entry_type` and `reason`, then the caller's refused requests (a 4xx
  with the code `accounting.posting_rule_not_found` or `..._ambiguous`).
- **Structured fields to search.** `reason`, `entry_type`; the caller's own log for the facts it
  sent, without the amounts.
- **Who acts.** The owner of the posting rules (a rule version is approved through maker-checker),
  and the team whose caller posts the facts.
- **Never.** Approve a rule version only to stop the alert, without checking that it balances and
  that it does not tie another rule for the same dates. Never widen a rule's effective window to
  cover a gap.

### W3. Posting retries exhausted (warning)

R13 applies to this expression: the first retry exhaustion of a series after a start can be missed.

```
sum(rate(finaxis_accounting_posting_transactions_total{outcome="retries_exhausted"}[15m])) > 0
```

- **What it means.** Postings lost a serialization race on every attempt. Callers received
  `accounting.posting_retries_exhausted` and nothing was recorded. This is contention, not
  corruption.
- **First query.** The `attempt` to `committed` ratio over the same window. A growing ratio is
  contention; a flat ratio with rising `retries_exhausted` points at a hot account or period.
- **Structured fields to search.** `outcome` on `transactions`; the caller's 409 with that code.
- **Who acts.** The platform engineer, for load. The accounting owner, if one tenant's batch posting
  drives it.
- **Never.** Raise the retry budget or change the isolation level to silence the alert. Either is a
  design change under ADR 0025.

### W4. Posting p99 above SLO (warning)

```
histogram_quantile(0.99, sum by (le) (rate(finaxis_accounting_posting_duration_seconds_bucket{
  outcome=~"posted|replayed"}[15m]))) > 0.020
```

- **What it means.** The 99th percentile of posting runs is above 20 ms, the threshold of
  `docs/architecture/accounting-foundation.md`. That threshold is a conjunction: p99 above 20 ms
  **and** time waiting on the `reference_sequence` row lock above 10% of it. The second half is not
  measured as a wait: the `number_allocation` stage includes the query as well as the wait, so it
  bounds the wait from above and cannot prove it. This alert therefore reads the first half only.
- **First query.** The stage timer's p99 by `stage`. The `number_allocation` stage is the one that
  contains the lock wait. Rejections are excluded, since refusals are fast and would hide the tail.
- **Structured fields to search.** `stage`, `entry_type`; `error` on the stage timer
  (`StageFailure` marks a failed stage).
- **Who acts.** The platform engineer. A design change to the posting path is an ADR 0025 matter.
- **Never.** Remove or move the SLO boundaries to change the reading. Never lower the threshold in
  the rule to make it fire.

### W5. Projection build failed (warning)

R13 applies to this expression: the first failed build of a series after a start can be missed.

```
sum(increase(finaxis_accounting_projection_builds_total{outcome="failed"}[1h])) > 0
```

- **What it means.** A daily-balance build (`settle_day`, the rollover settling one business date,
  or a `rebuild`) failed and rolled back. The projection is behind for that date. It is never
  authoritative: the journal wins, and the projection can be rebuilt from `journal_line` (ADR 0027).
- **First query.** The `kind` and the timer's count for the same window. Then the job's failure
  record; the exception is recorded by class name only, never its message.
- **Structured fields to search.** `kind`, `outcome`; the exception class in the job record.
- **Who acts.** The platform engineer for a failing job. The accounting owner decides any rebuild.
- **Never.** Edit a `gl_account_daily_balance` row by hand. Never treat a missing row as a zero
  balance.

### W6. Period-close error (warning)

R13 applies to this expression: the first error of a series after a start can be missed.

```
sum by (transition) (increase(finaxis_accounting_period_transitions_total{
  outcome="error"}[1h])) > 0
```

- **Ruling (planning).** The severity list names this alert as a warning, kept as written. R6
  says `error` is not an error rate: it also counts each serialization failure a retry recovers
  from, so it can fire under close contention. A firing means "a transition ended in an error;
  find out what", not "the error rate is high". It pages no one; the owner may raise the
  threshold, or drop the alert, once real contention is measured.
- **What it means.** A period transition (`open`, `close`, `approve_close`, `reopen`, `lock`)
  ended with an exception that is not an accounting refusal.
- **First query.** The same counter with `outcome="refused"` for comparison (refusals are the
  signal R6 names), and `period.transition.duration` p99 for lock contention.
- **Structured fields to search.** `transition`, `outcome`. The meter carries no amount and no
  identifier, so the record of the transition itself (its transition log row) is the evidence.
- **Who acts.** The accounting on-call, with the period's owner.
- **Never.** Lock or reopen a period to test a fix. Never set a period's status by SQL.

### W7. Proof sweep stale or absent (warning)

```
time() - max(finaxis_accounting_proof_sweep_last_run_epoch_seconds) > 26 * 3600
```

and, for a sweep that has never run or has stopped reporting:

```
absent_over_time(finaxis_accounting_proof_sweep_last_run_epoch_seconds[26h])
```

- **What it means.** No replica has run the sweep for 26 hours. It runs daily. The likely causes are
  a failing job, a stalled JobRunr scheduler, or the sweep disabled.
- **First query.** The age expression above. Then the JobRunr record of the recurring job
  `accounting-proof-sweep`, and `FINAXIS_ACCOUNTING_PROOF_SWEEP_ENABLED`.
- **Structured fields to search.** The sweep's summary line, and the job's error record.
- **Who acts.** The platform engineer.
- **Never.** Read a zero or a fresh value as healthy when the sweep is disabled: R8 says a
  disabled sweep publishes nothing. If the sweep is switched off on purpose, silence this alert
  deliberately. Never reset or write the last-run gauge by hand.
- **Note.** After a deploy the series is absent until the next run. `absent_over_time` over 26
  hours does not fire for a normal deploy.

### W8. Business-date advance blocked (warning, no paging)

```
max_over_time(
  (finaxis_lifecycle_business_date_blocked_organisations
    and on (instance) topk(1, finaxis_lifecycle_business_date_advance_last_run_epoch_seconds))
  [6h:1h]) > 0
```

Illustrative: the span is `6h`, which covers up to six windows, that is 3000 candidates at the
default cap of 500 (R14). It must be set from
`ceil(opted-in candidates / max-organisations-per-run)` hours plus margin. The `and on (instance)`
term keeps only the blocked series of the replica whose last run is newest. The `for: 48h` on the
alert applies to this current condition, so the table's For column is `48h`. The condition clears
within the span after the last positive reading, not at once.

- **What it means.** For 48 hours at least one organisation has been unable to advance its business
  date, because no open fiscal period covers the next date (`next_period_missing`,
  `next_period_not_yet_open` or `next_period_closed`). Postings for that date will refuse. It is a
  warning, not a page (owner decision).
- **First query.** The gauge by `outcome`; then the `WARN` line for each organisation, which names
  the organisation, the date left and the outcome ([business-date.md](business-date.md)).
- **Structured fields to search.** The `WARN` line's organisation id and outcome.
- **Who acts.** The tenant's accounting administrator opens or creates the fiscal period (the fiscal
  calendar, #52). The platform engineer acts only if the job itself misbehaves.
- **Never.** Switch the advance off to clear the gauge: that hides the block, and the gauge then
  goes absent (R9). Never move a business date by SQL.
- **Note.** A replica keeps its last value until a newer run replaces it, so a stale replica can
  hold a block that is resolved. The `topk` selection above ignores every replica but the one with
  the newest run. The label that names a replica is backend-dependent (`instance` is the mapping we
  expect from an OTLP-to-Prometheus exporter for `service.instance.id`); re-check it in the backend.

### W9. Sweep proofs failed (warning)

```
(sum by (instance) (
    finaxis_accounting_proof_sweep_findings{kind=~"failed|foreign_proofs_failed"})
  and on (instance) topk(1, finaxis_accounting_proof_sweep_last_run_epoch_seconds)) > 0
```

`for: 26h`: the condition must hold through two consecutive daily sweeps, so one transient failure,
which the next sweep retries, does not fire.

- **What it means.** The sweep ran, but one or more of its account proofs threw and recorded no
  result: a control account's reconciliation (`failed`) or a foreign-currency account's projection
  proof (`foreign_proofs_failed`, #443). A sweep that completes and refreshes its last-run gauge can
  still fail every proof, so W7 does not see it.
- **First query.** The `failed` and `foreign_proofs_failed` counts from the latest sweep, to tell
  which proof failed, and the sweep's summary line for the same day. Then the job's failure
  records, which carry class names only.
- **Structured fields to search.** The sweep's summary line (`failed`, `foreignProofsFailed`); the
  job record's exception class. The counts hold no account id.
- **Who acts.** The platform engineer, for the failing proof. The accounting owner, if a
  reconciliation cannot be proven for a control account, or a foreign account's own-currency
  balances cannot be proven against the journal.
- **Never.** Read a failed proof as a clean reconciliation or a sound projection. Never mark the
  account as matched, or rebuild the projection, only to clear the count.

### W10. Journal proofs failed (warning)

```
(finaxis_accounting_proof_sweep_findings{kind="journal_proofs_failed"}
  and on (instance) topk(1, finaxis_accounting_proof_sweep_last_run_epoch_seconds)) > 0
```

`for: 26h`, as W9.

- **What it means.** The journal proof threw for one or more tenants, so their recent journals
  were not checked against their lines. A clean `unsound_journals` count from the same sweep does
  not cover them.
- **First query.** The `journal_proofs_failed` count from the latest sweep, then the read-only
  header-versus-lines query ([journal-integrity-proofs.md](journal-integrity-proofs.md)) for the
  tenants concerned, run by hand.
- **Structured fields to search.** The sweep's summary line; the job record's exception class.
- **Who acts.** The platform engineer. A journal the query cannot be run against is an incident for
  A2's runbook, not a passed proof.
- **Never.** Report the tenant as sound because its proof did not run. Never edit a journal to make
  the proof run.

### W11. Posting outside its rule window (warning)

```
max_over_time(max(finaxis_accounting_proof_sweep_findings{
  kind=~"posting_rule_window_organisations|posting_rule_window_violations"})[8d:1h]) > 0
```

- **What it means.** The scheduled posting-rule window proof (#450, #365) found a posting made in
  the last `window-days` whose posting date lies outside the effective window of the rule version
  it cites, or which cites a version that is not approved. The posting is correct; the **rule
  configuration** moved after it, through an update outside `PostingRuleService` or an old release.
  Dry runs and re-posts for those dates now answer with a different version.
- **First query.** The sweep's `WARN` line, which names the tenant, the window and the first journal
  entry numbers, then [`posting-rule-version-window.sql`](sql/posting-rule-version-window.sql) for
  that tenant and a period around those dates.
- **Structured fields to search.** The sweep's summary line (`posting-rule window`) and its `WARN`.
- **Who acts.** The accounting owner, with the rule's maker and checker.
- **Never.** Edit the version or the posting. Retire or supersede forward.

### W12. Daily-balance projection behind (warning)

```
(max(max by (instance) (
    finaxis_accounting_proof_sweep_findings{kind="projection_lagging_organisations"})
  and on (instance) topk(1, finaxis_accounting_proof_sweep_last_run_epoch_seconds)) > 0)
  and on () (time() - max(finaxis_accounting_proof_sweep_last_run_epoch_seconds) < 26 * 3600)
```

The first line reads only the replica whose sweep ran last, as W9 does: with several replicas, a
replica that last swept while the projection was behind keeps exporting that positive gauge, and
a plain `max` over all replicas would hold the alert open after a later replica's clean sweep.
The outer `max` drops the `instance` label, so the alert keeps one identity and `for: 26h` does not
reset when the latest sweep moves to another replica.

`for: 26h`, as W9: the condition must hold through two consecutive daily sweeps, so a build that
is only slow, which the next sweep sees finished, does not fire. The second line keeps a stale
sweep from holding the alert open (W7 reports the stale sweep).

- **What it means.** One or more tenants have a journal recorded on a business date the tenant has
  already left, after the projection watermark, so the daily-balance build for that day did not run
  or did not finish. As-of balances stay correct (the reader adds the unprojected journals to its
  delta), but they get slower, the trial balance and statements read more of the journal, and the
  scheduled projection proofs are comparing a projection that is missing a day. The gauge
  `projection_max_lag_days` says how many days behind the worst tenant is, and
  `projection_organisations` how many tenants were measured (zero while tenants exist means the
  step is not running).
- **First query.** The tenants: run
  [`sql/projection-freshness.sql`](sql/projection-freshness.sql) read-only with `lag_days` set to
  the configured `projection-lag-days`. It names each tenant, its watermark, its earliest
  unprojected business date and the lag. Then the JobRunr dashboard for failed
  `BuildDailyBalanceJobRequest` jobs of those tenants, and `projection.builds{outcome="failed"}`
  (W5) for the trend.
- **Structured fields to search.** The sweep's summary line (`projection freshness`), and the build
  job's failure record.
- **Who acts.** The platform engineer retries or fixes the failed build job; the tenant's own
  accounting owner is not involved. If the job cannot be fixed, the operator rebuild
  (`reconciliation.run`) repairs a series.
- **Never.** Edit `gl_account_daily_balance` or its watermark rows to make the lag disappear, or
  advance a tenant's business date to hide it. The journal wins when they disagree.

### W14. Realised FX or year close unsound (warning)

```
max_over_time((
  (max(sum by (instance) (
      finaxis_accounting_proof_sweep_findings{
        kind=~"realised_fx_organisations|year_close_organisations"})
    and on (instance) topk(1, finaxis_accounting_proof_sweep_last_run_epoch_seconds)) > 0)
  and on () (time() - max(finaxis_accounting_proof_sweep_last_run_epoch_seconds) < 26 * 3600)
)[3d:1h])
```

`for: 26h`, with the second line, the latest-replica read and the three-day range of W13, for the
same reasons: the gauge is one rotating window of tenants.

- **What it means.** Either a journal posted in the last `window-days` holds a realised
  foreign-exchange line that is not what its restated lines declare (#489, ADR 0058), or a tenant's
  newest closed fiscal year still holds an income or expense balance at its last day (#370, ADR
  0059). Neither can come from the posting path: the engine derives the realised line, and the
  year's close clears every balance. A writer bypassed them, or a closed period was reopened,
  posted into and put back without a re-close.
- **First query.** The sweep's `WARN` lines name the tenant, the window or the year and the first
  entry numbers; then [`journal-realised-fx.sql`](sql/journal-realised-fx.sql) or
  [`fiscal-year-close-zero-pnl.sql`](sql/fiscal-year-close-zero-pnl.sql) for that tenant.
- **Structured fields to search.** The sweep's summary line (`realised FX`, `year close`).
- **Who acts.** The accounting owner and a platform engineer. A stale year close is repaired by
  reopening and re-closing the final period (two actors, break-glass), never by editing a journal.
- **Never.** Edit a journal or an evidence row to make the proof pass.

### W13. Suspense or clearing over threshold (warning)

```
max_over_time((
  (max(sum by (instance) (
      finaxis_accounting_proof_sweep_findings{
        kind=~"suspense_over_threshold|clearing_over_threshold"})
    and on (instance) topk(1, finaxis_accounting_proof_sweep_last_run_epoch_seconds)) > 0)
  and on () (time() - max(finaxis_accounting_proof_sweep_last_run_epoch_seconds) < 26 * 3600)
)[3d:1h])
```

`for: 26h`, as W9 and W12. The second line keeps a stale sweep from holding the alert open (W7
reports it). Only the replica that swept last is read, as W12, and the inner `max` drops
`instance` so `for` keeps one identity across sweep handoffs.

**The gauge is the count of one rotating window** (`max-watched-accounts-per-run`, the next window
each UTC day), so with more watched accounts than the limit a breach confined to one window reads
positive on one day and zero on the next. A bare `for` would reset on every zero and never fire.
The outer `max_over_time(... [3d:1h])` keeps the alert positive across a rotation of up to three
windows (at most 3,000 watched accounts at the default limit). **Limits:** the alert keeps firing
for up to three days after the last positive sweep, which is the price of not storing breach state;
with more than three windows (watched accounts over three times the limit) raise the range to the
number of windows plus one day, or raise `max-watched-accounts-per-run`. Reading the findings at
the first positive sweep is still the fastest signal; the alert is the backstop.

- **What it means.** One or more GL accounts a tenant tagged `SUSPENSE` or `CLEARING`
  (`gl_account.balance_watch`, #449) hold a tenant-wide functional balance, as of the tenant's
  business date, whose absolute value is strictly above the threshold the tenant approved for that
  kind (`balance_watch_threshold`). A tenant with no approved threshold for a kind is not measured
  for it. The gauge counts accounts, never names a tenant, an account or an amount (R1).
  `balance_watch_accounts` says how many watched accounts the run read (zero while tagged accounts
  exist means the step is not running) and `balance_watch_failed` how many reads threw.
- **First query.** The accounts: `GET /api/v1/accounting/gl-accounts?...` shows `balance_watch`,
  and the account balance route (`/gl-accounts/{id}/balance`) the figure. A tenant's approved
  thresholds are `GET /api/v1/accounting/balance-watch-thresholds`.
- **Structured fields to search.** The sweep's summary line (`balance watch`).
- **Who acts.** The tenant's accounting owner clears the items that built up (a posting, never an
  edit); a threshold that is wrong is replaced through a new proposal and approval.
- **Never.** Raise the threshold only to silence the alert without the accounting owner's
  agreement, or edit the journal.

## Open items

- **Per-finding severities.** `projection_unsound`, `drift_rows`, `opening_chain_breaks` and
  `projection_not_built` are read in [accounting-proof-sweep.md](accounting-proof-sweep.md) but
  carry no severity here. `projection_unsound` is deliberately left without one. The owner decides.
  `failed` and `foreign_proofs_failed` are W9, `journal_proofs_failed` is W10. The other foreign
  findings (`foreign_projection_unsound`, `foreign_drift_rows`, `foreign_opening_chain_breaks`,
  `foreign_projection_not_built`) follow their functional counterparts: no severity yet.
- **Follow-ups:** none open for the sweep gauges.
