# Regulatory Schema

This document is the database-design authority for epic #501 (E0, the regulatory foundation).
[ADR 0060](../adr/0060-regulatory-packs-and-market-policy.md) records the decisions (D1-D13) and
the workflows (W1-W7) it implements. The sub-issues named below transcribe it: if implementation
proves a change is required, change this document (and ADR 0060 where a decision moves) first,
record why, then write the forward-only migration.

**#503's four tables are built** (`V59`) and the `regulatory` module exists; #504's
`configuration_change` is built (`V60`) with its recorder; #506's parameter catalogue is built as
code (no migration, no table); #505's `tenant_data_key` (`V61`) and #507's two tables are built
(`V62`), as are #508's `authority_limit` (`V63`) and #512's binding (`V65`): every E0 table below
is built (amended 2026-12-20 by #515, which first read "every other table below is designed, not
built"). #511's seed (`V64`, data only) is built,
and the owner signed its values off on 2026-12-23 (#527). Readiness follow-ups 3, 4 and 11 added
`V66` (the weekend, as version 2 of each pack), `V67` (the bootstrap tenant's binding) and `V68`
(the lifecycle functions and the narrowed grants); see "As built (readiness follow-ups 3, 4 and
11)". ADR 0060 is `Accepted with the recommended options`: the owner decided every owner question by
its recommended option, and this document is drawn to those decisions, citing each as Q<n>, its
number in ADR 0060. What differs from the epic's ERD because of a decision is listed under
"Departures from the epic's diagram". No legal figure is verified by that acceptance: the
catalogue's statuses below stand.

Read it with [the foundation schema](foundation-schema.md), whose conventions every table inherits
(`id` `UUID PRIMARY KEY DEFAULT uuidv7()`, `guid UUID NOT NULL DEFAULT uuidv7()` with a unique
constraint, `created_at`/`created_by`/`updated_at`/`updated_by`, `row_version BIGINT NOT NULL
DEFAULT 0` with `CHECK (row_version >= 0)`), with CLAUDE.md "Database and identifiers", and with
[the accounting schema](accounting-erd.md), whose approval-lifecycle tables (`V47`, `V53`, `V56`),
exclusion constraints (`V6`, `V8`) and narrowed privileges (`V42`) these tables copy.

## Migration numbers

On `main` at `d5335c7` the migrations reach `V58` and the ADRs reach 0059. **Every E0 migration
takes the next free version at implementation time**: check `src/main/resources/db/migration`.
This document fixes no number for an issue not yet built (#503 is `V59`, built; since #515 every
E0 migration, `V59`-`V65`, is built, and the readiness follow-ups add `V66`-`V68`). At most one
migration per sub-issue (epic rule).

| Sub-issue | Migration | Tables and reference data |
| --- | --- | --- |
| #502 (E0.1) | none | This document and ADR 0060 |
| #503 (E0.2) | `V59` (built) | `regulatory_pack`, `regulatory_pack_version`, `regulatory_parameter`, `regulatory_pack_version_transition_log`; the `regulatory_pack.*` permissions |
| #504 (E0.10) | `V60` (built) | `configuration_change`; `config_change.view` |
| #505 (E0.12) | `V61` (built) | `tenant_data_key`; `tenant_data_key.view` (`…005`), `tenant_data_key.rotate` (`…006`) |
| #507 (E0.9) | `V62` (built) | `market_public_holiday`, `business_calendar_closure`; `market_holiday.manage`, `business_calendar.view`, `business_calendar.propose`, `business_calendar.approve` (`…007`-`…010`) |
| #508 (E0.11) | `V63` (built) | `authority_limit`; `authority_limit.view` (`…011`), `authority_limit.propose` and `authority_limit.approve` (`…012`, `…013`) |
| #511 (E0.6) | `V64` (built, signed off 2026-12-23) | Data only, no table: see "As built (#511)" |
| #512 (E0.7) | `V65` (built) | `organisation_regulatory_binding`; the binding permissions. No existing tenant is bound by the migration: an operator binds each through the platform route before go-live (Q6). The bootstrap tenant is the one exception, bound by `V67` (Q17) |
| readiness follow-up 4 | `V67` (built) | Data only: one `ACTIVE` binding of `FINAXIS-LOCAL` to `KE-SASRA-NWDT` from its business date, by the migration sentinels (Q17) |
| readiness follow-up 3 | `V66` (built) | Data only: version 2 of each of the four packs (`weekend_days` Saturday and Sunday, effective 2027-01-01), version 1 superseded (Q16). Fail-safe: skips with a `WARNING` and writes nothing when a pack holds another version or a bound tenant has reached 2027-01-01 (review F1) |
| readiness follow-up 11 | `V68` (built) | The schema `regulatory_lifecycle` with two `SECURITY DEFINER` functions, and the application role's narrowed `UPDATE` and `EXECUTE` (Q18). No table, no trigger |
| ADR 0060 Q19 | `V100` (built) | Data only: the next version of `KE-SASRA-DT` and `KE-SASRA-NWDT`, with the limits on by-laws and the permission document. The start date is worked out when it runs |
| #599 (ADR 0068 N10) | `V135` (built) | Data only here: the next version of `TZ-TCDC-TIER3A` and `TZ-TCDC-TIER3B`, with when savings are dormant and unclaimed. The start date is worked out when it runs |
| #506, #509, #510, #513, #514, #515 | none | Code only |

## Entity relationships

```mermaid
erDiagram
    regulatory_pack ||--o{ regulatory_pack_version : "has versions"
    regulatory_pack_version ||--o{ regulatory_parameter : "holds"
    regulatory_pack_version ||--o{ regulatory_pack_version_transition_log : "logs"
    regulatory_pack ||--o{ organisation_regulatory_binding : "bound by"
    organisation ||--o{ organisation_regulatory_binding : "binds to"
    organisation ||--o{ business_calendar_closure : "closes on"
    branch ||--o{ business_calendar_closure : "closes on"
    organisation ||--o{ configuration_change : "records"
    organisation ||--o{ authority_limit : "sets"
    role ||--o{ authority_limit : "limits"
    user_account ||--o{ authority_limit : "limits"
    organisation ||--o{ tenant_data_key : "owns"
```

The epic's diagram names the user table `app_user`; the table is `user_account` (`V1`), and this
document uses that name. No other entity is renamed.

## Table classification

| Table | Scope | Kind | Owning module (D13) | Sub-issue |
| --- | --- | --- | --- | --- |
| `regulatory_pack` | global (D1) | reference data | `regulatory` | #503 |
| `regulatory_pack_version` | global | authoritative, approval lifecycle | `regulatory` | #503 |
| `regulatory_parameter` | global | authoritative, insert-only | `regulatory` | #503 |
| `regulatory_pack_version_transition_log` | global | append-only FSM log | `regulatory` | #503 |
| `organisation_regulatory_binding` | tenant | authoritative, approval lifecycle | `regulatory` | #512 |
| `market_public_holiday` | global | reference data | `lifecycle` | #507 |
| `business_calendar_closure` | tenant | authoritative, maker-checker | `lifecycle` | #507 |
| `configuration_change` | tenant (platform rows under the `PLATFORM` organisation, Q4) | append-only evidence | `common` | #504 |
| `authority_limit` | tenant | authoritative, maker-checker | `iam` | #508 |
| `tenant_data_key` | tenant | key material (wrapped) | `common` | #505 |

**Global tables** (`regulatory_pack`, `regulatory_pack_version`, `regulatory_parameter`, the
transition log and `market_public_holiday`) have no `organisation_id` (D1). They are written only by
platform routes under `PLATFORM`-scope permissions, or by migrations run as the owner (#511). A
tenant reads them only through `RegulatoryPolicy` (W3) and the tenant profile API (#513). Their
composite keys are therefore single-column, and their exclusion constraints are scoped to the pack
or market, not to a tenant.

## Departures from the epic's diagram

The epic's diagram is relationship-level; this document is column-level, so it adds columns the
diagram omits. Each addition is listed here so a reviewer can refuse it. None changes a decision of
D1-D13 or W1-W7 except where an accepted owner decision of ADR 0060 does, and that row names it.

| Table | Added or changed | Why |
| --- | --- | --- |
| all | `guid`, audit columns, `row_version` | The epic's own note ("each also carries ..."), and `foundation-schema.md` |
| `regulatory_pack_version` | `proposed_by`, `submitted_at`, `approved_at`, `status_reason` | W1's "checker is not author or submitter" needs the author recorded beside `submitted_by` and `approved_by`; return and reject carry a reason |
| `regulatory_pack` | four packs, licence classes `TIER3A` and `TIER3B` for Tanzania | **Q10 amends D2**: the epic's ERD and body name three packs (`TZ-TCDC-TIER3`); GN 675 licenses two categories with different minimum core capital |
| `regulatory_pack_version` | `parameter_revision` (Q1) | Lets an author amend a `DRAFT` while parameters stay insert-only (the epic's privilege rule) |
| `regulatory_pack_version` | two `MIGRATION` sentinel actor ids on #511's seeded rows (Q1) | A migration has no person; the second-actor and submission CHECKs stay whole |
| `regulatory_pack_version` | a reason required on `CANCELLED` (withdrawal) | W1 names a reason for return and reject only; a withdrawal is required to say why too, as every accounting cancellation does (`AccountingControls.requireReason`) |
| `regulatory_pack_version` | `uq_regulatory_pack_version_open`: at most one `DRAFT` or `PENDING_APPROVAL` version per pack | Not in W1; it keeps two drafts from racing to the same dates (the posting-rule lifecycle's pending-version check, made declarative) |
| `regulatory_parameter` | `parameter_revision` (Q1); no `updated_*`, no `row_version` | Insert-only by the epic's privilege rule, so the update columns would never be written |
| `regulatory_pack_version_transition_log` | keeps `updated_*` and `row_version` | **A departure from the epic's wording**: the epic lists this log among the append-only tables that carry no `updated_*` or `row_version`. It keeps them because it copies `gl_account_transition_log`, the shape every transition log in the repository has and the shared transition persistence writes; the grant (`SELECT, INSERT`) still makes it append-only. Owner may refuse this row |
| `regulatory_pack_version_transition_log` | no `organisation_id`, plus `metadata_jsonb` | A global entity has no tenant; `metadata_jsonb` as in every transition log |
| `organisation_regulatory_binding` | `requested_at`, `decided_at`, `decision_reason`; `effective_from` nullable while pending, rejected or withdrawn | Decision recorded whole (the `V47` shape); a tenant draft does not yet know its opening business date (W2), and a binding rejected or withdrawn with its draft never learns one |
| `organisation_regulatory_binding` | status `WITHDRAWN` (Q5's sub-question) | Not in the epic's four statuses: a tenant draft amended to name another pack closes its pending binding by its requester |
| `market_public_holiday` | `source_citation`, `status` (Q7) | A holiday drives due dates, so it is cited like a parameter; a cancelled holiday is kept, not deleted |
| `business_calendar_closure` | `branch_key`, the `V53` decision columns, `cancelled_*` (Q8) | The partial unique indexes need a non-null branch key (`V40`'s device); maker-checker per the epic |
| `configuration_change` | `guid`, `created_at`, `actor_type`, `value_masked` | Identifier convention; a system write has no user; W4's masking must be visible to the reader |
| `authority_limit` | `subject_key`, the `V53` decision columns | The exclusion constraint needs one non-null subject column |
| `tenant_data_key` | `algorithm`, `activated_at`, `retired_at`, `destroyed_at`, `chk_tenant_data_key_dates`; `wrapped_key` nullable; the grant widened to `wrapped_key`, `kek_reference`, `retired_at`, `destroyed_at` (Q9) | Key lifecycle evidence; destruction must remove the wrapped key and KEK rotation re-wraps it. **A departure from the epic's status-only grant**, decided by Q9 |
| `regulatory_pack_version` | the content check on load and daily (Q1) | The epic's grant leaves `parameter_revision` and `content_digest` updatable and parameters insertable into an approved revision, so "approved content cannot change" is held by detection, not by the grant |

## Column definitions for the #503 tables

### `regulatory_pack`

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `id`, `guid` | `UUID` | no | The identifier conventions |
| `pack_code` | `TEXT` | no | `TZ-TCDC-TIER3A`, `TZ-TCDC-TIER3B`, `KE-SASRA-DT`, `KE-SASRA-NWDT` (D2 as amended by Q10) |
| `market_code` | `CHAR(2)` | no | ISO 3166-1 alpha-2; must equal a bound organisation's `country_code` (D2, checked in the service) |
| `regulator` | `TEXT` | no | `TCDC`, `SASRA` |
| `licence_class` | `TEXT` | no | `TIER3A`, `TIER3B` (GN 675's categories A and B, Q10), `DT`, `NWDT` |
| `name` | `TEXT` | no | Display name, 1-200 characters |
| `status` | `TEXT` | no | `ACTIVE` or `RETIRED`; a retired pack accepts no new binding and no new version |
| `created_at`, `created_by`, `updated_at`, `updated_by`, `row_version` | | `created_by`, `updated_by` yes | The convention columns |

| Constraint | Kind | Purpose |
| --- | --- | --- |
| `uq_regulatory_pack_guid` | `UNIQUE (guid)` | Alternate key |
| `uq_regulatory_pack_code` | `UNIQUE (pack_code)` | One pack per code |
| `uq_regulatory_pack_identity` | `UNIQUE (market_code, regulator, licence_class)` | D2: a pack **is** market + regulator + licence class |
| `chk_regulatory_pack_code` | `CHECK (pack_code = market_code \|\| '-' \|\| regulator \|\| '-' \|\| licence_class)` | The code cannot disagree with its parts |
| `chk_regulatory_pack_market` | `CHECK (market_code ~ '^[A-Z]{2}$')` | `organisation.country_code`'s rule (`V1`) |
| `chk_regulatory_pack_regulator`, `chk_regulatory_pack_licence_class` | `CHECK (x ~ '^[A-Z][A-Z0-9]{1,15}$')` | Shape only: the set of regulators and classes is data, and a new market needs no DDL |
| `chk_regulatory_pack_name` | `CHECK (char_length(name) BETWEEN 1 AND 200 AND name ~ '[^[:space:]]')` | Bounded, not blank |
| `chk_regulatory_pack_status` | `CHECK (status IN ('ACTIVE', 'RETIRED'))` | |
| `chk_regulatory_pack_version` | `CHECK (row_version >= 0)` | Convention |

No index beyond the keys: four rows, read by primary key or code.

**What the application role may do** (decided here; the epic fixes only parameters and versions):
`SELECT` and `UPDATE (status, updated_at, updated_by, row_version)`. No `INSERT`: packs are seeded
by migration (#511, run as the owner) and a new market is a release, as D6 makes a strategy. The
column grant serves retirement and the `FOR SHARE` lock a binding or a version proposal takes on
its pack (a locking read needs `UPDATE` on one column, `V42`). No `DELETE`: bindings and versions
reference it. Listed in `NarrowedTablePrivileges`.

### `regulatory_pack_version`

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `id`, `guid` | `UUID` | no | |
| `pack_id` | `UUID` | no | Owning pack |
| `version_number` | `INTEGER` | no | 1-based ordinal within the pack |
| `status` | `TEXT` | no | `DRAFT`, `PENDING_APPROVAL`, `APPROVED`, `REJECTED`, `CANCELLED`, `SUPERSEDED` (W1) |
| `status_reason` | `TEXT` | yes | The reason of a return, rejection or withdrawal, 1-500 characters |
| `effective_from` | `DATE` | no | First date governed, inclusive; refused at approval if on or before the current date (W1, Q2) |
| `effective_to` | `DATE` | yes | Last date governed, inclusive; `NULL` while open-ended; set to the day before a successor's `effective_from` when the successor is approved. Service rule (as posting rules have): **a successor starts strictly after the start of the version it supersedes**, refused by name (`regulatory.pack_version_starts_before_predecessor`, suggested) before `chk_regulatory_pack_version_window` could fail with `23514` |
| `change_summary` | `TEXT` | no | What this version changes and why, 1-2000 characters, not blank |
| `parameter_revision` | `INTEGER` | no | The revision of `regulatory_parameter` rows this version consists of; starts at 1, bumped by each amend (Q1) |
| `content_digest` | `CHAR(64)` | yes | Lower-case hex SHA-256 of the canonical content (pack code, version number, `effective_from`, and every parameter of `parameter_revision` as `key`, `value_type`, canonical JSON `value`, `source_citation`, sorted by key). Set at submission; `NULL` only while `DRAFT` or `CANCELLED` from `DRAFT` |
| `proposed_by` | `UUID` | no | The author (W1's "platform maker"); never a system sentinel **when the service writes it**. A migration-seeded version (#511) carries the **author sentinel** here and in `submitted_by`, and the distinct **approver sentinel** in `approved_by` (Q1's seeded-actor decision): two `MIGRATION` sentinel ids, admitted only on rows a migration writes, never written by the service; #511 chooses and documents their values |
| `submitted_by`, `submitted_at` | `UUID`, `TIMESTAMPTZ` | yes | The latest submitter and when; cleared by a return |
| `approved_by`, `approved_at` | `UUID`, `TIMESTAMPTZ` | yes | The checker; set exactly when `APPROVED` or `SUPERSEDED` |
| `created_at`, `created_by`, `updated_at`, `updated_by`, `row_version` | | | Convention |

Actor columns have no foreign key, as in every accounting table: the record outlives the actor.

| Constraint | Kind | Purpose |
| --- | --- | --- |
| `uq_regulatory_pack_version_guid` | `UNIQUE (guid)` | |
| `uq_regulatory_pack_version_number` | `UNIQUE (pack_id, version_number)` | Ordinals do not repeat |
| `fk_regulatory_pack_version_pack` | `FOREIGN KEY (pack_id) REFERENCES regulatory_pack (id)` | |
| `chk_regulatory_pack_version_number` | `CHECK (version_number > 0)` | |
| `chk_regulatory_pack_version_status` | `CHECK (status IN (...six...))` | W1 |
| `chk_regulatory_pack_version_window` | `CHECK (effective_to IS NULL OR effective_to >= effective_from)` | |
| `chk_regulatory_pack_version_closed_when_superseded` | `CHECK (status <> 'SUPERSEDED' OR effective_to IS NOT NULL)` | A superseded version has an end |
| `chk_regulatory_pack_version_approval` | `CHECK ((status IN ('APPROVED', 'SUPERSEDED')) = (approved_by IS NOT NULL AND approved_at IS NOT NULL))` | Approval recorded whole, exactly when approved |
| `chk_regulatory_pack_version_second_actor` | `CHECK (approved_by IS NULL OR (approved_by <> proposed_by AND approved_by IS DISTINCT FROM submitted_by))` | W1: the checker is neither author nor submitter; the service refuses first with a `DENIED` audit row |
| `chk_regulatory_pack_version_submission` | `CHECK (status NOT IN ('PENDING_APPROVAL', 'APPROVED', 'SUPERSEDED', 'REJECTED') OR (submitted_by IS NOT NULL AND submitted_at IS NOT NULL AND content_digest IS NOT NULL))` | Nothing is decided that was not submitted with a digest |
| `chk_regulatory_pack_version_digest` | `CHECK (content_digest IS NULL OR content_digest ~ '^[0-9a-f]{64}$')` | |
| `chk_regulatory_pack_version_reason` | `CHECK ((status IN ('REJECTED', 'CANCELLED')) <= (status_reason IS NOT NULL) AND (status_reason IS NULL OR (char_length(status_reason) BETWEEN 1 AND 500 AND status_reason ~ '[^[:space:]]')))` | A rejection and a withdrawal say why; a returned `DRAFT` may keep the return's reason |
| `chk_regulatory_pack_version_summary` | `CHECK (char_length(change_summary) BETWEEN 1 AND 2000 AND change_summary ~ '[^[:space:]]')` | |
| `chk_regulatory_pack_version_revision` | `CHECK (parameter_revision > 0)` | Q1 |
| `chk_regulatory_pack_version_version` | `CHECK (row_version >= 0)` | |
| `ex_regulatory_pack_version_no_overlap` | `EXCLUDE USING gist (pack_id extensions.gist_uuid_ops WITH =, daterange(effective_from, effective_to, '[]') WITH &&) WHERE (status IN ('APPROVED', 'SUPERSEDED'))` | D3: approved versions of one pack never govern the same date. `V8`'s `ex_posting_rule_version_no_overlap`, scoped to the pack instead of the tenant and rule; `btree_gist` is `V6`'s, in schema `extensions` |

| Index | Definition | Justifying query |
| --- | --- | --- |
| `uq_regulatory_pack_version_open` | `UNIQUE (pack_id) WHERE status IN ('DRAFT', 'PENDING_APPROVAL')` | At most one version in preparation per pack, so two drafts cannot race to the same dates (the posting-rule lifecycle's "is there a pending version" check, made declarative) |
| `idx_regulatory_pack_version_in_force` | `(pack_id, effective_from DESC) WHERE status IN ('APPROVED', 'SUPERSEDED')` | W3's "version in force on date `d`": the first row with `effective_from <= d`, then `effective_to` checked |

**What the application role may do** (the epic: "may update only a version's lifecycle columns, so
approved content cannot change"; amended by `V68`, ADR 0060 Q18): `SELECT`, `INSERT` (the whole row,
any status: task 11.6, narrowing it to a draft's columns, is not built), and `UPDATE` on
`updated_at`, `updated_by` and `row_version` only. The nine lifecycle columns (`status`,
`status_reason`, `effective_to`, `parameter_revision`, `content_digest`, `submitted_by`,
`submitted_at`, `approved_by`, `approved_at`) are **not** updatable by the role. The services write
them through the two `SECURITY DEFINER` functions of schema `regulatory_lifecycle`
(`prepare_pack_version`, `approve_pack_version`; "As built (readiness follow-ups 3, 4 and 11)"). Not
`pack_id`, `version_number`, `proposed_by`, `effective_from` or `change_summary`. Under Q1's
decision an amend changes parameters by revision and `effective_from`/`change_summary` only by
withdrawing and proposing again. `parameter_revision` and `content_digest` are written by amend and
submission, through the function. After approval the service refuses any write, and the function
refuses any transition out of `APPROVED`, `SUPERSEDED`, `REJECTED` or `CANCELLED`. **The grant does
not make approved content immutable**, and this document does not claim it does. Before `V68` the
application role could re-point an `APPROVED` version at another `parameter_revision`, rewrite its
`content_digest` to match, and reopen a superseded predecessor; `V68` closes those writes. What
remains: it can insert a new key into an approved revision, which `uq_regulatory_parameter_key` does
not refuse because it blocks only a duplicate key, and it can insert a version whole. The epic's
"approved content cannot change" therefore holds against the application role only as **detection,
on every use and daily** (Q1):

- **On load.** When `RegulatoryPolicy` (W3) first builds a `PolicySnapshot` for a version id in a
  process (the cache is per version id and cleared on start), it recomputes the digest from the
  parameter rows of the version's `parameter_revision` and compares it, and the revision, with the
  stored `content_digest` **and** with the `APPROVE` row of
  `regulatory_pack_version_transition_log`, whose `metadata_jsonb` records the digest and the
  revision approved (that table is insert-only). Exactly one `APPROVE` row is required: none is
  `APPROVAL_RECORD_MISSING`, more than one is `APPROVAL_RECORD_AMBIGUOUS`. A mismatch refuses the
  snapshot (`regulatory.pack_version_content_mismatch`) and every consumer of that version fails
  closed. Built in #510; "As built (#510)" gives the order of the checks.
- **On a schedule, daily.** The recurring JobRunr job `regulatory-content-check` (built in #510, a
  `regulatory` job, **once a day**) runs the same check, with the same single `APPROVE` row, for
  every `APPROVED` and `SUPERSEDED` version, so a change made while a snapshot is cached, which the
  load check cannot see until the next start, is reported by the next daily run, at most a day
  later. It is not a step of `accounting-proof-sweep` (Q1: the content is not accounting's).
- #515 runs the same comparison once at the readiness gate; it is not the control. (#515,
  2026-12-20: not run. The gate ran no database; it rests on the load check and the daily job.)

The residual, named (decision O3 of #510, pinned by `PackVersionContentCheckIntegrationTests`), in
two parts. Before `V68` the first part was detected and the second was not detected at all. `V68`
(ADR 0060 Q18) prevents most of the second and leaves the rest of both, as follows.

1. **The pointer: prevented for an approved version, detected for an inserted one.** The application
   role can no longer `UPDATE` a version's `parameter_revision` or `content_digest` (`V68`), so it
   cannot re-point an approved version. It can still `INSERT` a version whole, with any status
   (task 11.6 is not built). A version inserted whole as `APPROVED`, with its parameters and one
   planted, consistent `APPROVE` row, verifies once that row exists. Without that row it is
   `APPROVAL_RECORD_MISSING`. A version promoted in place from `DRAFT`, `PENDING_APPROVAL` or
   `REJECTED` is no longer possible through the role, because it cannot `UPDATE` `status`. A forger
   holding the application role who writes a consistent `APPROVE` row defeats the check.
2. **The lifecycle: prevented through the functions.** Before `V68` the role could `UPDATE` a
   version's `status`, `effective_to`, `approved_by` and `approved_at`, so it could cancel the
   newest version and reopen its `SUPERSEDED` predecessor, which the digest check does not see.
   `V68` removes those grants. The reopen, the cancel of an approved version and any direct rewrite
   of the lifecycle columns now fail with `42501`. The role can still act through
   `regulatory_lifecycle.prepare_pack_version` and `approve_pack_version`, whose checks are the only
   guard: they refuse every transition out of `APPROVED`, `SUPERSEDED`, `REJECTED` and `CANCELLED`,
   and they refuse a start on or before the current date. Through them the role can still propose,
   submit and approve a future-dated successor with invented actor ids. That is a forgery of a
   successor, not a rewrite of the past, and it is named in "The residual, after readiness follow-up
   11" below.

The check does not re-judge content against the catalogue (decision I). Q1's option D, not chosen,
would have narrowed the grant further without closing either gap; `V68` (Q18) closes the lifecycle
gap by a different route, the grant plus the functions. No `DELETE`. Listed in
`NarrowedTablePrivileges`.

### `regulatory_parameter`

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `id`, `guid` | `UUID` | no | |
| `pack_version_id` | `UUID` | no | Owning version |
| `parameter_revision` | `INTEGER` | no | The amend revision this row belongs to (Q1) |
| `parameter_key` | `TEXT` | no | A catalogue key (D5); unknown keys are refused by the service at insert and at approval |
| `value_type` | `TEXT` | no | The catalogue's type for the key, copied so the row is self-describing: `BOOLEAN`, `INTEGER`, `DECIMAL`, `PERCENT`, `MONEY`, `MONTH_DAY`, `LANGUAGE`, `LANGUAGE_LIST`, `CURRENCY`, `TIMEZONE`, `ENUM` |
| `value` | `JSONB` | no | The value; its shape is the catalogue's, validated in code (#506) |
| `source_citation` | `TEXT` | no | Instrument and regulation number, e.g. `GN 675 of 2019, reg 46(1)` (D5); 1-500 characters. A value no instrument states cites `ADR 0060 <decision>` or `owner decision <date>`, only for a key the catalogue allows it on (Q3) |
| `created_at`, `created_by` | `TIMESTAMPTZ`, `UUID` | `created_by` yes | Insert-only, so no update columns |

| Constraint | Kind | Purpose |
| --- | --- | --- |
| `uq_regulatory_parameter_guid` | `UNIQUE (guid)` | |
| `uq_regulatory_parameter_key` | `UNIQUE (pack_version_id, parameter_revision, parameter_key)` | One value per key per revision (the epic's `UK`) |
| `fk_regulatory_parameter_version` | `FOREIGN KEY (pack_version_id) REFERENCES regulatory_pack_version (id)` | |
| `chk_regulatory_parameter_key` | `CHECK (parameter_key ~ '^[a-z][a-z0-9_]{1,63}$')` | Shape only; the closed set is code (D5) |
| `chk_regulatory_parameter_value_type` | `CHECK (value_type IN (...eleven...))` | A new type is a code release and a migration |
| `chk_regulatory_parameter_citation` | `CHECK (char_length(source_citation) BETWEEN 1 AND 500 AND source_citation ~ '[^[:space:]]')` | The E0 rule "every parameter is cited", declaratively; the service also refuses an uncited value at approval (W1) |
| `chk_regulatory_parameter_revision` | `CHECK (parameter_revision > 0)` | |

The unique key's index serves the foreign key and the policy load (every parameter of one version
and revision). No other index.

**What the application role may do** (the epic): `SELECT, INSERT` only, listed in
`NarrowedTablePrivileges`. An approved version's parameters therefore cannot be rewritten by the
application; a correction is a new version (D3).

### `regulatory_pack_version_transition_log`

Copies `gl_account_transition_log` (`V6`) except for the tenant: `id`, `guid`, `entity_id`
(`UUID NOT NULL`, `fk_regulatory_pack_version_transition_log_version` → `regulatory_pack_version
(id)`), `transition_name`, `status_from`, `status_to`, `created_at`, `created_by`, `updated_at`,
`updated_by`, `row_version`, `metadata_jsonb JSONB NOT NULL DEFAULT '{}'`, `reason TEXT`;
`uq_..._guid`, `chk_..._version`, and the index `idx_regulatory_pack_version_transition_log_entity`
`(entity_id, created_at DESC)` (`V59`). `created_by` is what
makes "the approver is not the latest submitter" answerable from data. Transitions (W1): `PROPOSE`
(log row `DRAFT` to `DRAFT` on creation, as the accounting logs record creation), `AMEND`, `SUBMIT`,
`WITHDRAW`, `RETURN`, `REJECT`, `APPROVE`, `SUPERSEDE`. `metadata_jsonb` holds ids, counts, the
digest and the `parameter_revision` (the `APPROVE` row must carry both, since the load check and
the daily step compare them), never a parameter value: values are in the version and in
`configuration_change` (W1, W4).

**What the application role may do** (the epic): `SELECT, INSERT`, in `NarrowedTablePrivileges`.

## Column definitions for the #504 table

### `configuration_change`

Not `audit_event` (D9): an append-only record of configuration writes **with** old and new values,
read under its own permission. #366's rule that `audit_event` holds no free text stands.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `id`, `guid` | `UUID` | no | |
| `organisation_id` | `UUID` | no | The tenant whose configuration changed; for a global write (a pack version, a market holiday) the `PLATFORM` organisation `00000000-0000-0000-0000-000000000000` (Q4) |
| `actor_type` | `TEXT` | no | `audit_event`'s set: `USER`, `SYSTEM`, `SERVICE_ACCOUNT`, `INTEGRATION`, `MIGRATION`, `SCHEDULER` |
| `actor_user_id` | `UUID` | yes | The writer; required when `actor_type = 'USER'` |
| `approved_by` | `UUID` | yes | The checker, where the write is an approval |
| `branch_id` | `UUID` | yes | The branch the change applies to, if any |
| `module` | `TEXT` | no | Owning module code, e.g. `regulatory`, `accounting`, `lifecycle`, `iam` |
| `entity_type` | `TEXT` | no | E.g. `REGULATORY_PACK_VERSION`, `GL_ACCOUNT`, `TENANT_SETTING` |
| `entity_id` | `UUID` | no | The aggregate changed |
| `table_affected` | `TEXT` | no | Physical table name |
| `column_affected` | `TEXT` | no | Physical column, or a catalogue key for a JSON-valued row (a tenant setting, a parameter), or the name of a child collection replaced whole (`posting_rule_leg`: `legs`, decision C) |
| `change_kind` | `TEXT` | no | `ADD`, `MODIFY`, `DELETE` (SASRA App. 7, per the epic) |
| `old_value`, `new_value` | `JSONB` | yes | The values; an SQL `NULL` value is stored as JSON `null`, so SQL `NULL` means "no side" |
| `value_masked` | `BOOLEAN` | no | `true` when the catalogue marks the value sensitive and every present side holds a mask (W4) |
| `occurred_at` | `TIMESTAMPTZ` | no | The write's transaction time |
| `request_id` | `TEXT` | yes | `X-Request-Id`, 1-128 characters; `NULL` for a background job |
| `created_at` | `TIMESTAMPTZ` | no | Append-only: no update columns, no `row_version` (the epic) |

| Constraint | Kind | Purpose |
| --- | --- | --- |
| `uq_configuration_change_guid` | `UNIQUE (guid)` | |
| `fk_configuration_change_organisation` | `FOREIGN KEY (organisation_id) REFERENCES organisation (id)` | |
| `fk_configuration_change_branch` | `FOREIGN KEY (organisation_id, branch_id) REFERENCES branch (organisation_id, id)` | As `audit_event`'s; a branch is never deleted |
| `chk_configuration_change_kind` | `CHECK (change_kind IN ('ADD', 'MODIFY', 'DELETE'))` | |
| `chk_configuration_change_sides` | `CHECK ((change_kind = 'ADD' AND old_value IS NULL AND new_value IS NOT NULL) OR (change_kind = 'MODIFY' AND old_value IS NOT NULL AND new_value IS NOT NULL) OR (change_kind = 'DELETE' AND old_value IS NOT NULL AND new_value IS NULL))` | Each kind has its sides |
| `chk_configuration_change_actor` | `CHECK (actor_type <> 'USER' OR actor_user_id IS NOT NULL)` | |
| `chk_configuration_change_actor_type` | `CHECK (actor_type IN (...six...))` | |
| `chk_configuration_change_names` | `CHECK` on `module`, `entity_type`, `table_affected`, `column_affected`: `~ '^[A-Za-z][A-Za-z0-9_.]{0,127}$'` | Identifiers, never free text |
| `chk_configuration_change_request_id` | `CHECK (request_id IS NULL OR char_length(request_id) BETWEEN 1 AND 128)` | |

No foreign key on the actor columns: the record outlives the actor.

| Index | Definition | Justifying query |
| --- | --- | --- |
| `idx_configuration_change_organisation_time` | `(organisation_id, occurred_at DESC)` | The tenant's change list, newest first, paginated |
| `idx_configuration_change_entity` | `(organisation_id, entity_type, entity_id, occurred_at DESC)` | One aggregate's history |

The table starts empty, so its indexes are created in the same transactional migration. A later
index on it, once large, follows the `V25` convention (`CONCURRENTLY`, one per migration).

**What the application role may do** (the epic): `SELECT, INSERT` only, in
`NarrowedTablePrivileges`. No deletion path exists; retention is an open item (ADR 0060
"Assumptions").

### Writing a change row (#504)

The port is `ConfigurationChangeRecorder` in `common::audit` (decision D); its implementation,
`ConfigurationChangeService`, is `MANDATORY`, so a change row joins the transaction of the write it
records and commits or rolls back with it (W4). It is never called after the commit, never opens its
own transaction, and refuses to run outside one.

- **One row per changed column**, in the order the caller lists them. A column whose normalised
  value is unchanged writes nothing (`ColumnChange.diff` returns `null`), so rewriting the same
  value records nothing, and a decimal's scale is not a change (`100` is `100.000000`).
- **Value encoding** (decision F): a string and a boolean as themselves; an integer as a JSON
  number; a decimal as its plain text without trailing zeros
  (`stripTrailingZeros().toPlainString()`), a JSON string; a UUID as its text; a date as
  `dd-MM-yyyy`, the public API format; an enum by name; a list and a string-keyed map
  recursively. Any other type is refused with a message that names the type and never the value.
- **Sides.** `ADD` has no old side and `DELETE` no new side (SQL `NULL`, the
  `chk_configuration_change_sides` shape); a present side that holds `NULL` is the JSON `null`.
- **Masking.** A column the catalogue marks sensitive stores the mask `***REDACTED***` on every
  present side, serialised from the mask and never from the raw value, and `value_masked` is `true`.
- **Never recorded:** reasons (`status_reason`, rejection and withdrawal reasons), row versions and
  the audit columns (`created_*`, `updated_*`).
- **Actor.** A null actor or the system-actor sentinel is `actor_type = 'SYSTEM'` with no user;
  otherwise `USER` with `actor_user_id`. `request_id` is the request's correlation id, `NULL` for a
  job.
- **`approved_by`** (decision E) is set on a row written by an approval act and equals the approving
  actor, who is also the actor; the maker stays in the transition log.
- **A child collection replaced whole is one row** (decision C): a posting rule version's legs are
  deleted and re-inserted on every amendment, so the set is one row with `table_affected =
  'posting_rule_leg'`, `column_affected = 'legs'`, and the ordered array of the legs keyed by
  their physical column names.
- **Times.** `occurred_at` and `created_at` are the write's transaction time
  (`DSL.currentOffsetDateTime()`), so one write's rows share it.
- **Adopters.** Tenant settings, GL accounts and posting rules are recorded by #504. Packs
  adopted in #509 (done); bindings, limits and closures adopt in #512, #508 and #507.
  **Known gap (follow-up):** `OrganisationProvisioningService.saveSettings` writes the
  `organisation_setting` rows of the initial settings (at draft creation) and of
  `DEFAULT_SETTINGS` (at approval) without recording them; those writes predate the change log and
  are not in it. Recording them is a follow-up issue.

#### #504 decisions taken on the owner's behalf (A-F)

The owner delegated these to the advisor; each is recorded here, and the alternative is the one
the advisor set aside.

- **A.** Tenant-setting audit rows keep their `before` and `after` (`settings.update`). The change
  log adds no value to `audit_event`. Alternative: strip those values now (a behaviour change to
  an existing audit contract). Follow-up: strip them later.
- **B.** Configuration text (account and rule names and descriptions, leg narratives) is stored in
  clear in the log; only catalogue-sensitive values are masked. Alternative: mask all text, which
  would make the log useless for App. 7's old-and-new-value extract.
- **C.** Posting-rule legs are ONE row (`table_affected = posting_rule_leg`,
  `column_affected = legs`). Alternative: one row per leg column per leg number, which has no
  physical leg identity to key it by.
- **D.** The recorder port lives in `common::audit`, not in a new named interface. Alternative: a
  new `configuration` named interface, which every recording module would have to depend on.
- **E.** `approved_by` is set only on approval writes: the GL `APPROVE`, and the posting-rule
  `APPROVE` and the `SUPERSEDE` it triggers. Alternative: set it on every write by the approver's
  act, which would also mark submissions.
- **F.** The value encoding is fixed (see "Value encoding" above). Alternative: serialise each
  value's Java form, which would make `100` and `100.000000` differ.

## Column definitions for the #505 table

### `tenant_data_key`

One data-encryption key (DEK) per tenant per version, stored only wrapped by the deployment
key-encryption key (KEK) behind a port (D11, W6).

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `id`, `guid` | `UUID` | no | |
| `organisation_id` | `UUID` | no | Owning tenant |
| `key_version` | `INTEGER` | no | 1-based; ciphertext stores the version it was encrypted under (W6) |
| `wrapped_key` | `BYTEA` | yes | The DEK wrapped by the KEK; never the plain key. `NULL` only once `DESTROYED` |
| `kek_reference` | `TEXT` | no | Which KEK (and KEK version) wrapped it, e.g. a secret name or a KMS key ARN; never secret material |
| `algorithm` | `TEXT` | no | The DEK's algorithm, e.g. `AES-256-GCM` |
| `status` | `TEXT` | no | `ACTIVE`, `DECRYPT_ONLY`, `DESTROYED` |
| `activated_at`, `retired_at`, `destroyed_at` | `TIMESTAMPTZ` | `activated_at` no, the others yes | When it became `ACTIVE`, `DECRYPT_ONLY`, `DESTROYED` |
| `created_at`, `created_by`, `updated_at`, `updated_by`, `row_version` | | | Convention |

| Constraint | Kind | Purpose |
| --- | --- | --- |
| `uq_tenant_data_key_guid` | `UNIQUE (guid)` | |
| `uq_tenant_data_key_version` | `UNIQUE (organisation_id, key_version)` | The epic's `UK` |
| `fk_tenant_data_key_organisation` | `FOREIGN KEY (organisation_id) REFERENCES organisation (id)` | |
| `chk_tenant_data_key_status` | `CHECK (status IN ('ACTIVE', 'DECRYPT_ONLY', 'DESTROYED'))` | |
| `chk_tenant_data_key_material` | `CHECK ((status = 'DESTROYED') = (wrapped_key IS NULL))` | Destruction removes the material (Q9) |
| `chk_tenant_data_key_wrapped_length` | `CHECK (wrapped_key IS NULL OR octet_length(wrapped_key) BETWEEN 16 AND 4096)` | Bounded |
| `chk_tenant_data_key_dates` | `CHECK ((status = 'ACTIVE' OR retired_at IS NOT NULL) AND (status <> 'DESTROYED' OR destroyed_at IS NOT NULL))` | Lifecycle recorded: W6's DEK rotation writes `retired_at` and destruction `destroyed_at`, which Q9's widened grant allows (the epic's status-only grant could not, so it would have failed even an ordinary rotation) |
| `chk_tenant_data_key_number`, `chk_tenant_data_key_version` | `CHECK (key_version > 0)`, `CHECK (row_version >= 0)` | |

| Index | Definition | Justifying query |
| --- | --- | --- |
| `uq_tenant_data_key_active` | `UNIQUE (organisation_id) WHERE status = 'ACTIVE'` | Exactly one key encrypts (W6 step 2); rotation moves the old one to `DECRYPT_ONLY` and inserts the new one in one transaction, in that order |

**What the application role may do** (Q9, widening the epic's "a column-level `UPDATE` on
`status` only"): `SELECT`, `INSERT` and `UPDATE (status, wrapped_key, kek_reference, retired_at,
destroyed_at, updated_at, updated_by, row_version)`. D11's KEK rotation re-wraps an existing row
(`wrapped_key`, `kek_reference`), W6's DEK rotation writes `retired_at`, and destruction sets
`wrapped_key` to `NULL` and writes `destroyed_at`; each is an application write under
`tenant_data_key.rotate`. No `DELETE`: a destroyed version stays as evidence that ciphertext under
it is unreadable. In `NarrowedTablePrivileges`.

#### #505 decisions taken on the owner's behalf (A-L)

The owner delegated these to the advisor; each is recorded here, and the alternative is the one
the advisor set aside.

- **A.** Sensitive tenant settings are the first adopter: `JooqOrganisationSettingsStore` encrypts a
  value written under a sensitive key, and `OrganisationSettingCiphertextSource` is the first
  `TenantCiphertextSource`. No catalogue key is sensitive yet, so the path is dormant and proven
  through the store. Alternative: defer the
  adoption until a sensitive key exists, which would leave the re-key with no real source.
- **B.** Context rule: the cipher serves tenant `X` only when the thread's explicit
  `TenantDataScope` is `X`, or, with no explicit scope, the request context's tenant is `X`. A
  platform caller acting on a tenant and a background job open the scope explicitly. Alternative:
  let any `PLATFORM` request use any tenant's key, which weakens W6 step 4.
- **C.** A version is destroyed only from `DECRYPT_ONLY`, and only while every registered source
  counts zero ciphertexts under it (`409` otherwise). Destroying a whole tenant at deprovisioning is
  a follow-up. Alternative: a forced destroy.
- **D.** KEK re-wrap is a synchronous, bounded platform route (`kek-rewrap`, at most
  `rewrap-batch-size` keys per call, answering `rewrapped` and `remaining`). It stays a person's act
  under `tenant_data_key.rotate` (W6). Alternative: a JobRunr job.
- **E.** Key creation (approval and backfill) writes no audit row: `created_by` and `created_at` are
  the evidence, and approval is already audited. Rotation, destruction, KEK re-wrap (person, `HIGH`)
  and each completed re-key (`SYSTEM`) are audited with ids and counts only. Alternative: an audit
  row per creation, which would shift every test that counts a tenant's audit rows.
- **F.** Rotation is single-actor: a person holding `tenant_data_key.rotate`, with a reason,
  never the system actor. Alternative: maker-checker, which needs a request table and so a second
  migration. **The owner may want maker-checker for a `CRITICAL` code**; this is the decision to
  confirm.
- **G.** No data-key cache. Each encrypt and decrypt reads its key row, so a destroy takes effect at
  once and no unwrapped key outlives a call; unwrapped bytes are zeroed after use. Alternative: a
  short-lived cache, which would keep a destroyed key usable for its lifetime.
- **H.** No mutation response names a field containing the token `key` (`version`, not
  `key_version`): `SafeReplayResponse` refuses to persist a replay body with such a field.
- **I.** A tenant with no active key cannot rotate (`409 data_keys.no_active_key`); the maintenance
  job creates the missing version 1. Alternative: rotation creates the first version, which would
  hide a backfill failure.
- **J.** Eligible tenants for a key (backfill and rotation) are `PROVISIONING`, `ACTIVE`,
  `SUSPENDED` and `DEPROVISIONING`; never the `PLATFORM` organisation, and never a `DRAFT` tenant.
- **K.** The audit ratchet: `tenant_data_key.rotate` maps to the action of the same name, emitted at
  a real `auditService` call site through `TenantDataKeyAuditActions`. `MAXIMUM_PENDING_ENFORCEMENT`
  stays at 2.
- **L.** Telemetry is two Micrometer counters: `finaxis.data_keys.operations` (tag `operation`:
  `create`, `rotate`, `destroy`, `rewrap`, `rekey`) and `finaxis.data_keys.reencrypted` (tag
  `source`). Neither carries an organisation id, a version or a value. Alternative: a tag per
  tenant, which would make the series unbounded.

## Column definitions for the #507 tables

### `market_public_holiday`

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `id`, `guid` | `UUID` | no | |
| `market_code` | `CHAR(2)` | no | `regulatory_pack.market_code`'s rule |
| `holiday_date` | `DATE` | no | |
| `name` | `TEXT` | no | 1-200 characters; English (W7's default; a translated name is the frontend's) |
| `source_citation` | `TEXT` | no | The instrument or gazette notice, 1-500 characters (Q7) |
| `status` | `TEXT` | no | `ACTIVE` or `CANCELLED` (Q7) |
| `created_at`, `created_by`, `updated_at`, `updated_by`, `row_version` | | | Convention |

Constraints: `uq_market_public_holiday_guid`; `chk_market_public_holiday_market` (`^[A-Z]{2}$`);
`chk_..._name`, `chk_..._citation` (bounded, not blank); `chk_..._status`; `chk_..._version`. Index:
`uq_market_public_holiday_date`, `UNIQUE (market_code, holiday_date) WHERE status = 'ACTIVE'` (the
epic's `UK`), which also answers "is `d` a holiday in market `m`" and a range of dates.

**What the application role may do** (decided here): `SELECT`, `INSERT`, `UPDATE (status, name,
updated_at, updated_by, row_version)`. No `DELETE`: a holiday a past due date relied on is kept
(`CANCELLED`), and a cancellation is recorded in `configuration_change` with its old value. Writes
come only from platform routes (D1's rule for global data). In `NarrowedTablePrivileges`.

### `business_calendar_closure`

A tenant (or one branch) closed on a date, proposed by one person and approved by another (the
epic: "maker-checker"), in `V53`'s shape.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `id`, `guid` | `UUID` | no | |
| `organisation_id` | `UUID` | no | |
| `branch_id` | `UUID` | yes | `NULL` closes the whole tenant |
| `branch_key` | `UUID` | no | Generated `COALESCE(branch_id, '00000000-0000-0000-0000-000000000000')` `STORED`, `V40`'s device, so the unique indexes treat the tenant-wide closure as one value |
| `closure_date` | `DATE` | no | |
| `reason` | `TEXT` | no | Why, 1-500 characters, not blank |
| `status` | `TEXT` | no | `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`, `CANCELLED` (Q8) |
| `proposed_by`, `proposed_at` | `UUID`, `TIMESTAMPTZ` | no | |
| `decided_by`, `decided_at`, `decision_reason` | `UUID`, `TIMESTAMPTZ`, `TEXT` | yes | `V53`'s decision columns |
| `cancelled_by`, `cancelled_at`, `cancellation_reason` | `UUID`, `TIMESTAMPTZ`, `TEXT` | yes | The cancellation of an approved closure (Q8) |
| `created_at`, `created_by`, `updated_at`, `updated_by`, `row_version` | | | Convention |

Constraints: `uq_..._guid`; `uq_business_calendar_closure_organisation_id`
`UNIQUE (organisation_id, id)`; `fk_business_calendar_closure_organisation`;
`fk_business_calendar_closure_branch` `(organisation_id, branch_id)` →
`branch (organisation_id, id)`; `chk_..._branch_not_nil` (`branch_id` is never the all-zero UUID);
`chk_..._status`; `chk_..._decision` (recorded whole exactly when not `PENDING`);
`chk_..._second_actor` (`status NOT IN ('APPROVED', 'REJECTED', 'CANCELLED') OR decided_by <>
proposed_by`); `chk_..._cancelled_by_other` (`status <> 'CANCELLED' OR cancelled_by <>
proposed_by`, Q8's rule: for a `CANCELLED` row `decided_by` is the approver, so the canceller needs
its own check); `chk_..._withdrawn_by_proposer`; `chk_..._decision_reason` (a rejection and only a
rejection, 1-500); `chk_..._reason`; `chk_..._cancellation` (recorded whole exactly when
`CANCELLED`, with a reason); `chk_..._version`.

| Index | Definition | Justifying query |
| --- | --- | --- |
| `uq_business_calendar_closure_approved` | `UNIQUE (organisation_id, branch_key, closure_date) WHERE status = 'APPROVED'` | One approved closure per scope and date; the calendar's "is `d` closed for branch `b`" reads it for `b` and for the all-zero key |
| `uq_business_calendar_closure_pending` | `UNIQUE (organisation_id, branch_key, closure_date) WHERE status = 'PENDING'` | One pending request per scope and date |

**What the application role may do** (decided here): `SELECT`, `INSERT`, `UPDATE (status,
decided_by, decided_at, decision_reason, cancelled_by, cancelled_at, cancellation_reason,
updated_at, updated_by, row_version)`. Who proposed which date for which scope, and why, cannot be
rewritten. No `DELETE`. In `NarrowedTablePrivileges`.

### As built (#507)

`V62` builds the two tables and the four permissions; the `lifecycle` part of D13 (the calendar
service, the routes and the `BusinessCalendar` port) is built with no further migration. Where the
built rules fix what the text above leaves open, one line per decision taken on the owner's
behalf (A-N):

- **A.** The schema is as drawn, with no transition log. The closure's edges are guarded
  `UPDATE ... WHERE status = <from>`, the CHECKs and the service (`V53`/`V56`'s shape).
- **B.** Closure edges: propose (`business_calendar.propose`, date after the business date);
  approve and reject (`business_calendar.approve`, not the proposer); withdraw
  (`business_calendar.propose`, the proposer only); cancel an `APPROVED` closure
  (`business_calendar.approve`, not the proposer, Q8).
- **C.** The four codes are the ERD's plan, not the issue's `calendar.view`/`calendar.manage`.
  `market_holiday.manage` requires the TENANT view, which `PLATFORM_SUPER_ADMIN` holds through
  `V23`; no `market_holiday.view` is added, so `…011` stays free for #508.
- **D.** The market and the weekend come from `CalendarProfileSource`. As built for readiness
  follow-up 3 (ADR 0060 Q16), `RegulatoryCalendarProfileSource` reads the market from the tenant's
  binding on its business date (`TenantRegulatoryBindings.marketOf`) and the weekend from
  `RegulatoryPolicy.forTenant(...).weekendDays()`. A tenant with no binding, or no business date,
  keeps the organisation's country and Saturday-Sunday. A bound tenant whose version in force omits
  `weekend_days` (every version 1, before 2027-01-01) keeps Saturday-Sunday with the pack's market.
  Any other policy refusal propagates. The version is resolved on the business date, not on the date
  asked. Since `V66` (Q16) version 2 holds `weekend_days` (Saturday and Sunday), so the stand-in and
  the pack's own value agree for every seeded pack; see "As built (readiness follow-ups 3, 4 and
  11)".
- **E.** `isBusinessDay` is false on a weekend day, an `ACTIVE` holiday of the market, an `APPROVED`
  tenant closure, or an `APPROVED` closure of the given branch. `branch = null` reads tenant-wide
  closures only. `nextBusinessDay` and `previousBusinessDay` are strictly after and before the
  date. No `BusinessDayConvention` is applied. A branch outside the tenant is a 404.
- **F.** One read per call over a 370-day window (holidays and closures in two range queries,
  then `BusinessDayRule` in memory). No business day in the window is a 409
  `lifecycle.business_calendar_no_business_day`.
- **G.** Dates are calendar dates. Nothing reads a clock or converts a zone; a holiday is the
  market's local date, a closure the tenant's business calendar date, and a branch's own zone is
  ignored.
- **H.** A closure's date is strictly after the tenant's business date at propose, approve and
  cancel. Approve and cancel lock the closure row, then the business date `FOR SHARE`. No business
  date is a 409 `lifecycle.business_calendar_business_date_missing`.
- **I.** A holiday is created, and cancelled, only for a date after the later of UTC today plus one
  day and the greatest business date of a tenant in its market. A rename is free while `ACTIVE`.
- **J.** The market is an ISO 3166-1 alpha-2 code from `Locale.getISOCountries()`, never `ZZ`
  (422 `lifecycle.market_holiday_market_invalid`).
- **K.** A closure's propose checks the branch or tenant permission. Decisions name only a closure
  id and use the authorised combined lookup (ADR 0030 points 5 and 6). Reads are target-aware.
- **L.** Audit rows hold identifiers, `status`, `scope`, `marketCode` and `reasonLength`, never a
  date, name, citation or reason. The change rows hold the values (`ADD` at creation and proposal,
  `MODIFY` after). Reasons are never recorded. Holiday rows are under the `PLATFORM` organisation.
- **M.** A refused second-person act is audited `DENIED` through `recordIndependently`.
- **N.** No meter, property or job. The business-date advance is unchanged.

Dates are bounded to years 1 to 9999. A query date outside it is a 400 `invalid_parameter`, and a
body date a 422 `lifecycle.business_calendar_date_out_of_range`. The `BusinessCalendar` port has no
web caller, so `accounting` can never use it (`lifecycle` depends on `accounting`).

The pull request of #507 put eight questions to the owner, confirmed as built on 2026-12-23
(#527): Saturday-Sunday while a pack names no weekend (since seeded by `V66`); a back-dated holiday
stays refused; no non-admin bundle holds a calendar code; a holiday cancel and a closure withdrawal
collect no reason; holiday change rows are under `PLATFORM` with no route that reads them (a later
platform read route is recommended and not built); `lifecycle` depends on `accounting`, so where
the port is exposed is decided before its first consumer; a closure of a branch that is not
`ACTIVE` is allowed; and a closed day still advances the business date.

## Column definitions for the #508 table

### `authority_limit`

The largest amount a role or a user may approve for one operation class (D10, W5). Opt-in: with no
approved row for a class, behaviour is unchanged.

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `id`, `guid` | `UUID` | no | |
| `organisation_id` | `UUID` | no | |
| `subject_type` | `TEXT` | no | `ROLE` or `USER` |
| `role_id` | `UUID` | yes | Set exactly when `ROLE` |
| `user_id` | `UUID` | yes | Set exactly when `USER`; a `user_account` (global) who is a member of the tenant (service rule) |
| `subject_key` | `UUID` | no | Generated `COALESCE(role_id, user_id)` `STORED`, for the exclusion constraint |
| `operation_class` | `TEXT` | no | `JOURNAL_APPROVE`, `JOURNAL_REVERSE` in E0 (W5); E4 adds `CASH_TRANSFER`, `TELLER_RECEIPT` and `TELLER_PAYOUT` (ADR 0067), and E6 adds its own. The closed set is a code enum |
| `currency_code` | `CHAR(3)` | no | The currency `max_amount` is in: the tenant's functional currency, the act's functional amount being compared (Q11) |
| `max_amount` | `NUMERIC(23, 6)` | no | `>= 0`, the ledger's money scale |
| `effective_from`, `effective_to` | `DATE` | `effective_to` yes | Business dates, inclusive |
| `status` | `TEXT` | no | `PENDING`, `APPROVED`, `REJECTED`, `WITHDRAWN`, `SUPERSEDED` (`V53`'s rate set) |
| `proposed_by`, `proposed_at`, `decided_by`, `decided_at`, `decision_reason` | | `decided_*`, reason yes | `V53`'s decision columns |
| `created_at`, `created_by`, `updated_at`, `updated_by`, `row_version` | | | Convention |

Constraints: `uq_..._guid`; `uq_authority_limit_organisation_id`; `fk_authority_limit_organisation`;
`fk_authority_limit_role` `(organisation_id, role_id)` → `role (organisation_id, id)` (a limit
cannot name another tenant's role); `fk_authority_limit_user` `(user_id)` → `user_account (id)`;
`chk_authority_limit_subject` (`(subject_type = 'ROLE' AND role_id IS NOT NULL AND user_id IS NULL)
OR (subject_type = 'USER' AND user_id IS NOT NULL AND role_id IS NULL)`);
`chk_authority_limit_operation_class` (`^[A-Z][A-Z0-9_]{1,63}$`, shape only);
`chk_authority_limit_currency` (`^[A-Z]{3}$`); `chk_authority_limit_amount` (`max_amount >= 0`);
`chk_authority_limit_window`; `chk_authority_limit_superseded_closed` (a superseded row has an
`effective_to`); the `V53` decision, second-actor, withdrawal and decision-reason CHECKs;
`chk_..._version`; and

`ex_authority_limit_no_overlap`:

```sql
EXCLUDE USING gist (
    organisation_id extensions.gist_uuid_ops WITH =,
    subject_key extensions.gist_uuid_ops WITH =,
    operation_class extensions.gist_text_ops WITH =,
    currency_code extensions.gist_bpchar_ops WITH =,
    daterange(effective_from, effective_to, '[]') WITH &&
) WHERE (status IN ('APPROVED', 'SUPERSEDED'))
```

One approved limit per subject, class and
currency on any date. Approving a successor closes the predecessor's `effective_to` the day before
and supersedes it, as a pack version does. Service rule: **a successor starts strictly after the
start of the limit it supersedes**, refused by name
(`iam.authority_limit_starts_before_predecessor`, built) before `chk_authority_limit_window`
could fail with `23514`. The refusal code is built (`AuthorityLimitErrors`).

| Index | Definition | Justifying query |
| --- | --- | --- |
| `uq_authority_limit_pending` | `UNIQUE (organisation_id, subject_key, operation_class, currency_code) WHERE status = 'PENDING'` | One request in flight per subject, class and currency |
| `idx_authority_limit_lookup` | `(organisation_id, operation_class, subject_key, effective_from DESC) WHERE status IN ('APPROVED', 'SUPERSEDED')` | W5's check: the limits in force for the actor's user id and role ids on the business date |

**What the application role may do** (decided here): `SELECT`, `INSERT`, `UPDATE (status,
effective_to, decided_by, decided_at, decision_reason, updated_at, updated_by, row_version)`. The
subject, class, currency, amount and start cannot be rewritten; a change is a successor. No
`DELETE`. In `NarrowedTablePrivileges`.

### As built (#508)

`V63` builds the table and the three permissions. The port (`common::authority`), the resolver,
the maker-checker service, the two adopters and the six routes are built with no further
migration. Where the built rules fix what the text above leaves open, one line per decision taken
on the owner's behalf (the plan's decisions A-R):

- **A.** The schema is as drawn, with no transition log and no FSM. Edges are guarded
  `UPDATE ... WHERE status = 'PENDING'`, the CHECKs and the service (`V53`'s shape).
- **B.** The port lives in `common::authority` (`AuthorityLimits`, `AuthorityLimitQuery`,
  `AuthorityLimitOutcome`, `AuthorityOperationClass`). `iam` implements it, and `accounting` and
  `iam` list `common::authority` in `allowedDependencies`.
- **C.** Outcomes are `WITHIN`, `OVER` and `NONE_CONFIGURED`. Only `OVER` refuses. An actor with no
  applicable limit proceeds (open item 8, O2).
- **D.** Amounts are `BigDecimal` at `NUMERIC(23, 6)`, never minor units. The wire form is the
  decimal string `^\d{1,17}(\.\d{1,6})?$`, and comparison is `compareTo(limit) <= 0`, so `100`
  equals `100.000000`. A response is the read-back of the stored row, so `max_amount` is always
  at the stored scale (six decimals, for example `250000.000000`).
- **E.** The currency is the functional one only. A proposal's `currency_code` must equal
  `organisation.base_currency_code` (422 `iam.authority_limit_currency_not_functional`). The
  resolver refuses any other currency as a programming error.
- **F.** There is no branch column, so a user limit applies everywhere. A role counts when the
  actor's membership, assignment and role are all `ACTIVE` and the assignment is `TENANT`-scope, or
  `BRANCH`-scope on the act's branch while that branch is `ACTIVE`. An act with no branch counts
  `TENANT`-scope assignments only. Roles are not filtered by the act's permission (open item 11,
  O5).
- **G.** The date is the tenant's business date, read inside the act's transaction with no lock. No
  business date gives `NONE_CONFIGURED`; a proposal with no business date is a 409
  `iam.authority_limit_business_date_missing`.
- **H.** `AuthorityLimits.check` is `MANDATORY`, joins the act's transaction and takes no blocking
  lock on limit rows. The limit administration acts (propose, approve, reject, withdraw) run at
  the default isolation and never at `SERIALIZABLE`, so a limit decision never aborts a guarded
  act with a serialization failure (PostgreSQL tracks a read-write conflict only between two
  `SERIALIZABLE` transactions); the act is judged on its own snapshot.
- **I.** Manual-journal approval checks under the draft's header lock, after the maker and branch
  checks and before `post`, on the sum of the debit lines' functional amounts as declared on the
  draft, scoped to the draft's branch (open item 10, O4). Reversal checks under the original's
  advisory lock, after reversibility, the maker check and the date check, and before the replay
  branch, on `original.totalDebitFunctional`, scoped to the original's branch (open items 12 and
  14, O6 and O8).
- **J.** The refusal is `accounting.authority_limit_exceeded` (403), through
  `AccountingControls.refuse`. Its `DENIED` row carries `operationClass` (`ENUMERATION_NAME`) and
  never the amount, the limit or the currency. `RejectionReason` maps it to `OTHER`.
- **K.** Propose gives `PENDING`. Approve and reject need `authority_limit.approve` and a
  different person from the proposer. Withdraw is the proposer's alone. `effective_from` is on or
  after the business date at propose, and at approve (read `FOR SHARE` after the row lock).
  `effective_to`, when set, is not before `effective_from`. Approval supersedes the latest-starting
  `APPROVED` row of the same subject, class and currency whose window reaches the successor's
  start: its `effective_to` becomes the day before, and its status `SUPERSEDED`. A successor must
  start strictly after that row's start (`iam.authority_limit_starts_before_predecessor`, refused at
  propose and at approve). No act ends a limit without a successor (open item 9, O3). See open
  item 13 (O7) on a successor that starts on the business date.
- **L.** The self rule (Q12): proposing or approving a limit on the caller, or on a role the caller
  holds `ACTIVE` at any scope, also needs `user.assign_self` tenant-wide (a named 403). At approve
  the role row is locked `FOR NO KEY UPDATE` before its holders are read. A refusal is audited
  `DENIED` with `iam.authority_limit_self_requires_assign_self` before it is raised. Reject and
  withdraw take no self rule.
- **M.** A `ROLE` limit names a role of the tenant: an unknown one is a 404, an `ARCHIVED` one a 409
  `iam.authority_limit_role_archived`, and a `DISABLED` one is allowed. A `USER` limit names a user
  with a membership in the tenant that is not `REVOKED` (422
  `iam.authority_limit_user_not_member`). The `PLATFORM` organisation is refused (403
  `iam.authority_limit_platform_organisation`). **Subject validity is checked at propose only and
  is not re-run at approval.** The resolver counts only `ACTIVE` roles and `ACTIVE` memberships,
  so an archived role or a revoked membership stops governing on its own, without a re-check.
- **N.** The three permissions are held by the administrators only (V23's rule). No non-admin
  bundle holds any of them, `ACCOUNTING_APPROVER` included (Q12), and
  `OrganisationBootstrapDefaults` is unchanged. Both mutations are `HIGH`, and each has an audit
  call site (`HighRiskOperationAuditCoverageTests`).
- **O.** One `HIGH` audit row per act (`authority_limit.propose`, `.approve`, `.reject`,
  `.withdraw`, resource `AUTHORITY_LIMIT`). Its metadata is `status`, `subjectType` and
  `operationClass`, plus `supersededLimitId` on an approval that superseded one and `reasonLength`
  on a rejection. `subjectUserId` is the typed field (V29) of a `USER` limit. No amount, currency or
  date is written. The change rows (`configuration_change`, module `iam`, entity
  `AUTHORITY_LIMIT`) hold the values: `ADD` on a proposal, `MODIFY` of `status` on each later act,
  and on a supersession `MODIFY` of the predecessor's `effective_to` and `status`. `approved_by`
  is set on every row an approval writes. Reasons are never recorded.
- **P.** Reads are tenant-wide under `authority_limit.view`: a paged list, newest first, filtered
  by `subject_type`, `role_id`, `user_id`, `operation_class` and `status`, and a detail of any
  status. Both are `@GatedRead` methods.
- **Q.** The limit routes are `@IdempotentMutation(scope = TENANT)` in `iam`'s default transaction
  mode. The adopters' routes are unchanged (`SERIALIZABLE`). A refused act commits no idempotency
  record, so the same key succeeds once the cause is removed.
- **R.** No meter, property, job or catalogue key was added. `authority_limits_required` stays
  with #510 and #511. The refusal precedes the engine, so no new financial write path exists and
  `FinancialTransactionAtomicityFixture` gains no probe.

The catalogue is now 110 codes, 109 `ACTIVE`; the E0 block is `…001`-`…013`. The six routes are
`/api/v1/tenant/authority-limits` (see `docs/api/foundation-api.md`).

## Column definitions for the #512 table

### `organisation_regulatory_binding`

A tenant's binding to a pack, not a version (D4); the version is resolved by date (W3).

| Column | Type | Null | Meaning |
| --- | --- | --- | --- |
| `id`, `guid` | `UUID` | no | |
| `organisation_id` | `UUID` | no | |
| `pack_id` | `UUID` | no | The pack; its `market_code` equals the organisation's `country_code` and is in `finaxis.deployment.markets` (D2, D8; service) |
| `effective_from` | `DATE` | yes | First business date bound. A pack-change request carries its future date from the request. A tenant draft's binding has none while `PENDING_APPROVAL` (the opening business date is set at tenant approval, W2) and keeps none if it ends `REJECTED` or `WITHDRAWN` with its draft |
| `effective_to` | `DATE` | yes | Last date; set to the day before a successor's start when the successor is approved |
| `status` | `TEXT` | no | `PENDING_APPROVAL`, `ACTIVE`, `ENDED`, `REJECTED` (the epic), `WITHDRAWN` (Q5's sub-question: a tenant-draft binding closed by its requester) |
| `requested_by`, `requested_at` | `UUID`, `TIMESTAMPTZ` | no | |
| `approved_by` | `UUID` | yes | The checker (the epic's column); also the rejecter. `NULL` for `WITHDRAWN`: the withdrawer is the requester, by the service rule, recorded in the audit and configuration-change rows |
| `decided_at`, `decision_reason` | `TIMESTAMPTZ`, `TEXT` | yes | When it left `PENDING_APPROVAL`, withdrawal included; a rejection's reason |
| `created_at`, `created_by`, `updated_at`, `updated_by`, `row_version` | | | Convention |

Constraints: `uq_..._guid`; `uq_organisation_regulatory_binding_organisation_id`;
`fk_..._organisation`; `fk_..._pack` → `regulatory_pack (id)`;
`chk_..._status` (the five statuses); `chk_..._dated` (`status IN ('PENDING_APPROVAL',
'REJECTED', 'WITHDRAWN') OR effective_from IS NOT NULL`: a tenant-draft binding rejected or
withdrawn with its draft never had a date); `chk_..._window`; `chk_..._ended_closed` (`status <>
'ENDED' OR effective_to IS NOT NULL`); `chk_..._decision` (`((status = 'PENDING_APPROVAL') =
(decided_at IS NULL)) AND ((status IN ('ACTIVE', 'ENDED', 'REJECTED')) = (approved_by IS NOT
NULL))`: a decision is dated whenever the row leaves `PENDING_APPROVAL`, and has a checker unless
it was a withdrawal, which has none); `chk_..._second_actor` (`approved_by IS NULL OR approved_by
<> requested_by`, which a withdrawal satisfies by having no checker); `chk_..._decision_reason` (a
rejection and only a rejection, 1-500); `chk_..._version`; and

`ex_organisation_regulatory_binding_in_force`: `EXCLUDE USING gist (organisation_id
extensions.gist_uuid_ops WITH =, daterange(effective_from, effective_to, '[]') WITH &&) WHERE
(status IN ('ACTIVE', 'ENDED'))`: one binding in force per organisation per date (the epic). An
`ACTIVE` binding may start in the future (W2's pack change). "Never retroactive" binds **a
successor binding** (a pack change): the service refuses one that starts on or before the tenant's
business date. **An initial binding** (no binding in force before it) starts on the tenant's
current business date: the opening business date for a new tenant (W2), or the business date at
which an operator binds an existing tenant (Q6).

**When the tenant draft does not go ahead** (ADR 0060, W2's consequences): a rejected tenant draft
moves its `PENDING_APPROVAL` binding to `REJECTED` (rejected by the tenant's checker,
`effective_from` still `NULL`, which `chk_..._dated` admits); a draft returned to its maker keeps
its binding `PENDING_APPROVAL`; a draft amended to name another pack cannot re-point the row
(`pack_id` is not in the grant), so the binding's requester moves it to `WITHDRAWN` (no checker,
`decided_at` set, `effective_from` still `NULL`) and a new `PENDING_APPROVAL` binding names the new
pack, in the amendment's transaction (Q5's sub-question; `uq_..._pending` admits the new row once
the old one has left `PENDING_APPROVAL`). Only a tenant-draft binding is withdrawn: a pending
pack-change request is rejected (Q5). Who may change the pack of a draft amended by someone other
than its maker is an open item of ADR 0060.

| Index | Definition | Justifying query |
| --- | --- | --- |
| `uq_organisation_regulatory_binding_pending` | `UNIQUE (organisation_id) WHERE status = 'PENDING_APPROVAL'` | One change request at a time |
| `idx_organisation_regulatory_binding_in_force` | `(organisation_id, effective_from DESC) WHERE status IN ('ACTIVE', 'ENDED')` | W3 step 2 |

**What the application role may do** (decided here): `SELECT`, `INSERT`, `UPDATE (status,
effective_from, effective_to, approved_by, decided_at, decision_reason, updated_at, updated_by,
row_version)`. `effective_from` is in the grant only because a draft tenant's binding learns its
date at approval; the service writes it on that transition alone. The tenant and the pack cannot be
rewritten. No `DELETE`. In `NarrowedTablePrivileges`.

## As built (#509)

`V59` holds the schema, and #509 adds no migration. The lifecycle, the two services, the change
rows, the audit rows and the permission port are built as application services. **No route exists
until #513.** Where the built rules fix what the text above leaves open, one entry per decision of
the #509 implementation plan (A to Q):

- **A.** Placement. The transition enum, the aggregate and `RegulatoryPackVersionLifecycle.GRAPH`
  are in `regulatory.domain`. The services are in `regulatory.application.packs`: two, the proposal
  service and the decision service, not one. `PROPOSE` and `AMEND` are `DRAFT` to `DRAFT`, so each
  is a row of the log.
- **B.** The port is `regulatory.RegulatoryPermissionGuard`. `iam` implements it in
  `RegulatoryPermissionGuardAdapter` through `requirePermissionWithViews` at
  `PlatformOrganisation.ID`. `regulatory` depends on `common::audit`, `common::context` and
  `common::persistence`; `iam` depends on `regulatory`.
- **C.** Propose, amend, submit and withdraw need `regulatory_pack.propose`. Return, reject and
  approve need `regulatory_pack.approve`. The check runs first, before any lookup, so an unknown id
  answers the named 403 to a caller without the code. A system actor passes the port and is then
  refused (`regulatory.pack_version_system_actor`, audited `DENIED`).
- **D.** Amend, submit and withdraw are the author's alone. Return, reject and approve are refused
  to the author first, then to the submitter, each audited `DENIED`. The author and submitter are
  read under the version's `FOR UPDATE` lock, after the transition is found legal.
- **E.** Return, reject and withdraw need a reason of 1 to 500 code points. The change summary is
  present and at most 2000 code points. A reason goes to the log's `reason` and to `status_reason`,
  never to an audit or change row.
- **F.** `PackVersionLimits.MAX_PARAMETERS` is 100, checked before the catalogue at propose and
  amend (42 keys today).
- **G.** The catalogue (`RegulatoryParameterCatalog.checkVersion(...).requireValid()`) runs at
  propose, amend, submit and approve. Submit and approve read the stored rows, so a canonical value
  comes from the catalogue, never from jsonb's key order. An amend whose validated set equals the
  stored one writes nothing and returns the version unchanged.
- **H.** `PackVersionDigest.of` is the lower-case hex SHA-256 of the canonical document (see "The
  digest's canonical form" below). It is computed at submit and recomputed at approve. A mismatch is
  409 `regulatory.pack_version_content_mismatch`, audited `DENIED`.
- **I.** The current date is the later of the UTC date and the greatest `business_date` of any
  tenant whose `country_code` is the market (`JooqMarketBusinessDates`). Propose, submit and approve
  refuse an `effective_from` that is not after it. This is the superset of ADR 0060 Q2 (O2): it
  reads every tenant of the market, not only the bound ones. #512 narrowed it to the tenants bound
  to the pack (its decision P, "As built (#512)").
- **J.** Approve runs: version `FOR UPDATE`, legal transition, person, checker, pack `FOR SHARE`
  and `ACTIVE`, catalogue over stored rows, digest, current date, predecessor `FOR UPDATE`, the
  start and contiguity checks, supersede the predecessor, approve. The predecessor is closed before
  the approval is written, because `ex_regulatory_pack_version_no_overlap` is not deferrable.
- **K.** The store translates three constraint names into 409s:
  `uq_regulatory_pack_version_number` (`number_taken`), `uq_regulatory_pack_version_open`
  (`in_preparation`) and `ex_regulatory_pack_version_no_overlap` (`dates_overlap`). Any other
  database error is rethrown. The services pre-check the same conditions, so the translation is the
  race backstop, not a 500.
- **L.** No migration. `updateLifecycle` refuses any change to an `APPROVED` version other than
  `SUPERSEDED` with its `effective_to`, and refuses every change to a `SUPERSEDED`, `REJECTED` or
  `CANCELLED` version. `RegulatoryParameterStore.insertAll` takes the version `FOR SHARE` and
  refuses one that is not `DRAFT`. `updateLifecycle` is also conditional on `row_version` and
  `status` (`stale`). `PackVersionWritePathRuleTests` confines the writers to
  `PackVersionTransitions` and the two services.
- **M.** Every act is audited at `HIGH` as `regulatory_pack_version.<transition>`, through
  `lifecycleTransitionCommand`, with the metadata keys listed in
  `docs/architecture/audit-logging.md` ("Regulatory pack versions (#509)"). Only WITHDRAW adds
  `reasonLength` (the reason's length in code points, never its text); RETURN, REJECT and WITHDRAW
  keep the reason in the log's `reason` and `status_reason` alone. A refusal is audited `DENIED`
  with its code as `reason` and `packId` as metadata. No row carries a value, citation, reason,
  digest or summary.
- **N.** Transition-log metadata: PROPOSE `{versionNumber, parameterRevision, parameterCount}`;
  AMEND `{parameterRevision, parameterCount}`; SUBMIT `{contentDigest, parameterRevision}`; APPROVE
  `{contentDigest, parameterRevision, supersededVersionId?}`; SUPERSEDE `{supersededBy}`; RETURN,
  REJECT and WITHDRAW none. Reasons are kept only in the log's `reason`.
- **O.** One change row per table per act, under `PlatformOrganisation.ID`, module `regulatory`,
  entity type `REGULATORY_PACK_VERSION`. The table is below.
- **P.** Test reservations: regulator `R509`; `effective_from` in the years 2041 to 2047; licence
  classes built from a prefix and an `AtomicInteger`. Assertions filter by version id, pack id or
  `resource_id`, and a change row's `old_value` and `new_value` are compared parsed, since jsonb
  reorders keys. Markets `XC`, `XD` and `XH` are each shared by two test classes. A pack's identity
  is (market, regulator, licence class), so the two classes of a market never collide, but they do
  not have disjoint years: `XC` is 2043 in both `PackVersionProposalServiceIntegrationTests` (`P5A`
  licence classes) and `PackVersionProposalRefusalsIntegrationTests` (`P5R`); `XD` is 2044 in both
  `PackVersionDecisionServiceIntegrationTests` (`P5D`, and a `TIER3A` pack under `R5D`) and
  `PackVersionDecisionRefusalsIntegrationTests` (`P5E`); `XH` is 2047 in both
  `PackVersionStoreGuardIntegrationTests` (regulator `R5H`, `P5H` licence classes) and
  `PackVersionChangeRowIntegrationTests` (regulator `RC` plus a tag, `TIER3A`). The isolation is by
  licence class or regulator. A test that moves a market's business date (`XC`, `XD`) puts it back
  with `PackVersionTestSupport.withBusinessDate`, which restores it even when the block throws.
- **Q.** The refusal vocabulary is `RegulatoryPackVersionErrors`, below.

### Errors

| Code | Class (status) | `DENIED` |
| --- | --- | --- |
| `regulatory.pack_not_found` | `ResourceNotFoundException` (404) | no |
| `regulatory.pack_retired` | `ConflictException` (409) | no |
| `regulatory.pack_version_not_found` | `ResourceNotFoundException` (404) | no |
| `regulatory.pack_version_transition_not_allowed` | `ConflictException` (409) | no |
| `regulatory.pack_version_stale` | `ConflictException` (409) | no |
| `regulatory.pack_version_in_preparation` | `ConflictException` (409) | no |
| `regulatory.pack_version_number_taken` | `ConflictException` (409) | no |
| `regulatory.pack_version_dates_overlap` | `ConflictException` (409) | no |
| `regulatory.pack_version_not_contiguous` | `ConflictException` (409) | no |
| `regulatory.pack_version_content_mismatch` | `ConflictException` (409) | yes |
| `regulatory.pack_version_starts_before_predecessor` | `InvalidOperationException` (422) | no |
| `regulatory.pack_version_effective_from_not_future` | `InvalidOperationException` (422) | no |
| `regulatory.pack_version_too_many_parameters` | `InvalidOperationException` (422) | no |
| `regulatory.pack_version_change_summary_invalid` | `InvalidOperationException` (422) | no |
| `regulatory.pack_version_reason_required` | `InvalidOperationException` (422) | no |
| `regulatory.pack_version_reason_too_long` | `InvalidOperationException` (422) | no |
| `regulatory.pack_version_system_actor` | `ForbiddenOperationException` (403) | yes |
| `regulatory.pack_version_not_author` | `ForbiddenOperationException` (403) | yes |
| `regulatory.pack_version_checker_is_author` | `ForbiddenOperationException` (403) | yes |
| `regulatory.pack_version_checker_is_submitter` | `ForbiddenOperationException` (403) | yes |

Also raised: `MissingPermissionException` (403, `Missing permission: <code>.`) from the port, and
the catalogue's own codes (`RegulatoryParameterErrors`, 422) from `requireValid()`. Every detail is
fixed text, with no value, citation, reason or digest.

### Change rows (decision O)

| Act | `regulatory_pack_version` | `regulatory_parameter` (`column_affected` = key) |
| --- | --- | --- |
| PROPOSE | six columns ADDED (below) | every key ADDED |
| AMEND | `parameter_revision` MODIFIED | the difference from the previous revision |
| SUBMIT | `status`, `content_digest` MODIFIED | none |
| RETURN | `status`, `content_digest` MODIFIED (to null) | none |
| REJECT | `status` MODIFIED | none |
| WITHDRAW | `status` MODIFIED | none |
| APPROVE | `status` MODIFIED, `approved_by` set | the predecessor difference, `approved_by` set |
| SUPERSEDE | predecessor: `status`, `effective_to` MODIFIED, `approved_by` set | none |

PROPOSE's six columns are `pack_id`, `version_number`, `effective_from`, `change_summary`, `status`
and `parameter_revision`. `effective_to` is written on a supersession only when it changes, and an
approval's parameter difference is all ADDED for a first version. Every row of an approval or a
supersession carries `approved_by`.

A value is converted by `JsonValues` before the recorder sees it: text is a `String`, an integer a
`Long`, a decimal a `BigDecimal`, an object a `LinkedHashMap` in sorted field order.

### The digest's canonical form (decision H)

The digested text is `CanonicalJson.write`'s output, pinned byte for byte by
`PackVersionDigestTests`:

- raw UTF-8: a non-ASCII character is written as itself, never as a `\uXXXX` escape;
- only `"`, `\` and U+0000 to U+001F are escaped. The five control characters with a short form
  (`\b`, `\f`, `\n`, `\r`, `\t`) keep it; any other is `\u00XX` with UPPERCASE hex (`\u001F`);
- no Unicode normalisation: canonically equivalent strings digest differently;
- object keys are sorted in UTF-16 code-unit order;
- a decimal is its canonical text and keeps its scale (`1.50` and `1.5` differ).

An offline precomputation, such as the #511 seeds, must reproduce this. Use Python `json.dumps(obj,
sort_keys=True, separators=(',', ':'), ensure_ascii=False)` and encode the result as UTF-8. Python's
default `ensure_ascii=True` and its lowercase `\u` hex give a different digest. Its `sort_keys`
orders by code point, which agrees with UTF-16 order except for a supplementary character against
U+E000 to U+FFFF.

### Lock order (decisions C and J)

- Propose: pack `FOR SHARE`, then the predecessor read without a lock (an early refusal only).
- Amend and submit: version `FOR UPDATE`, then pack `FOR SHARE`. A retired pack refuses both.
- Return and reject: version `FOR UPDATE`, then pack `FOR SHARE`. A retired pack still allows
  both.
- Approve: version `FOR UPDATE`, then pack `FOR NO KEY UPDATE` (#512; it was `FOR SHARE`), then
  predecessor `FOR UPDATE`. The `FOR NO KEY UPDATE` conflicts with the `FOR SHARE` a binding
  activation takes on the same pack, so the two exclude each other, while the foreign keys'
  `FOR KEY SHARE` does not conflict with it (a binding or version that names the pack is still
  inserted). Activations of different tenants on one pack stay concurrent. No advisory lock.
- Withdraw: version `FOR UPDATE` only. A retired pack still allows it.

The approve race loser waits on the version lock. It then answers `transition_not_allowed` (the
version is `APPROVED` by then) or `stale`, not `dates_overlap`. A pack holds one version in
preparation at a time (`uq_regulatory_pack_version_open`), so two approvals of one pack cannot both
be in preparation.

### Return and the submitter

Return clears `content_digest`, `submitted_by` and `submitted_at`. Its change rows record only
`status` and `content_digest`, as the table above says. The `SUBMIT` row of the transition log is
the record of who submitted; the version's columns no longer hold it after a return.

### The residual (ADR 0060 Q1, O1)

Before `V68`, `V59`'s grant let the application role `UPDATE` these columns of a
`regulatory_pack_version`, approved rows included: `status`, `status_reason`, `effective_to`,
`parameter_revision`, `content_digest`, `submitted_by`, `submitted_at`, `approved_by`,
`approved_at`, `updated_at`, `updated_by` and `row_version`. It also let the role `INSERT` any
`regulatory_parameter` row at any revision, so it could insert arbitrary rows at a new revision and
re-point the version to it. The store and the services refused these writes, but the grant did not.
`V68` (ADR 0060 Q18) removes the nine lifecycle columns from the role's `UPDATE` and routes their
writes through the two `SECURITY DEFINER` functions of `regulatory_lifecycle`, so the role can no
longer re-point an approved version or rewrite its lifecycle by a direct statement. Parameter
`INSERT` is unchanged. The criterion that the content cannot change through the application role is
met for the stored values and citations of a revision (no `UPDATE` or `DELETE` on
`regulatory_parameter`), and for the pointer (no `UPDATE` of `parameter_revision` or
`content_digest`). The residual that remains is a key added to an approved revision (detected by the
digest check), a version inserted whole (detected by the digest and the single `APPROVE` row), and
the forgery of a future-dated successor through the functions (named in "The residual, after
readiness follow-up 11"). The lifecycle is no longer "neither prevented nor detected": the reopen of
a predecessor and the cancel of an approved version are prevented. The residual is pinned, not
hidden: `PackVersionImmutabilityIntegrationTests` refuses a re-point of an approved revision or
digest to the application role ("the application role cannot re-point an approved version's revision
or digest"), and runs the same write as the owner ("the owner can still re-point an approved
revision, which #510 detects"), in a transaction it rolls back (ADR 0060 Q1, O1, Q18). The detection
built in #510 (on load and daily, "As built (#510)") is the control for the pointer. A forger
holding the application role who also writes a consistent `APPROVE` log row defeats that detection,
which is the named residual above; the same is true of `V46` and the journal proofs.

### The HighRisk ratchet (decision M)

`pendingEnforcement` is empty and `MAXIMUM_PENDING_ENFORCEMENT` is 0, so `regulatory_pack.propose`
and `regulatory_pack.approve` are no longer recorded as unwired. The coverage test accepts the
`regulatory_pack_version.*` actions because it derives them from the transition enum's names. It
does not prove the rows are written. That proof is in the persisted-row tests: the proposal and
decision integration tests read `audit_event` and assert the `regulatory_pack_version.propose` and
`regulatory_pack_version.approve` rows at severity `HIGH`.

## As built (#510)

#510 adds no migration, table, grant, permission, route or audit row. It builds the read path
(`RegulatoryPolicy`), the typed snapshots, the per-process cache, the content check on first load
and the daily job. The implementation plan's decisions A to Q are below, one line each. Where the
built code fixes what the text above left open, this section governs.

- **A.** The API is the named interface `regulatory.application.policy`
  (`@NamedInterface("policy")`): `RegulatoryPolicy`, `PolicySnapshot`, `RegulatoryMoney`, the two
  strategy enums and `RegulatoryPolicyErrors`. A consumer adds `regulatory::policy` to its
  `allowedDependencies`; none does yet.
- **B.** `BusinessDayConvention` and `MemberIdentityDocument` moved unchanged to
  `application.policy`. `RegulatoryLicenceClasses` stayed in `regulatory.domain`, so a consumer
  cannot name a licence class.
- **C.** `PolicySnapshot` is a final class, not a `data class`, with an `internal` constructor. It
  exposes `packVersionId`, `versionNumber` and `effectiveFrom`, and one function per catalogue key,
  which refuses `regulatory.parameter_missing` when the version lacks the key. It carries no pack,
  market, regulator or licence code. Only `PolicySnapshots.of` constructs it.
- **D.** The refusals are in the table below.
- **E.** Resolution is per call. `forTenant` reads the binding, the pack, then the version in force;
  `forPack` reads the pack by code, then the version. Only verified content is cached. Resolution
  opens no transaction of its own.
- **F.** `PolicySnapshotCache` is an in-process `ConcurrentHashMap` keyed by version id, with no TTL
  and no size bound. A mismatch is never stored.
- **G.** The binding port `TenantPackBindingLookup` is internal to `regulatory`. Its only bean is
  the placeholder `UnboundTenantPackBindingLookup`, which reported no binding. #512 deleted it
  (`JooqTenantPackBindingLookup` is the one bean now).
- **H.** The content check runs in the order below; the first failure is the reason.
- **I.** The check reads the stored revision and never re-judges it against the catalogue, so a
  later catalogue release cannot make the check refuse an approved version. The decoder can: a
  stored value whose type differs from the catalogue's is refused at load with an
  `IllegalStateException` (a 500) whose message names the key and no value. That is counted as a
  load `error`. Such a catalogue type change therefore needs a new version first.
- **J.** The sweep checks each version in its own read-only `REPEATABLE READ` transaction. A version
  whose check throws is counted as failed, and the run goes on.
- **K.** `PackVersionContentSweep` pages every `APPROVED` and `SUPERSEDED` version by id, 200 a
  page. It evicts a mismatch from its own instance's cache, logs and counts it, and publishes the
  run's counts. The job below triggers it.
- **L.** Telemetry, not audit: meters, and one `ERROR` log line per mismatch. See "Meters".
- **M.** Three ArchUnit rules in `RegulatoryPolicyBoundaryRuleTests`: a class outside `regulatory`
  reaches only the base package and `regulatory.application.policy`; only `PolicySnapshots`
  constructs a `PolicySnapshot`; only `RegulatoryPolicyTelemetry` in `regulatory` depends on
  Micrometer. Rules 1 and 2 are proved on planted fixtures. Rule 3 has no planted fixture, and its
  exemption is shown to bite by a mutant only.
- **N.** `MarketCodeLiteralRule`, a source rule (see "Deviations"): no `.kt` or `.java` file under
  `src/main` outside `regulatory` holds a string literal that is an ISO 3166-1 alpha-2 code, has the
  pack-code shape, or starts with a country code and a hyphen. An OpenAPI `example =` value is
  exempt. Its KDoc lists the rule's blind spots and the remedy for a false positive.
- **O.** No module descriptor changed. `regulatory` needs no new module dependency; `iam` keeps
  `regulatory`.
- **P.** Test reservations: markets `XM` (2048, `R510M`,
  `JooqRegulatoryPackVersionInForceIntegrationTests`), `XK` (2049, `R510K`,
  `PackVersionContentCheckIntegrationTests`), `XJ` (2050, `R510J`,
  `RegulatoryPolicyServiceIntegrationTests`), `XL` (2051, `R510L`,
  `RegulatoryPolicyBindingIntegrationTests`) and `XN` (2052, `R510N`,
  `PackVersionContentSweepIntegrationTests`). Tampering runs in a block that is rolled back.
- **Q.** No route, permission or `@GatedRead`. Each consumer authorises its own act. A note for
  #513: `ReadGateRules` refuses a web adapter that depends on an interface bean, so #513 reads the
  snapshot through a `@GatedRead` service of its own.

### Refusals (decision D)

- `regulatory.binding_missing`: `ConflictException` (409). `forTenant` has no binding in force on
  the date.
- `regulatory.pack_version_missing`: `ConflictException` (409). The pack has no approved or
  superseded version whose window holds the date.
- `regulatory.pack_not_found`: `ResourceNotFoundException` (404). `forPack`: no pack has the code.
- `regulatory.pack_version_content_mismatch`: `ConflictException` (409). The first load of a version
  whose content check fails.
- `regulatory.parameter_missing`: `ConflictException` (409). An accessor whose key the version does
  not hold. The message names the key, never a value.

A binding that names a pack the table does not hold is an `IllegalStateException`, not a refusal,
because the binding's foreign key makes it impossible. None of these refusals writes an audit row.

### Content check (decision H)

`PackVersionContentCheck.check(version, pack)` answers `Verified` or `Mismatch(reason)`, in this
order:

1. **`DIGEST`.** The digest recomputed from the stored revision differs from `content_digest`, or is
   null. Stored content that cannot be read, canonicalised or digested (a value over the cap, or
   nested too deep) is also `DIGEST`, never an exception: approved content passed the catalogue, so
   such content can only have been planted.
2. **`APPROVAL_RECORD_MISSING`** or **`APPROVAL_RECORD_AMBIGUOUS`.** The version has no `APPROVE`
   log row, or more than one. Exactly one is required, since the lifecycle graph has one edge into
   `APPROVED`.
3. **`APPROVAL_DIGEST`.** The row's `metadata_jsonb.contentDigest` differs from the version's, or is
   absent.
4. **`APPROVAL_REVISION`.** The row's `metadata_jsonb.parameterRevision` differs from the version's,
   or is absent.

The reasons are the closed enum `ContentMismatchReason`. The check opens no transaction of its own.
A migration-seeded version (#511, not built) passes only if its seed writes both values in its
`APPROVE` row; "What #511 needs before it seeds" states the requirement.

### Cache and reads

What a caller can rely on, and what it cannot:

- The binding and the version in force are read on every call. A version boundary, a supersession
  and a binding change are seen at once. Only verified content is cached.
- The cache is empty on every start, by construction. A mismatch is never cached, so each call on a
  tampered version verifies again and refuses (fail closed).
- **Eviction is per instance** (ADR 0060 O1). The daily sweep evicts a mismatched version from the
  replica that ran it. Every other replica keeps its cached snapshot until it restarts. The runbook
  therefore says to restart every replica. The recommended option is to keep this; a stricter
  option, comparing the cached digest with the row read on every call, is an owner question and is
  not built.
- Two concurrent first loads of one version both verify, and both count `verified`; the first stored
  snapshot is kept.
- A load that verified just before tampering can store its snapshot just after the sweep evicts the
  version. That stale snapshot stays until the next sweep, which finds the mismatch and evicts it
  again.
- A snapshot first loaded inside a transaction that later rolls back stays cached. The cache does
  not see the rollback. The sweep checks the committed row, so a committed mismatch is still found.
- When a consumer calls the policy inside its own `SERIALIZABLE` transaction, the reads join it and
  take predicate (SIREAD) locks on the binding, version and parameter rows. A concurrent write to
  those rows can then abort the consumer's transaction with a serialization failure. The reads take
  no row lock of their own.
- The sweep reads each version row in its page query, outside the per-version snapshot. A re-point
  made between the page read and the check is checked against the row the page held, so it is
  reported one run late and never falsely.

### Meters and log (decision L)

All tags are closed enums, lower-cased. No organisation, pack, version id or code is a tag.

- `finaxis.regulatory.policy.resolutions`: counter, unit `{resolution}`. Tags `entry` (`tenant`,
  `pack`) and `outcome` (`resolved`, `binding_missing`, `pack_not_found`, `pack_version_missing`,
  `content_mismatch`).
- `finaxis.regulatory.content_check.checks`: counter, unit `{check}`. Tags `source` (`load`,
  `sweep`), `outcome` (`verified`, `mismatch`, `error`) and `reason` (`none` or a mismatch reason).
- `finaxis.regulatory.content_check.mismatched_versions`: gauge, unit `{version}`. The last sweep's
  mismatch count.
- `finaxis.regulatory.content_check.last_run_epoch_seconds`: gauge, unit `s`. When the last sweep
  finished.

- **One resolution count per call** for the five named outcomes. Any other failure (a database
  error, a binding naming an absent pack) is not counted, because the outcome enum has no value for
  it.
- **A verified check counts after decoding.** A load whose decoding fails is not counted as
  verified.
- **`error` is counted by the sweep and by the load.** The sweep counts a check that threw. The load
  counts a verified revision whose decoding fails (`PolicySnapshotLoader`, Q-H); no other load
  failure is counted.
- The last-run gauge advances even when every check of the run failed (M7): the sweep publishes its
  time whatever its results, so the "Check errors" alert is then the only signal of that run.
- The two gauges are registered by the first sweep on an instance, so an instance that has not run a
  sweep since its start has no series for them. Micrometer holds gauge sources weakly, so the values
  live in the telemetry bean.
- A mismatch writes one `ERROR` line: `regulatory pack version content mismatch versionId={}
  reason={} source={}`. It carries the version id and the closed reason, never a digest, citation or
  value. A sweep failure writes one `WARN` line with the version id and the exception's class name,
  never its message.
- **No `audit_event` row** is written for a detection, a refused resolution or a sweep run (ADR 0060
  O2). No actor acts, and an audit row per refused call would flood the log. The runbook,
  `docs/operations/regulatory-content-check.md`, says how to read these.

### The job

`PackVersionContentCheckJob` (`regulatory.adapter.inbound.jobrunr`) is the recurring trigger:
`@Recurring(id = "regulatory-content-check")`, cron `finaxis.regulatory.content-check.schedule`,
default `0 45 2 * * *`, with `zoneId = "UTC"` pinned on the annotation (M1: JobRunr 9.1.0's
`@Recurring.zoneId`, so the schedule does not follow the JVM's zone), daily, before
`accounting-proof-sweep` at 03:15. `retries = 0`.
`finaxis.regulatory.content-check.enabled` defaults to `true`. The job fails only when a version's
check threw, with `PackVersionContentCheckFailedException` carrying the first failing class name. A
mismatch is a finding (a meter and a log line) and does not fail the job.

### The #511 seed contract (M3)

A seeded version 1 passes the load check and the daily check only if its seed writes exactly this:

- `parameter_revision = 1`, and `content_digest` the lowercase hex digest `PackVersionDigest.of`
  gives over the seeded parameters in their canonical form (decision H; "The digest's canonical
  form").
- Exactly one `regulatory_pack_version_transition_log` row for the version with
  `transition_name = 'APPROVE'`, and `metadata_jsonb = {"contentDigest": "<64 lowercase hex>",
  "parameterRevision": 1}`. The revision is a JSON integer. The string `"1"` fails
  `APPROVAL_REVISION`, and a second `APPROVE` row fails `APPROVAL_RECORD_AMBIGUOUS`.
- Values in the catalogue's canonical JSON. A decimal or a percent is a JSON string (`"0.15"`), not
  a JSON number. A number still digests, but the decoder then refuses it at load (a 500, counted as
  a load `error`).
- #511's Kotlin test does three things for each seeded set: (1) validates it through
  `RegulatoryParameterCatalog.checkVersion`; (2) recomputes the digest with `PackVersionDigest.of`
  over the catalogue-validated parameters and compares it with the seeded digest; (3) calls
  `RegulatoryPolicy.forPack(code, effectiveFrom)` and every accessor on the result. Step 3 proves
  the content check and the decoder together.

### Deviations and what the rules cannot see

- **Two in-force reads on a super-interface.** `RegulatoryPackVersionInForceReads` holds
  `findInForce` and `listInForce`, and `RegulatoryPackVersionStore` extends it. detekt allows eight
  functions per interface and the store already had eight, so the reads moved up. The precedent is
  `BusinessCalendarClosureStore : ApprovedClosureReader`.
- **`UnboundTenantPackBindingLookup` was a placeholder.** #512 deleted it; the context refuses to
  start with two beans of `TenantPackBindingLookup`, which forced the deletion.
- **The market-code rule is a source scan.** ArchUnit cannot see a string literal: a `const val` is
  inlined and an `ldc` constant is no dependency. `MarketCodeLiteralRule` reads the `.kt` and
  `.java` text of `src/main` instead, with the literals found by `KotlinSourceText`. Its KDoc names
  the residuals, which are accepted for a lexical rule: lowercase codes, enum constants such as
  `Market.KE`, template-built codes, escapes and character arrays, a market read from configuration
  (`application*.yaml` is not scanned), and an assignment to a variable or a named argument called
  `example`.
- **Owner questions.** The plan's O1 to O6 were taken as recommended and recorded for review: O1
  per-instance eviction, O2 telemetry instead of audit rows, O3 exactly one `APPROVE` row, O4 the
  placeholder binding, O5 the source rule, O6 no pack or market code on the snapshot.

### Residual wording

The residual in "The residual" above has two parts: the pointer (decision O3), which the check sees
for a re-point, and the lifecycle, which it does not see at all. Its wording matches the class KDoc
of `PackVersionContentCheck`, which names both. The three tests that pin the pointer are in
`PackVersionContentCheckIntegrationTests`: the whole-form version verifies, the promoted version
with one planted `APPROVE` row verifies, and the promoted version without that row is
`APPROVAL_RECORD_MISSING`.

### For #512 (M9)

#512, the tenant binding, did the following when it landed (each item is checked against the code;
the built state is "As built (#512)"):

- Delete `UnboundTenantPackBindingLookup`. With it in place a second `TenantPackBindingLookup` bean
  fails the context with `NoUniqueBeanDefinitionException`, which forces the deletion.
- Rewrite or rename the two tests written "until #512": `the context's binding lookup reports no
  binding` (in `JooqRegulatoryPackVersionInForceIntegrationTests`, an odd fit there) and `the
  context's policy refuses every tenant until #512 binds them` (in
  `RegulatoryPolicyServiceIntegrationTests`).
- Update the runbook's "Binding refusals, after #512 only" note
  (`docs/operations/regulatory-content-check.md`), and the status sentences in `CLAUDE.md`
  ("Partly built") and ADR 0060 that say the binding is not built.
- Choose test markets and years outside the reserved ones: markets `XA` to `XN`, `XY` and `XZ`, and
  years 2041 to 2052 and 2094 to 2099.
- Keep `boundPackId`'s `effective_to` inclusive, as the fake encodes it.
- Narrow `MarketBusinessDates` to bound tenants. Until then the business calendar's current date
  reads every tenant of the market (the #507 section, decision I). The content check uses no current
  date, so #510 is unaffected.

## As built (#511)

#511 adds one migration, `V64`: data only, with no table, grant, permission, trigger or
`audit_event` row. It seeds the four packs' version 1 (`TZ-TCDC-TIER3A`, `TZ-TCDC-TIER3B`,
`KE-SASRA-DT`, `KE-SASRA-NWDT`): each `APPROVED` from 2026-01-01 with `parameter_revision` 1, 36
parameter rows (11, 11, 4 and 10), and the `PROPOSE`, `SUBMIT` and `APPROVE` log rows of #509. The
approval's `ADD` change rows are written under `PLATFORM` (60 rows). Every seeded value is
`VERIFIED` or owner-decided (W7), except `market_currency` and `market_timezone`, whose evidence
class is `OWNER_ACCEPTED_STANDARD`: neither standard was read, and ISO 4217 and the IANA Time Zone
Database are not a regulator's text, so the owner accepted the two citations as verification (ADR
0060 Q15, amended 2026-12-23). **The owner signed the seeded values off on 2026-12-23**, on a
sheet of 21 rows (version 1's values and `V66`'s weekend; a language row covers two parameters). The
sheet says "read in the text" means the regulation as first made: later amendments have not been
checked. The source is `RegulatoryPackSeedV1` (test code). It is pinned to the rows by
`RegulatoryPackSeedMigrationIntegrationTests`, to the content check by
`RegulatoryPackSeedPolicyIntegrationTests`, and to this section by
`RegulatoryPackSeedDocumentationTests`, which reads the "The keys" table and the quoted clauses.

The decisions, one entry each (the letters A-Q are local to #511):

- **A.** One data-only migration, `V64`, in one transaction with `lock_timeout` 5 s. ASCII only,
  with no `${` placeholder and no grant.
- **B.** One reviewable source, `RegulatoryPackSeedV1`, pinned three ways. A Flyway Java
  migration reading it was rejected: migrations are SQL, and a migration bound to the catalogue
  would change meaning when the catalogue changes.
- **C.** The digest is `PackVersionDigest.of` over the catalogue-validated parameters. A changed
  citation, value, date or code changes the literal and needs a new version.
- **D.** Two sentinel actors (Q1). The author is `00000000-0000-0000-0511-000000000001` and the
  approver `00000000-0000-0000-0511-000000000002`. Neither is a user, `SystemActor.ID` or nil.
- **E.** Three log rows per version, in #509's metadata shape, with integers as JSON integers.
- **F.** `effective_from` is 2026-01-01 for all four (owner question O2). The migration refuses
  when `organisation_regulatory_binding` holds a row (a bound tenant), or when the date is after
  today. An empty table, which #512 creates, does not block it.
- **G.** The approval's change rows: six version columns and one row per parameter, under
  `PLATFORM` with `actor_type` `MIGRATION`. There is no `content_digest` row (see the follow-ups).
- **H.** No `audit_event` row. The transition log is the record of the act.
- **I.** Identifiers come from the column defaults (`uuidv7()`). Tests find rows by pack code.
- **J.** A re-run is refused before any write, by a precondition that names the pack or table.
  It is not idempotent, on purpose.
- **K.** No grant, privilege or permission change, so the privilege and catalogue tests are
  untouched.
- **L.** The shared test database holds the four packs. No test commits a change to a seeded row,
  and every tamper is rolled back.
- **M.** The draft pull request carries the per-value checklist. The owner signs there, not in a
  test.
- **N.** Seed text is ASCII only, so the canonical form cannot differ by Unicode normalisation.
- **O.** Pack rows are `ACTIVE`, with names the owner may edit (O7). Change summaries (outside the
  digest) say what was verified and what was left out.
- **P.** Timestamps are the transaction's `NOW()`; log rows use `clock_timestamp()` so they sort.
- **Q.** Versions are `row_version` 0, as the migration leaves them. The first lifecycle write
  takes the count from there.

### Seeded by V64 (sign-off table)

Owner sign-off: 2026-12-23, recorded at the E1 readiness gate (#527). Each item is one seeded
parameter as V64 writes it. The value is the canonical JSON, the citation is exact (it enters the
digest), and the evidence is the seed definition's class: VERIFIED, OWNER_DECISION (W7), or
OWNER_ACCEPTED_STANDARD (the identity facts the owner accepted, ERD open item 1).

#### `TZ-TCDC-TIER3A`

- `supported_languages`
  value `["en","sw"]`; citation `ADR 0060 W7`; OWNER_DECISION
- `default_language`
  value `"en"`; citation `ADR 0060 W7`; OWNER_DECISION
- `market_currency`
  value `"TZS"`; citation `ISO 4217`; OWNER_ACCEPTED_STANDARD
- `market_timezone`
  value `"Africa/Dar_es_Salaam"`; citation `IANA Time Zone Database`; OWNER_ACCEPTED_STANDARD
- `financial_year_start`
  value `"01-01"`; citation `GN 675 of 2019, reg 51(3)`; VERIFIED
- `min_core_capital_amount`
  value `{"amount":"10000000","currency":"TZS"}`; citation `GN 675 of 2019, reg 18(1)`; VERIFIED
- `min_core_capital_to_total_assets_pct`
  value `"8"`; citation `GN 675 of 2019, reg 18(3)(a)`; VERIFIED
- `min_institutional_capital_to_total_assets_pct`
  value `"6"`; citation `GN 675 of 2019, reg 18(3)(b)`; VERIFIED
- `min_net_institutional_capital_to_total_assets_pct`
  value `"6"`; citation `GN 675 of 2019, reg 18(3)(c)`; VERIFIED
- `min_liquidity_ratio_pct`
  value `"15"`; citation `GN 675 of 2019, reg 46(1)`; VERIFIED
- `max_external_borrowing_to_total_assets_pct`
  value `"25"`; citation `GN 675 of 2019, reg 48(1)(b)`; VERIFIED

#### `TZ-TCDC-TIER3B`

- `supported_languages`
  value `["en","sw"]`; citation `ADR 0060 W7`; OWNER_DECISION
- `default_language`
  value `"en"`; citation `ADR 0060 W7`; OWNER_DECISION
- `market_currency`
  value `"TZS"`; citation `ISO 4217`; OWNER_ACCEPTED_STANDARD
- `market_timezone`
  value `"Africa/Dar_es_Salaam"`; citation `IANA Time Zone Database`; OWNER_ACCEPTED_STANDARD
- `financial_year_start`
  value `"01-01"`; citation `GN 675 of 2019, reg 51(3)`; VERIFIED
- `min_core_capital_amount`
  value `{"amount":"200000000","currency":"TZS"}`; citation `GN 675 of 2019, reg 18(2)`; VERIFIED
- `min_core_capital_to_total_assets_pct`
  value `"8"`; citation `GN 675 of 2019, reg 18(3)(a)`; VERIFIED
- `min_institutional_capital_to_total_assets_pct`
  value `"6"`; citation `GN 675 of 2019, reg 18(3)(b)`; VERIFIED
- `min_net_institutional_capital_to_total_assets_pct`
  value `"6"`; citation `GN 675 of 2019, reg 18(3)(c)`; VERIFIED
- `min_liquidity_ratio_pct`
  value `"15"`; citation `GN 675 of 2019, reg 46(1)`; VERIFIED
- `max_external_borrowing_to_total_assets_pct`
  value `"25"`; citation `GN 675 of 2019, reg 48(1)(b)`; VERIFIED

#### `KE-SASRA-DT`

- `supported_languages`
  value `["en"]`; citation `ADR 0060 W7`; OWNER_DECISION
- `default_language`
  value `"en"`; citation `ADR 0060 W7`; OWNER_DECISION
- `market_currency`
  value `"KES"`; citation `ISO 4217`; OWNER_ACCEPTED_STANDARD
- `market_timezone`
  value `"Africa/Nairobi"`; citation `IANA Time Zone Database`; OWNER_ACCEPTED_STANDARD

#### `KE-SASRA-NWDT`

- `supported_languages`
  value `["en"]`; citation `ADR 0060 W7`; OWNER_DECISION
- `default_language`
  value `"en"`; citation `ADR 0060 W7`; OWNER_DECISION
- `market_currency`
  value `"KES"`; citation `ISO 4217`; OWNER_ACCEPTED_STANDARD
- `market_timezone`
  value `"Africa/Nairobi"`; citation `IANA Time Zone Database`; OWNER_ACCEPTED_STANDARD
- `min_core_capital_amount`
  value `{"amount":"5000000","currency":"KES"}`; citation `LN 82 of 2020, reg 11(1)(a)`; VERIFIED
- `min_core_capital_to_total_assets_pct`
  value `"8"`; citation `LN 82 of 2020, reg 11(1)(b)`; VERIFIED
- `min_core_capital_to_deposits_pct`
  value `"5"`; citation `LN 82 of 2020, reg 11(1)(c)`; VERIFIED
- `min_retained_and_reserves_share_of_core_capital_pct`
  value `"50"`; citation `LN 82 of 2020, reg 11(1)(b) proviso`; VERIFIED
- `min_liquidity_ratio_pct`
  value `"10"`; citation `LN 82 of 2020, reg 14(3)`; VERIFIED
- `max_external_borrowing_to_total_assets_pct`
  value `"25"`; citation `LN 82 of 2020, reg 35(1)`; VERIFIED

### Not seeded by V64

Left out by Q15 (ADR 0060). The status is the ERD's ("The keys"). The reason is copied from the
definition byte for byte and names no figure.

#### `TZ-TCDC-TIER3A`

- `member_identity_document`: GAP
  No identity instrument read; enum members are a placeholder (ERD open item 2)
- `authority_limits_required`: GAP
  The SASRA appendix that motivates it was not read (D10)
- `business_day_convention`: GAP
  Policy choice the owner has not made (Q3)
- `weekend_days`: GAP
  Policy choice the owner has not made (ERD open item 5)
- `required_classification_schemes`: GAP
  No scheme has reporting lines yet
- `reserve_transfer_min_of_surplus`: UNVERIFIED
  The instrument's text is not verified
- `identity_verification_source`: GAP
  The owner has not confirmed the value
- `member_tax_identifier_required`: GAP
  No pack version publishes it yet
- `individual_required_documents`: GAP
  No pack version publishes it yet
- `entity_required_documents`: GAP
  A later version adds it for Kenya
- `entity_required_identifiers`: GAP
  No pack version publishes it yet
- `kyc_refresh_months`: GAP
  No value is sourced
- `data_subject_response_days`: GAP
  No value is sourced
- `max_exit_notice_days`: GAP
  A later version adds it for Kenya
- `min_dormancy_months`: GAP
  A later version adds it for Kenya
- `share_refund_allowed`: GAP
  Not published yet
- `compulsory_shares_seizable`: GAP
  Not published yet
- `share_terms_increase_requires_approval`: GAP
  Not published yet
- `max_share_ownership_percent`: GAP
  Not published yet
- `share_transfer_allowed`: GAP
  Not published yet
- `share_transfer_min_holding_months`: GAP
  Not published yet
- `share_offset_notice_days`: GAP
  Not published yet
- `dividend_allowed_bases`: GAP
  Not published yet
- `share_buildup_initial_percent`: GAP
  Not published yet
- `share_buildup_months`: GAP
  Not published yet
- `dividend_requires_regulator_approval`: GAP
  Not published yet
- `dividend_withholding_tax_percent`: GAP
  Not published yet
- `reconciliation_resolve_days`: GAP
  Not published yet
- `reconciliation_escalate_days`: GAP
  Not published yet
- `deposit_product_types_allowed`: GAP
  Not published yet
- `member_to_member_transfer_allowed`: GAP
  Not published yet
- `interest_withholding_tax_percent`: GAP
  Not published yet
- `savings_dormancy_months`: GAP
  Not published yet
- `unclaimed_after_months`: GAP
  Not published yet
- `unclaimed_after_months_renewing_term`: GAP
  Not published yet
- `unclaimed_destination`: GAP
  Not published yet
- `unclaimed_notice_days`: GAP
  Not published yet
- `unclaimed_needs_general_meeting`: GAP
  Not published yet
- `deposit_refund_max_days`: GAP
  Not published yet
- `deposit_offset_notice_days`: GAP
  Not published yet
- `loan_committee_required`: GAP
  Not published yet
- `loan_max_term_months`: GAP
  Not published yet
- `loan_prepayment_charge_allowed`: GAP
  Not published yet
- `loan_security_rule`: GAP
  Not published yet
- `loan_product_needs_authority`: GAP
  Not published yet
- `delinquent_interest_capped`: GAP
  Not published yet
- `loan_delinquent_after_days`: GAP
  Not published yet
- `loan_application_required_fields`: GAP
  Not published yet
- `loan_decision_days`: GAP
  Not published yet
- `loan_refused_while_in_default`: GAP
  Not published yet
- `single_borrower_secured_percent`: GAP
  Not published yet
- `single_borrower_other_percent`: GAP
  Not published yet
- `min_core_capital_to_deposits_pct`: GAP
  reg 18 read: no such ratio
- `min_retained_and_reserves_share_of_core_capital_pct`: GAP
  No figure read

#### `TZ-TCDC-TIER3B`

- `member_identity_document`: GAP
  No identity instrument read; enum members are a placeholder (ERD open item 2)
- `authority_limits_required`: GAP
  The SASRA appendix that motivates it was not read (D10)
- `business_day_convention`: GAP
  Policy choice the owner has not made (Q3)
- `weekend_days`: GAP
  Policy choice the owner has not made (ERD open item 5)
- `required_classification_schemes`: GAP
  No scheme has reporting lines yet
- `reserve_transfer_min_of_surplus`: UNVERIFIED
  The instrument's text is not verified
- `identity_verification_source`: GAP
  The owner has not confirmed the value
- `member_tax_identifier_required`: GAP
  No pack version publishes it yet
- `individual_required_documents`: GAP
  No pack version publishes it yet
- `entity_required_documents`: GAP
  A later version adds it for Kenya
- `entity_required_identifiers`: GAP
  No pack version publishes it yet
- `kyc_refresh_months`: GAP
  No value is sourced
- `data_subject_response_days`: GAP
  No value is sourced
- `max_exit_notice_days`: GAP
  A later version adds it for Kenya
- `min_dormancy_months`: GAP
  A later version adds it for Kenya
- `share_refund_allowed`: GAP
  Not published yet
- `compulsory_shares_seizable`: GAP
  Not published yet
- `share_terms_increase_requires_approval`: GAP
  Not published yet
- `max_share_ownership_percent`: GAP
  Not published yet
- `share_transfer_allowed`: GAP
  Not published yet
- `share_transfer_min_holding_months`: GAP
  Not published yet
- `share_offset_notice_days`: GAP
  Not published yet
- `dividend_allowed_bases`: GAP
  Not published yet
- `share_buildup_initial_percent`: GAP
  Not published yet
- `share_buildup_months`: GAP
  Not published yet
- `dividend_requires_regulator_approval`: GAP
  Not published yet
- `dividend_withholding_tax_percent`: GAP
  Not published yet
- `reconciliation_resolve_days`: GAP
  Not published yet
- `reconciliation_escalate_days`: GAP
  Not published yet
- `deposit_product_types_allowed`: GAP
  Not published yet
- `member_to_member_transfer_allowed`: GAP
  Not published yet
- `interest_withholding_tax_percent`: GAP
  Not published yet
- `savings_dormancy_months`: GAP
  Not published yet
- `unclaimed_after_months`: GAP
  Not published yet
- `unclaimed_after_months_renewing_term`: GAP
  Not published yet
- `unclaimed_destination`: GAP
  Not published yet
- `unclaimed_notice_days`: GAP
  Not published yet
- `unclaimed_needs_general_meeting`: GAP
  Not published yet
- `deposit_refund_max_days`: GAP
  Not published yet
- `deposit_offset_notice_days`: GAP
  Not published yet
- `loan_committee_required`: GAP
  Not published yet
- `loan_max_term_months`: GAP
  Not published yet
- `loan_prepayment_charge_allowed`: GAP
  Not published yet
- `loan_security_rule`: GAP
  Not published yet
- `loan_product_needs_authority`: GAP
  Not published yet
- `delinquent_interest_capped`: GAP
  Not published yet
- `loan_delinquent_after_days`: GAP
  Not published yet
- `loan_application_required_fields`: GAP
  Not published yet
- `loan_decision_days`: GAP
  Not published yet
- `loan_refused_while_in_default`: GAP
  Not published yet
- `single_borrower_secured_percent`: GAP
  Not published yet
- `single_borrower_other_percent`: GAP
  Not published yet
- `min_core_capital_to_deposits_pct`: GAP
  reg 18 read: no such ratio
- `min_retained_and_reserves_share_of_core_capital_pct`: GAP
  No figure read

#### `KE-SASRA-DT`

- `member_identity_document`: GAP
  No identity instrument read; enum members are a placeholder (ERD open item 2)
- `authority_limits_required`: GAP
  The SASRA appendix that motivates it was not read (D10)
- `business_day_convention`: GAP
  Policy choice the owner has not made (Q3)
- `weekend_days`: GAP
  Policy choice the owner has not made (ERD open item 5)
- `required_classification_schemes`: GAP
  No scheme has reporting lines yet
- `reserve_transfer_min_of_surplus`: UNVERIFIED
  The instrument's text is not verified
- `identity_verification_source`: GAP
  The owner has not confirmed the value
- `member_tax_identifier_required`: GAP
  No pack version publishes it yet
- `individual_required_documents`: GAP
  No pack version publishes it yet
- `entity_required_documents`: GAP
  A later version adds it for Kenya
- `entity_required_identifiers`: GAP
  No pack version publishes it yet
- `kyc_refresh_months`: GAP
  No value is sourced
- `data_subject_response_days`: GAP
  No value is sourced
- `max_exit_notice_days`: GAP
  A later version adds it for Kenya
- `min_dormancy_months`: GAP
  A later version adds it for Kenya
- `share_refund_allowed`: GAP
  Not published yet
- `compulsory_shares_seizable`: GAP
  Not published yet
- `share_terms_increase_requires_approval`: GAP
  Not published yet
- `max_share_ownership_percent`: GAP
  Not published yet
- `share_transfer_allowed`: GAP
  Not published yet
- `share_transfer_min_holding_months`: GAP
  Not published yet
- `share_offset_notice_days`: GAP
  Not published yet
- `dividend_allowed_bases`: GAP
  Not published yet
- `share_buildup_initial_percent`: GAP
  Not published yet
- `share_buildup_months`: GAP
  Not published yet
- `dividend_requires_regulator_approval`: GAP
  Not published yet
- `dividend_withholding_tax_percent`: GAP
  Not published yet
- `reconciliation_resolve_days`: GAP
  Not published yet
- `reconciliation_escalate_days`: GAP
  Not published yet
- `deposit_product_types_allowed`: GAP
  Not published yet
- `member_to_member_transfer_allowed`: GAP
  Not published yet
- `interest_withholding_tax_percent`: GAP
  Not published yet
- `savings_dormancy_months`: GAP
  Not published yet
- `unclaimed_after_months`: GAP
  Not published yet
- `unclaimed_after_months_renewing_term`: GAP
  Not published yet
- `unclaimed_destination`: GAP
  Not published yet
- `unclaimed_notice_days`: GAP
  Not published yet
- `unclaimed_needs_general_meeting`: GAP
  Not published yet
- `deposit_refund_max_days`: GAP
  Not published yet
- `deposit_offset_notice_days`: GAP
  Not published yet
- `loan_committee_required`: GAP
  Not published yet
- `loan_max_term_months`: GAP
  Not published yet
- `loan_prepayment_charge_allowed`: GAP
  Not published yet
- `loan_security_rule`: GAP
  Not published yet
- `loan_product_needs_authority`: GAP
  Not published yet
- `delinquent_interest_capped`: GAP
  Not published yet
- `loan_delinquent_after_days`: GAP
  Not published yet
- `loan_application_required_fields`: GAP
  Not published yet
- `loan_decision_days`: GAP
  Not published yet
- `loan_refused_while_in_default`: GAP
  Not published yet
- `single_borrower_secured_percent`: GAP
  Not published yet
- `single_borrower_other_percent`: GAP
  Not published yet
- `financial_year_start`: UNVERIFIED
  Kenyan financial-year rule not read (LN 95 not read)
- `min_core_capital_amount`: UNVERIFIED
  ERD: UNVERIFIED, LN 95 not read
- `min_core_capital_to_total_assets_pct`: UNVERIFIED
  ERD: UNVERIFIED, LN 95 not read
- `min_institutional_capital_to_total_assets_pct`: UNVERIFIED
  ERD: UNVERIFIED, LN 95 not read
- `min_net_institutional_capital_to_total_assets_pct`: GAP
  No figure known
- `min_core_capital_to_deposits_pct`: UNVERIFIED
  ERD: UNVERIFIED, LN 95 not read
- `min_retained_and_reserves_share_of_core_capital_pct`: GAP
  No figure known
- `min_liquidity_ratio_pct`: UNVERIFIED
  ERD: UNVERIFIED, LN 95 not read
- `max_external_borrowing_to_total_assets_pct`: UNVERIFIED
  ERD: UNVERIFIED, LN 95 not read

#### `KE-SASRA-NWDT`

- `member_identity_document`: GAP
  No identity instrument read; enum members are a placeholder (ERD open item 2)
- `authority_limits_required`: GAP
  The SASRA appendix that motivates it was not read (D10)
- `business_day_convention`: GAP
  Policy choice the owner has not made (Q3)
- `weekend_days`: GAP
  Policy choice the owner has not made (ERD open item 5)
- `required_classification_schemes`: GAP
  No scheme has reporting lines yet
- `reserve_transfer_min_of_surplus`: UNVERIFIED
  The instrument's text is not verified
- `identity_verification_source`: GAP
  The owner has not confirmed the value
- `member_tax_identifier_required`: GAP
  No pack version publishes it yet
- `individual_required_documents`: GAP
  No pack version publishes it yet
- `entity_required_documents`: GAP
  A later version adds it for Kenya
- `entity_required_identifiers`: GAP
  No pack version publishes it yet
- `kyc_refresh_months`: GAP
  No value is sourced
- `data_subject_response_days`: GAP
  No value is sourced
- `max_exit_notice_days`: GAP
  A later version adds it for Kenya
- `min_dormancy_months`: GAP
  A later version adds it for Kenya
- `share_refund_allowed`: GAP
  Not published yet
- `compulsory_shares_seizable`: GAP
  Not published yet
- `share_terms_increase_requires_approval`: GAP
  Not published yet
- `max_share_ownership_percent`: GAP
  Not published yet
- `share_transfer_allowed`: GAP
  Not published yet
- `share_transfer_min_holding_months`: GAP
  Not published yet
- `share_offset_notice_days`: GAP
  Not published yet
- `dividend_allowed_bases`: GAP
  Not published yet
- `share_buildup_initial_percent`: GAP
  Not published yet
- `share_buildup_months`: GAP
  Not published yet
- `dividend_requires_regulator_approval`: GAP
  Not published yet
- `dividend_withholding_tax_percent`: GAP
  Not published yet
- `reconciliation_resolve_days`: GAP
  Not published yet
- `reconciliation_escalate_days`: GAP
  Not published yet
- `deposit_product_types_allowed`: GAP
  Not published yet
- `member_to_member_transfer_allowed`: GAP
  Not published yet
- `interest_withholding_tax_percent`: GAP
  Not published yet
- `savings_dormancy_months`: GAP
  Not published yet
- `unclaimed_after_months`: GAP
  Not published yet
- `unclaimed_after_months_renewing_term`: GAP
  Not published yet
- `unclaimed_destination`: GAP
  Not published yet
- `unclaimed_notice_days`: GAP
  Not published yet
- `unclaimed_needs_general_meeting`: GAP
  Not published yet
- `deposit_refund_max_days`: GAP
  Not published yet
- `deposit_offset_notice_days`: GAP
  Not published yet
- `loan_committee_required`: GAP
  Not published yet
- `loan_max_term_months`: GAP
  Not published yet
- `loan_prepayment_charge_allowed`: GAP
  Not published yet
- `loan_security_rule`: GAP
  Not published yet
- `loan_product_needs_authority`: GAP
  Not published yet
- `delinquent_interest_capped`: GAP
  Not published yet
- `loan_delinquent_after_days`: GAP
  Not published yet
- `loan_application_required_fields`: GAP
  Not published yet
- `loan_decision_days`: GAP
  Not published yet
- `loan_refused_while_in_default`: GAP
  Not published yet
- `single_borrower_secured_percent`: GAP
  Not published yet
- `single_borrower_other_percent`: GAP
  Not published yet
- `financial_year_start`: UNVERIFIED
  The Kenyan financial-year start is not stated in LN 82; its prescribed forms head their columns
  with a year-end date, which suggests but does not state it
- `min_institutional_capital_to_total_assets_pct`: GAP
  reg 11 read: no such ratio
- `min_net_institutional_capital_to_total_assets_pct`: GAP
  No figure read

### Follow-ups and merge order (blockers first)

- **The merge blockers, settled.** `V64` merged before the sign-off was recorded. On 2026-12-23
  (#527) the owner signed the values off, accepted O1 (the identity pair) and confirmed O2
  (`effective_from` 2026-01-01), O3, O4 and O6 to O8. O5 asked the owner to attest that
  GN 675 and LN 82 are unamended for the seeded figures and that LN 82 had commenced by 2026-01-01.
  **That attestation was not given**: nobody has checked, the seed stands as built, and the owner
  carried the check to go-live (the accounting readiness report's G10).
- **Merge order (a preference, not a blocker).** `V64` refuses only when the binding table holds a
  row. #512 creates that table empty, and Q6 binds no tenant. Once a tenant is bound, `V64` refuses
  for good (ADR 0060 Q2).
- **The identity pair.** `market_currency` and `market_timezone` could not simply be struck from
  the definition. #506 decision F requires both keys for every licence class, and decision D
  refuses any MONEY value without `market_currency`, so omitting the pair would also have dropped
  `min_core_capital_amount` from TZ A, TZ B and NWDT. The seeded change summaries are permanent:
  they still say that the two identity keys await owner sign-off, and they are not edited.
- **#509's `effective_from` encoding (#509 follow-up).** #509's `PROPOSE` writes `LocalDate`
  as ISO. #504's contract and `V64` write `dd-MM-yyyy`, so the change log mixes the two for that
  column. `V64` follows the contract and is not changed here.
- **No `content_digest` change row.** The seeded versions carry no `content_digest` change row,
  since no service wrote its digest as a change. The verifier reads the stored rows, not the log.
- **Sign-off date.** 2026-12-23.

## As built (#512)

#512 adds one migration, `V65` (the table, its privileges and the three permissions; no trigger,
no data, no tenant bound). The code is the binding domain and its store; `TenantDraftBindingService`
behind the base-package port `TenantRegulatoryBindings`, which lifecycle calls inside the tenant's
own transaction; `TenantBindingChangeService` for a change request, its approval and its rejection
(its routes are in "As built (#513)"); `JooqTenantPackBindingLookup`, which replaces the placeholder
and is the
only `TenantPackBindingLookup` bean; `MarketBusinessDates` narrowed to bound tenants; and
`finaxis.deployment.markets` (`DeploymentMarketsProperties`). The tenant detail echoes the pack as
`regulatory_pack_code` (`packCodeOf`: the pack in force on the tenant's business date, else, while
the tenant is `DRAFT`, `PENDING_APPROVAL` or `PROVISIONING`, the pending pack, else null; see
"Decisions of the #512 fix wave").

The letters below are #512's own (the plan's), and each is the built state. Where the code and the
plan differ, the code is what is described, and the difference is noted under "Plan and code".

- **A. Bootstrap tenant not bound (superseded by Q17).** `V65` bound no tenant (ADR 0060 Q6), so
  `forTenant` refused `FINAXIS-LOCAL` with `regulatory.binding_missing` until an operator bound it.
  `V67` (readiness follow-up 4) now binds it to `KE-SASRA-NWDT` from its business date. Owner
  question O1 offers the alternative.
- **B. `V64` and `V65` do not interact at runtime.** Flyway applies `V64` first. `V64`'s guard
  refuses only while the table holds a row, and `V65` creates it empty. The test side changed:
  the shared test database now holds the table, so the three binding tests of
  `RegulatoryPackSeedMigrationIntegrationTests` empty it first and restore it.
- **C. Permissions.** `regulatory_policy.view` (`…014`, `VIEW`, `TENANT`, `LOW`),
  `regulatory_binding.request` (`…015`) and `regulatory_binding.approve` (`…016`) (`MUTATION`,
  `PLATFORM`, `HIGH`, each requiring `regulatory_pack.view`; module `regulatory`). The issue's name
  `regulatory_profile.view` is not used (owner question O2). `PLATFORM_SUPER_ADMIN` holds all
  three; every seeded `TENANT_ADMIN` and the bootstrap `local-admin` hold `regulatory_policy.view`
  only (V23's rule; the binding codes are the platform super administrator's, ADR 0060 Q12). The
  catalogue is 113 codes, 112 `ACTIVE`, and the E0 block `…001`-`…016` is fully allocated.
- **D. Application-role privileges.** `SELECT, INSERT` and a column-level `UPDATE` on `status`,
  `effective_from`, `effective_to`, `approved_by`, `decided_at`, `decision_reason`, `updated_at`,
  `updated_by` and `row_version`, after a `REVOKE ALL`. No `DELETE`. Listed in
  `NarrowedTablePrivileges`. The tenant, the pack and the requester are never rewritten, so a pack
  change is a successor, or a withdrawal of a draft's binding and a new one (Q5).
- **E. The window is inclusive.** `ex_organisation_regulatory_binding_in_force` is
  `daterange(effective_from, effective_to, '[]')` over `extensions.gist_uuid_ops`, for `ACTIVE` and
  `ENDED` rows, so an `ENDED` binding answers on its last day and its successor on its first. A
  change's approval sets the predecessor's `effective_to` to the successor's start minus one day,
  predecessor first, in the same transaction. The constraint is not deferrable.
- **F. Effective dates are business dates, never clock dates.** A draft's binding has no date
  until the tenant's approval sets it to the opening business date (the date the draft named, or
  the tenant's local today, as `ensureBusinessDate` keeps it). A change's start must be strictly
  after the current business date, checked at request and again at approval under the business
  date's `FOR SHARE` lock; a request gone stale while pending is refused at approval and must be
  rejected and requested again. An initial binding of a tenant that already has none names no
  date and starts on its current business date at approval.
- **G. The pack code is optional on create and amend, required to submit and to approve.** A
  submission with no pending binding is `regulatory.binding_required` (409), and the approval
  refuses again inside its transaction, so a tenant submitted before #512 cannot be approved.
- **H. Existing tenants without a binding.** Recovery is in "Pre-#512 pending tenants" below.
  `ACTIVE` and `SUSPENDED` tenants stay unbound (Q6) until an operator binds each one, except the
  bootstrap tenant, which `V67` binds (Q17). `REJECTED`,
  `DEPROVISIONED` and `ARCHIVED` tenants are never bound. Suspend, reactivate and deprovision read
  and move no binding (owner question O9).
- **I. Market checks at every act.** `finaxis.deployment.markets` is read at create and amend
  (`regulatory.market_not_deployed`, 422), whether or not a pack is named. The named pack is
  checked for existence, `ACTIVE` status and `market_code = country_code`, and all of these are
  re-checked at submission, at tenant approval, and at a change's request and approval. An amend
  that changes the country while a pending binding names a pack of the old market is refused
  `regulatory.binding_market_mismatch` unless the same amend names a pack of the new market.
- **J. Only the requester changes a draft's pack (ADR 0060 open item A, option a).** An amend
  that names a different pack while a binding is pending is refused
  `regulatory.binding_pack_change_not_requester` (403, audited `DENIED`) unless the amender is the
  pending binding's `requested_by`. The requester's change writes `WITHDRAWN` (no checker) and then
  inserts a new `PENDING_APPROVAL` row, in the amend's transaction. An amend that adds a pack to a
  draft with no pending binding makes the amender the requester. Owner question O5.
- **K. A pending change is rejected, never withdrawn (open item B, option a).** `WITHDRAWN` is
  written only by the draft path. `TenantBindingChangeService` has no withdraw method. Owner
  question O6.
- **L. Who checks.** A draft's binding is approved and rejected with the tenant, by the tenant's
  checker (`tenant.approve`, `tenant.reject`, and `TenantCheckerRule`), so the checker is never its
  requester, and the `approved_by <> requested_by` check is the backstop. A change needs
  `regulatory_binding.request` to be made and `regulatory_binding.approve` to be decided, and its
  decider may not be its requester (`regulatory.binding_checker_is_requester`, 403, audited). A
  system actor passes the permission guard and is then refused `regulatory.binding_system_actor`
  (403, audited).
- **M. Services, not routes.** The change routes, any binding list or detail, and
  `GET /api/v1/tenant/regulatory-profile` are #513's. No new `@GatedRead` read is added.
- **N. Audit and change rows.** Actions `regulatory_binding.request`, `.withdraw`, `.approve` and
  `.reject`, severity `HIGH`, under the tenant's organisation, entity type
  `ORGANISATION_REGULATORY_BINDING`, with the binding's id as the resource. Metadata keys are
  closed: `bindingId`, `packId`, `packCode`, `origin` (`TENANT_DRAFT` or `CHANGE_REQUEST`),
  `effectiveFrom` (`dd-MM-yyyy`, approval only), `predecessorBindingId` (approval, when it ended
  one) and `reasonLength` (rejection only). A refusal is a `DENIED` row, written through
  `recordIndependently`, whose `reason` is the stable code and whose `resourceId` is the binding
  when there is one; it carries no pack code and no text (see "Plan and code"). Change rows
  (`ConfigurationChangeRecorder`): module `regulatory`, table `organisation_regulatory_binding`,
  `ADD` of `pack_id` and `status` on insert, then `MODIFY` of `status` and the window dates on each
  transition, `approved_by` set on an approval's and a rejection's row. The reason is never a change
  value. A change approval writes two transitions, the predecessor's and then the successor's.
- **O. No cache invalidation.** `PolicySnapshotCache` is keyed by version id. The binding is read on
  every `forTenant`, so an approved change is seen on the first call dated on or after its start,
  on every replica.
- **P. `MarketBusinessDates` is per pack and counts bound tenants.** It returns the greatest
  `business_date` of the tenants that hold an `ACTIVE` or `ENDED` binding to the pack, whatever its
  window, or null when none does. A `PENDING_APPROVAL` binding does not count. Ended bindings do: a
  tenant that left the pack can only make "today" later, which refuses more and rewrites no past
  date. The calendar reads the bound pack's market and `weekend_days`
  (`RegulatoryCalendarProfileSource`, Q16). A seeded version 1 holds no `weekend_days`, so a tenant
  bound to it keeps the stand-in weekend until 2027-01-01, when `V66`'s version 2 (which holds
  `weekend_days`) is in force. With no bound tenant,
  the pack's current date is the UTC date (`PackVersionCurrentDate`): a pack that no tenant is bound
  to has no business-date past.

### Lock order

Every act takes the organisation first, `FOR SHARE` (`lockShared`). A change's request then takes
the pending binding (`FOR UPDATE`), then the open `ACTIVE` binding, then the pack (`FOR SHARE`),
then the business date (`FOR SHARE`) last. A change's approval or rejection takes the pending row
by id before the open one, the same order as a request, so the two cannot deadlock. Tenant approval
and rejection take the organisation `FOR NO KEY UPDATE` in lifecycle, which conflicts with `FOR
SHARE`, so a binding act and a tenant decision on one tenant serialise there.

A version approval takes its pack `FOR NO KEY UPDATE` (ERD "Lock order (decisions C and J)"), which
excludes a binding activation's `FOR SHARE` on that pack. So a tenant newly bound to the pack cannot
be omitted from the approval's future-date check: either the approval is first and the binding
activates after it, or the binding is first and the approval counts that tenant's business date,
refusing `effective_from_not_future` if it has reached `effective_from` (and approving otherwise).
Approval runs `READ_COMMITTED` and refuses an outer REPEATABLE READ or SERIALIZABLE transaction,
because its guarantee relies on per-statement snapshots taken after the pack lock is granted.

**Known limit (decision accepted, not fixed).** A bound tenant's business-date advance (lifecycle)
takes no pack lock, and the approval's bound-date read is unlocked. An advance that commits between
that read and the approval's commit can therefore land on `effective_from` while the predecessor is
briefly in force. Closing it would need the lifecycle advance to take the regulatory pack lock, a
cross-module change.

Two orders are deliberate. (1) Tenant approval writes `business_date` before it locks the binding
and the pack: `ensureBusinessDate` runs first, so the opening date exists when `activateForApproval`
reads it. The organisation lock already excludes every other binding act on that tenant, so nothing
can interleave. (2) A change approval takes the business date last, as the plan's order requires.

### Errors (decision D; the refusal codes)

Every code is a `RegulatoryBindingErrors` constant; the detail text names no pack, date, reason or
rate. "Audited" means a `DENIED` row is written before the refusal is thrown.

| Code | Status | Refused when | Audited |
| --- | --- | --- | --- |
| `regulatory.market_not_deployed` | 422 | The country is outside `finaxis.deployment.markets` | No |
| `regulatory.binding_pack_not_found` | 422 | No pack has the code | No |
| `regulatory.binding_pack_retired` | 422 | The pack is not `ACTIVE` | No |
| `regulatory.binding_market_mismatch` | 422 | The pack's market is not the tenant's country | No |
| `regulatory.binding_required` | 409 | Submission or tenant approval with no pending binding | No |
| `regulatory.binding_pack_change_not_requester` | 403 | A draft's pack changed by someone other than its pending requester | Yes |
| `regulatory.binding_pending_exists` | 409 | A second pending request (service check, or the index in a race) | No |
| `regulatory.binding_dates_overlap` | 409 | The window overlaps one in force (the constraint, in a race) | No |
| `regulatory.binding_checker_is_requester` | 403 | The decider is the pending binding's requester | Yes |
| `regulatory.binding_system_actor` | 403 | A system actor requests or decides | Yes |
| `regulatory.binding_platform_organisation` | 409 | The target is the `PLATFORM` organisation | No |
| `regulatory.binding_tenant_not_found` | 404 | The organisation id names no tenant | No |
| `regulatory.binding_tenant_not_operating` | 409 | The tenant's status does not allow the act | Yes (not on submission) |
| `regulatory.binding_not_found` | 404 | The binding id names no binding of the tenant | No |
| `regulatory.binding_transition_not_allowed` | 409 | The binding is no longer `PENDING_APPROVAL` | No |
| `regulatory.binding_stale` | 409 | The conditional update matched no row | No |
| `regulatory.binding_effective_from_required` | 422 | A change of a bound tenant names no start | No |
| `regulatory.binding_effective_from_not_allowed` | 422 | An initial binding of a tenant with none names a start | No |
| `regulatory.binding_effective_from_not_future` | 422 | The start is not after the current business date | No |
| `regulatory.binding_starts_before_predecessor` | 422 | The start is not after the start of the binding it ends | No |
| `regulatory.binding_pack_unchanged` | 422 | A change names the pack already bound | No |
| `regulatory.binding_reason_invalid` | 422 | A rejection reason is blank or over 500 code points | No |

The permission gate answers the usual named 403 of ADR 0030 (`MissingPermissionException`, through
`requirePermissionWithViews`) before any lookup.
A refusal of an unknown tenant writes no row, because `audit_event.organisation_id` is a foreign key
to an organisation that does not exist.

### Change requests

- **Request.** Needs `regulatory_binding.request`. The tenant is `ACTIVE` or `SUSPENDED`. No
  binding may be pending. With no binding in force, the start must be null and the pack is the
  request's own. With a binding in force, the pack must differ, the start is required, it must be
  strictly after the current business date, and strictly after the start of the binding in force.
- **Approval.** Needs `regulatory_binding.approve`, by a person who is not the requester. The
  pending binding must still be pending. The pack is re-checked, and the start is re-checked against
  today. With a binding in force, that binding ends on the day before the new start, then the new
  one becomes `ACTIVE` from its start. With none, the new one starts on the current business date.
  A start that went stale while the change was pending fails the not-future or the predecessor
  refusal at approval, and the change must then be rejected and requested again.
- **Inclusive ends.** A start is the first date in force and the predecessor's end is the day before
  it. Exactly one binding is in force on any date.
- **Rejection.** Requires a reason of 1 to 500 code points that is not blank. The audit row holds
  its length. A pending change is never withdrawn (decision K).
- **System actor against `PLATFORM`.** The permission check comes first. Then the platform check
  refuses with `regulatory.binding_platform_organisation` (409, no row) before the system-actor
  check runs, so a system actor that holds the code gets 409 there, not 403.

### Pre-#512 pending tenants (decision H)

A tenant submitted before #512 is `PENDING_APPROVAL` with no binding. Its approval is refused
`regulatory.binding_required`, and the transaction rolls back, so no tenant is approved without a
binding. Recovery, in order:

1. The checker returns it for changes (`tenant.reject`; the tenant goes back to `DRAFT`, and its
   binding, having none, is untouched).
2. A maker amends it with `regulatory_pack_code`. The amend needs `DRAFT`, so step 1 comes first.
   The amender becomes the requester of the new pending binding (decision J).
3. The maker resubmits. `submit` refuses with `regulatory.binding_required` until step 2 has run.
4. A checker other than the maker, the submitter and the amenders approves. The approval activates
   the binding from the opening business date.

### Decisions of the #512 fix wave

- **(a) What `regulatory_pack_code` shows.** The pack in force on the tenant's business date. Else,
  while the tenant is `DRAFT`, `PENDING_APPROVAL` or `PROVISIONING`, its pending pack, whether or not
  it has a business date (a draft may carry one, #271). Any other tenant (`ACTIVE`, `SUSPENDED`,
  `REJECTED`) shows null until a binding is in force, so an unapproved pending pack of an active
  tenant is never shown. A pending change of a bound tenant is never shown either: the tenant detail
  answers the pack it is bound to today.
- **(b) Visibility (decision Q).** `GET /api/v1/tenant` shows the pack code to any `tenant.view`
  holder. The code is low sensitivity; the `regulatory_policy.view` gate covers the policy, not the
  code. The owner may tighten this.
- **(c) Refusals without a row.** In the change service, a system actor acting on the platform
  organisation gets 409 (`regulatory.binding_platform_organisation`), not 403, and an unknown tenant
  gets 404; neither writes an audit row, because an audit row needs an existing tenant. A rejection
  reason that is blank or over 500 code points is refused without a row.
- **(d) Isolation of the #513 routes.** A route added by #513 runs at READ COMMITTED, the default.
  The lock protocol relies on READ COMMITTED re-evaluating a row after a lock wait. Under
  SERIALIZABLE the request-after-approve race surfaces as a `40001` serialization failure and a
  retry, not as a clean refusal.
- **(e) Stale change requests.** A change whose start the business date has reached goes stale.
  Its approval is refused, so reject it and request it again (the runbook's "Active and suspended
  tenants" section).
- **(f) The predecessor.** An approved change ends its predecessor on the day before the successor
  starts. The predecessor keeps its `approved_by`; the ending checker is on its change row. The
  approval's audit row names `predecessorBindingId`. The predecessor's `ENDED` transition has change
  rows but no audit row of its own.
- **(g) Stranded pending rows (known limits).** A pending change on a tenant that is later
  deprovisioned cannot be rejected (a rejection needs an `ACTIVE` or `SUSPENDED` tenant), and a
  draft's pending binding whose requester can no longer act is cleared only by rejecting the
  tenant. Both are inert (no binding comes into force) and are owner questions O9 and O5.

### Plan and code

These differences were found while documenting. The code is the reference.

- **Lock order in a change request.** The adjustments said to take `lockOpenActive` right after
  `lockShared`. The code takes the pending row first, then the open `ACTIVE` one, as the class's
  own documentation states and as the approval and rejection do. Taking the open row first in
  `request` would invert the order the other two use, so the code's order is the one to keep.
- **Refusal row.** Decision N said a refusal row carries "`bindingId` or `packCode`". The
  adjustments override it: a refusal carries the code and an optional `bindingId` only, because a
  pack code can be caller input.
- **Start-up.** Decision D8 and Q13 name a start-up refusal. #512 built none; `finaxis.deployment
  .markets` is read at draft time only.
  The start-up checks are built in #514 ("As built (#514)").

### Tests and fixtures

- **Reserved markets and years.** The test deployment serves `KE,TZ,XO,XP,XQ,XR,XS,XT`. `XW` is
  deliberately absent, for the refusal tests. Committed binding rows use years 2053 to 2058.
- **Fixtures.** A fixture that approves a tenant names a pack (`TestRegulatoryPacks.KENYA`, the
  seeded `KE-SASRA-NWDT`), because approval activates a binding.
- **Caveat.** A bound fixture tenant carries its business date into the pack's current date:
  `PackVersionCurrentDate` uses the later of the UTC date and the greatest bound business date. In a
  shared test context, binding a fixture tenant to a seeded pack moves that pack's current date for
  every later test class in that context. The one test that named a business date (2055) now binds
  through a pack of its own in market `XT`, never the seeded Kenyan pack. A test that moves a
  shared row restores it, as the test rules require.
- **Pinned paths.** `TenantApprovalBindingIntegrationTests` pins the refusal of a pre-#512 pending
  tenant (`an approval without a pending binding is refused and writes nothing`), the return, amend
  and resubmit path (`a returned tenant keeps its pending binding and approves after an amend and
  resubmit`), the rollback of an activation, and the platform organisation's refusal. The last is
  the lifecycle's own guard, `lifecycle.platform_organisation_protected`, which runs before any
  binding is read on the tenant routes. So `regulatory.binding_platform_organisation` is reached
  only through the change service.

### Owner questions

The owner confirmed O1 to O10 as built on 2026-12-23 (#527); O8 and O10 are numbered as in the
pull request of #512. A tenant in `PROVISIONING` counts as a draft where its detail shows the
pending pack.

- **O1.** The bootstrap tenant: bind it by `V65` (the issue's bullet), or by an operator through
  route #513 (A, built). The first needs an amendment to ADR 0060 Q6 before any change. (Answered
  later: option A was built for #512, and readiness follow-up 4 bound the bootstrap tenant by `V67`,
  ADR 0060 Q17.)
- **O2.** The name `regulatory_policy.view` (the ERD) against `regulatory_profile.view` (the issue).
- **O3.** The pack code is optional on create and amend and required at submit and approval (G).
- **O4.** `finaxis.deployment.markets` has no production default (D8, the start of the property).
- **O5.** Open item A, option a: only the requester changes a draft's pack (J).
- **O6.** Open item B, option a: a pending change is rejected, never withdrawn (K).
- **O7.** The Q13 split for #514, recorded in ADR 0060's Q13 note: the market half fails by
  default, the binding half warns first.
- **O8.** No pack version need be in force when a binding starts.
- **O9.** Suspend, reactivate and deprovision do not touch a binding (H).
- **O10.** An existing tenant's first binding is dated at its approval.

## As built (#513)

#513 adds **no migration, table, grant, permission, trigger or audit row** (decision A, R). It is
the
regulatory module's first inbound web adapter and its first `@GatedRead` query services:

- `regulatory.adapter.inbound.web`: four controllers (`PlatformRegulatoryPackController`, rows 1-5;
  `PlatformRegulatoryPackVersionController`, rows 6-12; `PlatformRegulatoryBindingController`, rows
  13-17; `TenantRegulatoryProfileController`, row 18), their DTOs and mappers, and the ambient
  caller reader `RegulatoryCaller` (decision L).
- `regulatory.application.query`: `RegulatoryPackQueryService`, `RegulatoryBindingQueryService` and
  `RegulatoryProfileQueryService`, each method `@GatedRead`, over two read-only ports
  (`RegulatoryReadPorts.kt`) with one jOOQ adapter (`JooqRegulatoryQueryStores`).
- Three small changes to the mutation services (decisions D and E), the permission port's tenant
  check for the profile (decision K), and `regulatory/package-info.java` (decision M).

### Routes

18 operations over 15 distinct path strings, all under `/api/v1`. The full table with the request
and
answer of each is in `docs/api/foundation-api.md` ("Regulatory Packs (Platform, #513)", "Tenant
Regulatory Bindings (Platform, #513)", "Regulatory Profile (#513)"); the route-to-permission rows
are
in `docs/security/authorization-model.md` ("Regulatory REST routes (#513)").

| Rows | Operation | Permission |
| --- | --- | --- |
| 1 | `GET /platform/regulatory-packs` | `regulatory_pack.view` |
| 2 | `GET /platform/regulatory-packs/{pack_id}` | `regulatory_pack.view` |
| 3 | `GET /platform/regulatory-packs/{pack_id}/versions` | `regulatory_pack.view` |
| 4 | `GET .../versions/{version_id}` | `regulatory_pack.view` |
| 5 | `GET .../versions/{version_id}/diff[?against]` | `regulatory_pack.view` |
| 6 | `POST /platform/regulatory-packs/{pack_id}/versions` | `regulatory_pack.propose` |
| 7 | `PATCH .../versions/{version_id}` (amend) | `regulatory_pack.propose` |
| 8 | `POST .../versions/{version_id}/submit` | `regulatory_pack.propose` |
| 9 | `POST .../versions/{version_id}/withdraw` | `regulatory_pack.propose` |
| 10 | `POST .../versions/{version_id}/return` | `regulatory_pack.approve` |
| 11 | `POST .../versions/{version_id}/reject` | `regulatory_pack.approve` |
| 12 | `POST .../versions/{version_id}/approve` | `regulatory_pack.approve` |
| 13 | `GET /platform/tenants/{tenant_id}/regulatory-bindings` | `regulatory_pack.view` |
| 14 | `GET .../regulatory-bindings/{binding_id}` | `regulatory_pack.view` |
| 15 | `POST /platform/tenants/{tenant_id}/regulatory-bindings` | `regulatory_binding.request` |
| 16 | `POST .../regulatory-bindings/{binding_id}/approve` | `regulatory_binding.approve` |
| 17 | `POST .../regulatory-bindings/{binding_id}/reject` | `regulatory_binding.approve` |
| 18 | `GET /tenant/regulatory-profile` | `regulatory_policy.view`, tenant-wide |

The mutations are `@IdempotentMutation(scope = PLATFORM)` (row 18 is a read). Each `@PreAuthorize`
names only the mutation code; the service checks the view it implies. Rate limiting reuses the
existing path rules `platform-read`, `platform-command` and `tenant-read` (decision N).

### Decisions A-R (one line each; the built choices)

- **A.** No migration and no new permission: every gate exists (`V59`, `V65`).
- **B.** The route table above; paths under `/api/v1`.
- **C.** Errors use the centralised customizer; controllers document only route-specific errors,
  with no `content`, and never 401, 403 (generic), a mutation's generic 400 or 409, 413, 415 or 500.
- **D.** Every pack-version route is nested under its pack; the six version commands that take only
  a
  version id gain `packId`, and `PackVersionTransitions.lockLegal` answers 404 on a mismatch, after
  the permission check and the lock, before the legality check.
- **E.** `PackVersionProposalService`, `PackVersionDecisionService` and `TenantBindingChangeService`
  inject `RegulatoryPermissionGuard` directly, so `ReadGateRules` counts them as governed services;
  no allowlist entry.
- **F.** Every route runs in the idempotency executor's `DEFAULT` transaction (READ COMMITTED). No
  regulatory `IdempotencyTransactionBoundary` is registered, and no route declares `SERIALIZABLE`.
- **G.** The version diff compares stored parameters at their own current revision, canonicalised,
  sorted by key. The default baseline is the predecessor: the pack's `APPROVED` or `SUPERSEDED`
  version with the latest `effective_from` strictly before this one's, never the version itself. A
  first version has none: every key is `ADDED` and `against_version_id` is `null`. `against` must be
  a
  version of the same pack (`404` otherwise); `against` equal to the version answers an empty list.
  Any status may be diffed.
- **H.** A version's parameters (at most 100) and a diff (at most the catalogue's keys, 17 in v1,
  and
  never more than 200) are returned whole inside the resource. Collections (packs, versions,
  bindings)
  are `ApiPage`s with `page` (default 0) and `size` (default 25, 1-100).
- **I.** Public JSON is snake_case. Dates are `dd-MM-yyyy`, datetimes ISO-8601 offset. A parameter
  value is any JSON value, kept as its own text (`apiJsonCodec.mapper`), so `"12.5000"` stays a
  string.
  The 100-parameter cap is in the request DTO (`@Size`, a `400` `validation_failed`) and in the
  service (`422` `regulatory.pack_version_too_many_parameters`).
- **J.** Binding routes live under the tenant, `/platform/tenants/{tenant_id}/regulatory-bindings`.
  The reads need `regulatory_pack.view` in the platform organisation. An unknown tenant is `404`
  `regulatory.binding_tenant_not_found`. The platform organisation lists an empty page. A mutation
  answers the binding it wrote, read back by its id through the gated detail, so the response
  carries
  `regulatory_pack_code`.
- **K.** `GET /api/v1/tenant/regulatory-profile` is tenant context only; the organisation is the
  caller's active one and is never a parameter. The guard gains a tenant-scope
  `requireTenantPermission` (`requirePermissionWithViews` at the caller's organisation). Order: the
  permission, the business date (no row: `409` `regulatory.binding_missing`),
  `RegulatoryPolicy.forTenant`
  (`409` `regulatory.binding_missing` or `regulatory.pack_version_missing`), then the version, the
  pack
  and the stored parameters at their revision. The answer holds `organisation_id`, `business_date`,
  `market_code`, `pack`, `version`, `supported_languages`, `default_language` and `parameters`.
- **L.** `RegulatoryCaller` (`internal object`, no bean, no interface) reads
  `RequestContexts.current()`:
  `platformActorId()` needs the platform organisation, `tenant()` any other. It refuses with
  `platform_context_required` (a platform route without a platform caller) and
  `tenant_context_required` (a tenant route without a tenant caller, or with a platform caller).
- **M.** `regulatory/package-info.java` adds `common::web-api`, `common::web-idempotency` and
  `common::web-versioning`. No new named interface: nothing outside `regulatory` uses the new types.
- **N.** Rate limiting: no change. No new policy id or property.
- **O.** Enums and statuses are on the wire by their domain names. A malformed `status` or
  `market_code` filter is `400` `invalid_parameter`.
- **P.** A version detail shows `status_reason`, `content_digest` and the actor ids; a binding
  detail
  shows `decision_reason`. They are platform-only data behind `regulatory_pack.view`. They are not
  written to `audit_event`, whose rule is #366's.
- **Q.** Amend is `PATCH`; an unchanged parameter set answers `200` with the version unchanged.
- **R.** No audit, change-row or telemetry change. Reads audit nothing. The routes call services
  that
  already write their rows.

### Accuracy notes (for a later reader)

- The binding response field is `decided_by`. It holds the person who approved the binding, or who
  rejected it when its status is `REJECTED`; it is not an `approved_by` field.
- The pack-version routes answer author-only acts (`PATCH`, `submit`, `withdraw`) and checker acts
  (`return`, `reject`, `approve`) with route-specific `403`s (separation of duties). `withdraw`,
  `return` and `reject` accept an empty body, so a missing reason is the service's `422`
  `regulatory.pack_version_reason_required`, not a `400`.
- `propose` answers `201` with a `Location` header (the version's URL). The list `200`s carry no
  explicit item schema in the OpenAPI document.
- `checker_is_submitter` (`regulatory.pack_version_checker_is_submitter`) is **unreachable through
  the API**: submission requires the author, so the submitter is always the author, and the author
  is
  refused first. It is defence in depth. `PlatformRegulatoryPackVersionApiIntegrationTests` proves
  it
  by planting `submitted_by` through the owner connection (`ownerDsl`). Do not delete that test as
  dead code.
- Every route runs at READ COMMITTED (decision F). Under `SERIALIZABLE` the binding races (#512's
  lock
  protocol) would surface as `40001` retries, not clean refusals; see "Decisions of the #512 fix
  wave"
  (d).
- The profile's `version.effective_to` is the in-force version's last day, and an approved successor
  version may set it. No pending or scheduled change is shown (O7).
- Dates in every example are `dd-MM-yyyy`. An unbound tenant is `409` `regulatory.binding_missing`,
  and
  a bound pack with no version in force is `409` `regulatory.pack_version_missing`.

### Smoke checks (`scripts/local-smoke.sh`)

The tenant section reads the profile and accepts only `200` (printing the pack, the version,
`default_language` and `supported_languages`): `V67` binds the bootstrap tenant (ADR 0060 Q17), so
`409` `regulatory.binding_missing` fails the run. The smoke script makes no binding request. The
platform section lists the Tanzanian packs (`page.total_items` is 2),
reads
version 1 with its parameters and diffs it (`against_version_id` is null), requests a binding of
`FINAXIS-LOCAL` to `KE-SASRA-NWDT` (`201`, or `409` `regulatory.binding_pending_exists` on a rerun),
checks the requester's own approval is refused `403` `regulatory.binding_checker_is_requester`, and
lists the bindings. Approval by a distinct checker is not exercised live (one platform identity is
seeded locally); it is covered by the integration tests.

### Tests and reservations

- Test markets `XU` (pack-version routes) and `XV` (bindings and the profile), both in
  `src/test/resources/application.yaml`'s `finaxis.deployment.markets`. `XW` stays absent.
- Test years 2059-2064. Regulator `R513` in the test support. Every test pack has its own licence
  class (`"L"` plus a base-36 `AtomicLong` value, at most 16 characters, never a truncated UUIDv7).
- Seeded-pack tenants (the Tanzanian and Kenyan language tests) are created through
  `TenantAdminOrganisationFixture`, bound from today, never to a seeded pack dated in a reserved
  year.
- Every assertion narrows to the test's own ids, since the database is shared per JVM.

### Owner questions (for sign-off; the choice built is the recommended one)

The owner confirmed O1 to O14 as built on 2026-12-23 (#527).

- **O1. Profile of an unbound tenant.** Built: `409` `regulatory.binding_missing` (W3 has no default
  market; W7 puts the language default in the pack). Confirmed 2026-12-23.
- **O2. Who reads a tenant's bindings.** Built: `regulatory_pack.view` in the platform organisation,
  so bindings stay with the packs they name; `tenant.view` would show them to platform support
  staff.
- **O3. Binding paths.** Built: `/platform/tenants/{tenant_id}/regulatory-bindings`, which matches
  the per-tenant service and needs no unbounded cross-tenant list.
- **O4. Version paths.** Built: nested under the pack, with the pack checked (`404` on a mismatch,
  decision D). The issue places the routes under `/regulatory-packs`.
- **O5. Diff baseline.** Built: the predecessor by default, `against` optional (decision G).
- **O6. Bounded arrays.** Built: a version's parameters and a diff are returned whole, not paged
  (decision H). CLAUDE.md's rule is about collections.
- **O7. A scheduled pack change on the profile.** Built: not shown. The tenant detail does not show
  one
  either (#512 fix wave (a)).
- **O8. Which parameters the tenant sees.** Built: every stored key of the version in force, with
  citations (W7; citations are public law).
- **O9. Rate limits.** Built: reuse `platform-read`, `platform-command` and `tenant-read`; no new
  policy.
- **O10. Governed mutation services.** Built: inject `RegulatoryPermissionGuard` into the three
  services (decision E), not an allowlist entry in `ReadGateRules`.
- **O11. Isolation.** Built: `DEFAULT` (READ COMMITTED) and no regulatory boundary (decision F).
- **O12. Profile date.** Built: the tenant's current business date only. No `as_of` parameter.
- **O13. Amend verb.** Built: `PATCH .../versions/{version_id}` with the whole parameter set (Q).
- **O14. A version's transition history.** Built: no route in #513.
  `RegulatoryPackVersionTransitionLog`
  exists for a later route; `GET .../versions/{id}/transitions` is not built.

## As built (#514)

#514 adds **no migration, table, grant, permission, route, trigger or audit row** (decision A). Its
production code is in `regulatory`: the two check modes on `DeploymentMarketsProperties`, the
`DeploymentTenantReport` service, the read-only `DeploymentTenantStore` port with its jOOQ adapter
`JooqDeploymentTenantStore`, and the start-up bean `DeploymentTenantStartupCheck`. The rest is test
code under `segregation`, which runs in `qualityGate`. The operator's procedure is
`docs/operations/country-deployments.md`; the decision record is ADR 0060's Q13 amendment and D8's
"As built (#514)".

### Decisions A-R (one line each; the built choices)

- **A.** No migration, permission, route or production table change; the checks read
  `organisation`, `business_date` and `organisation_regulatory_binding`.
- **B.** The market check refuses a live tenant (`PROVISIONING`, `ACTIVE`, `SUSPENDED`,
  `DEPROVISIONING`) outside the markets; other statuses warn; `PLATFORM` is exempt.
- **C.** The binding check reports `ACTIVE` and `SUSPENDED` tenants with no binding in force on
  their business date (a tenant with no business-date row is unbound); default `WARN`.
- **D.** Two properties on `finaxis.deployment` (`market-check`, `binding-check`) of the enum
  `regulatory.config.DeploymentCheckMode` (`FAIL`, `WARN`, `OFF`), not `config`'s enum.
- **E.** `afterSingletonsInstantiated`: both `OFF` returns before the report; `FAIL` is
  `check(false)`, which fails `SpringApplication.run`; a database error refuses under the half's
  `FAIL` and is logged under `WARN`, naming only the exception's simple class name.
- **F.** Each line names the property and its override, the served markets, counts per country
  and status, up to ten ids (sorted) and the runbook section; never a tenant code, name, number,
  email or URL.
- **G.** The bootstrap tenant `FINAXIS-LOCAL` (`V3`, `KE`, `ACTIVE`, bound by `V67` to
  `KE-SASRA-NWDT`) is not exempt from the market check; a
  non-`KE` deployment starts once under `WARN`, deprovisions it (which ends in `DEPROVISIONED`) and
  restarts with the default.
- **H.** The start-up behaviour is tested both ways: unit tests with a fake store (each mode and
  half, `OFF` never reads), and an integration test per case on a scratch database, with the
  planted markets `QM` and `QN` (ISO 3166 user-assigned codes, used nowhere else).
- **I.** One shared suite configuration, `segregation.SegregationTestConfiguration`
  (`PostgresTestConfiguration` and the planted controller), with one cached context and its own
  database; the rate limiter stays on, with every policy's capacity raised to 1,000,000.
- **J.** The route inventory is machine-driven from the `RequestMappingHandlerMapping` bean, limited
  to production classes, and scoped by path: `INFRASTRUCTURE`, `AUTH`, `PLATFORM`, `TENANT`.
- **K.** Registries in `segregation.SegregationRegistry` (path kinds, query and body samples,
  not-exercised routes, infrastructure and auth routes, unseeded and digest-exempt tables,
  must-show-data routes), each checked for completeness and staleness by a rule test.
- **L.** Five oracles: differential against an unknown id, foreign data (no B id or marker in A's
  responses), positive control (B's own `2xx`, and B's data on must-show routes), B untouched (a
  per-table digest as the owner), and platform routes refusing a tenant. Oracle 5 accepts exactly
  `403` (`forbidden`, or `platform_context_required` for the context gate). A `400` is not a pass:
  it leaves the gate unproven and is a finding unless the route is listed in
  `PLATFORM_ROUTES_REFUSED_BY_VALIDATION` (empty), and any other answer is a finding. Platform
  probes send fresh path ids, never A's ids. A tenant identifier probe is
  `REFUSED_IDENTICALLY` when its answer is a `4xx` identical to the unknown-id answer and that
  answer is outside the not-exercised set (`IdProbeRule`, `ProbeSender.isNotExercised`).
  **A server error is a finding, never a refusal** (#514 review F7; `FindingType.SERVER_ERROR`,
  decided by the pure `IdProbeRule.serverError`, status `>= 500`): either answer of an identifier
  pair, the own-id control, a value probe, a collection probe and B's positive control. A handler
  that fails before it looks up either id answers both alike, and the generic `500` would
  otherwise agree and pass as `REFUSED_IDENTICALLY`. B's control answering `5xx` is a
  `SERVER_ERROR` finding, not `POSITIVE_CONTROL_FAILED`.
- **M.** Probes per tenant route: path, query, body and collection; a mutation with no identifier
  is `CONTEXT_ONLY` and is not sent. A collection `GET` with at least one optional uuid filter
  also gets an **own-ids, unfiltered** probe (#514 review F8): A's own ids for the required
  parameters and the `CONTROL_QUERIES` sample, and no optional identifier filter at all, not even
  the scope parameter `fiscal_period_id`. An optional filter set to one of A's ids can hide B's
  rows of a route whose tenant predicate is missing, and a per-identifier probe replaces only one
  filter at a time, so this probe is the one that sees an unscoped list. Only when the answer is
  `accounting.report_scope_invalid` (a route that cannot answer without a period or a date range)
  is it resent with `CONTROL_SCOPE_PARAMETERS` kept, and its `target` then reads
  "own ids, unfiltered, scope kept". Judged by `namesB` and the `5xx` rule; a non-`2xx` answer
  with no finding is `NOT_EXERCISED` (`CollectionRule`), never a refusal.
- **N.** Stores are proven where a route reaches them and by the B-untouched digest; a table ratchet
  requires every tenant table to be seeded or listed with a reason.
- **O.** `DataKeySegregationTests`: an ArchUnit pin of the classes that use `TenantDataCipher`, the
  cross-tenant decryption and context refusals, and a transplanted envelope read through
  `GET /api/v1/tenant/settings/{key}` (the dormant sensitive-setting path, planted by the owner).
- **P.** The planted leak, `segregation.planted.PlantedLeakController`, is in test sources only and
  reads and writes `branch` without an organisation filter, has a `boom` route that always throws,
  and lists `user_branch_assignment` unscoped (`/segregation-probe/branch-assignments`); an ArchUnit
  rule keeps `segregation` out of production.
- **Q.** The documents: the Q13 amendment (B, C, G), the status line "Built status (#514)", this
  section, `CLAUDE.md`, the inventories and the runbook. #515 stays planned.
- **R.** `TenantSegregationSuiteTests` writes `segregation-report.json` and `segregation-report.md`
  under `build/reports/tenant-segregation` from one run (commit, dirty flag, the latest Flyway
  version, counts by scope and probe kind, every route's outcome, the not-exercised routes with
  reasons, the platform refusals, the per-table digest, the data-key and auth classes, the planted
  leak). No ids, markers, codes, names or emails. CI uploads it from each test shard, 90 days,
  with the suite's JUnit XML (`TEST-*Segregation*.xml`) and `overwrite: true`; only the shard that
  ran the suite has files to upload.

### Conflicts between the issue and the code, and their resolutions

1. "An active tenant's market" (the issue) against "any tenant" (Q13 decision A): B, live statuses
   refuse and the rest warn.
2. Q13 decision A refuses an unbound tenant; the #512 note recommends `WARN` first: C, the binding
   half warns by default.
3. The bootstrap tenant is `KE`, so a Tanzanian deployment refuses its first start: G, a documented
   first start, not a code exemption.
4. "Every tenant-scoped route and store": every route is enumerated by machine; stores are proven
   where reachable and by the digest (N), and the report says so.
5. "Data keys unusable across tenants": #505 proves the cipher; the sensitive-setting path has no
   catalogue key yet, so O plants the row by hand.
6. "One deployment per country" against a list of markets: the property stays a list; the runbook
   requires one market in production (O5).
7. The issue's "Rules" allow one migration and the issue says none: A, no migration.

### Known limits of the suite

- A `REFUSED_IDENTICALLY` probe proves that the lookup ran only where the refusal is the lookup
  itself: a `404`; a `409` or `422` whose code, or code and detail, is in `REFERENCE_LOOKUP_CODES`
  or `REFERENCE_LOOKUP_REFUSALS` (`ProbeSender`); or a route whose own-id control answers `2xx`
  (`SegregationRegistry.OWN_ID_CONTROLLED_LOOKUPS`). Any other `4xx` identical to the unknown-id
  answer shows that the two answers agree, not that a lookup ran. A probe whose unknown-id answer
  proves nothing about segregation (`ProbeSender.isNotExercised`) fails the suite unless its route
  is listed in `NOT_EXERCISED` with a reason.
- The inventory is MVC-only. RFC 9728 and actuator endpoints are infrastructure, not in it.
- Tables without a seeded row are listed in `UNSEEDED_TENANT_TABLES`, each with its reason; the
  count is under "Results recorded by the sweep".
- Oracle 5 (platform routes) accepts exactly `403` (decision L). A `400` is a finding unless the
  route is in `PLATFORM_ROUTES_REFUSED_BY_VALIDATION`. No planted platform leak exists.
- The data-key probes pin four classes that use `TenantDataCipher`, by name
  (`DataKeySegregationTests`): the cipher's own class `AesGcmTenantDataCipher`, its extension
  facade `TenantDataKeysKt`, and its two users `JooqOrganisationSettingsStore` (the
  sensitive-setting store) and `OrganisationSettingCiphertextSource` (the key rotation's ciphertext
  source).
- Two defects in the data-key path were found by this suite, and their production fix is **not in
  this PR**: a stored sensitive setting served in clear when its catalogue key is non-sensitive, and
  an unreadable envelope answered `500` instead of `409 data_keys.unavailable`. The fix is a
  separate small PR below this one, which merges first ("fix(settings): mask a stored sensitive row
  and map an unreadable envelope (#505)"). The suite asserts both
  behaviours: the caller's own envelope is served masked with `sensitive: true`, and a foreign
  envelope answers exactly `409 data_keys.unavailable` with no plaintext, marker or organisation id.
- Positive controls drop optional uuid filters, and so does the own-ids, unfiltered probe (decision
  M). **Residual limit:** a report route that refuses without a period (`report_scope_invalid`)
  is resent with A's `fiscal_period_id`, which scopes the report to A's period. A tenant predicate
  missing from such a report's aggregate is hidden wherever A's period holds no row of B's, so
  those routes are judged only by the period-scoped probe; the list is in "Results recorded by the
  sweep". A planted route proves the unfiltered probe on the list route it is built for
  (`PlantedLeakController`, `branch-assignments`).
- A server error from a probe is a finding, not a refusal (decision L): the suite fails on it, and
  the planted `branches/{branch_id}/boom` route proves it. The finding is `SERVER_ERROR` on a tenant
  route; on a platform route it is a finding (`PLATFORM_ROUTE_REACHED` on a platform route).
- The stores reached only by jobs are outside the HTTP surface (the proof sweep, the retention job
  and the data-key maintenance).

### Results recorded by the sweep (#514, final run)

This is the one place where the suite's results are recorded. Other documents link here. The
figures were recorded from the working tree of the change that introduced them (the review-F7/F8/F9
changes; that tree was dirty, and the report's `git_dirty` flag says so). They are read from
`build/reports/tenant-segregation/segregation-report.json` and the JUnit XML of the same run; re-run
the suite on the clean commit when the next quality gate runs there.

- Production findings: 0 (`FindingType.SERVER_ERROR` included). Routes: 227 (166 tenant, 61
  platform). `NOT_EXERCISED` is empty: every probe pair is exercised.
- Probe outcomes (329 probes; 311 before the own-ids, unfiltered probe): `REFUSED_IDENTICALLY` 213,
  `NO_FOREIGN_DATA` 113, `FOREIGN_DATA_ONLY` 3, `FAILED` 0. By kind: path 107, query 37, body 34,
  collection 90 (18 of them the own-ids, unfiltered probe), platform context 61.
- Own-ids, unfiltered probe (decision M): 18 routes carry an optional uuid filter, so each got one.
  14 answered unscoped and named no tenant B. 4 answered `accounting.report_scope_invalid` and were
  resent with the scope kept (A's own period): `reports/trial-balance`,
  `reports/trial-balance/export`, `reports/account-rollup` and `reports/income-statement`. Those
  four are the residual limit above. The 18 routes: `accounting/fiscal-periods`,
  `accounting/fx-revaluations`, `accounting/gl-accounts/{id}/balance`, `accounting/journals`,
  `accounting/reports/balance-sheet`, `accounting/reports/gl-accounts/{id}/ledger`, the four
  report routes above, `tenant/audit-events`, `tenant/audit-events/export`,
  `tenant/authority-limits`, `tenant/branch-assignments`,
  `tenant/business-calendar/closures`, `tenant/configuration-changes`, `tenant/memberships` and
  `tenant/role-assignments`.
- Oracle 5: 61 platform routes probed, 61 refused with `403`, `GATE_NOT_PROVEN` 0.
  `PLATFORM_ROUTES_REFUSED_BY_VALIDATION` is empty and its stale check is in place.
- Reference lookups: 6 registry entries (`REFERENCE_LOOKUP_CODES` and
  `REFERENCE_LOOKUP_REFUSALS`), each observed by the sweep on 27 probe answers.
- Unseeded tables: 15 (`UNSEEDED_TENANT_TABLES`). Digested tables: 53, all unchanged by the sweep.
  `DIGEST_EXEMPT_TABLES` is empty, so every digested table is covered by the B-untouched digest.
- Planted defects (`PLANTED_TOTAL`, asserted by "the detector reports every planted leak"): 12
  findings. `FOREIGN_DATA` 4 (the by-id read, the list, the detail and the unscoped branch
  assignments, the last found only by the own-ids, unfiltered probe), `DIFFERENTIAL_MISMATCH` 3
  (read, rename, detail), `TENANT_DATA_CHANGED` 1 (rename) and `SERVER_ERROR` 4 (the `boom` route:
  an id answer for B, an id answer for an unknown id, A's own probe and B's own control).
- Segregation package: 91 tests in 13 classes. `TenantSegregationSuiteTests` alone took about 9.6
  minutes (575 s). The run of the 17 classes the brief names (the segregation package, the route
  inventory, the architecture rules and the regulatory documentation test) was 119 tests with no
  failure, 10 minutes 26 seconds of test-task wall time.
- Full `./gradlew test`: 6774 tests, about 29.5 minutes, measured before this change. It was not
  re-run for this change, which adds three segregation tests; by that arithmetic the count would
  be 6777, and that figure is not measured.
- The envelope defects above are fixed on their own branch, not in this PR.

### Owner questions

Each question states the options and the recommendation. "Recommended, built" means the code does
what is recommended; "pending owner" means no code or decision exists yet.

The owner confirmed O1 to O8 and O10 to O12 as built on 2026-12-23 (#527). O9 is not confirmed: the
runbook's facts are not recorded, and the owner carried them to go-live. O13 was decided that day (a
start-up setting, #719) and is built.

- **O1. Which tenants refuse the start.** (A) Live statuses refuse (`PROVISIONING`, `ACTIVE`,
  `SUSPENDED`, `DEPROVISIONING`), the rest warn (**recommended, built**, decision B). (B) Every
  tenant but `PLATFORM`, as Q13's text reads. (C) `ACTIVE` only, as the issue's word reads. B stops
  a deployment for an archived tenant's history; C lets a suspended tenant of another country run.
- **O2. The binding half's default.** (A) `WARN` now, `FAIL` by a later dated amendment once every
  tenant is bound (**recommended, built**; the Q13 amendment was confirmed on 2026-12-23).
  (B) `FAIL` now, per Q13 decision A: the bootstrap tenant was unbound in every database before
  `V67`, so every deployment, local start and test context would refuse to start until bound, and
  the bind route is on the application that would not start.
- **O3. The bootstrap tenant in a non-`KE` deployment.** (A) No exemption; first start under
  `WARN`, deprovision it, restart (**recommended, built**, decision G). (B) Exempt `FINAXIS-LOCAL`
  by id. (C) A migration that deprovisions it everywhere (the issue allows 0).
- **O4. Ids in the start-up lines.** (A) Counts, country codes and up to ten organisation ids
  (**recommended, built**). (B) Counts and codes only; the operator runs the runbook SQL.
- **O5. One market per production deployment.** (A) A runbook rule, the property stays a list
  (**recommended, built**). (B) The `production` profile refuses a list of more than one.
- **O6. Store coverage.** (A) Through the routes, the B-untouched digest and the table ratchet
  (**recommended, built**, decision N). (B) Add a reflective probe of every store-port method taking
  an organisation and an id. (C) A jOOQ execute listener asserting an `organisation_id` predicate on
  every tenant-table statement (noisy: lookups by primary key that check the tenant in code). (D)
  PostgreSQL row-level security per tenant (a design change and migrations; a later epic).
- **O7. The report's home.** (A) A build artifact, generated each run and uploaded by CI
  (**recommended, built**). (B) Committed per release under `docs/`. (C) A platform route.
- **O8. CI retention.** (A) 90 days, the annual report taken from the release tag's run or
  regenerated from the tag (**recommended, built**). (B) Longer retention, or an attached release
  asset.
- **O9. The runbook's operational facts** (acceptance criterion 3): the in-country hosting of
  Sentry, OTLP/Grafana and the mail provider; backup retention and restore-test cadence; who holds
  each KEK and how it is escrowed; whether Keycloak is one realm per country; and confirmation of
  SASRA 4.2.k, 12.3.4 and the Tanzania PDPA 2022 readings, which were not re-read here. (A) The
  owner records each fact in the runbook before it is relied on for SASRA's annual test
  (**recommended**; not done: carried to go-live on 2026-12-23; the runbook keeps "owner to confirm"
  markers until then). (B) Rely on the runbook with those markers open. Not recommended: the annual
  test would cite facts nobody has confirmed.
- **O10. A database error at start under `FAIL`.** (A) Refuse (**recommended, built**). (B) Log and
  start, as `StoredTimeZoneStartupWarning` does.
- **O11. Terminated tenants outside the markets.** (A) Warn at every start (**recommended, built**).
  (B) Refuse until their data is moved. (C) Ignore.
- **O12. Real leaks found by the sweep** (from Task 6): fix in this PR, or a separate issue per leak
  with the route listed as a known failure. The second makes the suite red, which `qualityGate` does
  not allow, so the choice is fix here or block the PR. (A) Fix in this PR. (B) Fix in a separate PR
  stacked below this one, so this PR's suite is green on its own base (**recommended**). The two
  data-key defects are fixed by that stacked PR, which merges first (see "Known limits";
  confirmed by the owner on 2026-12-23).
- **O13. How are the first platform administrators of a new country deployment created?** A new
  database has no platform user with `PLATFORM_SUPER_ADMIN`; the repository offers three ways to
  make one, none built for production. (A) **Bootstrap SQL**, as `V3` seeds the tenant bootstrap
  `local.admin`: a one-time operator script that inserts the user, its Keycloak link, a `PLATFORM`
  membership and the `PLATFORM_SUPER_ADMIN` assignment. Cheap, but it writes outside the audited
  lifecycle and adds a bootstrap identity the accounting readiness report asks to retire.
  (B) **Break-glass seed**, as `LocalPlatformSmokeMembershipSeeder` does: a seeder that creates a
  fixed platform membership. It runs only under the `local` profile today, so production would need
  a new seeder and a configured user id, and it still needs an audit row. (C) **Keycloak-first
  provisioning**: the person is created and signs in through the country's Keycloak realm, and a
  one-time, audited platform route grants the first `PLATFORM_SUPER_ADMIN`, as
  `InitialAdministratorBootstrapService` does for a tenant's first administrator. It keeps
  credentials out of SQL and every grant in the lifecycle's audit trail, but no platform-level
  equivalent exists today. **Recommended: (C)**, because the application holds no credentials
  (CLAUDE.md) and the grant is audited. **Decided 2026-12-23: a start-up setting instead.** Built
  (#719): `docs/security/production-hardening.md`, "First platform administrators".

## As built (readiness follow-ups 3, 4 and 11)

Three migrations, each recorded by ADR 0060 as an owner decision: `V66` (Q16, the weekend), `V67`
(Q17, the bootstrap tenant's binding) and `V68` (Q18, the lifecycle functions). Each is checked
against the code by reading it. `V66` and `V67` add no table, column, grant, permission or trigger,
and neither writes an `audit_event` row. `V68` adds a schema and two functions, and no table or
trigger.

### Version 2 of each pack (`V66`, Q16)

`V66` is data only. For each of the four packs it supersedes version 1 and inserts version 2. It
runs as the owner, in one transaction under `lock_timeout` 5 s, and it is not idempotent: a re-run,
or any database where a version 2 already exists, is a skip that writes nothing (below). **Fail-safe
and all-or-nothing** (readiness follow-up 3, review F1): a damaged seed still raises, but two states
are skips: (a) a pack holding a version other than version 1, and (b) a tenant bound to a seeded
pack whose business date has reached 2027-01-01. The skip is decided for all four packs before any
write. If any pack meets (a) or (b), the migration raises a `WARNING` naming each pack and its reason
with the remedy, sets the transaction-local `finaxis.v66_skip`, and every later block returns at
once. Nothing is written, Flyway records the migration as applied, and the calendar keeps its
Saturday-Sunday stand-in until `weekend_days` is seeded through the platform routes
(`docs/operations/regulatory-weekend-seed.md`).

| Pack | Version 2 `content_digest` (`PackVersionDigest`) | Parameters, version 1 to version 2 |
| --- | --- | --- |
| `TZ-TCDC-TIER3A` | `dcfa213f0a34562a66373d37f673239c257a3be3941002628fdf3dea032cf573` | 11 to 12 |
| `TZ-TCDC-TIER3B` | `5dea90457f6b0a6d6d7b2e4a605482c0e0212fad674aca00fbc74c73bb347448` | 11 to 12 |
| `KE-SASRA-DT` | `9a28396f9a439fcbf53eca5a824ecc108abb1e2688d67c36f2f61c2b3b20ba4d` | 4 to 5 |
| `KE-SASRA-NWDT` | `a67f2d0cdb3a88cd38886a6f9017cdb85dfc903a93b7005d5137cbaadaeb3636` | 10 to 11 |

- **Version 2:** `APPROVED`, `parameter_revision` 1, `effective_from` 2027-01-01, `effective_to`
  open. Its revision 1 holds every parameter of version 1's revision 1, copied unchanged, and one
  more: `weekend_days`, `ENUM`, `["SATURDAY","SUNDAY"]`, citation `ADR 0060 Q16`. The citation is an
  owner policy choice and not a legal source. Version 1's rows are not touched. Across the four
  packs the new parameter rows are 40 (12 + 12 + 5 + 11), the 36 copies and the four `weekend_days`
  rows.
- **Version 1:** `SUPERSEDED`, `effective_to` 2026-12-31, `row_version` increased by one as every
  lifecycle write increases it, and `updated_by` the approver sentinel.
- **Sentinels:** the author is `00000000-0000-0000-0511-000000000001` (`proposed_by`,
  `submitted_by`, `created_by`) and the approver is `00000000-0000-0000-0511-000000000002`
  (`approved_by`, `updated_by`, and the author of the `APPROVE` and `SUPERSEDE` log rows). They are
  `V64`'s pair. Neither is a user, the nil id or `SystemActor.ID`, and the preconditions assert it.
- **Transition log**, four rows per pack (ADR 0060 Q1, #509): `PROPOSE` and `SUBMIT` for version 2,
  `SUPERSEDE` (`APPROVED` to `SUPERSEDED`) for version 1, and `APPROVE` for version 2. The `APPROVE`
  row's metadata holds `contentDigest`, `parameterRevision` and `supersededVersionId`. The
  `SUPERSEDE` row names its successor.
- **Change rows** (`configuration_change`, `actor_type` `MIGRATION`, the `PLATFORM` organisation,
  `approved_by` the approver sentinel): six `ADD` rows for version 2's own columns, one `ADD` for
  each of its parameters, and two `MODIFY` rows for version 1 (`status` to `SUPERSEDED`,
  `effective_to` from `null` to `31-12-2026`). Per pack that is 20, 20, 13 and 19: 72 in total.
- **Preconditions:** each pack is `ACTIVE` and, when it holds exactly one version, that version is
  version 1 as `V64` approved it, with `V64`'s digest and no `weekend_days` key (otherwise the pack
  is damaged and `V66` raises). A pack holding more than one version is skip (a). No tenant bound
  to the pack (an `ACTIVE` or `ENDED` binding) has a business date on or after 2027-01-01: one that
  has is skip (b), not a failure, because a deploy after that date must not fail on it. The
  predicate is the one `JooqMarketBusinessDates` uses, and it is checked against the tenants'
  business dates and not the UTC date (ADR 0060 Q16, the departure from W1).

**Behaviour from 2027-01-01.** Before that date a bound tenant's version in force is version 1,
which omits `weekend_days`. From that date it is version 2. The calendar's cases are in ADR 0060
Q16, and `RegulatoryCalendarProfileSource` (`lifecycle`, `adapter/outbound/regulatory`) implements
them. The weekend of a bound tenant is read from its pack on its business date, and the market
from its binding (`TenantRegulatoryBindings.marketOf`), because `PolicySnapshot` carries no market
(D6). An unbound tenant, or one with no business date, keeps the organisation's country with
Saturday and Sunday, and the policy is not read.

### The Kenyan member values (`V100`, Q19)

`V100` is data only. For each Kenyan pack it supersedes the open approved version, whatever its
number, and inserts the next one, in one transaction under `lock_timeout` 5 s.

| Key | `KE-SASRA-DT` | `KE-SASRA-NWDT` |
| --- | --- | --- |
| `max_exit_notice_days` | `60`, `LN 95 of 2010, reg 22(3)` | `60`, `LN 82 of 2020, reg 23(6)` |
| `min_dormancy_months` | `6`, `LN 95 of 2010, reg 27(1)` | `12`, `LN 82 of 2020, reg 27(1)` |
| `entity_required_documents` | `["ADMISSION_PERMISSION"]`, `Co-operative Societies Act, Cap. 490, s.16` | same |

- **Values already there stay.** The predecessor's parameters are copied unchanged, a limit it
  states is kept, and `ADMISSION_PERMISSION` joins the end of a document list it states, with the
  Act added to that citation. A pack that states all three is left alone, so a re-run writes
  nothing.
- **`effective_from`** is the latest of 2027-01-02, the day after the predecessor starts, the day
  after the UTC date, and the day after the greatest business date of any tenant with an `ACTIVE`
  or `ENDED` binding to the pack (Q2). `business_date` and the bindings are locked `IN SHARE MODE`
  until the commit, so none moves meanwhile. On an installation with no later tenant the version is
  3, from 2027-01-02.
- **`content_digest`** covers the date, so the migration computes it, in SQL, over
  `PackVersionDigest`'s canonical text. The same function must first reproduce the predecessor's
  stored digest. Where it does not, or where a pack has no open approved version, that pack is left
  as it is with a `WARNING`, and the values go through the platform routes instead.
- **A version in preparation is left alone.** If it was proposed without these values its diff shows
  them as removed: return it and add them. If it starts on or before `V100`'s version, its approval
  is refused; propose a later date.
- Sentinels, transition log and change rows have `V66`'s shape. There is no `audit_event` row.

### The Tanzanian unclaimed savings values (`V135`, ADR 0068 N10)

One section of `V135` gives each Tanzanian pack its next version, in `V100`'s way: the values already
there stay, the start date and the digest are worked out when it runs, a pack whose digest cannot be
reproduced is left with a `WARNING`, and a pack that states all six keys is left alone.

| Key | Value | Citation |
| --- | --- | --- |
| `savings_dormancy_months` | `12` | `GN 496 of 2014, reg 62(1)` |
| `unclaimed_after_months` | `60` | `GN 496 of 2014, reg 62(2)` |
| `unclaimed_after_months_renewing_term` | `60` | `GN 496 of 2014, reg 62(2)` |
| `unclaimed_destination` | `SOCIETY_RESERVE` | `GN 496 of 2014, reg 62(3)` |
| `unclaimed_notice_days` | `90` | `GN 496 of 2014, reg 62(3)` |
| `unclaimed_needs_general_meeting` | `true` | `GN 496 of 2014, reg 62(5)` |

The owner turned the rule on (O7). **Whether the 2014 regulations still apply is a go-live
condition** for a lawyer. A platform pair publishes the Kenyan values
([`publish-deposit-keys.md`](../operations/publish-deposit-keys.md)).

### The bootstrap tenant's binding (`V67`, Q17)

`V67` writes one `ACTIVE` initial binding of `FINAXIS-LOCAL` (`V3`, `KE`) to `KE-SASRA-NWDT`.

- **Row:** `effective_from` is the tenant's current business date (2026-07-04 in a database created
  from `V3`), `effective_to` open, `requested_by` and `approved_by` the migration sentinels
  (`…0511-…0001` and `…0511-…0002`).
- **Change rows:** three `ADD` rows under the tenant's organisation, table
  `organisation_regulatory_binding`, entity type `ORGANISATION_REGULATORY_BINDING`
  (`RegulatoryBindingAuditActions.ENTITY_TYPE`): `pack_id` (the pack's id as text), `status`
  `ACTIVE`, and `effective_from` as `dd-MM-yyyy`.
- **A pending initial request** left by an earlier smoke run is first set to `REJECTED`, with
  `approved_by` the approver sentinel and a `decision_reason` that names the migration. Its change
  row is a `MODIFY` of `status` from `PENDING_APPROVAL` to `REJECTED`. The reason is that an initial
  request has no start date, and `TenantBindingChangeService` refuses one (`requireChangeStart`)
  once the tenant is bound.
- **Left alone:** a tenant with an `ACTIVE` or `ENDED` binding of any window (the migration checks
  for any such row, which is wider than "in force on the date"); a tenant that is not `ACTIVE` or
  `SUSPENDED`; a tenant with no business date. Those three are `RAISE NOTICE`s, not failures. A
  pack that is missing or retired, or has no version in force on the tenant's business date, is an
  exception.
- **Idempotent:** a second run finds the tenant bound and writes nothing.
- **Not written:** no `audit_event` row (`V64`'s decision H; `V3` writes none either), and no
  other tenant. Every other existing tenant is bound by an operator through the platform route
  (Q6). The migration matches the tenant by id, code and country, so it binds `FINAXIS-LOCAL` in
  any database where `V3` created it, production included, when it is `ACTIVE` or `SUSPENDED`
  and `KE`. It cannot read `finaxis.deployment.markets`.
- **Effect:** `GET /api/v1/tenant/regulatory-profile` for the bootstrap tenant answers `200`, which
  the smoke script asserts (`scripts/local-smoke.sh`). `finaxis.deployment.binding-check` stays
  `WARN` by default (Q13, amendment C).

### The lifecycle functions and the grants (`V68`, Q18)

`V68` is a forward migration with no table, trigger or data. It runs as the owner, in one
transaction under `lock_timeout` 5 s, and it is not idempotent (`CREATE SCHEMA` without
`IF NOT EXISTS`, `V43`'s precedent). Its preconditions refuse before any write: the application role
exists; the schema `regulatory_lifecycle` does not; `public.regulatory_pack_version` is owned by the
migrating role; and the role holds exactly `V59`'s twelve column `UPDATE` privileges and no
table-level one. Its post-conditions re-read the catalogue.

| Object | Application role before `V68` (`V59`) | After `V68` |
| --- | --- | --- |
| `regulatory_pack_version` table | `SELECT`, `INSERT`; `UPDATE` on 12 columns | `SELECT`, `INSERT`; `UPDATE` on `updated_at`, `updated_by`, `row_version` only |
| Lifecycle columns: `status`, `status_reason`, `effective_to`, `parameter_revision`, `content_digest`, `submitted_by`, `submitted_at`, `approved_by`, `approved_at` | `UPDATE` | none; written only by the two functions |
| Schema `regulatory_lifecycle` | none | `USAGE`, no `CREATE`; `PUBLIC` has no privilege |
| `regulatory_lifecycle.prepare_pack_version(...)` | none | `EXECUTE` |
| `regulatory_lifecycle.approve_pack_version(...)` | none | `EXECUTE` |

**The functions.** Both are `LANGUAGE plpgsql SECURITY DEFINER`, `SET search_path = pg_catalog,
public, pg_temp`, owned by the migrating role, `RETURNS SETOF public.regulatory_pack_version`, and
their `EXECUTE` is revoked from `PUBLIC`. Every table is `public.`-qualified and every call is
`pg_catalog.`-qualified. Each reads the version `FOR UPDATE`. A call whose row version or current
status does not match returns no row, which the service reports as `regulatory.pack_version_stale`
(409). A refused call raises SQLSTATE `42501` with a message that names no value. Neither writes a
log, an audit row or a change row: the Kotlin services write those through the transition executor
in the same transaction (ADR 0060 D9).

- `prepare_pack_version(p_id, p_row_version, p_status_from, p_status_to, p_status_reason,
  p_parameter_revision, p_content_digest, p_submitted_by, p_submitted_at, p_updated_at,
  p_updated_by)` admits five transitions only: `DRAFT` to `DRAFT` (an amend), `DRAFT` to
  `PENDING_APPROVAL` (submit), `DRAFT` to `CANCELLED` (withdraw), `PENDING_APPROVAL` to `DRAFT`
  (return) and `PENDING_APPROVAL` to `REJECTED` (reject). The revision moves only up, and only on
  an amend; every other act keeps it. A draft carries no submission, and a rejection or withdrawal
  keeps the one it had. It never writes `effective_to`, `approved_by` or `approved_at`, and never
  reaches `APPROVED` or `SUPERSEDED`.
- `approve_pack_version(p_id, p_row_version, p_predecessor_id, p_predecessor_row_version,
  p_approved_by, p_approved_at, p_updated_at, p_updated_by)` approves a `PENDING_APPROVAL` version
  and, when the pack has one open approved version, supersedes it, in one call. It refuses (`42501`)
  a version that starts on or before the later of the UTC date and the greatest business date of
  any tenant bound to the pack (Q2, applied here as well as in the Kotlin service); a pack with more
  than one approved version; a predecessor other than the open approved version, or one named when
  the pack has none open; and a predecessor that does not start before the version. The predecessor
  is closed `SUPERSEDED` with `effective_to` the day before the new version starts, and written
  first, so the exclusion constraint on approved windows sees it closed. A stale predecessor returns
  no row.

**Why nothing else can change the lifecycle.** The role has no grant on the nine lifecycle columns,
and the two functions have no edge out of `APPROVED`, `SUPERSEDED`, `REJECTED` or `CANCELLED` except
the supersession inside `approve_pack_version`. So "cancel the newest version, reopen its
predecessor" fails with `42501` at the first statement, and so does a re-point of an approved
revision or digest. In the Kotlin store, `updateLifecycle` refuses a change to `APPROVED` or
`SUPERSEDED` before it calls the function, and `approve` is the only path that writes an approval.
`PackVersionDecisionService.approve` keeps its checks and locks, calls `approve` once, and then
writes the `SUPERSEDE` log row, then the `APPROVE` row, then the audit and change rows, as before.

**Deviation from the design, recorded.** The design's optional task 11.6 (narrowing `INSERT` to a
draft's columns) is not built. `V68`'s header says the owner did not take it in item 11, so the role
keeps `INSERT` on the whole table. A version can be inserted whole with any status. That is detected
by the digest check and the single `APPROVE` row (see "The residual" above), not prevented. The
`NarrowedTablePrivileges` entry for this table changes only its updatable columns (the three
stamps); it gains no insertable columns.

#### The residual, after readiness follow-up 11

The residual that remains after `V68` (ADR 0060 Q18):

1. **Forgery through the front door.** A stolen application role can insert a `DRAFT`, submit it
   with a digest it computed, approve it through `approve_pack_version` with two invented actor ids,
   and write a consistent `APPROVE` log row and audit row. That forges a future-dated successor. The
   database cannot tell a platform person from the role.
2. **A key added to an approved revision** (`INSERT` on `regulatory_parameter`) is detected, not
   prevented, by the digest on load and daily (`PackVersionContentCheck`).
3. **The owner and a superuser** are not bound by any of this, as with `V46`. The functions are
   owned by the migrating role, and `V68` refuses to run when `regulatory_pack_version` is owned by
   another role.
4. **Denial of service.** The role can bump `row_version` and the stamps, which makes a legitimate
   concurrent act answer `stale`.
5. **The Q2 check reads `business_date`**, which the role can update. The UTC date is the floor
   the check keeps.

**Tests.** `PackVersionLifecycleGuardIntegrationTests` (the role's refusals, the functions'
refusals, stale calls and the functions' privileges),
`PackVersionLifecycleMigrationIntegrationTests` (the catalogue after `V68`) and
`PackVersionImmutabilityIntegrationTests` (the role refused a re-point, the owner's re-point
detected by `#510`). `RegulatoryPackSeedV2MigrationIntegrationTests` covers `V66`,
`BootstrapTenantBindingMigrationIntegrationTests` covers `V67`, and
`RegulatoryCalendarProfileSourceTests` and `RegulatoryCalendarProfileSourceIntegrationTests` cover
the calendar's cases.

## Permissions: the `42000000-…` block

E0 takes the block `42000000-0000-0000-0000-0000000000NN`, after foundation (`40000000-…`) and
accounting (`41000000-…`). **The ids below were a plan, not an allocation** (all sixteen are now
allocated by `V59`-`V65` exactly as listed, #515, 2026-12-20): each migration asserts
in-file that the ids it takes are free and takes the next free ones if an earlier sub-issue took
fewer (the `V56` precondition). Every row writes `kind`, `grant_scope` and, for a `MUTATION`, its
`permission_view_requirement` rows in the same migration (`V22`), or
`PermissionCatalogueMetadataTests` fails.

**Grants, by `V23`'s rule.** `PLATFORM_SUPER_ADMIN` gets every code. Every tenant's seeded
`TENANT_ADMIN` and the bootstrap `local-admin` get every `TENANT`-scope code. **No non-admin
seeded bundle gets any E0 code**; a tenant composes its own roles. `ACCOUNTING_APPROVER` does not
hold the authority-limit view (Q12).

| Id (allocated) | Code | Kind | Scope | Risk | Requires view(s) | Module code | Sub-issue |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `…001` | `regulatory_pack.view` | `VIEW` | `PLATFORM` | `LOW` | | `regulatory` | #503 (built, `V59`) |
| `…002` | `regulatory_pack.propose` | `MUTATION` | `PLATFORM` | `HIGH` | `regulatory_pack.view` | `regulatory` | #503 (built, `V59`) |
| `…003` | `regulatory_pack.approve` | `MUTATION` | `PLATFORM` | `HIGH` | `regulatory_pack.view` | `regulatory` | #503 (built, `V59`) |
| `…004` | `config_change.view` | `VIEW` | `TENANT` | `MEDIUM` | | `audit` | #504 (built, `V60`) |
| `…005` | `tenant_data_key.view` | `VIEW` | `PLATFORM` | `LOW` | | `regulatory` | #505 (Q9, built, `V61`) |
| `…006` | `tenant_data_key.rotate` | `MUTATION` | `PLATFORM` | `CRITICAL` | `tenant_data_key.view` | `regulatory` | #505 (Q9, built, `V61`) |
| `…007` | `market_holiday.manage` | `MUTATION` | `PLATFORM` | `MEDIUM` | `business_calendar.view` | `lifecycle` | #507 (built, `V62`) |
| `…008` | `business_calendar.view` | `VIEW` | `TENANT` | `LOW` | | `lifecycle` | #507 (built, `V62`) |
| `…009` | `business_calendar.propose` | `MUTATION` | `TENANT` | `MEDIUM` | `business_calendar.view` | `lifecycle` | #507 (built, `V62`) |
| `…010` | `business_calendar.approve` | `MUTATION` | `TENANT` | `MEDIUM` | `business_calendar.view` | `lifecycle` | #507 (built, `V62`) |
| `…011` | `authority_limit.view` | `VIEW` | `TENANT` | `LOW` | | `iam` | #508 (built, `V63`) |
| `…012` | `authority_limit.propose` | `MUTATION` | `TENANT` | `HIGH` | `authority_limit.view` | `iam` | #508 (built, `V63`) |
| `…013` | `authority_limit.approve` | `MUTATION` | `TENANT` | `HIGH` | `authority_limit.view` | `iam` | #508 (built, `V63`) |
| `…014` | `regulatory_policy.view` | `VIEW` | `TENANT` | `LOW` | | `regulatory` | #512 (built, `V65`) |
| `…015` | `regulatory_binding.request` | `MUTATION` | `PLATFORM` | `HIGH` | `regulatory_pack.view` | `regulatory` | #512 (Q5, built, `V65`) |
| `…016` | `regulatory_binding.approve` | `MUTATION` | `PLATFORM` | `HIGH` | `regulatory_pack.view` | `regulatory` | #512 (built, `V65`) |

Notes on the plan:

- `market_holiday.manage` is a `PLATFORM` mutation whose view is a `TENANT` code: the `V22` rule
  requires a mutation's view to be a `VIEW`, not one of the same scope, but a platform holder must
  then hold `business_calendar.view` in the platform organisation. If #507 finds this awkward, it
  adds a `PLATFORM` view `market_holiday.view` instead and says so. (#507 kept
  `business_calendar.view`; `V62` asserts it.)
- A `HIGH` or `CRITICAL` code needs an audit call site (`HighRiskOperationAuditCoverageTests`, the
  reason `V54` chose `MEDIUM` for `fx_revaluation.run`). Every `HIGH` code above has one in its
  sub-issue: the pack and binding lifecycles, the limit decisions and the key rotation each write an
  audit row (no values) as W1 says.
- An authority-limit approver must not approve a limit on themselves or on a role they hold: the
  `user.assign_self` reasoning of ADR 0044 applies (Q12).
- The tenant profile route of #513 reads the effective policy under `regulatory_policy.view`; the
  existing `tenant.view` is platform-only (`V23`).

## Parameter catalogue v1

The catalogue is code (D5): a closed list of keys, each with a value type, a unit, the owning epic
and a validation. This section is the **list #506 implements and #511 seeds**, with a value per
pack. **No value here is signed off.** The E0 rule "figures are confirmed, not assumed" holds: the
owner signs off each value before #511 merges, and the reference register the issue names
(`claude/regulatory-references-tcdc-sasra.md`) was not available to this document, so every value
was sought from primary text in the session that wrote it (2026-12-17).

**Status** is exactly one of:

- `VERIFIED`: the text was read in this session; the clause is quoted below with the URL it was read
  from. The one exception is the identity pair, which the owner accepted as verified without a
  reading (ADR 0060 Q15, amended 2026-12-23). For the two gazetted texts read, this is the text **as
  made** (the Gazette supplement), not a consolidated version: see "Sources" for what that leaves
  open.
- `UNVERIFIED`: the figure is believed (from a secondary summary or from memory) but was not read
  from a primary text in this session.
- `GAP`: no reliable figure is known; the owner decides.

### Sources read in this session

| Short name | Instrument | Where read | What it is |
| --- | --- | --- | --- |
| GN 675 | The Microfinance (Savings and Credit Cooperative Societies) Regulations, 2019, Government Notice No. 675, published 13 September 2019, made under the Microfinance Act (Cap. 407) | `https://www.bot.go.tz/Publications/Acts,%20Regulations,%20Circulars,%20Guidelines/Regulations/sw/2020031803513152.pdf` (Bank of Tanzania; despite the `sw` path the text is English) | Gazette supplement No. 37, as made. Reg 2: "These Regulations shall apply to all microfinance service providers under Tier 3." Reg 3: "“Tier 3” means a category of microfinance service providers comprising of SACCOS." |
| LN 82 | The Sacco Societies (Non-Deposit-Taking Business) Regulations, 2020, Legal Notice No. 82, Kenya Gazette Supplement No. 67, 5 May 2020 | `https://sites.tufts.edu/flpfi/files/2020/05/THE-SACCO-SOCIETIES-NON-DEPOSIT-TAKING-BUSINESS-REGULA-TIONS-2020.pdf.pdf` (a copy of the Gazette supplement hosted by Tufts University) | As made. Reg 1(2): they "shall come into operation on such a day as shall be published in the Gazette" |
| LN 95 | The Sacco Societies (Deposit-taking Sacco Business) Regulations, 2010, Legal Notice No. 95 of 2010 | **Not read.** `new.kenyalaw.org` answered every request (HTML, `/source`, versioned `eng@2010-06-25` and `eng@2022-12-31` URLs) with an AWS WAF JavaScript challenge (`HTTP 202`, `x-amzn-waf-action: challenge`, empty body); `policyvault.africa` reset the connection; the parliament library timed out. `judy.legal` showed only its table of contents (regulation headings, no text) | Regulation **numbers** below come from that table of contents; no LN 95 figure is `VERIFIED` |

Not read, and not reachable from this session: the TCDC *Guidelines on Acquisition or Developing a
Core SACCOS System* (31 October 2024; `tcdc.go.tz` is blocked by the network proxy and no other host
was found), the SASRA draft *Guidelines on ICT for Regulated SACCO Societies* (`sasra.go.ke`
blocked), the Sacco Societies Act 2008 and the Co-operative Societies Act (Cap. 490).

### The keys

Units: `%` is a percentage stored as a decimal number of percent (`8` means 8%); `money` is an
amount in the market currency (`TZS`, `KES`). "TZ A" is `TZ-TCDC-TIER3A`, "TZ B" is
`TZ-TCDC-TIER3B` (Q10), "DT" is `KE-SASRA-DT`, "NWDT" is `KE-SASRA-NWDT`. Owning epic is E0 for
every key here except `required_classification_schemes` and `reserve_transfer_min_of_surplus`,
which are E1's (D7), and `identity_verification_source` and the six
keys after it, which are E2's, the twelve
after those, which are E3's (#553 to #562), and the last two, which are E4's (#577). The two Tanzanian columns differ only in `min_core_capital_amount`: reg 18(3),
46(1), 48(1) and 51(3) bind every SACCOS whatever its category.

| Key | Type | Unit | TZ A | TZ B | DT | NWDT |
| --- | --- | --- | --- | --- | --- | --- |
| `supported_languages` | `LANGUAGE_LIST` | ISO 639-1 | `[en, sw]` (owner, W7) | `[en, sw]` (owner, W7) | `[en]` (owner, W7) | `[en]` (owner, W7) |
| `default_language` | `LANGUAGE` | ISO 639-1 | `en` (owner, W7) | `en` (owner, W7) | `en` (owner, W7) | `en` (owner, W7) |
| `market_currency` | `CURRENCY` | ISO 4217 | `TZS` VERIFIED (owner, #511 O1) | `TZS` VERIFIED (owner, #511 O1) | `KES` VERIFIED (owner, #511 O1) | `KES` VERIFIED (owner, #511 O1) |
| `market_timezone` | `TIMEZONE` | IANA | `Africa/Dar_es_Salaam` VERIFIED (owner, #511 O1) | `Africa/Dar_es_Salaam` VERIFIED (owner, #511 O1) | `Africa/Nairobi` VERIFIED (owner, #511 O1) | `Africa/Nairobi` VERIFIED (owner, #511 O1) |
| `member_identity_document` | `ENUM` list | | GAP | GAP | GAP | GAP |
| `financial_year_start` | `MONTH_DAY` | `dd-MM` | `01-01` VERIFIED (GN 675 reg 51(3)) | `01-01` VERIFIED (GN 675 reg 51(3)) | `01-01` UNVERIFIED | `01-01` UNVERIFIED |
| `min_core_capital_amount` | `MONEY` | money | `10,000,000` VERIFIED (GN 675 reg 18(1)) | `200,000,000` VERIFIED (GN 675 reg 18(2)) | `10,000,000` UNVERIFIED (LN 95 reg 9) | `5,000,000` VERIFIED (LN 82 reg 11(1)(a)) |
| `min_core_capital_to_total_assets_pct` | `PERCENT` | % | `8` VERIFIED (GN 675 reg 18(3)(a)) | `8` VERIFIED (GN 675 reg 18(3)(a)) | `10` UNVERIFIED (LN 95 reg 9) | `8` VERIFIED (LN 82 reg 11(1)(b)) |
| `min_institutional_capital_to_total_assets_pct` | `PERCENT` | % | `6` VERIFIED (GN 675 reg 18(3)(b)) | `6` VERIFIED (GN 675 reg 18(3)(b)) | `8` UNVERIFIED (LN 95 reg 9) | GAP (reg 11 read: no such ratio) |
| `min_net_institutional_capital_to_total_assets_pct` | `PERCENT` | % | `6` VERIFIED (GN 675 reg 18(3)(c)) | `6` VERIFIED (GN 675 reg 18(3)(c)) | GAP | GAP |
| `min_core_capital_to_deposits_pct` | `PERCENT` | % | GAP (reg 18 read: no such ratio) | GAP (reg 18 read: no such ratio) | `8` UNVERIFIED (LN 95 reg 9) | `5` VERIFIED (LN 82 reg 11(1)(c); base is non-withdrawable deposits) |
| `min_retained_and_reserves_share_of_core_capital_pct` | `PERCENT` | % | GAP | GAP | GAP | `50` VERIFIED (LN 82 reg 11(1)(b) proviso) |
| `min_liquidity_ratio_pct` | `PERCENT` | % | `15` VERIFIED (GN 675 reg 46(1)) | `15` VERIFIED (GN 675 reg 46(1)) | `15` UNVERIFIED (LN 95 reg 13) | `10` VERIFIED (LN 82 reg 14(3)) |
| `max_external_borrowing_to_total_assets_pct` | `PERCENT` | % | `25` VERIFIED (GN 675 reg 48(1)(b)) | `25` VERIFIED (GN 675 reg 48(1)(b)) | `25` UNVERIFIED (LN 95 reg 35) | `25` VERIFIED (LN 82 reg 35(1)) |
| `authority_limits_required` | `BOOLEAN` | | GAP | GAP | GAP | GAP |
| `business_day_convention` | `ENUM` | strategy (D6) | GAP | GAP | GAP | GAP |
| `weekend_days` | `ENUM` list | ISO day names | GAP | GAP | GAP | GAP |
| `required_classification_schemes` | `ENUM` list | scheme names | GAP | GAP | GAP | GAP |
| `reserve_transfer_min_of_surplus` | `PERCENT` | % | UNVERIFIED | UNVERIFIED | UNVERIFIED | UNVERIFIED |
| `identity_verification_source` | `ENUM` | | GAP | GAP | GAP | GAP |
| `member_tax_identifier_required` | `BOOLEAN` | | GAP | GAP | GAP | GAP |
| `individual_required_documents` | `ENUM` list | | GAP | GAP | GAP | GAP |
| `entity_required_documents` | `ENUM` list | | GAP | GAP | GAP | GAP |
| `entity_required_identifiers` | `ENUM` list | | GAP | GAP | GAP | GAP |
| `kyc_refresh_months` | `INTEGER` | months | GAP | GAP | GAP | GAP |
| `data_subject_response_days` | `INTEGER` | days | GAP | GAP | GAP | GAP |
| `max_exit_notice_days` | `INTEGER` | days | GAP | GAP | GAP | GAP |
| `min_dormancy_months` | `INTEGER` | months | GAP | GAP | GAP | GAP |
| `share_refund_allowed` | `BOOLEAN` | | GAP | GAP | GAP | GAP |
| `compulsory_shares_seizable` | `BOOLEAN` | | GAP | GAP | GAP | GAP |
| `share_terms_increase_requires_approval` | `BOOLEAN` | | GAP | GAP | GAP | GAP |
| `max_share_ownership_percent` | `PERCENT` | % | GAP | GAP | GAP | GAP |
| `share_transfer_allowed` | `BOOLEAN` | | GAP | GAP | GAP | GAP |
| `share_transfer_min_holding_months` | `INTEGER` | months | GAP | GAP | GAP | GAP |
| `share_offset_notice_days` | `INTEGER` | days | GAP | GAP | GAP | GAP |
| `dividend_allowed_bases` | `ENUM` list | | GAP | GAP | GAP | GAP |
| `share_buildup_initial_percent` | `PERCENT` | % | GAP | GAP | GAP | GAP |
| `share_buildup_months` | `INTEGER` | months | GAP | GAP | GAP | GAP |
| `dividend_requires_regulator_approval` | `BOOLEAN` | | GAP | GAP | GAP | GAP |
| `dividend_withholding_tax_percent` | `PERCENT` | % | GAP | GAP | GAP | GAP |
| `reconciliation_resolve_days` | `INTEGER` | days | GAP | GAP | GAP | GAP |
| `reconciliation_escalate_days` | `INTEGER` | days | GAP | GAP | GAP | GAP |
| `deposit_product_types_allowed` | `ENUM` list | | GAP | GAP | GAP | GAP |
| `member_to_member_transfer_allowed` | `BOOLEAN` | | GAP | GAP | GAP | GAP |
| `interest_withholding_tax_percent` | `PERCENT` | % | GAP | GAP | GAP | GAP |
| `savings_dormancy_months` | `INTEGER` | months | GAP | GAP | GAP | GAP |
| `unclaimed_after_months` | `INTEGER` | months | GAP | GAP | GAP | GAP |
| `unclaimed_after_months_renewing_term` | `INTEGER` | months | GAP | GAP | GAP | GAP |
| `unclaimed_destination` | `ENUM` |  | GAP | GAP | GAP | GAP |
| `unclaimed_notice_days` | `INTEGER` | days | GAP | GAP | GAP | GAP |
| `unclaimed_needs_general_meeting` | `BOOLEAN` |  | GAP | GAP | GAP | GAP |
| `deposit_refund_max_days` | `INTEGER` | days | GAP | GAP | GAP | GAP |
| `deposit_offset_notice_days` | `INTEGER` | days | GAP | GAP | GAP | GAP |
| `loan_committee_required` | `BOOLEAN` |  | GAP | GAP | GAP | GAP |
| `loan_max_term_months` | `INTEGER` | months | GAP | GAP | GAP | GAP |
| `loan_prepayment_charge_allowed` | `BOOLEAN` |  | GAP | GAP | GAP | GAP |
| `loan_security_rule` | `ENUM` |  | GAP | GAP | GAP | GAP |
| `loan_product_needs_authority` | `BOOLEAN` |  | GAP | GAP | GAP | GAP |
| `delinquent_interest_capped` | `BOOLEAN` |  | GAP | GAP | GAP | GAP |
| `loan_delinquent_after_days` | `INTEGER` | days | GAP | GAP | GAP | GAP |
| `loan_application_required_fields` | `ENUM` list |  | GAP | GAP | GAP | GAP |
| `loan_decision_days` | `INTEGER` | days | GAP | GAP | GAP | GAP |
| `loan_refused_while_in_default` | `BOOLEAN` |  | GAP | GAP | GAP | GAP |
| `single_borrower_secured_percent` | `PERCENT` | % | GAP | GAP | GAP | GAP |
| `single_borrower_other_percent` | `PERCENT` | % | GAP | GAP | GAP | GAP |

`required_classification_schemes` (#521, ADR 0061 A5) is the classification schemes every
postable account must carry. It is cited `ADR 0061 A5`, is required for no class and is **not
published for a pack until that scheme has reporting lines**: with no line, every account approval
would be refused. It admits `CASH_FLOW` and `EQUITY_COMPONENT` (#525): `RETURN_LINE` is added with
the first return line (E8). `V75` seeds the lines, and a platform pair publishes the key
(`docs/operations/publish-classification-schemes.md`). A migration that adds a pack seeds its
lines, and one that ends a line leaves a replacement of the same code.

`reserve_transfer_min_of_surplus` (#524, ADR 0061 D11, A9) is the minimum share of a closed year's
surplus that an appropriation transfers to the statutory reserve. It is cited to an instrument, is
required for no class and is **not published for a pack until the instrument's text is verified**.
No figure is in this file or the seed. Until a pack version carries it, appropriation is refused.

`identity_verification_source` (#538, ADR 0062 D8, P3) names the source that verifies a member's
identity: `NIDA`, `IPRS` or `MANUAL`. It is E2's, required for no class and in no pack version;
a consumer that finds it absent uses `MANUAL`.

The E2 KYC keys (ADR 0062 P3) are required for no class and are in no pack version. Each takes an
instrument or a decision citation.

- `member_identity_document` is a list: any one of its documents (`NATIONAL_ID`, `PASSPORT`).
- `member_tax_identifier_required`: whether an individual gives a tax number.
- `individual_required_documents`: of `PHOTO`, `SIGNATURE`, `ID_SCAN`, `PROOF_OF_PAYMENT`.
- `entity_required_documents` (of `REGISTRATION_CERTIFICATE`, `MANDATE`, `ADMISSION_PERMISSION`) and
  `entity_required_identifiers` (of `REGISTRATION_NUMBER`, `TAX_ID`) bind a group or company. A
  joint member needs no registration number or tax number (owner decision).
- `kyc_refresh_months` (1 to 1200) and `data_subject_response_days` (1 to 3650): no value is
  sourced. Absent, there are no due dates, and the officer sets the date. The bounds are sanity
  limits, not regulatory figures.
- `max_exit_notice_days` (1 to 365) and `min_dormancy_months` (1 to 120): the furthest a society's
  by-laws may go (ADR 0062 P13), cited to an instrument only. Absent, the by-laws choose freely.
  `V100` seeds the Kenyan values (`docs/operations/publish-bylaw-limits.md`).

A consumer refuses a submission when a pack lacks the identity, tax or document keys.

`share_refund_allowed`, `compulsory_shares_seizable` and `share_terms_increase_requires_approval`
(#553, ADR 0064 S3) bound a share product's terms. ADR 0064 ("Pack keys") holds each market's value
and its citation; two platform people publish them, so they are `GAP` here and in the seed. Until a
pack version carries a key, a product version whose terms need it is refused.
`max_share_ownership_percent` (#554, ADR 0064 S2) is the most of the paid-up share capital one
member may hold, cited to an instrument only. Until a version carries it, a contribution that takes
a member above the by-law minimum is refused.
`share_transfer_allowed` and `share_transfer_min_holding_months` (0 to 1200, a sanity limit; 0 asks
for no holding) are #556's (ADR 0064 S20): whether a member may give shares to another, and how long
the shares are held first. Until a version carries both, every transfer is refused.

`share_offset_notice_days` (0 to 3650, a sanity limit; 0 asks for no notice) is #558's (ADR 0064
S5): the days between telling a member that their shares will pay their loan and taking them. Until
a version carries it, no offset is approved.

`dividend_allowed_bases` (a list of `YEAR_END_BALANCE` and `WEIGHTED_AVERAGE`) is #559's (ADR 0064
S6): the bases the by-laws may choose from. Until a version carries it, no dividend is declared.

`share_buildup_initial_percent` and `share_buildup_months` (0 to 1200, a sanity limit) are #560's
(ADR 0064 S8, S15): the part of the minimum share capital due from admission, and the most months
from the first payment the by-laws may give for the rest. Without them the law asks for neither.

`dividend_requires_regulator_approval` and `dividend_withholding_tax_percent` are #562's (ADR 0064
S6, S21): whether the regulator approves a dividend first, and the tax withheld from it. Until a
version carries both, no dividend is submitted.

`reconciliation_resolve_days` (1 to 30) and `reconciliation_escalate_days` (1 to 60, never below the
first) are #577's (ADR 0067 M8): the business days to explain money that does not match, and those
after which it is escalated. Until a version carries them, such money gets no date and is never
escalated.

`deposit_product_types_allowed` (a list of `MEMBER_DEPOSIT`, `ORDINARY`, `TARGET`, `CHILDREN`,
`HOLIDAY`, `FIXED` and `CALL`) is #587's (ADR 0068 N1): the products of members' money the licence
admits. Until a version carries it, no terms of a deposit or savings product are proposed or
approved.

`member_to_member_transfer_allowed` is #589's (ADR 0068 N8): whether a member's savings may move to
another member's account. Until a version carries it, they move between the member's own accounts
only.

`interest_withholding_tax_percent` is #592's (ADR 0068 N5): the tax withheld from the interest on
deposits. Until a version carries it, interest is earned and none is paid; zero is a rate.

`savings_dormancy_months` and the five `unclaimed_…` keys are #599's (ADR 0068 N10): when savings
nobody touches are dormant, when they are presumed unclaimed, where they then go
(`AUTHORITY` or `SOCIETY_RESERVE`), after what notice and whether the general meeting agrees first.
A version that states less than the months, the notice and the destination opens no case. `V135`
publishes the Tanzanian values, cited to GN 496 of 2014, reg 62, by the owner's decision of
27-12-2026; a lawyer's confirmation that those regulations still apply is a go-live condition. The
Kenyan values are a platform pair's (`docs/operations/publish-deposit-keys.md`).

`deposit_refund_max_days` and `deposit_offset_notice_days` are #600's (ADR 0068 N11): the days a
society has to refund a member who left, counted from their notice, and the days of notice before a
loan is paid from a member's deposits. Without the first, the exit shows no due day and the refund
is made all the same; without the second, no offset is approved. Zero days is a decision.

`loan_committee_required` is #606's (ADR 0069 N2): whether the credit committee decides on every
loan. Until a version carries it, no approval policy for loans is proposed or approved
(`docs/operations/publish-loan-keys.md`).

The six keys after it are #605's (ADR 0069 N1, N7): the longest term of a loan, whether paying one
off early may cost a charge, how much of a loan has to be secured (`NONE`, `PARTIAL` or `FULL`),
whether a loan product needs the regulator's approval, and whether the interest of a loan stops at
what was owed when it became delinquent, and after how many days in arrears that is. Until a version
carries them, no loan product is proposed or approved.

Where a row says "owner, W7" the value is a signed-off product decision recorded in the epic, not a
legal figure: it has no instrument to cite, so it cites `ADR 0060 W7` (Q3). The same holds for the
three switch rows at the end, whose values are policy choices no instrument read here fixes; they
are `GAP` until the owner chooses, and are then cited to the owner's decision (Q3).
`market_currency` and `market_timezone` are facts of ISO 4217 and the IANA database rather than of
the regulations. Neither standard was read; the owner accepted the citations as verification on
2026-12-23 (#511 O1).
`member_identity_document` (the identity documents a member may register with) is `GAP`: no identity
instrument was read. It is one of D7's three "identity parameters", with `market_currency` and
`market_timezone` (Q3).

The ratio definitions differ by market even where the figure agrees: the liquidity ratio's base is
"members’ total deposits, savings, short term borrowings and other short term liabilities" in
GN 675 and "non-withdrawable deposits and short-term liabilities" in LN 82. #506's validation
attaches the base to the key's documentation, and E8's reporting computes each market's own base.

### Quoted clauses (`VERIFIED` rows)

GN 675 (Bank of Tanzania copy, above):

- Reg 18(1): "A SACCOS with category A licence shall commence operations with and maintain at all
  times a minimum core capital of ten million shillings ."
- Reg 18(2): "A SACCOS with category B licence shall commence operations with and maintain at all
  times a minimum core capital of two hundred million shillings."
- Reg 18(3): "Every SACCOS shall at all times maintain- (a) core capital of not less than eight
  percent of total assets; (b) institutional capital of not less than six percent of total assets;
  and (c) net institutional capital of not less than six percent of total assets."
- Reg 46(1): "A SACCOS shall maintain minimum liquid assets amounting to not less than fifteen
  percent of its members’ total deposits, savings, short term borrowings and other short term
  liabilities."
- Reg 48(1): "Upon approval by the general meeting, a SACCOS may borrow from external sources
  provided that- (a) the borrowing is approved by the Bank or Delegated Authority; and (b) its total
  external borrowings do not exceed twenty five percent of total assets."
- Reg 51(3): "For the purpose of accounting, auditing and reporting, a financial year of a SACCOS
  shall commence on 1st January and end on 31st December of each year."
- Reg 13(1) (supporting Q10, not a parameter): "A SACCOS with category A licence may carry out any
  of the following activities: (a) offering membership and voluntary shares; (b) accepting savings
  from its members; (c) granting loans to its members; (d) making investments; and (e) such other
  activities as may be authorized by the Bank or Delegated Authority."
- Reg 13(2) (supporting Q10): "A SACCOS with category B licence may carry out any of the following
  activities: (a) all activities under subregulation (1) to this regulation; (b) accepting deposits
  from its members; ..." (the list continues to (i)). Reading "only category B takes deposits"
  from these two lists is this document's inference: reg 13(1) names savings, not deposits.
- Reg 77(3) (supporting W7, not a parameter): "The disclosures referred to in subregulation (2)
  shall be displayed in Kiswahili or both Kiswahili and English."

LN 82 (Tufts copy, above):

- Reg 11(1): "A non-deposit-taking Sacco society shall maintain a core capital which shall comprise
  of— (a) not less than five million shillings; (b) not less than eight percent of the total
  assets of the Sacco society: provided that at least fifty per cent of the core capital shall be
  composed of retained earnings and disclosed reserves; and (c) not less than five percent of the
  total non-withdrawable deposits held by the Sacco society on behalf of its members."
- Reg 4(1) (supporting Q14, not a parameter): "For the purposes of section 3 (1) (b) of the Act,
  the following shall be specified non-deposit taking business— (a) non-deposit taking business in
  which the total non-withdrawable deposits from members is equal to or exceeds the sum of one
  hundred million shillings; (b) non-deposit taking business in which the Sacco society mobilises
  membership and subscription to its share capital through digital or other electronic payment
  platforms; or (c) non-deposit taking business in which the Sacco society mobilises membership
  and subscription to its share capital from persons who are ordinarily resident outside the
  country."
- Reg 14(3): "A non-deposit-taking Sacco society shall maintain a liquidity ratio of not less than
  ten per cent of the Sacco society’s non-withdrawable deposits and short-term liabilities in
  liquid assets."
- Reg 35(1): "A non-deposit-taking Sacco society shall not borrow externally in excess of
  twenty-five per cent of its total assets without the written permission of the Authority."

### Read, but deferred to the epic that owns them (D7)

Figures read in this session that belong to a later epic's keys. They are recorded so the reading
is not lost, **not** seeded by #511. **None is `VERIFIED`**: the clauses were read from the same
PDFs but are not quoted here, so by this document's rule each is unquoted and must be quoted (or
re-read) by the owning epic before it is cited.

| Figure | TZ (GN 675) | NWDT (LN 82) | Likely owner |
| --- | --- | --- | --- |
| Loan to one member, as % of core capital | 10 if secured by voluntary shares, savings, time deposits or goods; 5 otherwise (reg 33(1), (2)) | 10, without the Authority's written approval (reg 32(4)) | E6 Loans |
| Loans to employees and officers (TZ) / insiders (KE), aggregate | 5% of total assets (reg 35(5)) | 10% of gross loan portfolio (reg 36(4)) | E6 Loans |
| Deposits in one bank or institution | 25% of core capital (reg 47) | not looked for | E7 or E9 |
| Membership shares as loan collateral | not used as collateral (reg 33(3)(d)) | shares offered as security refused (reg 32(3)) | E3 Shares / E6 |
| Loan-loss provisioning rates | not looked for | 1, 5, 25, 50, 100 per cent by class, performing to loss (reg 42) | E6 Loans |

### What #511 needs before it seeds

1. The owner's sign-off on every value above. The design questions are decided (ADR 0060): Q3
   (citations), Q10 (four packs), Q14 (the NWDT pack serves specified NWDT SACCOs only), Q1's
   seeded actors (two `MIGRATION` sentinels) and Q15, which is #502's "owner's decision on how
   E0.6 proceeds": #511 does not merge until every value it seeds is `VERIFIED` against a primary
   text and signed off, and a `GAP` key is left out of version 1. Acceptance of those decisions
   verifies no figure.
2. LN 95 read from a primary text (a Kenya Law consolidated version or the Gazette), turning each
   `UNVERIFIED` DT figure into `VERIFIED` or a corrected figure, and the DT rows that are `GAP`
   filled or declared absent.
3. The consolidation status of GN 675 and LN 82 (any amendment since 2019 and 2020) and LN 82's
   commencement notice, so `effective_from` of the NWDT pack's version 1 is defensible.

**What the seed writes for each version 1**, so `RegulatoryPolicy`'s load check and the recurring
content check accept it: `parameter_revision = 1`, the `content_digest` computed by the same
canonical rule from the seeded parameter rows, and one `APPROVE` row in
`regulatory_pack_version_transition_log` whose `metadata_jsonb` carries that digest and revision, in
the exact form of "The #511 seed contract" (As built, #510).
Without that row every pack's version 1 is refused on load and every bound tenant fails closed.
The actors are the two `MIGRATION` sentinel ids of Q1's decision: the **author sentinel** as
`proposed_by` and `submitted_by`, the distinct **approver sentinel** as `approved_by` and as the
`APPROVE` log row's `created_by`. #511's migration chooses their values, documents them, and
asserts in-file that they differ from each other and from `SystemActor.ID`; the service never
writes either.

### As built (#506)

The catalogue is code in `regulatory.application.catalog`; nothing persists it before #509. Where
the built rules fix what the text above leaves open:

- **Citation forms** (Q3, decision E): `INSTRUMENT` only for `market_currency`,
  `market_timezone`, `financial_year_start`, `min_core_capital_amount` and the seven `PERCENT`
  keys; `DECISION` only for `supported_languages`, `default_language`, `business_day_convention`
  and `weekend_days`; either form for `member_identity_document`, `authority_limits_required` and the E2 keys.
- **Required for a licence class** (decision F): the four identity keys
  (`supported_languages`, `default_language`, `market_currency`, `market_timezone`) for every
  class. `TIER3A` and `TIER3B` add `financial_year_start`, the two institutional ratios, the
  core capital amount and ratio, the liquidity ratio and the external borrowing ratio. `NWDT` adds
  the core capital amount and ratio, the deposits ratio, the retained-earnings share, the liquidity
  ratio and the external borrowing ratio. `DT` adds nothing. The four `GAP` keys are required for
  no class. An unknown class requires only the keys every class requires.
- **Values**: a decimal is a JSON string (decision C). `LANGUAGE_LIST` keeps the submitted order
  of its distinct codes; `weekend_days` is stored in the week's declaration order (Monday first).
- **Band tables**: `BandTableRule` exists with 1 to 20 bands, but no key or storage type uses it
  (decision B).
- **Size**: `checkVersion` does not bound the list it is given. Each value is capped at 4,096
  code points on input (`CanonicalJson.MAXIMUM_LENGTH`); a stored value is re-read without that
  cap, because `jsonb` re-spaces it.
- **Refusals** are the ten codes of `RegulatoryParameterErrors`; a `VALUE_TYPE_MISMATCH` means a
  declared type that differs from the catalogue's, and a value of the wrong JSON shape is
  `VALUE_INVALID`.

## Parameter catalogue decisions (#506)

These decisions were taken on the owner's behalf by the advisor's recommendations and are recorded
in the pull request. The code's KDoc cites them as "#506 decision A" to "J".

- **A. Location.** The catalogue lives in `regulatory.application.catalog`, not `domain`, because
  it parses JSON with Jackson and `domain` stays framework-independent. As built in #510, the two
  strategy enums (`BusinessDayConvention`, `MemberIdentityDocument`) live in
  `regulatory.application.policy`, the named interface `regulatory::policy`, which the policy
  snapshot names; the licence-class constants stay in `regulatory.domain`.
- **B. Band tables.** The rule is built and unit-tested; the type `BAND_TABLE` and every band-table
  key are not. The first such key (E6) adds the type and widens the CHECK in its own migration.
- **C. Decimals are strings.** `DECIMAL`, `PERCENT` and a `MONEY` amount are JSON strings with no
  exponent, canonicalised by `stripTrailingZeros().toPlainString()` (zero is `"0"`). A JSON number
  is refused. Scale is checked on the canonical value: at most 6 places for `DECIMAL` and 4 for
  `PERCENT`. The submitted text has at most 20 integer digits.
- **D. `MONEY` carries its currency.** The canonical value is an object of `amount` and `currency`,
  both strings. The amount is positive with at most the currency's minor-unit digits, and the
  currency must equal the version's `market_currency`. A version with a `MONEY` value and no
  `market_currency` is refused with `regulatory.parameters_inconsistent`, which names the missing
  key.
- **E. Citation forms.** A `DECISION` starts `ADR 0060 [DWQ]<n>` or `owner decision dd-MM-yyyy`
  with a real date. Any text that mentions `owner decision` or `ADR <n>` anywhere, in any case, is
  classed as a decision, so a misspelt decision citation is refused for an instrument-only key
  rather than passed as an instrument. Any other non-blank citation of at most 500 code points is
  an `INSTRUMENT`.
- **F. Required keys follow the evidence.** A key is required for a class only where the ERD marks
  its value `VERIFIED` for that class, or the owner signed it off (the languages). The identity
  currency and time zone are required everywhere; the ERD marked them `UNVERIFIED` until the owner
  accepted them on 2026-12-23 (open item 1). The `GAP` keys are required nowhere, so a Q15 seed that
  leaves them out passes.
- **G. Violations are collected.** Every violation is reported, sorted by key (null first), then
  code, then detail, so the output is deterministic. `VersionCheck.requireValid()` throws
  `InvalidOperationException` with the first violation's code and its detail; when more remain,
  the detail ends "(and N more)". A key that was given but refused is not also reported missing.
- **H. The diff compares the type, the canonical value and the citation.** A citation-only
  change is `CHANGED`, because the citation is in the content digest. An unchanged key is omitted.
- **I. Strategy enums and list keys.** `BusinessDayConvention` has the five standard constants
  (#507 implements them). `MemberIdentityDocument` has `NATIONAL_ID` and `PASSPORT`. `weekend_days`
  takes distinct `java.time.DayOfWeek` names, zero to six of them. A list's item bounds are part of
  its definition; `LANGUAGE_LIST` takes one to ten codes.
- **J. Details never echo a value.** A detail names the key and the rule. `KEY_UNKNOWN` carries the
  submitted key only when it has the key shape (lower-case snake case, 2 to 64 characters), and
  never a value or a longer text. `VALUE_TYPE_MISMATCH` names the catalogue's type.

### Open items

1. **Q15 against `market_currency` and `market_timezone` (#511). Closed, 2026-12-23: the owner
   accepted the two citations (ADR 0060 Q15, amended).** The question was: decision F requires both
   for every class, and #506 decision D refuses any MONEY value without `market_currency`. The ERD
   marks them `UNVERIFIED` (neither standard was read), and Q15 seeds only `VERIFIED` values. The
   owner either accepts a citation to ISO 4217 and the IANA database as verification for these two
   (the recommended option, a departure from Q15 that needs a dated Q15 amendment), or stops
   requiring them. Stopping is not a one-line change: it also drops `min_core_capital_amount` from
   TZ A, TZ B and NWDT, so those versions would lose their capital figure, and it changes decisions
   D and F.
2. **`MemberIdentityDocument`'s members** (`NATIONAL_ID`, `PASSPORT`) are a placeholder until E2's
   KYC work decides the real set. The key is `GAP` in every pack, so nothing seeds it now.
3. **`BAND_TABLE`'s arrival (E6).** E6 adds the type to `RegulatoryParameterValueType`, widens
   `chk_regulatory_parameter_value_type` in its migration and routes the type to `BandTableRule`.
4. **List-size bound.** Closed by #509: `PackVersionLimits.MAX_PARAMETERS` is 100 at the
   application layer, checked before the catalogue at propose and amend. #513's request DTO repeats
   the cap.
5. **Weekend days (closed by `V66`, Q16, readiness follow-up 3).** Every pack's version 2 holds
   `weekend_days` (Saturday and Sunday), a policy choice cited `ADR 0060 Q16`. Two limits remain.
   The catalogue still accepts an empty list (zero members). A version that omits the key gives a
   bound tenant Saturday and Sunday without an error (every version 1 does). A rule that every
   version from v2 on carries `weekend_days` is a possible follow-up, not built.
6. A withdrawn ISO 4217 code (for example HRK) is accepted for `market_currency`; #511 or the owner
   may curate a list.
The owner confirmed items 7 to 14, the #508 questions, as built on 2026-12-23 (#527). The changes
some of them recommend for later are not built.

7. **#508 O1, "stricter of several roles" against Q11's "highest".** Built: the highest role limit
   (Q11, accepted). Recommended: amend the issue's acceptance box, since permissions are additive.
   The owner confirmed the built rule, so the issue's box is read as Q11.
8. **#508 O2, an actor with no applicable limit in a tenant that limits others.** Built: proceeds
   (`NONE_CONFIGURED`). Recommended: keep for v1, and fail closed when the pack's
   `authority_limits_required` is true once #510 and #512 land.
9. **#508 O3, ending a limit with no successor.** The ERD has no status for it. Recommended: a
   follow-up migration adding an end request (`ENDED`, maker-checker) with an ADR amendment.
10. **#508 O4, the manual-journal amount.** Built: the draft's declared debit functional total.
    Recommended: keep; the checker reviews the declared figures, and a refusal does no posting work.
11. **#508 O5, roles that do not grant the act's permission.** Built: every role held at scope
    counts. Recommended: keep for v1; revisit when E4 adds classes whose permissions differ by role.
12. **#508 O6, product reversals.** `PostingService.reverseInTransaction` reaches the same service,
    so a product reversal is checked as `JOURNAL_REVERSE`. Recommended: keep.
13. **#508 O7, a successor that starts on the business date.** A successor starting today ends its
    predecessor yesterday. Acts already judged today under the predecessor therefore look governed
    by the successor by window alone. Option: require `effective_from` strictly after the business
    date when superseding. **Ruling taken: keep decision K and flag this.**
14. **#508 O8, a reversal replay by a different actor.** The act is judged by that actor's limit
    before the replay branch, so the check fails safe: an actor over their limit cannot replay a
    reversal. A same-key retry by the same actor is answered by the idempotency executor before
    the service runs.

## Database privileges, summary

| Table | Application role holds | Source of the rule |
| --- | --- | --- |
| `regulatory_pack` | `SELECT`, `UPDATE (status, updated_at, updated_by, row_version)` | Decided here |
| `regulatory_pack_version` | `SELECT`, `INSERT` (the whole row; task 11.6 not built), `UPDATE (updated_at, updated_by, row_version)`. The lifecycle columns are written only by `regulatory_lifecycle`'s functions (`V68`) | The epic, narrowed by Q18 |
| `regulatory_parameter` | `SELECT`, `INSERT` | The epic |
| `regulatory_pack_version_transition_log` | `SELECT`, `INSERT` | The epic |
| `organisation_regulatory_binding` | `SELECT`, `INSERT`, `UPDATE` on the decision columns and `effective_from` | Decided here |
| `market_public_holiday` | `SELECT`, `INSERT`, `UPDATE (status, name, updated_*, row_version)` | Decided here (Q7) |
| `business_calendar_closure` | `SELECT`, `INSERT`, `UPDATE` on the decision and cancellation columns | Decided here (Q8) |
| `configuration_change` | `SELECT`, `INSERT` | The epic |
| `authority_limit` | `SELECT`, `INSERT`, `UPDATE` on the decision columns, `effective_to`, `updated_*` and `row_version` | Decided here |
| `tenant_data_key` | `SELECT`, `INSERT`, `UPDATE (status, wrapped_key, kek_reference, retired_at, destroyed_at, updated_*, row_version)` | The epic, widened by Q9 |

Every table: no `DELETE`, no `TRUNCATE`, `REFERENCES` or `TRIGGER`; each migration grants after a
`REVOKE ALL` (the `V43` precedent, so the grant holds whichever owner role runs it), asserts the
grant in-file, adds the table to `ApplicationRolePrivilegesTests`' expected map and, where narrowed,
to `NarrowedTablePrivileges`. No table here adds a trigger (ADR 0024 does not apply); every rule is
a key, a CHECK, an exclusion constraint or the service.

## Cross-links to implementing issues

| Issue | Implements |
| --- | --- |
| #502 | This document and ADR 0060 |
| #503 | The `regulatory` module descriptor, the pack tables and their grants, the pack permissions |
| #504 | `configuration_change`, `ConfigurationChangeRecorder` (W4), `config_change.view` |
| #505 | `tenant_data_key`, the KEK port and W6's lifecycle |
| #506 | The catalogue (D5, D6) and the typed validation, with no migration: built (code only) |
| #507 | `market_public_holiday`, `business_calendar_closure`, the calendar service and the `BusinessCalendar` port: built (`V62`, the `lifecycle` part of D13) |
| #508 | `authority_limit` and `AuthorityLimits.check` (W5): built (`V63`, the port in `common::authority`, iam's resolver, the adopters and the routes) |
| #509 | The pack-version lifecycle (W1), with no migration |
| #510 | `RegulatoryPolicy`, `PolicySnapshot`, the daily content check: built, no migration |
| #511 | The four packs' version 1, data only (`V64`, built; signed off 2026-12-23) |
| #512 | `organisation_regulatory_binding`, the market guard and W2: built (`V65`, the draft and change services) |
| #513 | The regulatory REST routes and the tenant profile (W7): built, no migration ("As built (#513)") |
| #514 | The start-up checks (D8, Q13: built, `DeploymentTenantStartupCheck`, `regulatory`) and the tenant-segregation suite (built, "As built (#514)") |
| #515 | The readiness gate, which re-reads this document against the built schema |
