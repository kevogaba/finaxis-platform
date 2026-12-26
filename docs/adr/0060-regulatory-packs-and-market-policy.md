# ADR 0060: Regulatory Packs, Tenant Binding And The Market Policy Port

## Status

**Accepted with the recommended options** (2026-12-17, #502, epic #501). The owner accepted the
recommended option of every owner question, Q1-Q15 and the two sub-questions of Q1 and Q5, with the
instruction "Proceed with the recommendations" in the implementation session, and those options are
now the decisions recorded under "Owner questions and their decisions". Decisions D1-D13 and
workflows W1-W7 were signed off by the owner on 2026-12-17 in the epic and stand as signed off,
except where a decision here amends one and says so: **Q10 amends D2** (four packs, not three).
Acceptance settles design choices only: it verifies no legal figure, "What could not be verified"
stands unchanged, and every value #511 seeds is still confirmed by the owner before its migration
merges. **Partly built:** #503 built `V59`, the `regulatory` module's descriptor, its stores and
the `regulatory_pack.*` permissions. #504 built D9 and W4 (`V60`, the configuration change log):
the append-only `configuration_change` table, the `config_change.view` permission, the
`ConfigurationChangeRecorder` port in `common::audit`, the read route and the adoption by tenant
settings, GL accounts and posting rules. #505 built `V61`, the per-tenant data keys (D11, W6, Q9):
the `tenant_data_key` table, the `tenant_data_key.view` and `tenant_data_key.rotate` permissions,
the cipher and its key-encryption-key port in `common::data-keys`, the platform routes and the
runbook `docs/operations/tenant-data-keys.md`. #506 built D5 and D6 in code: the closed
parameter catalogue with typed validation, Q3's citation forms and the key-by-key version diff
(no migration). #507 built `V62`, the business calendar (D13's `lifecycle` part, Q7, Q8): market
holidays, tenant and branch closures and the `BusinessCalendar` port. #508 built `V63`, the
authority limits (D10, W5, Q11, Q12): the `authority_limit` table, the `AuthorityLimits` port in
`common::authority` implemented by `iam`, the maker-checker service and routes, and the first
adopters, manual-journal approval and reversal. #509 built E0.3 (the pack-version lifecycle, no
migration): the propose, amend, submit, withdraw, return, reject, approve and supersede services
behind the `RegulatoryPermissionGuard` port, with the platform maker-checker; #513 gave them
their routes. Q2's current date reads the tenants bound to the pack, as decision P narrowed it,
since #512.
#510 built W3 with no migration: `RegulatoryPolicy` and `PolicySnapshot` (`regulatory::policy`), the
cache of verified content per version id, the content check on first load and the daily
`regulatory-content-check` job. #512 deleted the placeholder binding port and built `V65` (the
binding table and its three permissions) with the tenant binding: the draft's pack, the approval
that activates it, and the change services, which #513 routed. Decisions are untouched;
the built choices are recorded in `docs/database/regulatory-erd.md` ("As built (#510)"). #511 built
`V64` (data only, no table): the four packs' version 1, with the verified figures and W7's languages
seeded, and `market_currency` and `market_timezone` cited to ISO 4217 and the IANA Time Zone
Database. The owner signed the seeded values off on 2026-12-23 and accepted those two citations:
see the dated amendment under Q15. Every other decision in this record is built, except what
"Implementation notes" item 4 lists (amended 2026-12-20 by #515, which replaced "still planned":
E0's ten tables and sixteen permission codes exist in `V59`-`V65`).

**Built status (#513).** The REST routes of W1, W2 and W7 are built with no migration and no change
to any decision here: the platform pack and version routes, the platform binding routes and the
tenant regulatory profile. The built choices and the owner questions behind them (O1-O14) are in
[the regulatory schema](../database/regulatory-erd.md), "As built (#513)", and the public contract
is in [the foundation API](../api/foundation-api.md).

**Built status (#514).** The start-up checks of D8 and Q13 (`DeploymentTenantStartupCheck`, the two
properties of `finaxis.deployment`) and the tenant-segregation suite with its generated report are
built with no migration, as is the country-deployment runbook
([country deployments](../operations/country-deployments.md)). The choices made are in the Q13
amendment below and in [the regulatory schema](../database/regulatory-erd.md), "As built (#514)".
The readiness gate (#515) is recorded in
[the regulatory readiness report](../architecture/regulatory-readiness-report.md) (2026-12-20),
and no product module posts yet.

**Amended (2026-12-20, readiness follow-ups 3, 4 and 11).** Three owner decisions amend this record
and are built: **Q16**, the weekend of the four seeded packs (`V66`, version 2 of each pack, and the
calendar reads the weekend and the market from the tenant's bound pack); **Q17**, the bootstrap
tenant `FINAXIS-LOCAL` bound to `KE-SASRA-NWDT` by migration (`V67`; amends Q6 for that tenant
only); and **Q18**, the pack-version lifecycle written only through two `SECURITY DEFINER` functions
(`V68`; amends Q1's detection decision for the lifecycle columns). Each is recorded under "Owner
questions and their decisions", and the schema is in [the regulatory
schema](../database/regulatory-erd.md), "As built (readiness follow-ups 3, 4 and 11)".

**Amended (2026-12-25).** **Q19**: the platform ships the Kenyan legal values of the member module
(`V100`), a one-time exception to the two-person route.

The column-level design is [the regulatory schema](../database/regulatory-erd.md), which this record
and the epic's sub-issues treat as the design authority for every E0 migration.

Date: 2026-12-17

Builds on:

- [ADR 0002](0002-fsm-transition-infrastructure.md), the transition infrastructure every lifecycle
  below uses;
- [ADR 0004](0004-membership-activation-notification-pipeline.md), the reference event pattern;
- [ADR 0030](0030-mutation-permission-implies-view-permission.md) and `V22`/`V23`, permission
  metadata and the administrators' grants;
- [ADR 0048](0048-period-close-request-and-approval.md) and
  [ADR 0054](0054-reference-exchange-rates-and-tolerance.md), the request-and-approval shape every
  maker-checker table here copies;
- the posting-rule versions of `V8` (#44, #45), the effective-dated, non-overlapping, approved and
  immutable versions D3 adopts;
- [ADR 0017](0017-bian-semantic-reference-architecture.md), the BIAN mapping rule.

## Context

Finaxis serves SACCOs in Tanzania, regulated as Tier 3 microfinance service providers under the
Microfinance Act (Cap. 407) and its SACCOS regulations (GN 675 of 2019), with the Tanzania
Cooperative Development Commission (TCDC) as the supervising body the epic names; and in Kenya,
regulated by the Sacco Societies Regulatory Authority (SASRA) under the Sacco Societies Act 2008 and
its deposit-taking (LN 95 of 2010) and non-deposit-taking (LN 82 of 2020) regulations. Every
product epic after E0 (membership, shares, deposits, loans, payments, reporting) needs market rules:
a capital ratio, a financial year, a language, a limit. Without one place for them, each epic would
branch on `country_code` in code, and a regulator's change would be a code release.

Both regulators also expect platform controls of a shared core system: a log of configuration
changes with old and new values (SASRA's draft ICT guidelines, appendix 7, per the epic), amount
limits per role and user (appendix 6), and segregation of each tenant's data (4.2.k). The platform
has none of them today: `audit_event` holds no values by #366's rule, authority is permission codes
without amounts, and data at rest is encrypted, if at all, by the database's own means.

The repository baseline the epic recorded is stale: at `d5335c7` the migrations reach `V58` and the
ADRs reach 0059, so this is ADR 0060 and the first E0 migration is `V59` or later. No E0 document
fixes a migration number.

## Decision

Each decision is the epic's, quoted in meaning and in the epic's words where they are short. The
options are those the decision excludes; the consequences are what each sub-issue must respect.

### D1. Packs are platform reference data

Global, not tenant-owned; tenants read them and never edit them. Writes need `PLATFORM`-scope
permissions.

- *Options considered.* A per-tenant copy of the pack (each tenant edits its own values): rejected,
  a regulator's rule is the same for every SACCO of the class, and per-tenant copies drift. A
  tenant override layer: deferred (no tenant tightening in E0, below).
- *Consequences.* The pack tables have no `organisation_id`, so the tenant predicate every tenant
  table carries does not apply to them, and their keys and exclusion constraints are scoped to the
  pack. Tenants reach them only through `RegulatoryPolicy` (W3).

### D2. A pack is market + regulator + licence class

Codes `TZ-TCDC-TIER3`, `KE-SASRA-DT`, `KE-SASRA-NWDT`. A pack's market must equal the
organisation's `country_code`.

**Amended by Q10** (2026-12-17): GN 675 licenses Tier 3 SACCOS in two categories, so the Tanzanian
pack is two packs, and the codes are `TZ-TCDC-TIER3A`, `TZ-TCDC-TIER3B`, `KE-SASRA-DT` and
`KE-SASRA-NWDT`: four packs.

- *Options considered.* One pack per market (rejected: Kenya's deposit-taking and non-deposit-taking
  SACCOs are under different regulations with different ratios). One pack per regulator (same
  objection).
- *Consequences.* `regulatory_pack` is unique on `(market_code, regulator, licence_class)` and its
  code is derived from them. The market check is the service's (the organisation's country is not
  a column a CHECK on another table can read). GN 675 splits Tier 3 into category A and category B
  licences with different minimum core capital, so the licence classes are `TIER3A`, `TIER3B`,
  `DT` and `NWDT` (Q10).

### D3. Versions follow the posting-rule pattern

Effective-dated by `DATE`, non-overlapping (exclusion constraint), proposed by one platform person
and approved by another, immutable once approved. A correction is a new version.

- *Options considered.* Timestamped versions (rejected: business dates are `DATE`s, and a parameter
  read for a business date must have one answer). Mutable approved versions with an audit trail
  (rejected: D4's evidence would then point at values that changed).
- *Consequences.* `ex_regulatory_pack_version_no_overlap` over `daterange(effective_from,
  effective_to, '[]')` for `APPROVED` and `SUPERSEDED` versions, as `V8` does for posting rules.
  The application role's grants (parameters insert-only, versions updatable only in lifecycle
  columns) narrow what can change, but do not stop the application re-pointing an approved version
  at another revision or adding a key to its revision (Q1). What they cannot stop is caught by
  recomputing the content digest on every first load and daily (Q1, the ERD), not by the one-time
  readiness gate.

### D4. A tenant binds to a pack, not a version

The version in force is resolved by the tenant's business date. Any computation that relies on a
parameter stores the version id it used, as evidence.

- *Options considered.* Binding to a version (rejected: every regulatory change would need a
  re-binding per tenant, and a tenant could be left on a stale version).
- *Consequences.* `PolicySnapshot.packVersionId` is persisted by every consumer that persists a
  result (W3 step 4). A change of version is a date crossing, not an act on the tenant.

### D5. The parameter catalogue is closed, in code

Like `TenantSettingCatalog`: unknown keys refused; each key has a value type, unit, owning epic and
validation. Every value carries a source citation (instrument and regulation number).

- *Options considered.* A catalogue table (rejected: validation is code anyway, and a key without
  code that reads it is dead data). Free-form keys (rejected: typos become silent defaults).
- *Consequences.* `regulatory_parameter.parameter_key` is shape-checked only; the closed set is
  #506's code. `source_citation` is `NOT NULL` and bounded. The catalogue v1 list is in the ERD.
  Values no instrument states are Q3.

### D6. Behaviour switches are enum parameters

Selecting strategies in code. Adding a strategy is a code release; choosing it for a market is a
pack release.

- *Options considered.* Script or rule-engine parameters (rejected: untestable, and a regulator's
  choice would be executable data). Country checks in code (rejected: the E0 rule "no country
  checks in code", enforced by ArchUnit from #510).
- *Consequences.* An `ENUM` value type whose allowed values are the strategy enum's constants.

**Note (2026-12-23, #521, ADR 0061 A4, A5).** `PolicySnapshot` also carries `packId`, an opaque
id used to find pack-keyed reference data and never branched on. The key
`required_classification_schemes` is an `ENUM` list; it is not published for a pack until that
scheme has reporting lines (#525).

### D7. Each epic owns its keys

E0 seeds language, identity, financial-year and prudential parameters plus the switches. Later
epics add keys and publish a new pack version in their own migration.

- *Consequences.* A later epic's migration inserts a new version (with every existing parameter
  carried forward plus its own) by proposing it through the lifecycle, so two platform people
  approve it (Q1's decision); only #511's version 1 is seeded `APPROVED` by migration. Figures read
  while preparing E0 that belong to later epics are listed in the ERD but not seeded. "Identity
  parameters" are `market_currency`, `market_timezone` and `member_identity_document` (Q3).

### D8. Deployments declare their markets

`finaxis.deployment.markets` lists the countries a deployment serves; a tenant outside it is
refused at draft and at start-up.

- *Options considered.* One global deployment for every market (rejected by the regulators'
  data-residency expectations as the epic reads them; #514 delivers country deployments).
- *Consequences.* A typed property, validated at start. The `PLATFORM` organisation (`country_code
  ZZ`, `V2`) is never a tenant and is exempt. "Refused at start-up" stops the application, behind
  a `FAIL`/`WARN`/`OFF` property (Q13).
- *As built (#512).* The draft half: `finaxis.deployment.markets` (`DeploymentMarketsProperties`,
  `KE,TZ` by default outside production, no default in production) and the refusal
  `regulatory.market_not_deployed` (422) at create and amend, with the pack and market re-checks at
  submit and approval. The start-up half is #514 (Q13).
- *As built (#514).* The start-up half: `finaxis.deployment.market-check` (`FAIL` default; `WARN`
  logs at `ERROR`; `OFF`) refuses the start while a live tenant (`PROVISIONING`, `ACTIVE`,
  `SUSPENDED`, `DEPROVISIONING`) sits outside `finaxis.deployment.markets`, and
  `finaxis.deployment.binding-check` (`WARN` default) reports an `ACTIVE` or `SUSPENDED` tenant with
  no binding in force on its business date. Both are read by `DeploymentTenantStartupCheck` at
  every start. No migration. The operator's procedure is `docs/operations/country-deployments.md`.

### D9. The configuration change log is not `audit_event`

An append-only table holding old and new values for configuration, readable under its own
permission. #366's no-free-text rule for `audit_event` stays.

- *Options considered.* Widening `audit_event`'s allow-list to values (rejected: every
  `audit.view` holder reads `audit_event`, and #366 made it hold no amounts or text for that
  reason).
- *Consequences.* `configuration_change`, `SELECT, INSERT` only for the application role, read under
  `config_change.view`. An E0 write writes both rows: the audit row (no values) and the change row
  (values, masked where sensitive).

### D10. Authority limits are opt-in per tenant

With no limit configured, behaviour is unchanged. A pack can make limits mandatory
(`authority_limits_required`), which the go-live checklist reads.

- *Consequences.* `AuthorityLimits.check` answers `NONE_CONFIGURED` and the act proceeds as today.
  `authority_limits_required` is a catalogue key whose per-pack value is `GAP` until the owner sets
  it (the SASRA appendix that motivates it was not read, below).

### D11. One data key per tenant, envelope-encrypted

By a deployment key-encryption key (secret now, KMS later, behind a port). Rotation re-wraps; a
re-key job migrates data.

- *Options considered.* One deployment key for all tenants (rejected: SASRA 4.2.k segregation, per
  the epic). Database-level encryption only (rejected: it does not separate tenants).
- *Consequences.* `tenant_data_key` holds only wrapped keys. Two rotations exist and are named
  apart here: **KEK rotation** re-wraps every tenant's keys under a new KEK version (D11's
  "rotation re-wraps"); **DEK rotation** adds a new key version per tenant and moves the old one to
  `DECRYPT_ONLY` (W6). The epic's status-only grant does not allow the first, so Q9's decision
  widens it.

### D12. Languages come from the pack

English is the default in both markets; Tanzania also supports Kiswahili. Where more than one
language is configured, each user chooses in the UI. The backend publishes and validates the
options; the frontend renders them.

- *Consequences.* `supported_languages` and `default_language` are catalogue keys (W7). GN 675
  reg 77(3), read for this record, requires complaint-handling disclosures "in Kiswahili or both
  Kiswahili and English": it supports, but does not by itself require, a Kiswahili UI.

### D13. Module and numbering

New module `regulatory`; ADR 0060; permission block `42000000-…`. The change log and keys live in
`common`, the calendar in `lifecycle`, limits in `iam`.

- *Consequences.* #503 adds `regulatory`'s `package-info.java` with `@ApplicationModule`, explicit
  `allowedDependencies` and the line `BIAN: Regulatory Compliance (adapted)`; the BIAN Service
  Domain `RegulatoryCompliance` exists in v14.0.0 (fetched 2026-12-17 from
  `bian-official/public`, `release14.0.0/.../RegulatoryCompliance.yaml`, HTTP 200). Until then the
  module is listed as planned only, in CLAUDE.md and the BIAN landscape. The permission plan
  (sixteen codes, ids `…001`-`…016`, not allocated until each migration asserts them) is in the ERD.
  (#515, 2026-12-20: the module exists and all sixteen ids are allocated by `V59`-`V65`.)

### Also signed off

- **No tenant tightening of pack values in E0.** Owning epics may add it per key later.
- **The business date keeps advancing daily**, and the calendar drives due dates: a holiday or a
  closure moves a due date, never the business date.
- **The NWDT pack is seeded in E0.**
- **English is the default language in both markets; Tanzania also offers Kiswahili** (D12, W7).
- **The KEK sits behind a port** (D11): a secret now, KMS later, with no schema change between.

## Workflows

Each sub-issue implements its part and must not redefine them.

### W1. Pack version lifecycle

```mermaid
stateDiagram-v2
    [*] --> DRAFT: propose (platform maker)
    DRAFT --> DRAFT: amend (author only)
    DRAFT --> PENDING_APPROVAL: submit
    DRAFT --> CANCELLED: withdraw
    PENDING_APPROVAL --> DRAFT: return (checker, reason)
    PENDING_APPROVAL --> REJECTED: reject (checker, reason)
    PENDING_APPROVAL --> APPROVED: approve (checker is not author or submitter)
    APPROVED --> SUPERSEDED: a later version is approved
    REJECTED --> [*]
    CANCELLED --> [*]
    SUPERSEDED --> [*]
```

- Approval validates every parameter against the catalogue, requires a source citation for each,
  and refuses an `effective_from` on or before the current date, so no tenant's past is rewritten
  ("current date" for a global pack is the later of the platform's UTC date and the greatest
  business date of a bound tenant, Q2).
- Approving closes the previous version's `effective_to` to the day before. Each transition writes
  a transition-log row, an audit row (no values) and a configuration change row (with values, W4).
- *Consequences.* The checker rule is also a CHECK (`chk_regulatory_pack_version_second_actor`);
  the service refuses first with a `DENIED` audit row, as accounting's maker-checker does. At most
  one version per pack is in preparation (`DRAFT` or `PENDING_APPROVAL`), a partial unique index the
  ERD adds so two drafts cannot race to the same dates.

### W2. Tenant binding

```mermaid
flowchart TD
    A[Tenant draft names a pack] --> B{Pack market equals country<br/>and is in deployment markets?}
    B -- no --> X[Refuse draft: 422]
    B -- yes --> C[Binding PENDING_APPROVAL]
    C --> D[Tenant approval activates binding<br/>effective from the opening business date]
    D --> E[Binding ACTIVE]
    E --> F[Change request: new pack, future date]
    F --> G{Platform checker approves?}
    G -- yes --> H[Old binding ends the day before<br/>new binding ACTIVE from its date]
    G -- no --> E
```

- A pack change is always future-dated, never retroactive. A tenant has exactly one binding in
  force on any date (`ex_organisation_regulatory_binding_in_force`).
- *Consequences.* The tenant approval that activates the binding is the existing platform tenant
  approval (`approve`, #221's maker-checker), so the binding inherits its checker. A platform
  person requests a pack change and a second approves; a pending request is rejected, not withdrawn
  (Q5). An existing tenant is bound by an operator through the platform route before go-live,
  never by migration (Q6).
- *Consequences, when the tenant draft does not go ahead* (no change to W2's flow): a rejected
  tenant draft moves its pending binding to `REJECTED` with no `effective_from`; a draft returned to
  its maker keeps the binding pending; a draft amended to name another pack moves the binding to
  `WITHDRAWN` by its requester and opens a new pending one (Q5's sub-question). "Never
  retroactive" applies to a pack change; an initial binding starts on the tenant's
  current business date (the opening one, or, for an existing tenant, the date an operator binds
  it under Q6).

### W3. Policy resolution

1. A module calls `RegulatoryPolicy.forTenant(organisationId, businessDate)`.
2. The port resolves the binding in force on that date, then the pack version in force on that date.
3. It returns an immutable `PolicySnapshot`: typed accessors, strategy enums and `packVersionId`.
4. Consumers read values only through the snapshot, never by key string, and store
   `packVersionId` with any result they persist.
5. Snapshots are cached per version id (approved versions are immutable); the cache is cleared on
   start.
6. No binding throws `regulatory.binding_missing`. There is no default market.

- *Consequences.* A date with a binding but no approved version in force is also a refusal; #510
  names its code (`regulatory.pack_version_missing` is the suggestion). Under Q1's decision the
  first load of a version id also recomputes its content digest and refuses a mismatch, and a daily
  JobRunr job owned by #510 repeats the check while snapshots are cached. The cache relies on
  approved content not changing (D3), which the grants alone do not guarantee against the
  application role (Q1): the load check and the daily job are what make a change visible; the
  start-up clear covers what the owner can change (a migration).

### W4. Configuration change recording

1. Every configuration write calls `ConfigurationChangeRecorder` inside its own transaction: tenant
   settings, GL accounts, posting rules, packs, bindings, limits and closures.
2. It records old and new values per changed column, the actor, the approver where there is one,
   the branch and the request id.
3. Catalogue-sensitive values are stored masked. Reads need `config_change.view`.

- *Consequences.* "Inside its own transaction" is read as **inside the transaction of the write it
  records** (so the change row commits or rolls back with the write), not a separate transaction;
  the reading is listed under "Assumptions" so the owner can correct it. Recording GL accounts and
  posting rules means accounting calls a `common` port; if #504 publishes the recorder under a new
  named interface, every recording module adds it to its `allowedDependencies`. Accounting's audit
  rule (#366) is unaffected because the change row is not `audit_event`. A global write (a pack
  version, a market holiday) records its change under the `PLATFORM` organisation (Q4).

### W5. Authority limit check

1. A guarded act calls `AuthorityLimits.check(actor, operationClass, amount, currency)`: within,
   over, or none configured.
2. Over the limit, the act needs an approver whose own limit covers the amount. Each refusal is a
   `DENIED` audit row.
3. First adopters: manual-journal approval and reversal. Teller and disbursement classes come with
   E4 and E6.

- *Consequences.* The `DENIED` row is written through `AuditService.recordIndependently`, as every
  accounting refusal is; for the accounting adopters it is built through `AccountingAuditCommands`
  (ids and enumerations only, never the amount or the limit). A user limit in force replaces role
  limits, otherwise the highest role limit at the act's scope applies, compared in the functional
  currency (Q11).

### W6. Tenant data key lifecycle

1. Tenant approval creates key version 1, wrapped by the deployment key-encryption key.
2. Encryption uses the `ACTIVE` version; decryption uses the version stored with the ciphertext.
3. Rotation adds a new `ACTIVE` version and moves the old one to `DECRYPT_ONLY`; a re-key job
   migrates ciphertext, after which the old version can be destroyed.
4. A key is used only inside its own tenant's context. The segregation suite (#514) proves it every
   build.

- *Consequences.* The re-key job is JobRunr's (durable background work), never the outbox. The key
  is created in the tenant-approval transaction, so a rolled-back approval leaves no key. KEK
  re-wrap and destruction are application writes under `tenant_data_key.rotate` (Q9).

### W7. Language options

1. The pack publishes `supported_languages` and `default_language`. TZ (both packs, Q10) is
   `[en, sw]`, default `en`; KE is `[en]`, default `en`.
2. The tenant profile API returns both. The frontend shows a language choice to each user only when
   more than one language is configured, and falls back to the default.
3. A user's choice is a frontend preference for now. If it is later stored server-side, the
   backend refuses a language outside the tenant's supported list.

## Owner questions and their decisions

Each question is a real ambiguity or inconsistency found while transcribing D1-D13 and W1-W7. Each
was put to the owner with options and a recommendation, and the owner decided every one, the two
sub-questions included, by accepting the recommended option ("Proceed with the recommendations",
2026-12-17, see "Status"). The numbers are stable: other documents cite them. The ERD is drawn to
these decisions and carries no pending marker. A decision settles a design choice only; it verifies
no legal figure (see "What could not be verified").

1. **Amending a `DRAFT` when parameters are insert-only.** W1 lets the author amend a draft; the
   epic's privileges let the application only insert parameters.
   - **Decision: option A, parameter revisions.** The version carries `parameter_revision`; an
     amend inserts a whole new parameter set at revision + 1 and bumps the version's column.
     Approved content is the rows of the approved revision. Parameters stay insert-only; the cost
     is superseded draft rows kept for good (a few dozen keys). Header fields (`effective_from`,
     `change_summary`) change only by withdrawing and proposing again.
   - **Detection, decided with A.** The version's grant includes `parameter_revision` and
     `content_digest` (amend and submission write them), so the application role can still
     re-point an `APPROVED` version at another revision or insert a key into the approved revision;
     "approved content cannot change" therefore holds against the application role by detection.
     `RegulatoryPolicy` recomputes the digest when it first loads a version id and compares it, and
     the revision, with the stored digest and with the `APPROVE` transition-log row (insert-only),
     refusing the snapshot on a mismatch; **a daily JobRunr job owned by #510** repeats the
     comparison for every approved version, so a change made while a snapshot is cached is reported
     by the next daily run. #515's one-time gate is not the control. The residual: a forger holding
     the application role who also inserts a matching `APPROVE` log row is not caught, as with
     `V46`'s proofs.
   - **Later epics (D7), decided.** Anything after #511 proposes a `DRAFT` through the lifecycle,
     so W1's checker rule is never bypassed. #511 itself seeds `APPROVED` version 1 by migration,
     with the owner's sign-off standing in for the checker; the seed writes `content_digest`,
     `parameter_revision = 1` and an `APPROVE` transition-log row with both in its
     `metadata_jsonb`, so the load check accepts a migration-seeded version as it does an approved
     one (the ERD, "What #511 needs before it seeds").
   - **Seeded actors (sub-question). Decision: option a, two distinct `MIGRATION` sentinel ids.**
     One sentinel is the seeded version's author and submitter, the other its approver; they are
     admitted only on rows a migration writes, and the service never writes either. No new column;
     `chk_regulatory_pack_version_second_actor` and `_submission` hold unchanged. "Never a system
     sentinel" binds the service's writes. #511's migration chooses and documents the two values.
   - **Alternatives not chosen.** B: add `effective_from` and `change_summary` to the version's
     grant (an approved row's start then protected only by the digest). C: grant `DELETE` on
     parameters (the application could delete an approved parameter). D: an insert-only
     `regulatory_pack_submission` table to narrow the version's grant (narrows the gap without
     closing it, and a table the epic does not have). Hosting the daily check inside
     `accounting-proof-sweep` (the content is not accounting's). Seeded actors b (a `seeded` marker
     column relaxing the CHECKs) and c (seeding through the platform service at start-up under two
     real identities).
2. **"Current date" in W1 for a global pack.** A pack has no tenant, so no business date.
   - **Decision: option A.** The later of the platform's calendar date (UTC) and the greatest
     business date of any tenant bound to the pack, so no bound tenant's past is rewritten,
     whichever is ahead.
   - **Alternatives not chosen.** B: the platform's calendar date only (a tenant whose business
     date is ahead of the calendar could have a past rewritten).
3. **Citing a value no instrument states.** D5 and the E0 rule require an instrument and a
   regulation number for every value; the languages (W7) are owner decisions, the switches are
   policy choices, and `market_currency`/`market_timezone` are facts of ISO 4217 and IANA. D7's
   "identity parameters" was not defined.
   - **Decision: option A.** `source_citation` takes either an instrument and regulation, or
     `ADR 0060 <decision>` / `owner decision <date>` for a value no instrument fixes; the catalogue
     marks per key which form it accepts, so a prudential ratio can never be cited to an owner
     decision. "Identity parameters" are `market_currency`, `market_timezone` and
     `member_identity_document`, and nothing else until an epic adds one.
   - **Note (2026-12-23, #521).** A decision citation may also name ADR 0061, as
     `ADR 0061 <D|W|A|B><n>`, so that `required_classification_schemes` can cite `ADR 0061 A5`.
   - **Alternatives not chosen.** B: only instruments, moving the switches and languages to code
     defaults (contradicts D6 and D12). C: exempt `ENUM` and language keys from citation.
4. **Where a global write records its configuration change.** `configuration_change.organisation_id`
   is a foreign key to `organisation`, but a pack version or a market holiday has no tenant.
   - **Decision: option A.** Under the `PLATFORM` organisation `00000000-…-000000000000`; the
     column stays `NOT NULL` and the platform's reader filters on it.
   - **Alternatives not chosen.** B: a nullable `organisation_id` (every tenant read must exclude
     `NULL`). C: one change row per bound tenant (the count changes with bindings).
5. **Who requests a pack change, and can it be withdrawn?** W2 names a platform checker but not the
   requester, and the epic's binding statuses have no `WITHDRAWN`.
   - **Decision: option A.** A platform person requests (`regulatory_binding.request`, `PLATFORM`
     scope) and a second platform person approves; a pending pack-change request is rejected, not
     withdrawn. Matches D1.
   - **Tenant-draft case (sub-question). Decision: option i, `WITHDRAWN` for the requester.** A
     tenant draft amended to name another pack closes its pending binding as `WITHDRAWN`, by the
     binding's requester (the draft's maker), in the amendment's transaction, and a new
     `PENDING_APPROVAL` binding names the new pack. `WITHDRAWN` joins the binding's statuses (a
     change to the epic's ERD, in the ERD's "Departures"); a withdrawn binding has no approver and
     no `effective_from`.
   - **Alternatives not chosen.** B: the tenant administrator requests and the platform approves (a
     cross-scope maker-checker). C: `WITHDRAWN` for every pending request. Tenant-draft ii: fix the
     pack at draft creation. Tenant-draft iii: `pack_id` in the grant while `PENDING_APPROVAL`.
6. **Bindings for tenants that already exist.** W2 binds only at a tenant draft, the bootstrap
   tenant `FINAXIS-LOCAL` is `KE` (`V3`), and a `KE` tenant's licence class cannot be read.
   - **Decision: option A.** #512's migration binds no existing tenant; the start check (D8, Q13)
     lists each unbound tenant, and an operator binds each through the platform route before
     go-live. No licence class is guessed. The `PLATFORM` organisation (`ZZ`) is never bound.
   - **Alternatives not chosen.** B: #512's migration binds every `TZ` and `KE` tenant to a guessed
     pack from its first business date.
7. **Market holidays: lifecycle and citation.** The epic's `market_public_holiday` has no status,
   no citation and no maker-checker, but holidays drive due dates and are gazetted.
   - **Decision: option A.** `status` (`ACTIVE`, `CANCELLED`) and `source_citation`; single-step
     platform writes under `market_holiday.manage`, each recorded in `configuration_change`.
   - **Alternatives not chosen.** B: maker-checker per holiday. C: the epic's shape with `DELETE`
     (a cancelled holiday disappears from history).
8. **Cancelling an approved closure.**
   - **Decision: option A.** `CANCELLED` by a `business_calendar.approve` holder who did not
     propose it, before the date, with a reason.
   - **Alternatives not chosen.** B: cancellation as its own request and approval. C: no
     cancellation.
9. **`tenant_data_key`'s grant versus re-wrap and destruction.** The epic grants `UPDATE` on
   `status` only, but D11's KEK rotation re-wraps existing rows and W6's destruction must remove the
   wrapped key; nor does the epic name the rotation permissions.
   - **Decision: option A.** The grant adds `wrapped_key`, `kek_reference`, `retired_at` and
     `destroyed_at`; `wrapped_key` is nullable with `CHECK ((status = 'DESTROYED') = (wrapped_key
     IS NULL))`; `chk_tenant_data_key_dates` is built; `tenant_data_key.view` (`PLATFORM`, `LOW`)
     and `tenant_data_key.rotate` (`PLATFORM`, `CRITICAL`) are added. A departure from the epic's
     status-only grant, in the ERD's "Departures".
   - **Alternatives not chosen.** B: the status-only grant, with KEK re-wrap and destruction as an
     owner-run operator script (destruction per tenant then needs one KEK per tenant, and the dates
     CHECK could not be built).
10. **Tanzania's two licence categories.** GN 675 reg 18 sets a minimum core capital of ten million
    shillings for a category A licence and two hundred million for category B. Reg 13 lists
    deposits among category B's activities and savings among category A's (both clauses quoted in
    the ERD, VERIFIED; "only category B takes deposits" is an inference from the two lists).
    - **Decision: option A, two packs, `TZ-TCDC-TIER3A` and `TZ-TCDC-TIER3B`.** D2 already says a
      pack is a licence class, and category is the class GN 675 licenses. **This amends D2**: E0
      seeds four packs, not three (D2, "Amended by Q10").
    - **Alternatives not chosen.** B: one pack with two keys and the category as a tenant fact
      outside the pack. C: one pack seeded with category A's figure, category B deferred.
11. **Which limit applies, and in which currency (W5).**
    - **Decision: option A.** A user limit, when one is in force, replaces role limits; otherwise
      the highest limit among the roles the user holds `ACTIVE` at the act's scope applies. Limits
      are in the tenant's functional currency and the act's functional amount is compared.
    - **Alternatives not chosen.** B: the lowest applicable limit. C: limits per currency compared
      without conversion (a foreign-currency approval escapes a functional limit).
12. **Self-limits, and who may view limits.**
    - **Decision: option A.** Proposing or approving a limit on oneself or on a role one holds
      `ACTIVE` is refused unless the caller holds `user.assign_self` (ADR 0044's rule); no E0 code
      goes to a non-admin bundle.
    - **Alternatives not chosen.** B: maker-checker only, no self rule. C: as A, plus
      `authority_limit.view` for `ACCOUNTING_APPROVER`.
13. **"Refused at start-up" (D8).**
    - **Decision: option A.** The application refuses to start while any tenant (other than
      `PLATFORM`) has a country outside `finaxis.deployment.markets` or, once #512 lands, no binding
      in force, with a `FAIL`/`WARN`/`OFF` property like `DatabaseApplicationRoleCheck`'s (`FAIL`
      default). A country deployment holding another country's tenant is the wrong database.
    - **Alternatives not chosen.** B: the application starts and each such tenant is refused at
      every request.
    - **Note (#512, no decision changed).** #512 built no start-up check: the issue puts it out of
      scope, and it is #514. The recommendation for #514 is in the ERD's "As built (#512)": split
      the market half (`FAIL` default) from the binding half (`WARN` first, raised to `FAIL` by a
      dated amendment once every existing tenant is bound). Under Q6 an existing tenant is bound
      only through #513's route on a running application, so a `FAIL` binding half would stop the
      application that hosts that route.
    - **Amended (2026-12-19, #514), confirmed by the owner on 2026-12-23.** Decision A stands (no
      migration, no permission, no route). Three choices of #514 refine option A's text:
      - **B. What refuses.** Only a tenant in a live status (`PROVISIONING`, `ACTIVE`, `SUSPENDED`,
        `DEPROVISIONING`) outside the markets refuses the start under `FAIL`. A tenant in any other
        status is warned in every mode but `OFF`, and `PLATFORM` is exempt. Why: a draft cannot go
        live outside the markets (create, amend, submit and approval re-check them, #512), and a
        terminated tenant is never served, so refusing a deployment's start for its history would
        stop it for data it does not serve. This narrows "any tenant" to the tenants a deployment
        can serve.
      - **C. What the binding half checks, and its default.** Only `ACTIVE` and `SUSPENDED` tenants,
        the statuses an operator binds by hand, are checked, and the default is `WARN`, not `FAIL`.
        Why: a tenant is bound only through the platform binding route (#513), which lives in the
        running application, so a `FAIL` default would stop the application that hosts the route
        and every deployment before its first tenant is bound. Raising the default is a later dated
        amendment, once every tenant is bound.
      - **G. The bootstrap tenant is not exempt.** `FINAXIS-LOCAL` (`V3`) is a live `KE` tenant in
        every database. A deployment that does not serve `KE` refuses its first start under `FAIL`,
        so its first start is made under `WARN`, the tenant is deprovisioned, and the deployment
        restarts with the default. Why: a code exemption would be a permanent hole for a known,
        credentialed tenant; one documented `WARN` start is the lesser risk.
      The owner confirmed B, C and G on 2026-12-23 (#527): the owner questions O1, O2, O3 and O11
      of `docs/database/regulatory-erd.md`, "As built (#514)".
14. **Which Kenyan non-deposit-taking SACCOs the NWDT pack serves.** LN 82 reg 4 applies to
    *specified* non-deposit-taking business only: non-withdrawable deposits of one hundred million
    shillings or more, or membership mobilised through digital platforms, or from persons resident
    outside the country (reg 4(1), quoted in the ERD, VERIFIED). LN 82 does not apply to a smaller
    SACCO; whether the Act gives SASRA any other hold on one was not read.
    - **Decision: option A.** The pack serves specified NWDT SACCOs only; a tenant outside reg 4 is
      not served by E0, and the tenant draft records nothing to prove eligibility (the operator
      does).
    - **Alternatives not chosen.** B: serve every Kenyan non-deposit-taking SACCO with LN 82's
      ratios as good practice.
15. **How #511 proceeds while the `KE-SASRA-DT` figures are `UNVERIFIED`.** LN 95 could not be read
    in this session (below).
    - **Decision: option A.** #511 does not merge until every seeded value is `VERIFIED` against a
      primary text and signed off by the owner; `GAP` keys are left out of version 1 rather than
      seeded with a guess. A missing key makes `PolicySnapshot` refuse the accessor. This decision
      does not weaken the E0 rule: every seeded value is still confirmed by the owner before #511's
      migration merges.
    - **Alternatives not chosen.** B: seed the `TZ` and `NWDT` packs first and the `DT` pack in a
      follow-up issue. C: seed `UNVERIFIED` figures with the owner's sign-off recorded in
      `change_summary`.
    - **Amended (2026-12-23, owner, recorded by #527).** The identity facts `market_currency` and
      `market_timezone`, cited to ISO 4217 and the IANA Time Zone Database, count as verified by
      the owner's sign-off, although neither standard was read and neither is a regulator's primary
      text. The owner signed off a sheet of 21 rows of seeded values the same day. The sheet records
      that the regulations were read as first made and that later amendments have not been checked.
      The rule
      for every other value is unchanged.
    - **Owner, 2026-12-23, recorded by #527.** #511's O2 (version 1 of the four packs is in force
      from 2026-01-01), O3, O4 and O6 to O8 are confirmed as built. **Nobody has checked** that GN
      675 and LN 82 are unamended for the seeded figures or that LN 82 had commenced by 2026-01-01
      (O5); the check is a go-live condition. So are the unrecorded operating facts of #514 (O9).
16. **The weekend of the seeded packs (readiness follow-up 3, 2026-12-20).** Owner decision.
    - **Decision: Saturday and Sunday in all four packs, as version 2 of each.** The value is a
      policy choice and not a legal source, and it is cited `ADR 0060 Q16`. `V66` seeds version 2
      (`APPROVED`, `parameter_revision` 1, `effective_from` 2027-01-01, open-ended) of
      `TZ-TCDC-TIER3A`, `TZ-TCDC-TIER3B`, `KE-SASRA-DT` and `KE-SASRA-NWDT`. Version 2 holds version
      1's parameters unchanged and one more, `weekend_days` `["SATURDAY","SUNDAY"]`. Version 1 is
      `SUPERSEDED` with `effective_to` 2026-12-31. Approved content is immutable (Q1), so a pack
      without a weekend takes a new version and no version is edited. The migration sentinels of
      `V64` write the rows, with the transition log and the change rows of #509 and #504, and no
      `audit_event` row (D9).
    - **Departure from W1 and Q2, recorded.** Q2 requires a successor to start after the later of
      the UTC date and the bound tenants' business dates. A forward-only migration fixes its
      `effective_from` inside the digest, so the date cannot always be in the future: `V64` seeded
      2026-01-01 in the same way. `V66` keeps Q2's purpose, not its UTC part. It does not write
      when a tenant bound to a pack has a business date on or after 2027-01-01, because version 2
      would rewrite that tenant's past. This is a **skip, not a refusal** (review F1): a deploy
      after that date must not fail Flyway at startup, and business dates track the real date. The
      skip is all-or-nothing across the four packs and says so in a `WARNING` that names each pack
      and its reason. A pack holding a version other than version 1 (someone proposed one) is skipped
      on the same terms. The check is made once, when the migration runs; a database where it skipped
      keeps version 1 and seeds the weekend through the platform routes instead, as the runbook
      (`docs/operations/regulatory-weekend-seed.md`) describes. A damaged seed still fails. From
      `V68` on, the approval function repeats the Q2 check at every approval (Q18).
    - **The calendar reads the pack.** `RegulatoryCalendarProfileSource` (in `lifecycle`) takes the
      weekend from `RegulatoryPolicy.forTenant(...).weekendDays()`, on the tenant's business date.
      It takes the market from the tenant's binding (`TenantRegulatoryBindings.marketOf`), because
      `PolicySnapshot` carries no market (D6, which stands). The market is a holiday key only. It
      equals `organisation.country_code` by #512's market guard. The table of cases:
      - no business date, or no binding on it: the organisation's country and Saturday-Sunday
        (`BusinessCalendarDefaults.WEEKEND_DAYS`); the policy is not read;
      - a binding whose version in force holds `weekend_days`: the bound pack's market and that
        weekend;
      - a binding whose version in force omits `weekend_days` (every version 1, before 2027-01-01):
        the bound pack's market and Saturday-Sunday. Only `regulatory.parameter_missing` is
        absorbed this way;
      - any other policy refusal (`regulatory.binding_missing` on a race, `pack_version_missing`,
        `content_mismatch`) and any fault propagates. The calendar fails closed.
    - **Limits, recorded.** (a) The version is resolved on the tenant's current business date,
      because the binding is keyed by it, so a weekend change that starts after that date reaches
      the calendar only when the business date does. (b) A version that omits `weekend_days` gives a
      bound tenant Saturday-Sunday without an error. A later version that leaves the key out for a
      market whose weekend is not Saturday-Sunday would be served that default. A rule that every
      version from v2 on carries `weekend_days` is a possible follow-up, not built. (c) The
      catalogue still accepts an empty `weekend_days` list. ERD open item 5 is replaced by these
      limits.
    - **Alternatives not chosen.** B: add a market accessor to `PolicySnapshot`, which amends D6.
      C: keep the stand-in until the owner decides a weekend for each market, with no version.
17. **The bootstrap tenant is bound by migration (readiness follow-up 4, 2026-12-20). Amends Q6
    for `FINAXIS-LOCAL` only.** Owner decision.
    - **Decision: `V67` binds `FINAXIS-LOCAL` to `KE-SASRA-NWDT`.** The tenant (`V3`, `KE`) gets one
      `ACTIVE` initial binding, `effective_from` its current business date (2026-07-04 in a database
      created from `V3`) and no end. The requester and the approver are the migration sentinels
      `00000000-0000-0000-0511-000000000001` and `…0002`, the pair `V64` and `V66` use. Neither is a
      person, the nil id, `SystemActor.ID` or a user account. The second actor is the documented
      sentinel, not a maker-checker bypass: the owner decided the binding. The change rows are three
      `ADD`s (`pack_id`, `status`, `effective_from` as `dd-MM-yyyy`), under the tenant's
      organisation, with `actor_type` `MIGRATION`. No `audit_event` row is written.
    - **Narrow and idempotent.** A tenant with any `ACTIVE` or `ENDED` binding is left alone, and so
      is a tenant that is not `ACTIVE` or `SUSPENDED`, or has no business date. Those are notices,
      not failures. A `PENDING_APPROVAL` initial request left by an earlier smoke run is `REJECTED`
      first, with a reason and a `MODIFY` change row, because an initial request with no start
      date cannot be approved once the tenant is bound.
    - **Why.** The local profile endpoint (`GET /api/v1/tenant/regulatory-profile`) answers `200`
      for the bootstrap tenant, which the smoke script asserts. Under Q6 the tenant would answer
      `409` `regulatory.binding_missing` in every database until an operator bound it. The start-up
      check's binding half stays `WARN` by default (Q13, amendment C): a `FAIL` default would still
      refuse a fresh database, because the other tenants are unbound.
    - **What `V67` does not do.** It binds no other tenant. Every other existing tenant is still
      bound by an operator through the platform route (Q6). The migration matches the tenant by its
      fixed id and code, so it binds the bootstrap tenant wherever `V3` created it, production
      included, when that tenant is `ACTIVE` or `SUSPENDED` and `KE`. It cannot read
      `finaxis.deployment.markets`. In a deployment that does not serve `KE`, the market check
      already refuses that tenant (Q13 and decision G of #514), so the tenant must be dealt with
      first (`docs/operations/country-deployments.md`, step 4). The bootstrap identities,
      `local.admin`, `local.checker` and the bootstrap tenant itself, remain an open
      platform-administrator item (the readiness report's item 17, #514 O13). `V67` does not close
      it.
18. **Pack-version lifecycle columns are written only by definer functions (readiness follow-up 11,
    2026-12-20). Amends Q1's detection decision for the lifecycle columns.** Owner decision.
    - **Decision: `V68` narrows the application role and adds two `SECURITY DEFINER` functions.**
      The role loses `UPDATE` on `status`, `status_reason`, `effective_to`, `parameter_revision`,
      `content_digest`, `submitted_by`, `submitted_at`, `approved_by` and `approved_at`. It keeps
      `UPDATE` on `updated_at`, `updated_by` and `row_version`, which the services' `FOR UPDATE`
      locks need (a locking read needs `UPDATE` on one column). The functions live in the schema
      `regulatory_lifecycle`, owned by the migrating role and not `public`, so jOOQ does not
      generate them and the pool does not search them. Each is `LANGUAGE plpgsql SECURITY DEFINER`
      with `SET search_path = pg_catalog, public, pg_temp`. `EXECUTE` is revoked from `PUBLIC` and
      granted to the application role alone. A refusal is SQLSTATE `42501` with a message naming no
      value. A stale call returns no row, which the service reports as
      `regulatory.pack_version_stale`.
      - `prepare_pack_version` writes the preparation acts only: `DRAFT` to `DRAFT` (an amend,
        whose revision only moves up), `DRAFT` to `PENDING_APPROVAL`, `DRAFT` to `CANCELLED`,
        `PENDING_APPROVAL` to `DRAFT` (a return, which clears the submission) and `PENDING_APPROVAL`
        to `REJECTED`. It never reaches `APPROVED` or `SUPERSEDED`, and it never touches
        `effective_to`, `approved_by` or `approved_at`.
      - `approve_pack_version` approves a `PENDING_APPROVAL` version and, when the pack has an open
        approved version, supersedes it, in one call. The predecessor is closed the day before the
        new version starts. The call refuses a predecessor other than the open approved version, and
        a version that starts on or before the later of the UTC date and the greatest business date
        of a tenant bound to the pack (the Q2 check, which the Kotlin service also makes first).
        Both rows are written in the function, the predecessor first, so the exclusion constraint on
        approved windows sees it closed.
      - The services still write the transition log, the audit row and the change rows through the
        transition executor, in the same transaction (D9). The functions write the version row only.
    - **Why a definer function, and what ADR 0024 says.** ADR 0024 governs *triggers*: its five
      conditions decide when a trigger is admitted. It does not forbid a `SECURITY DEFINER`
      function, and its rejection of one for the journal insert path rested on two facts, both now
      changed. First, the application connected as the table owner, so a definer function gave it no
      right it did not have; `V42` ended that. Second, jOOQ generates routines from `public`; these
      functions sit in a schema outside `inputSchema`. A refuse-only `BEFORE UPDATE` trigger was the
      other option. It is cheaper, but it cannot make approval and supersession atomic: a role could
      supersede a predecessor alone and then fail the successor's approval, which leaves a gap. That
      fails closed, but it is a gap. The functions are not a guard. They are the write path, so the
      five conditions do not apply: they write by design, where condition three says a trigger
      refuses and never writes, and their business rules are not a safety net, where condition two
      says the same of a trigger. The cost is one locked row and a few indexed reads, and the limits
      are written here (condition five). ADR 0024's status block points to this record.
    - **Residual, stated plainly.** (1) `INSERT` on `regulatory_pack_version` is still granted in
      full: task 11.6 (narrowing it to a draft's columns) was not done. The role can insert a
      version whole with any status. Such a version is detected by the digest check and by the
      single `APPROVE` row (ERD, "The residual"), not prevented. (2) A stolen application role can
      still call the functions. It can propose a `DRAFT`, submit it with a digest it computed, and
      approve it with two invented actor ids, which forges a future-dated successor. The database
      cannot tell a platform person from the role. The functions' checks are the only guard. (3) The
      Q2 check reads `business_date`, which the role can update; the UTC date is the floor. (4) The
      role can bump `row_version` and the stamps, which makes a legitimate concurrent act answer
      stale. That is a denial of service, not tampering. (5) The owner and a superuser bypass all of
      this, as with `V46`. (6) The functions are owned by the migrating role. A migration run by
      another owner would need the owner check its preconditions make. What the role can no longer
      do is reopen a `SUPERSEDED` predecessor, cancel an `APPROVED` version, re-point an approved
      revision or digest, or set `approved_by`, `approved_at` or `effective_to` directly. Those were
      the reopen and the re-point of the residual in Q1, and they are closed.
    - **Alternatives not chosen.** A `LIFECYCLE` detection reason in the digest check (the ERD's
      follow-up): it detects the reopen only after the fact, and the owner chose prevention. A
      refuse-only trigger, above.
19. **The Kenyan member values (2026-12-25).** Owner decision, after reviewing the five values.
    - **Decision: the platform ships them**, by migration (`V100`), as the next version of
      `KE-SASRA-DT` and `KE-SASRA-NWDT`: `max_exit_notice_days` 60 in both, `min_dormancy_months` 6
      and 12, and `entity_required_documents` with `ADMISSION_PERMISSION` in both. The owner's
      sign-off stands in for the two platform people, once. This departs from D7, as `V66` did: a
      later change is proposed and approved on the platform routes.
    - **Tenants already live are included.** `V66` skipped where a bound tenant had passed its fixed
      date. `V100` fixes no date: it starts the day after the latest business date of any bound
      tenant, at the earliest 2027-01-02, so Q2 holds and no past date changes. The owner chose the
      next day over a longer notice, because a by-law beyond the law is adjusted automatically (ADR
      0062 P13).
    - **It succeeds whatever version is open**, and keeps every value platform people published.
    - **What it does not claim.** The regulations were read as first made, on public copies. The
      check of later amendments stays a go-live condition (Q15).

### Open items for the owner

Found while applying the decisions above; not owner questions of the epic, and nothing is built on
them yet.

- **A. Who may change a tenant draft's pack when someone other than its maker amends the draft.**
  Q5's sub-question gives the withdrawal to the binding's requester (the draft's maker), but #221
  lets an `organisation.amend_draft` holder other than the maker amend a draft. Options: a. only
  the draft's maker may change its pack, and another amender's change of pack is refused
  (recommended: keeps Q5's "the requester withdraws" exact); b. the amender withdraws the binding
  and becomes the requester of the new one. **Built (#512) with option a, confirmed by the owner
  on 2026-12-23.**
- **B. Whether a pack-change request may also be withdrawn.** Q5 decides a pending pack-change
  request is rejected, not withdrawn, while its sub-question adds `WITHDRAWN` for tenant drafts.
  Options: a. keep the split, `WITHDRAWN` only for a tenant-draft binding, a service rule
  (recommended: it is what was decided); b. let a pack-change requester withdraw too, which the
  schema already admits. **Built (#512) with option a, confirmed by the owner on 2026-12-23.**

## Assumptions

Listed so they can be checked:

- W4's "inside its own transaction" means the recorded write's transaction (above).
- The tenant approval route of #221 is where W2 activates the initial binding and W6 creates key
  version 1; both join that transaction.
- `regulatory_pack` rows are created only by migrations, so the application role needs no `INSERT`
  on it; retiring a pack is a platform act with no route in E0.
- A tenant's `country_code` does not change while it has a binding (no route changes it today).
- `configuration_change` has no retention or deletion path in E0; it is kept for good, like
  `posting_request`. A retention rule (as ADR 0042 is for `audit_event`) is later work.
- The values in `configuration_change` can include personal data only through a tenant setting, and
  the catalogue's sensitivity flag masks it; no E0 configuration holds member data.
- GN 675 is still in force as made on 13 September 2019 and LN 82 as made on 5 May 2020: no
  amendment was looked for successfully (below).
- The supervising body for Tier 3 SACCOS is TCDC, as the epic says. GN 675 refers throughout to
  "the Bank or Delegated Authority" and defines the "Commission" as the Tanzania Cooperative
  Development Commission (reg 3); the delegation itself is under the Microfinance Act, which was not
  read.
- `btree_gist`'s `gist_text_ops` and `gist_bpchar_ops` are available in schema `extensions`
  (installed by `V6`), as `gist_uuid_ops` is; `authority_limit`'s exclusion constraint needs them.

## What could not be verified

- **LN 95 of 2010** (the deposit-taking regulations), consolidated or as made. `new.kenyalaw.org`
  answered every request this session (`/akn/ke/act/ln/2010/95`, `.../eng@2010-06-25`,
  `.../eng@2022-12-31` and its `/source`) with an AWS WAF challenge (`HTTP 202`,
  `x-amzn-waf-action: challenge`, empty body), which a non-browser client cannot pass;
  `policyvault.africa`'s copy reset the connection and returned `503` to a second client; the Kenya
  parliament library timed out; `judy.legal` served only the table of contents. Every `KE-SASRA-DT`
  figure is therefore `UNVERIFIED` or `GAP`, and the regulation numbers given for them come from
  that table of contents only. The issue's "confirm the DT values against the current consolidated
  LN 95" is **not done**.
- **LN 82 of 2020** was read as made (a Tufts University copy of Kenya Gazette Supplement No. 67),
  not in a consolidated version: Kenya Law's `eng@2022-12-31` version was behind the same
  challenge, so any amendment since May 2020 is unknown, and its commencement notice (reg 1(2)) was
  not found.
- **GN 675 of 2019** was read as made (the Bank of Tanzania's copy). Whether it has been amended
  was not established (a secondary listing calls a January 2022 version current).
- **The TCDC *Guidelines on Acquisition or Developing a Core SACCOS System*** (31 October 2024):
  `tcdc.go.tz` is blocked by the network proxy and no other copy was found. Nothing in this record
  relies on its text.
- **The SASRA draft *Guidelines on ICT for Regulated SACCO Societies***, including the appendices 6
  and 7 and section 4.2.k the epic cites: `sasra.go.ke` is blocked. The references to them here are
  the epic's.
- **The reference register** `claude/regulatory-references-tcdc-sasra.md` named by #502 was not
  available anywhere this session; every value was sought from primary text instead.
- The Sacco Societies Act 2008, the Co-operative Societies Act (Cap. 490), the Microfinance Act
  (Cap. 407) and any Kenyan rule on the financial year: not read. Kenya's financial-year start is
  `UNVERIFIED` (LN 82's prescribed forms head their columns "31st Dec Current", which suggests but
  does not state it).
- No database was run: every constraint in the ERD is a design, untested. (#515, 2026-12-20: true
  when written; `V59`-`V65` now build them and their schema tests run on PostgreSQL, see the
  readiness report.)

## The pull requests

Per the epic's sub-issue table, one per sub-issue, at most one migration each, stacked where the
dependency graph sequences them:

1. **#502: this record, the ERD and the two small edits.** No code, no migration.
2. **Wave 2:** #503 (module, permissions, pack schema), #504 (configuration change log), #505
   (tenant data keys).
3. **Wave 3:** #506 (catalogue, no migration), #507 (calendar), #508 (limits).
4. **Waves 4-8:** #509, #510 and #511, #512, #513 and #514, #515 (the readiness gate, which re-reads
   this record and the ERD against the built schema and records any implementation notes).

A change to D1-D13 or W1-W7 amends this record first (the epic's rule).

## Consequences

- Market rules live in data with a cited source, read through one port; a product module never
  branches on a country or a pack code (ArchUnit from #510).
- A regulator's change is a new pack version approved by two platform people and dated in the
  future; a tenant's past results keep the version id they used.
- Every configuration write in E0's scope records its old and new values outside `audit_event`.
- Amount authority exists beside permission codes, opt-in per tenant.
- Each tenant's data has its own key, and the segregation suite proves it each build.
- Ten new tables and sixteen new permission codes (a plan, in the ERD; built by `V59`-`V65`), each
  table with its own narrowed grants.
- Nothing posts from a product module until the policy port and tenant binding exist (the epic's
  rule, as #55 required of the GL).
- E0 seeds four packs (`TZ-TCDC-TIER3A`, `TZ-TCDC-TIER3B`, `KE-SASRA-DT`, `KE-SASRA-NWDT`), D2 as
  amended by Q10. **The body of epic #501 still says three packs and is stale on this point**; it is
  not edited here, and this record and the ERD are the authority.

## Implementation notes

Recorded by #515 on 2026-12-20, after re-reading this record and the ERD against `V59`-`V65`. The
full gate is [the regulatory readiness report](../architecture/regulatory-readiness-report.md).

1. **The schema matches the ERD.** Every table, column, CHECK, exclusion constraint, index, grant
   and permission id in `V59`-`V65` was compared with the ERD's tables by reading the SQL; no
   difference of substance was found. The drift was in status text only (this record's "still
   planned" sentences and the ERD's "planned" ids), amended in place with a dated note.
2. **Q15 departure (closed, 2026-12-23).** `V64` seeds `market_currency` and `market_timezone`
   citing ISO 4217 and the IANA Time Zone Database. Q15 is amended and the owner accepted them.
3. **Q13 amendment and open items A and B (closed, 2026-12-23).** The owner confirmed all three.
4. **Not built though the decisions anticipate it.** No product module reads `RegulatoryPolicy` yet.
   `lifecycle`'s business calendar no longer stands in for the weekend of a bound tenant: it reads
   the weekend from the bound pack's `weekend_days` and the market from the tenant's binding (Q16,
   `V66`, readiness follow-up 3). Saturday and Sunday (`BusinessCalendarDefaults.WEEKEND_DAYS`)
   remain the stand-in for an unbound or undated tenant and for a version that omits the key. The
   rule "a product module never branches on a country" is enforced by
   `RegulatoryPolicyBoundaryRuleTests` (ArchUnit) and the source scan `MarketCodeLiteralRuleTests`,
   not by an ArchUnit rule on `country_code` reads.
5. **D9's coverage gap.** `OrganisationProvisioningService.saveSettings` writes a new tenant's
   initial settings without a `configuration_change` row (the ERD records it under #504).
   Closed: the draft writes one row per initial setting, and approval one for the platform's
   defaults, in the same transaction (follow-up 2 of the readiness report). Closed by
   kevogaba/finaxis-platform#696.
