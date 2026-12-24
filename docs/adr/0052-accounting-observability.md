# ADR 0052: Accounting Observability Records Attempts, Commits And Stages, Within A Closed Tag Set

## Status

Accepted as the design for #53, under epic #55. The decisions below are implemented by the stack
named in "Delivery". PR A implements decisions 1 to 4 and 6 to 9 (the posting meters, the stage
observations, the integrity event, the OTLP export, the exemplars and the exposure change). PR B
implements decision 5 (the proof-sweep gauges), decision 14 (the reconciliation, period-transition
and projection-build meters) and the integrity-violation sites of decision 9. PR C adds the
blocked-advance gauge and the runbook. Projection freshness and suspense thresholds are follow-ups
(decisions 12 and 13). No alert rule, Prometheus rules file or dashboard is committed (see "Alert
rules are documentation only"). The owner decided the alert-rule question on 2026-12-13.

Date: 2026-12-13

Builds on:

- [ADR 0018](0018-financial-transaction-atomicity-invariant.md), the financial transaction
  atomicity invariant that the posting path's retries sit under;
- [ADR 0025](0025-serializable-posting-and-the-covering-period-lock.md), serializable posting and
  the covering-period lock whose retries and lock waits are measured here;
- [ADR 0027](0027-derived-balance-projection-and-its-build-trigger.md), which names projection
  freshness and build duration as #53 signals;
- [ADR 0046](0046-reconciliation-tolerance-is-policy-and-the-proofs-are-scheduled.md), the
  scheduled proof sweep whose findings are read here;
- [ADR 0047](0047-commit-time-journal-balance-trigger.md), the commit-time balance check whose
  refusal is one of the invariant signals;
- [ADR 0024](0024-journal-line-append-guard-and-trigger-policy.md), the trigger policy that the
  metrics are an observation of and not an enforcement of.

The contract for the three signals the issue names is
`docs/architecture/accounting-foundation.md` (the #53 row, and the posting p99 above 20 ms and lock
wait above 10% threshold) and `docs/operations/accounting-proof-sweep.md` ("What it emits").

## Context

Accounting has no metrics, no stage timing and no structured operational events. The only signal a
person has today is a log line from the proof sweep and the database itself. The module must answer
four questions without reading journal data: how often a posting is attempted and how often it
commits, how long each stage of the posting path takes, whether the scheduled proofs found a
break, and whether the projection is fresh.

Three facts shape the design:

- The posting engine retries a serialization failure (`40001`) under `SERIALIZABLE`. One user
  request therefore runs the posting body more than once, and a count of "postings" would
  overstate what was recorded.
- The platform already exports traces and logs through Spring Boot's OpenTelemetry starter, and
  Micrometer's OTLP registry pushes metrics over the same channel. A pull endpoint would be a
  second, unauthenticated surface on every replica.
- Accounting audit rows must hold no free text (ADR 0007, amended by #366). The same discipline
  applies to telemetry, which outlives the request and is readable by whoever can query the
  observability backend. A metric tag is indexed; a value placed there cannot be redacted later.

## Decision

### 1. Attempts and commits are separate meters, and a retry is a transaction attempt

A posting that the engine re-runs after a serialization failure (`40001`) runs its transaction
body more than once, and only one run can commit. The posting meters are:

- `finaxis.accounting.posting.attempts{entry_type,outcome}` (counter, unit `{posting}`), one
  increment per posting call through the engine, or per refusal made before the engine is reached
  (`refused`: a manual-journal draft's create, amend, submit or approve balance refusal, and a
  reversal's own refusals), with `outcome` POSTED, REPLAYED (a replayed receipt), REJECTED or
  ERROR;
- `finaxis.accounting.posting.rejections{entry_type,reason}` (counter, unit `{posting}`), one
  increment per refused posting, with `reason` from the closed reason enum;
- `finaxis.accounting.posting.duration{entry_type,outcome}` (timer, unit `s`), the whole call;
- `finaxis.accounting.posting.transactions{outcome}` (counter, unit `{transaction}`), recorded at
  the SERIALIZABLE transaction boundary, with `outcome` ATTEMPT, COMMITTED, REFUSED,
  RETRIES_EXHAUSTED or ERROR. ATTEMPT counts every run of the transaction body, including each
  retry after a `40001`; COMMITTED counts once, after the commit.

This is where retries are visible. The test pins `transactions{attempt} = 2` and
`transactions{committed} = 1` for one `40001` followed by success. A refused posting that never
commits increments ATTEMPT and REFUSED and never COMMITTED. An attempt is therefore a measure of
contention and a commit is a measure of work recorded. Neither is derived from the other.

For the runbook: `attempts{outcome=error}` also counts each run the boundary retries after a
`40001`, because the engine's serialization failure is not an `ApplicationException` and is
recorded as `error` on every run it ends. Contention therefore shows in `attempts{error}`, and an
alert on that series fires under normal contention. Alerts read
`transactions{outcome=retries_exhausted}` for contention that gave up, and `rejections` for
refusals, and never `attempts{error}` as an error rate.

### 2. Tags come from closed enums, and the tag keys are a fixed list

The tag keys are exactly: `entry_type`, `outcome`, `reason`, `stage`, `check`, `trigger`, `status`,
`transition`, `kind`, `error` and `module.identifier`. The first nine are written by accounting
code, and every value of them is a constant of a Kotlin enum declared in the observability package.
The last two are framework-added and not written by accounting code: `error` is added by
Micrometer's observation handler to every observation timer (its value is the simple class name of
the observation's error, which for a stage is the `StageFailure` stand-in, or `none`, never a
message), and `module.identifier` is added by Spring Modulith's
observation context to observations made inside a module (its value is a module name from the
closed set of application modules). `error` takes a stand-in's class name, `StageFailure`, or
`none`; the real exception is never passed to the observation (decision 3). Without them the
`stage` timer would be refused. The per-key
cap bounds all eleven. `AccountingTelemetry` accepts those enums and never a `String` or an identifier, so a
caller cannot write a high-cardinality value by mistake.

No organisation, branch, account, journal, member, actor, source reference or amount is ever a tag.
An error code that the enum does not know is recorded as `reason = other`. It is never added as a
new value, and a dynamically built code (one assembled from a message or a class name) lands there
too.

The rule has three layers:

1. By construction, the `AccountingTelemetry` API takes only closed enums.
2. At runtime, `AccountingObservabilityGuard`, a `MeterFilter` bean, denies any
   `finaxis.accounting.*` or `finaxis.lifecycle.business_date.*` meter that carries a tag key
   outside the list above, and caps the distinct values per key with
   `MeterFilter.maximumAllowableTags`. No property can restrict tag keys, so a bean is the only way
   to enforce this; its KDoc says so, and `docs/development/configuration-properties.md` lists it.
   The cap is Micrometer's documented last-resort bound, not the design.
3. By test, every scenario runs with sentinel values (an e-mail in a narrative, an account code,
   an amount and the organisation UUID). The text of every registered meter is then searched, and
   it must contain none of them, and no UUID, e-mail address or decimal amount pattern.

### 3. High-cardinality values are not attached to observations

High-cardinality values are **not attached to observations** in this design. The stage observation
carries only the `stage` key, and the tests pin that. Organisation id and posting request id are
not span attributes: a trace joins a tenant through the MDC `organisationId` on its log lines and
through the trace id. Nothing else is added to a span, and `source_reference` is never added to a
span or a log. A later change that does attach a high-cardinality value uses
`highCardinalityKeyValue` only, never a tag, and records it on the observation alone. Span and log
attributes carry no amount, narrative, account code or exception message, since several engine
`check(...)` messages embed amounts; a log line names the exception class and a closed code. The
only key-values this PR adds to a log are those of `integrityViolation`: the check's closed code,
the organisation id and the optional subject id.

### 4. Stages are observations; outcomes are counters

The posting engine's stages are recorded as the observation `finaxis.accounting.posting.stage`,
whose only low-cardinality key is `stage`. One call yields one timer and one span. A hand-written
timer beside a span would drift from it, so a stage is never timed twice.

Outcomes (a posting committed, refused, retried; a reversal; a reconciliation break) are counters
recorded at the emit point, where the code that decides the outcome already runs. This is a
deliberate choice against `ApiExceptionHandler`:

- the handler exists only for HTTP, so it would miss every in-process product caller of
  `PostingService`;
- it would have to tag on a code string it does not own, which is the dynamic-tag risk of
  decision 2;
- it would count a request, not an outcome, so a retried posting would be counted once per
  response instead of once per attempt.

A refused posting rethrows the **same** exception instance. `PostingTransactionBoundary` decides
what to retry and what to answer from the exception itself, so an instrumented wrapper that wraps or
replaces it would change the outcome. The test asserts identity, not only type.

### 5. Gauges, not counters, for sweep findings

The proof sweep's findings (`controlAccounts`, `matched`, `breaks`, `projectionUnsound`,
`driftRows`, `openingChainBreaks`, and the informational counts) are exported as gauges holding
the latest run's value, with a `last_run` timestamp gauge beside them. A counter first seen at `n`
loses its `0 -> n` step to `increase()`, because the series starts at `n`; a gauge keeps the value
the alert needs.

A disabled sweep (`ProofSweepRun.NONE`) does not refresh the `last_run` gauges. Otherwise "the job
is not running" could never alert, since the gauge would look fresh. The alert is on the age of
`last_run`, so a sweep that stops running goes stale.

A gauge carries no exemplar (decision 7).

### 6. Per-replica, in-memory meters, exported by push

Meters are held in memory by each replica and pushed over OTLP. They are not aggregated across
replicas by the application. Two replicas exporting cumulative sums with the same resource would
overwrite each other's series, so `service.name` is set and a per-replica `service.instance.id` is
set, and it is the same across that replica's metrics, traces and logs. A meter therefore starts
from zero on restart, and a rate or an increase is read over a window, never as an absolute value.

The resource attributes are stated in `application.yaml`, as are the two OTLP choices: sums are
`cumulative` and histograms are `explicit-bucket`. Stating them makes the choice visible to the
person who reads the configuration, whatever the library's default. Histogram and SLO buckets go
under `management.metrics.distribution.*`, not in
builder code (CLAUDE.md, properties first). The posting duration timer
(`finaxis.accounting.posting.duration`) has a percentile histogram and SLO boundaries of 5 ms, 10 ms,
20 ms, 50 ms, 100 ms, 250 ms and 1 s, so the 20 ms threshold of `accounting-foundation.md` is a
bucket boundary rather than an interpolated estimate.

The OTLP base time unit is set to seconds, so every time meter exports in seconds. Every
accounting meter carries a unit: a time meter in `s`, a count or gauge in a UCUM annotation such as
`{posting}` or `{finding}`.

### 7. Exemplars: trace id and span id only, on counters and timers only

An exemplar links a sample of a counter or a timer to the trace that produced it. It carries only a
trace id and a span id, because Spring Boot's provider adds no other key-values, and it is never a
tag, so the tag allow-list and the guard are unaffected.

An exemplar is attached to counters, timers and distribution summaries only, never to a gauge. It
needs three things, and without any one of them the id points at a trace nobody stored: OTLP metric
export, a current **sampled** span at the moment of recording, and trace export. A meter recorded
with no sampled span current (a gauge, a background job, an unsampled request) carries no exemplar.

### 8. The `metrics` and `prometheus` actuator endpoints are removed from web exposure

Metrics leave the process only by OTLP push. The `metrics` and `prometheus` actuator endpoints are
removed from `management.endpoints.web.exposure`, so no scrape endpoint is served on any replica.
This keeps one export channel, adds no unauthenticated route, and keeps the high-cardinality
decision of decision 3 from depending on who scrapes.

### 9. Operational events are fixed-message structured logs

An operational event is a fixed-message `ERROR` or `WARN` log written through the SLF4J 2 fluent
API, with key-values from the closed sets above. The message is a constant. The exception message
is never logged (decision 3). An invariant event for a failed header-versus-lines verification
carries the check's closed code and no amount.

The test captures the log output for a failed verification and searches it for the amounts that
were posted.

### 10. Alert rules are documentation only

No Prometheus rules file, no Grafana provisioning and no alert configuration is committed by this
design (owner decision, 2026-12-13). The observability track implements the alerts later as Grafana
or Prometheus alerts, depending on the deployment.

The meter names, tag keys and gauge semantics in the catalogue are the stable contract that track
reads. The alert document states each rule in both the Micrometer form (the meter name as
registered) and the Prometheus form (the name as translated, with the `_total` suffix Prometheus
adds to counters). A meter name carries no `.total` suffix (see "Meter naming").

### 11. Meter naming

Every meter name starts with `finaxis.accounting.` (the lifecycle's own meters start with
`finaxis.lifecycle.`), is lower-case and dotted, and has no `.total` suffix. This deliberately
departs from `MeteredEmailGateway`'s `...attempts.total`. The Micrometer OTLP registry sends names
exactly as given, using the `dot` naming convention, and OpenTelemetry's naming guidance leaves the
`_total` suffix to the Prometheus translation. The email meters are left as they are.

### 12. Suspense and clearing thresholds are not supported yet

The design does not measure suspense or clearing balances against a threshold. No configuration
exists that names those accounts or their limits, and a threshold with no configuration would be a
number chosen in code. That is follow-up issue #449. Until it lands, no alert reads a suspense or
clearing figure.

### 13. The projection's freshness and the proof rules' schedule are follow-ups

ADR 0027 names projection freshness and build duration as #53 signals. Projection freshness is
follow-up issue #451. Build duration is measured by decision 14; freshness is not.

Schedule numbering and the rule-window proofs are follow-up issue #450. They are not measured here.

### 14. Reconciliation, period-transition and projection-build meters

The meters below are registered by `AccountingTelemetry`, the only writer of accounting meters
(decision 2). Each tag value is a constant of an enum in `TelemetryVocabulary.kt`.

- `finaxis.accounting.reconciliation.runs{trigger,status}` (counter, unit `{run}`): one increment
  per completed run. `trigger` is `manual` (a person with `reconciliation.run`) or `scheduled` (the
  proof sweep). `status` is `matched`, `break` or `resolved`, mirroring `ReconciliationStatus`. A
  refused request ends before a run exists and is not counted.
- `finaxis.accounting.proof_sweep.findings{kind}` (gauge, unit `{finding}`): one gauge per count of
  `ProofSweepRun`, holding the latest sweep's value. The `kind` values are the snake-case names of
  the counts (`breaks`, `drift_rows`, `unsound_journals`, and the rest).
- `finaxis.accounting.proof_sweep.last_run_epoch_seconds` (gauge, unit `s`): the time of the latest
  sweep that ran. A disabled sweep changes neither gauge (decision 5).
- `finaxis.accounting.period.transitions{transition,outcome}` (counter, unit `{transition}`) and
  `finaxis.accounting.period.transition.duration` (timer, unit `s`), with the same tags.
  `transition` is `open`, `close`, `approve_close`, `reopen` or `lock`. `outcome` is `succeeded`
  (the body returned), `refused` (an accounting refusal, `ApplicationException`) or `error`
  (anything else).
- `finaxis.accounting.projection.builds{kind,outcome}` (counter, unit `{build}`) and
  `finaxis.accounting.projection.build.duration` (timer, unit `s`). `kind` is `settle_day` (the
  business-date rollover) or `rebuild` (an operator's repair). `outcome` is `succeeded`, `refused`
  or `failed`. Only `rebuild` can record `refused`: a rollover has no caller to blame, so any
  exception a `settle_day` build throws, a refusal included, is `failed`.

The outcome of a timed call is recorded in its `finally`, and the original exception is rethrown as
the same instance.

For the runbook, two caveats apply to these meters, and they are the reason an alert must not read
them as an error rate.

- **Retries.** The period, reconciliation and projection meters record inside the body of a
  transaction that the idempotency layer may retry after a serialization failure (`40001`). A retry
  therefore counts again. `period.transitions{outcome=error}` also counts each serialization failure
  that a retry then recovers from, so it fires under normal close contention. A commit-time `40001`
  after the body has returned is counted `succeeded`, and when the retry succeeds it is counted
  `succeeded` again, so `succeeded` and `reconciliation.runs` can over-count by one. Alerts read
  `period.transitions{outcome=refused}` and the integrity meters, never `outcome=error` as an error
  rate. `succeeded` means the body reached its end, not that the commit landed.
- **Replicas.** The proof sweep is a recurring JobRunr job, and any one replica runs each tick.
  Each replica therefore exports the gauge values of the last sweep it ran, and a replica that did
  not run the latest sweep exports an ageing `last_run`. An alert must reduce across replicas to
  the series with the greatest `last_run` (or take `max` over a window longer than the sweep's
  rotation), never a per-series `breaks > 0`, which would fire on a replica that swept a break
  long ago and never clear. The sweep's rotating window also publishes only that window's counts,
  so `breaks` can read `0` while a break in an account outside the window stands. An alert on the
  findings is a maximum over the rotation, not an instant value.

### 15. The exchange-rate check counter

`finaxis.accounting.exchange_rate.checks{outcome}` (counter, unit `{check}`) counts each foreign leg
whose declared rate was checked against the approved reference (ADR 0054 decision 7, #444).
`outcome` is `within`, `outside`, `missing` or `not_enforced`, the constants of
`ExchangeRateCheckOutcome`, which mirrors the policy's `RateCheckOutcome` through an exhaustive
`when`. It uses the existing `outcome` key, so the allow-list of decision 2 is unchanged, and it has
no tag for a currency, a rate or an account. The two refusals are also counted by the posting
rejections as `other`, since `RejectionReason` is a closed set this change leaves as it is.

## Delivery

PR A, the telemetry core and the posting path, implements decisions 1 to 4 and 6 to 9. PR B, the
sweep, reconciliation, period-transition, projection-build and integrity-site meters, implements
decisions 5 and 14. PR C adds the blocked-advance gauge and the runbook. The decisions are not
changed by the implementation; a change to one is made by amending this ADR first.

The observability work adds no Flyway migration. The latest migration is `V49`, and it adds no
table, column or grant.

## Consequences

Positive:

- A retried posting is visible as contention, and a committed posting is visible as work, without a
  reader having to reconcile the two.
- The tag set is closed in code, in the runtime filter and in the output test, so a sensitive value
  has three independent places to be stopped.
- A stopped sweep alerts, because its `last_run` gauge goes stale rather than staying fresh.
- The alert rules can change deployment without a change to the meters they read.

Negative:

- Gauges hold only the latest value, so a short break between two scrapes is not seen unless the
  sweep's own log line carries it. The sweep's log line stays the evidence record.
- Exemplars need trace export to be on. In an environment that samples traces away, the link from a
  metric to a trace is absent by design, not broken.
- A metric is per replica and resets on restart, so any alert reads a window, which delays a
  one-off spike by at most that window.
- The `metrics` and `prometheus` removal means a deployment that scrapes today must switch to OTLP
  push. That is a deployment change the observability track owns.

## Not covered

- The throughput cost of the instrumentation under SERIALIZABLE posting. #419 measures the posting
  path; this design adds no measurement of its own overhead.
- Suspense and clearing thresholds (#449).
- Schedule numbering and rule-window proofs (#450).
- Projection freshness (#451).
- The alert rules themselves, which the observability track writes (decision 10).
