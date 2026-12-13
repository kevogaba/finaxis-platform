# ADR 0046: The Reconciliation Tolerance Is Policy, And The Proofs Are Scheduled

## Status

Accepted, **implemented** in the release containing this change (issue #362: RUL-02, SEC-01, RUL-10,
RUL-11, RUL-12, BAL-06), amended by #392 (at the end). The per-tenant tolerance is **deferred**
and named as such below.

Date: 2026-11-29

Builds on [ADR 0027](0027-derived-balance-projection-and-its-build-trigger.md) (the projection the
proofs check), [ADR 0038](0038-cob-readiness-and-approval-counts.md) (readiness), and
[ADR 0041](0041-scheduled-business-date-advance.md) (a system-run entry point whose callers an
architecture rule fixes). It amends the first two and supersedes nothing.

## Context

`ControlAccountReconciliationService.run` recorded `MATCHED` when `abs(gl - subledger) <=
command.tolerance`, and the tolerance was a field of the command, validated only as non-negative.
`reconciliation.run` is `MEDIUM` and in the default maker role. A maker could therefore pass
`tolerance = 50`, turn a 50.00 break into `MATCHED` evidence, make it the account's latest run and
clear the close-of-business warning, alone. The accounting authorization model says accepting a
break is `reconciliation.resolve`'s job at `CRITICAL` by a different person; the tolerance was a
second, unguarded way to do the same thing.

Nothing scheduled the proofs either: no caller of the reconciliation, the drift proof, the
opening-chain proof or the rebuild existed in production code, so INV-14's detective control and
`INV-13`'s "continuously provable" held only for a person who remembered to ask. The sub-ledger
proof port had no conformance suite, an undefined meaning for a null branch, and a snapshot
obligation no test exercised; and the evidence row did not say which part of the derived projection
its ledger side had leaned on.

## Decision

1. **The tolerance is policy, never input.** `RunReconciliationCommand` carries none, so there is
   nothing to supply and nothing to validate. A run applies
   `finaxis.accounting.reconciliation-tolerance`, default `0` (exact equality), capped at 1 in code
   by `AccountingProperties.MAXIMUM_RECONCILIATION_TOLERANCE`: the service refuses to start with
   more, so a mistyped value cannot launder a real break. It changes through reviewed deployment
   configuration only.
2. **Evidence is self-describing.** The run's `tolerance` column holds the bound it was judged
   against; `subledger_detail_jsonb` names `toleranceSource` (`EXACT` or `CONFIGURED`),
   `glCheckpointDate` and `glProjectionWatermark`. Accounting's keys are written after the
   provider's, and a provider's entry under one is dropped. No migration: the columns that matter
   exist, and `snapshotId` already set the precedent for provenance in the detail.
3. **A tolerance that decided a verdict is audited and counted.** A run `MATCHED` with a non-zero
   difference writes `reconciliation.tolerance_match` (`HIGH`; ids, a date and an enumeration, no
   amount, as ADR 0007's accounting rule requires) and close-of-business readiness gains the
   advisory `reconciliation_tolerance_matches` check. Readiness also counts a break per account
   **and scope**, so a run of another scope (an empty branch) cannot clear it: it amends ADR 0038
   decision 3 (see Rulings).
4. **The proofs are scheduled.** The recurring job `accounting-proof-sweep` proves a bounded window
   of control accounts a day, each in its own `REPEATABLE READ` transaction, taking no locks: the
   drift proof and the opening-chain proof over a bounded window, then the reconciliation **only if
   both are clean**, recorded as the system. It returns counts for #53 and adds no metrics
   infrastructure. *Note, 2026-12-13 (#53): the counts are now gauges; see ADR 0052 and
   `docs/operations/accounting-observability.md`.* Lifecycle hosts the trigger and accounting does
   the work, as for ADR 0027, and
   the two permission-free entry points are callable only by the sweep's per-account class, which
   `ScheduledProofRuleTests` enforces. An operator's own proof range is capped at 366 days.
5. **The proof port has a conformance suite.** `SubledgerProofContract` defines sign, null branch
   (every branch, not head office), empty scopes, as-of, currency, detail and snapshot adoption, and
   a meta-test shows it fails a provider that breaks each of the three named defects.

## Rulings

- **The per-tenant, approved, versioned tolerance is deferred.** The issue's end state is a
  maker-checker tenant setting. Tenant settings are single-step today (`settings.update` writes the
  row), so that setting needs an approval flow of its own, which is a feature and not part of
  closing a P1. The cost of deferring is that one deployment-wide value serves every tenant; the
  cost of the alternative, a tolerance a single holder can set, is the defect this ADR closes. Until
  it is built no tenant holder can set a tolerance at all.
- **A configured tolerance is not an override.** Making the cap configurable per request (a
  caller-supplied value within the cap, perhaps behind `reconciliation.resolve`) would keep the
  per-run override the review called wrong, and still let a maker clear breaks up to the cap alone.
- **The sweep skips the reconciliation when the projection is unsound** rather than recording it
  with a flag. If it recorded one, a wrong `MATCHED` would be the account's latest evidence and
  clear readiness. The cost is no new evidence for an account until the projection is repaired; the
  sweep's `projectionUnsound` count and a `WARN` are the signal.
- **A tenant whose projection was never built passes the projection proofs.** With no watermark
  there is no frontier to clamp the drift proof to, so it would call the whole window missing. The
  reconciliation reads such a tenant from the journal.
- **Readiness is keyed by account and scope** (amends ADR 0038 decision 3). Taking the newest run of
  the account whatever its scope let a maker with only `reconciliation.run` clear a tenant-wide
  `BREAK` from close-of-business by proving a branch the break is not in, for the same date: both
  sides are zero, the run is `MATCHED` and newest. Two sound fixes were open: only tenant-wide runs
  supersede, or the latest per `(account, branch)` and a break counts in any scope. The second was
  chosen. It is the safer reading (a branch-scoped break is a real break and the first option would
  stop counting it at all), it keeps "control accounts" as the unit (an account counts once), and it
  is one `DISTINCT ON` in the same statement. The cost: a branch-scoped break stays counted until it
  is resolved or that branch is proved again and matches, and the query sorts the tenant's runs
  instead of probing an index per account (an index on the scope would restore the probe).
- **Not done here:** requiring a later `MATCHED` run before `resolve` (#54).

## Consequences

- A `reconciliation.run` holder can no longer record anything but the exact verdict, unless the
  deployment configured a tolerance, in which case every use of it is visible.
- Every control account is proved on a schedule, and a drifting projection is found by the platform
  rather than by an auditor.
- The scheduled rows are attributed to the system actor, so any `reconciliation.resolve` holder may
  resolve a break the sweep records.
- A tenant's first business day is proved from the journal alone; the projection starts at the first
  advance.

## Amendment (#392): the tolerance in the run's currency, the warning, and the rotation

- **The tolerance is read in the run's currency.** One deployment value serves tenants whose
  functional currencies have different minor units, and a cap of one whole unit is wrong for any
  currency that does not have two decimals: in a three-decimal currency it forgives a thousand minor
  units. `ReconciliationTolerancePolicy.current(currency)` therefore applies the configured value in
  two steps that can only make it stricter: truncated (`DOWN`) to the currency's minor unit, so
  `0.005` in a two-decimal currency is applied as zero and named `EXACT` (a difference finer than
  the minor unit cannot arise between two settled balances, so forgiving it meant nothing), and
  capped at 100 minor units (`MAXIMUM_MINOR_UNITS`): `1.00` in a two-decimal currency as before,
  `0.100` in a three-decimal one. The deployment bound of decision 1 (0 to 1, at most six decimals)
  is unchanged, so no configuration that started before stops starting, and a zero-decimal currency
  forgives at most one unit (not 100, which would loosen what decision 1 allows). The evidence row's
  `tolerance` is the value applied, not the value configured. Rejected: the property in minor units
  (a breaking configuration change), and a per-currency map (configuration surface for a value the
  deferred per-tenant setting will replace). `ReconciliationTolerancePolicyTests` pins the 0-, 2-
  and 3-decimal boundaries.
- **A non-zero tolerance is announced.** The policy logs one `WARN` when it is constructed (once per
  start), naming the configured value and the property, so an operator sees that runs may record a
  difference as `MATCHED`. It names configuration only.
- **A projection never built is now visible.** The ruling above stands - such a tenant passes the
  projection proofs and is reconciled from the journal - but passing no longer looks like proving:
  `ProjectionProof.projectionNotBuilt`, `ScheduledProof.projectionNotBuilt` and the sweep's
  `projectionNotBuilt` count say so, for #53 to alert on. *Note, 2026-12-13 (#53): they are gauges
  now; see ADR 0052 and `docs/operations/accounting-observability.md`.* It is not in
  `needsAttention`, because the
  account was still reconciled correctly; a monitoring rule decides how long a tenant may stay
  unbuilt.
- **The rotation no longer skips an account when the set grows.** The window is an offset into the
  enumerated control accounts, and they were ordered by tenant and class, so a control account added
  to an earlier tenant pushed every later account one place back and the one at a window's edge into
  the window already proven: skipped until the next rotation. They are now ordered by `id` (UUIDv7,
  creation order), so a new account joins at the end and none moves, and after any change of count
  the next `ceil(total / limit)` days cover every account. Residual: an existing account
  reclassified as a control account, or a draft's classification released by a cancellation, still
  enters or leaves mid-order and can delay one account by one rotation per such event.
- **The per-tenant approved tolerance stays deferred**, for three reasons. Tenant settings are
  single-step today, so a maker-checker tolerance needs a two-step setting mechanism that does not
  exist, a feature of its own. `reconciliation.run` is `MEDIUM`, so a tenant-level value must not be
  settable by its holder alone, which a single-step setting would allow. And the deployment
  tolerance, default zero and now currency-aware, already closes the P1 this ADR was for.
  **Resolving a break still needs no proving run**; that stays #54.

## Amendment (#361): the journal proof joins the sweep

- **The header-versus-lines proof is scheduled.** PostgreSQL does not refuse a journal whose lines
  do not sum to its header or do not balance (`INV-4`); whether it should, at commit, is #361's open
  decision, waiting on #119's cost measurement. Until now the only detectors were the period close
  (`PERIOD_TRIAL_BALANCE_UNBALANCED`, at month end, per period) and an operator running
  `journal-header-vs-lines.sql` by hand. The sweep now runs that query, clause for clause, per
  tenant over the last `window-days` of posting dates, after the control accounts, and reports
  `journalOrganisationsUnsound` and `unsoundJournals` (critical) beside its other counts. This is
  option (a) of #361; options (b) and (c) keep it, so it is not wasted whatever the ADR decides.
- **Per tenant, not per control account.** A journal that does not balance is a defect in any
  ledger, including one with no control account, which is every tenant today. Tenants are those with
  a fiscal calendar, rotated by UTC day with the control accounts' rule (`ProofSweepWindow`), at most
  `max-organisations-per-run` (default 1000) a run. A tenant needs a business date to have a window;
  without one it is counted not eligible. Postability is not asked, because a suspended tenant's
  ledger can still be wrong.
- **Read-only, and parity-tested.** One read-only `REPEATABLE READ` transaction per tenant, no lock
  and no write. `JournalIntegrityProofIntegrationTests` requires the jOOQ query and the operator
  file to list the same rows against every planted defect, so the two cannot drift. The store is
  permission-free and cross-tenant in its enumeration, so `ScheduledProofRuleTests` lets only the
  journal sweep's two classes use it.
- **Residual.** A journal posted before the window is not reached by the sweep (the period close
  still is), and a journal completed after committing short is invisible once complete (`V13`'s
  limit (a)). Logs carry tenant ids, the window and up to ten entry numbers, never amounts.
