# ADR 0054: Reference Exchange Rates And A Tolerance On Declared Rates

## Status

**Accepted** (2026-12-15, #444, step 2 of 5 of #122's follow-ups, under epic #55), with the
migration that transcribes it (`V53`), the stores and lifecycle services (`ExchangeRateService`,
`ExchangeRateToleranceService`), the engine check of decisions 4 to 7 (below) and the REST adapter
of decision 8 (`ExchangeRateController`, `ExchangeRateToleranceController`). "Owner questions"
lists what the code cannot settle, each with a recommendation.

**What the engine pull request delivers** (decisions 4 to 7; no migration):

- `DeclaredRatePolicy.checkDeclaredRate` is the pure function (`WITHIN`, `OUTSIDE`, `MISSING`,
  `NOT_ENFORCED`), `referenceFor` the one lookup the check and the product read port share, and
  `checksDeclaredRates` the exhaustive `when` over `JournalEntryType` that exempts a `REVERSAL`. The
  snapshot is `ExchangeRateCheckSnapshot`; `DeclaredRateChecks.forLegs` reads it once per journal
  (port `ExchangeRateCheckReader`, adapter `JooqExchangeRateCheckReader`: one statement for the
  approved tolerances, a second for the references only when a default tolerance exists) and the
  engine, the dry run, a rule's submission preview, a version preview and a manual journal's
  submission all obtain their check from it. The refusals are
  `accounting.exchange_rate_outside_tolerance` and `accounting.exchange_rate_reference_missing`,
  each a 422 whose detail names the currency and the posting date only.
- A manual journal is checked at submission (so the maker meets the refusal) and again by the
  engine at approval, inside the `SERIALIZABLE` transaction and against the references then in
  force; approval does not run a second, separate check, which would count the legs twice. A
  refused approval rolls back the claim, the status, the log and the audit row together
  (`ExchangeRateCheckIntegrationTests`).
- **Dates.** A posting is dated by its resolved posting date. A manual journal's submission, a
  rule's submission preview and a version preview have no resolved date when none was given, and
  use the tenant's current business date (the date the engine would derive for a current-dated
  posting); with no business date there is nothing to date the check by and it is skipped.
- **The snapshot's isolation.** The engine reads the references inside its `SERIALIZABLE`
  transaction, from its snapshot. A reference superseded after the posting's snapshot is not seen
  by it; the posting is judged by the reference in force when it began, and a serialization failure
  retries it against the newer one if the two conflict. References and tolerances take no lock.
- **The read port** is `ExchangeRateReference.rateFor` in the `accounting::posting` named interface
  (`ExchangeRateReferenceService`). For a tenant with no tolerance it applies the widest age bound,
  31 days, since there is no per-tenant bound to read.
- **Telemetry** is `finaxis.accounting.exchange_rate.checks{outcome}` (ADR 0052 decision 15).

Implementation notes that refine the text below:

- The migration is `V53`, not `V52` (`V52` is #446's control-account rekey). The ids are
  `41000000-...-029` to `-033`.
- The maker bundle is `ACCOUNTING_OPERATOR`, the role the repository has; there is no
  `ACCOUNTING_OPERATOR`.
- A rate that is superseded keeps its approver's `decided_by` and `decided_at`; only `status`,
  `updated_at`, `updated_by` and `row_version` change, so the evidence of who approved it survives
  and `chk_exchange_rate_second_actor` holds.
- Approving a tolerance for a scope that already has an `APPROVED` row retires that row in the same
  transaction (`retired_by` is the new approver). The new approver must differ from the retired
  row's approver, else 403 `accounting.exchange_rate_tolerance_retirer_is_approver`: one person
  cannot replace a band that another approved and so have both of their approvals stand as the one
  that matters. A retirement has a reason of its own since `V125` (see the amendment below).
- The audit rows carry the new fact keys `currencyCode`, `rateType` and `rateDate`, and reuse
  `requestedBy` and `status`. No rate, band or reason is ever written to `audit_event`; the rate and
  band are on the aggregate, and a rejection reason is on the row, never in the audit row.
- **A rate or a tolerance is not a balance-bearing write path**: it posts nothing, moves no balance
  and only configures a later check, so `FinancialTransactionAtomicityFixture` does not apply to it
  (ADR 0018 governs a write that changes money). The lifecycle's own atomicity (the decision, the
  supersession or retirement and the audit row commit together) is proved by its integration tests.

## Amendment: revocation and reasons (`V125`)

- **An approved rate can be revoked.** Until now a wrong rate could only be corrected, so one that
  should never have existed (a wrong day, a wrong type) stayed in force. `REVOKED` takes it out of
  force with nothing in its place. It is a second person's act like the approval it undoes: whoever
  approved the rate is refused (403 `accounting.exchange_rate_revoker_is_approver`), under
  `exchange_rate.approve`, with a reason kept on the row. The approval stays as evidence. Posted
  journals keep the rate they declared, a revaluation run keeps the rate it used, and a period whose
  `CLOSING` rate was revoked is refused `FX_REVALUATION_CLOSING_RATE_MISSING` at close until another
  is approved.
- **A superseded rate names its successor** (`superseded_by_rate_id`).
- **A batch is decided as it is proposed**: `POST /exchange-rates/approve` and `/reject` take 1 to
  100 pending rates, all or none, with one audit row for each. The rates are locked in id order.
- **Retiring a tolerance needs a reason** (`retirement_reason`), because retiring the default turns
  the check off for every currency. A band that an approved successor replaces has none.

Date: 2026-12-15

Builds on:

- [ADR 0050](0050-per-account-currency-and-declared-exchange-rates.md), the declared rate and its
  direction (decision 3), and decision 12, which deferred this record;
- [ADR 0046](0046-reconciliation-tolerance-is-policy-and-the-proofs-are-scheduled.md)'s principle
  that a tolerance is policy and never caller input, and its deferral of a per-tenant approved
  tolerance;
- [ADR 0048](0048-period-close-request-and-approval.md), whose request-and-approval shape the rate
  and tolerance lifecycle copies;
- [ADR 0023](0023-posting-idempotency-and-account-locking.md) and [ADR
  0025](0025-serializable-posting-and-the-covering-period-lock.md), the `SERIALIZABLE` posting
  transaction the check runs inside.

Amends ADR 0050 decision 12's last bullet ("a tolerance against a reference rate ... is deferred").

## Context

A foreign-currency leg declares its own rate (ADR 0050). Today the only check on that number is a
second person approving a manual journal. A product module's rate is accepted unseen, and a typo of
`1295` for `129.5` posts a journal that balances and is wrong by a factor of ten.

Four things are missing. A place to keep a trusted rate; a rule for when a declared rate is close
enough to it; an answer for what happens when it is not; and an answer for when there is no trusted
rate at all. The last matters most for rollout: every tenant that posts a foreign currency today has
no reference rate table, so a check that refuses on "missing" would break them on deploy.

Out of scope, as the issue says: a rate provider. The table carries a `source` so one can be added
without a schema change.

## Decision

### 1. A reference rate is a dated point, one per currency, per type, per day

`exchange_rate` is tenant-scoped. A row says: on `rate_date`, one unit of `currency_code` was worth
`functional_per_unit_rate` units of the tenant's functional currency. The direction is ADR 0050's,
the column is `NUMERIC(20, 10)` with the same `> 0` and fit rules, and a rate that does not fit is
refused, not rounded (`accounting.exchange_rate_invalid`).

- `rate_type` is `DAILY` or `CLOSING`. `DAILY` is what the check below reads. `CLOSING` is the
  period-end rate that [ADR 0055](0055-period-end-fx-revaluation.md) reads. One column keeps the two
  series apart without two tables.
- Only a foreign currency has a row. The inverse is never stored, and a rate between two foreign
  currencies is never stored: each foreign leg is checked against its own currency's rate to the
  functional currency, because every leg is converted to functional anyway (ADR 0050 decision 4).
- `functional_currency_code` is stored on the row (`V40`'s precedent for copying it), and the
  application refuses a row whose functional currency is not the tenant's. The functional currency
  cannot change once a journal exists (#121), and a tenant that has none yet may still hold rates.

The rate in force for a posting date `D` is the approved row with the greatest `rate_date <= D`, and
no older than the tenant's maximum age (decision 4). The lookup is one index probe:
`(organisation_id, currency_code, rate_type, rate_date DESC) WHERE status = 'APPROVED'`.

Rejected: effective-dated windows (`effective_from`, `effective_to`) as `posting_rule_version` has
them. Market rates are published as a value for a day, not as an interval, and a window needs the
previous row closed on every entry, which is ceremony with no benefit here.

### 2. A rate is a request and an approval

Entering a rate is a proposal. A different person approves it, as for a period close request (ADR
0048): `PENDING`, `APPROVED`, `REJECTED` or `WITHDRAWN`. The proposer never approves or rejects, and
only the proposer withdraws. A rate is used by the check only once `APPROVED`.

An approved rate is never edited. A correction is a new proposal for the same key. Approving it
moves the earlier approved row to `SUPERSEDED` in the same transaction, so at most one `APPROVED`
row exists per `(organisation_id, currency_code, rate_type, rate_date)`
(`uq_exchange_rate_approved`, a partial unique index) and the history stays. A journal line keeps
the rate its caller declared, never the reference, so a superseded reference changes no posted
amount.

The same lifecycle, with the same two-person rule, governs the tolerance (decision 3). Both write
`SELECT, INSERT` plus a column-level `UPDATE` on the decision columns only, granted after a `REVOKE
ALL` and listed in `NarrowedTablePrivileges` (`V47`'s pattern), so who proposed a rate, for which
day and at what value cannot be rewritten.

### 3. The tolerance is an approved, per-tenant policy, with an optional per-currency override

`exchange_rate_tolerance` holds a band as a percentage of the reference, in basis points
(`tolerance_bps`, `0` to `10000`): `currency_code` null is the tenant default, a currency code is
that currency's override. The same request-and-approval lifecycle applies, with a fifth state,
`RETIRED`, an approved row the tenant has stopped using.

A leg's declared rate `d` against a reference `r` is **within tolerance** when `|d - r| <= r *
tolerance_bps / 10000`, computed exactly in `BigDecimal`. The band edge is within. The check is on
the declared rate, which is direction-safe: an inverted rate (`1/129.5`, about `0.00772`) is outside
any sane band against `129.5`, so ADR 0050's inversion mistake is caught by this check as well as by
decision 4's recomputation.

The tolerance is policy, never input (ADR 0046): no command, DTO or fact carries one.

### 4. Enforcement is on exactly when a tenant has an approved default tolerance

There is no separate on/off switch. A tenant with **no approved default tolerance** is in today's
behaviour: no check, no new refusal, nothing changes on deploy. A tenant with one is enforcing.
Approving the first default turns the check on, and retiring the only default turns it off. Both are
two-person acts, so loosening the control is as controlled as tightening it.

A tenant that enforces also holds `max_rate_age_days` on the tolerance row (`INTEGER`, `0` to `31`,
default `0`): how many days before the posting date the greatest-dated reference may be. `0` means
the reference must be dated the posting date. Setting it is the same approval.

Outcomes for each foreign leg of an enforcing tenant, named and tested:

| Outcome | Code | Status |
| --- | --- | --- |
| Within the band | none | posts |
| Outside the band | `accounting.exchange_rate_outside_tolerance` | 422 |
| No approved reference within the age bound | `accounting.exchange_rate_reference_missing` | 422 |

Neither refusal names a rate or an amount. The detail carries the currency and the posting date
only, since a journal's narrative and amounts stay out of error text, as they stay out of audit
rows.

### 5. A product module's rate outside the band is refused, not queued

A balance-bearing product posting commits its business effect and its journal in one transaction
(ADR 0018). Queueing "for a checker" would either hold the business effect open or split it from the
ledger, and either breaks that invariant. So a declared rate outside the band is refused as above
and the product's transaction fails whole, exactly as any other posting refusal does.

Accountability is therefore the product's, and it is given the means to meet it: a public read port,
`ExchangeRateReference.rateFor(currency, date)`, returns the approved reference a product should
declare from, so the common case never trips the check. The port answers the same lookup the engine
uses. A tenant that wants a human decision on a one-off rate posts it as a manual journal, which is
maker-checker already (ADR 0050 decision 12); the check applies to that journal at submission and
again at approval, because a reference can be superseded in between.

Rejected: an override permission that lets a person post outside the band. It is a break-glass code,
and nothing in this issue needs one. It can be added with its own reason, audit and `BREAK_GLASS`
entry if an operation shows it is wanted.

### 6. One check, shared by every path

The check is a pure function in `LegConversionPolicy`, next to ADR 0050's conversion rules, given
the leg's currency, declared rate, posting date and a **snapshot** of the references and tolerance
the caller read. The engine reads the snapshot once per posting for the journal's foreign currencies
(one bounded query), inside the `SERIALIZABLE` transaction. The dry run, the manual-journal
submission preview and a rule's submission preview read the same snapshot through the same function,
so the three cannot disagree with the engine.

Exempt, by the same `when`-over-every-entry-type that ADR 0050 uses for the FX-rounding line, so a
new entry type cannot compile without answering:

- `REVERSAL`: it mirrors a line admitted when it was posted;
- `CLOSING` (#370) and `REVALUATION` ([ADR 0055](0055-period-end-fx-revaluation.md)): both are
  derived from the ledger and from approved references, not declared by a caller.

### 7. Evidence and telemetry carry no amount

`audit_event` holds identifiers, enumerations, dates, counts and lengths only (ADR 0007 amendment,
`AccountingAuditCommands`). A rate is a number the allow-list does not admit, so the audit row for a
proposal, an approval or a retirement names the row's id, the currency, the rate type, the date and
the outcome, and the value stays on the `exchange_rate` row, which is the aggregate that owns it.

`AccountingTelemetry` gains one counter of check outcomes with the closed enum `WITHIN`, `OUTSIDE`,
`MISSING`, `NOT_ENFORCED`, and no tag for currency, rate or account.

### 8. Permissions and REST

New codes in the accounting block (`41000000-...-029` onward, final numbers fixed by the migration):

| Code | Kind | Risk | Requires |
| --- | --- | --- | --- |
| `exchange_rate.view` | `VIEW` | `LOW` | none |
| `exchange_rate.propose` | `MUTATION` | `MEDIUM` | `exchange_rate.view` |
| `exchange_rate.approve` | `MUTATION` | `HIGH` | `exchange_rate.view` |
| `exchange_rate_tolerance.propose` | `MUTATION` | `HIGH` | `exchange_rate.view` |
| `exchange_rate_tolerance.approve` | `MUTATION` | `HIGH` | `exchange_rate.view` |

`PLATFORM_SUPER_ADMIN`, every tenant's seeded `TENANT_ADMIN` and the bootstrap `local-admin` get all
five (V23's rule). The non-admin `ACCOUNTING_OPERATOR` bundle gets `exchange_rate.view` and
`exchange_rate.propose`, and `ACCOUNTING_APPROVER` gets `exchange_rate.view` and
`exchange_rate.approve`. **No non-admin bundle holds a tolerance code**: loosening the band is an
administrator's act. Routes under `/api/v1/accounting/exchange-rates` and
`/api/v1/accounting/exchange-rate-tolerances`: paginated list and detail (`@GatedRead`), propose,
approve, reject and withdraw, each an `@IdempotentMutation(transaction = SERIALIZABLE)`. A propose
accepts a bounded batch (at most 100 rates) so a day's rates are one request.

### 9. One migration, and the proof it needs

`V53` creates `exchange_rate` and
`exchange_rate_tolerance` with their CHECKs, the partial unique indexes, the lookup index and the
grants, and seeds the five permissions with `kind`, `grant_scope` and view requirements. It asserts
its pre- and post-conditions in-file and uses `CREATE TABLE` without `IF NOT EXISTS`, as `V43` and
`V47` do. No trigger: the two-person rules are CHECKs over the decision columns, as `V47`'s are.
`ApplicationRolePrivilegesTests`' map gains both tables.

## Owner questions

Each has a recommendation, marked first.

1. **Rate shape.**
   - **A. A dated point with a maximum age (recommended).** Decision 1.
   - B. An effective-dated window per rate. More ceremony, no extra expressiveness.
2. **A product's rate outside the band.**
   - **A. Refuse (recommended).** Decision 5. Keeps ADR 0018.
   - B. Post and flag for a checker. A flagged balance-bearing journal is a second ledger state that
     every report must then explain.
   - C. Refuse unless a break-glass override. Deferred until needed.
3. **Tolerance granularity.**
   - **A. Tenant default plus optional per-currency override (recommended).** A volatile currency
     needs a wider band than a pegged one.
   - B. One band per tenant. Simpler, and wrong for a tenant holding both.
4. **No reference rate, tenant enforcing.**
   - **A. Refuse with a named code (recommended).** The issue asks for it as a named outcome, and an
     accepted unchecked rate would make enforcement optional by omission.
   - B. Accept and warn. Quieter, and it hides the gap the check exists to close.
5. **Enforcement switch.**
   - **A. Implied by an approved default tolerance (recommended).** Decision 4: no new setting, and
     both directions are two-person.
   - B. A separate `exchange_rate_check` tenant setting. Another surface to keep consistent with the
     tolerance rows.

## Assumptions

- The functional currency of a tenant is stable once it holds rates (#121).
- Posting dates and rate dates are business dates in the organisation's time zone, as everywhere in
  the accounting module.
- No rate provider exists, so every rate is entered by a person.
- A tenant posting foreign currency today has no table and must see no behaviour change on deploy.

## Interactions

- [ADR 0055](0055-period-end-fx-revaluation.md) reads `CLOSING` rows and requires an approved one
  for each foreign currency at a period end.
- [ADR 0057](0057-posting-rules-that-exchange-between-currencies.md) relies on this check bounding
  each foreign fact of a rule-driven exchange.
- ADR 0046's per-tenant reconciliation tolerance stays deferred. This record gives it a lifecycle to
  copy, and does not change `finaxis.accounting.reconciliation-tolerance`.

## The pull requests

1. **This record and the ERD.** No code.
2. **The migration (`V53`).** Decisions 1-3, 8's seed and 9, with the store and the lifecycle
   services, so the tables are live.
3. **The engine (delivered).** Decisions 4-7: the snapshot read, the shared check in
   `LegConversionPolicy`, the dry-run and submission previews, the read port, telemetry, and tests
   in both rate directions, at both band edges and with a missing reference.
4. **The REST adapter (delivered).** Decision 8's routes over the two services, with a
   `@WebMvcTest` slice and an HTTP integration suite (`ExchangeRateApiIntegrationTests`). A list
   whose `to` precedes its `from` is a 422 `accounting.report_range_invalid`.

## Consequences

- A tenant opts into enforcement with one two-person act, and no existing tenant changes behaviour.
- A rate typo is caught before it posts, in either direction.
- A product module can read the rate it should declare, so refusals are rare.
- The ledger stores no reference and no check result. The reference history lives in
  `exchange_rate`, and the declared rate on every line is unchanged.
- Rate entry is operational work: a day without an approved rate stops an enforcing tenant's foreign
  postings. The age bound is the tenant's lever.
