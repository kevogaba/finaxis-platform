# E0.7 (#512): Tenant Regulatory Binding And Deployment-Market Guard Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`)
> syntax for tracking.

**Goal:** Implement ADR 0060 W2: every tenant is bound to one regulatory pack at a time, named on
the tenant draft, activated by the tenant approval from the opening business date, and changed
only by a future-dated request a second platform person approves. Replace #510's placeholder
binding lookup with the real one, and refuse a draft whose pack or country is outside the
deployment's markets (D8, draft half only).

**Architecture:** One migration, `V65`, creates `organisation_regulatory_binding` (the ERD's table,
one exclusion constraint so one binding is in force per date) and seeds three permissions. The
`regulatory` module owns the table: an internal store and lookup (`JooqTenantPackBindingLookup`
replaces `UnboundTenantPackBindingLookup`), a change-request service (request, approve, reject; no
route, #513 builds them) and a lifecycle-facing port, `TenantRegulatoryBindings`, in the module's
**base package** (beside `RegulatoryPermissionGuard`, the only other base-package type). Lifecycle
calls that port inside the tenant draft, submit, approve and reject transactions, so the binding
commits or rolls back with the tenant. A new typed property, `finaxis.deployment.markets`, is read
by the binding rules. `MarketBusinessDates` (#509's "current date", ADR 0060 Q2) is narrowed from
"tenants of the market" to "tenants bound to the pack".

**Tech Stack:** Kotlin, Spring Boot Web MVC, jOOQ, PostgreSQL 18 (Flyway SQL), Spring Modulith,
JUnit 5 + kotlin.test, Testcontainers via `SharedTestContainers`.

**Spec (read all before Task 1; the plan argues from them):**
- `docs/adr/0060-regulatory-packs-and-market-policy.md`: D2, D4, D8, W2, W3, W4, Q2, Q5 (and its
  sub-question), Q6, Q13, "Open items for the owner" A and B, "Assumptions".
- `docs/database/regulatory-erd.md`: "Migration numbers" (#512 row), "Departures" (the two
  binding rows), "Column definitions for the #512 table", "As built (#509)" decisions I and O, "As
  built (#510)" decisions E-G and "For #512 (M9)", "As built (#511)" decision F and "Follow-ups and
  merge order", "Permissions: the `42000000-…` block", "Database privileges, summary".
- Issue #512 (`gh api repos/kevogaba/finaxis-platform/issues/512 --jq .body`), and #513/#514 for
  what is NOT built here.
- Code: `V63__authority_limits.sql` (the migration template), `iam/application/authority/*` (the
  maker-checker template without an FSM), `regulatory/application/resolution/*`,
  `regulatory/application/packs/PackVersionControls.kt`, `JooqMarketBusinessDates.kt`,
  `lifecycle/application/OrganisationProvisioningService.kt`, `PlatformTenantController.kt`,
  `TenantApiDtos.kt`, `common/audit/ConfigurationChange.kt`, `config/NarrowedTablePrivileges.kt`.

---

## Decisions (advisor, on the owner's behalf; each goes in the PR body)

The letters A-P are local to #512. "Rec." is the option taken.

- **A. The bootstrap tenant is NOT bound by `V65`** (ADR 0060 Q6, option A). The issue body says
  "a binding for the bootstrap tenant", but it was written (2026-12-17 07:48) before ADR 0060 was
  accepted, and Q6 names `FINAXIS-LOCAL` (`KE`, `V3`) and decides that #512's migration binds no
  existing tenant and guesses no licence class; the ERD's "Migration numbers" row for #512 says the
  same. A design change amends ADR 0060 first, so the issue's bullet is not built: owner question
  O1 offers the alternative with its exact shape. Consequence: `forTenant` keeps refusing
  `regulatory.binding_missing` for `FINAXIS-LOCAL` until an operator binds it through the change
  service (route: #513). Nothing in #512 reads the bootstrap tenant's policy.
- **B. `V64` and `V65` do not interact.** Flyway applies `V64` before `V65` on every database
  (`outOfOrder` is off), and `V64`'s guard only refuses while the binding table holds a row. `V65`
  creates the table empty and binds no one (A). What changes is `V64`'s **test**: the shared test
  database now has the table, and other classes commit bindings into it, so the three binding tests
  of `RegulatoryPackSeedMigrationIntegrationTests` are rewritten (Task 1). If O1 is answered B,
  the same holds: `V64` has already run when `V65` inserts the row.
- **C. Permission names and ids are the ERD's:** `regulatory_policy.view` (`…014`, `VIEW`,
  `TENANT`, `LOW`), `regulatory_binding.request` (`…015`) and `regulatory_binding.approve`
  (`…016`), both `MUTATION`, `PLATFORM`, `HIGH`, requiring `regulatory_pack.view`, module
  `regulatory`. The issue says `regulatory_profile.view`; the ERD (the design authority every E0
  migration implements, and the source of #513's profile route permission) says
  `regulatory_policy.view`. Owner question O2. Grants by `V23`'s rule: `PLATFORM_SUPER_ADMIN` all
  three; every seeded `TENANT_ADMIN` and the bootstrap `local-admin` the `TENANT` view only; no
  other role. Catalogue becomes 113 codes (112 `ACTIVE`), PLATFORM 23, TENANT 90, VIEW 26,
  MUTATION 84; the E0 block `…001`-`…016` is then fully allocated.
- **D. Application-role privileges (decided in-file, the ERD's):** `SELECT`, `INSERT`, `UPDATE
  (status, effective_from, effective_to, approved_by, decided_at, decision_reason, updated_at,
  updated_by, row_version)`, after a `REVOKE ALL`; no `DELETE`, `TRUNCATE`, `REFERENCES`,
  `TRIGGER`. In `NarrowedTablePrivileges` and `ApplicationRolePrivilegesTests`. The organisation
  and the pack of a binding are never rewritten (Q5's withdraw-and-replace exists for this).
- **E. Exclusion constraint shape: `daterange(effective_from, effective_to, '[]')`**, both ends
  inclusive, a `NULL` end unbounded, `WHERE status IN ('ACTIVE', 'ENDED')`, over
  `extensions.gist_uuid_ops` for `organisation_id`. Inclusive matches `V59` (pack versions), `V63`
  and #510's `boundPackId` contract ("keep `effective_to` inclusive", ERD M9). `'[)'` was rejected:
  it would make the binding's `effective_to` mean "the day after", unlike every other window in the
  schema. "Exactly one in force across a change" holds because the approval sets the
  predecessor's `effective_to` to the successor's `effective_from` minus one day in the same
  transaction, predecessor first (the constraint is not deferrable, #509 decision J's order).
- **F. Effective dates are business dates, never clock dates.** An initial binding for a new
  tenant starts on its **opening business date**: the `business_date` row the approval holds after
  `ensureBusinessDate` (a date the draft named, or the tenant's local "today" in its timezone,
  `BusinessDateCalendar.localToday`). A **pack change** carries an `effective_from` that must be
  strictly after the tenant's `business_date.current_business_date`, checked at request and again
  at approval (under `business_date FOR SHARE`); a request that went stale while pending is refused
  at approval and must be rejected and requested again. An **initial binding of an existing
  tenant** (Q6: an `ACTIVE` or `SUSPENDED` tenant with no binding) is requested without a date and
  starts on the tenant's current business date at approval (ERD: "the business date at which an
  operator binds an existing tenant"). Timezone enters only through the tenant's business date.
- **G. The pack code is optional on create and amend, required at submit and at approval.**
  Existing API clients keep working for draft creation (backward compatible), and "no tenant can be
  approved without a binding" is enforced twice: `submit` refuses a draft with no pending binding
  (409 `regulatory.binding_required`), and `approve` refuses again inside its transaction (a draft
  submitted before #512 has none). Owner question O3.
- **H. Existing tenants without a binding.** `DRAFT`: amend it with a pack code. `PENDING_APPROVAL`
  (submitted before #512): its approval is refused `regulatory.binding_required`; the checker
  returns it for changes (#221 `return`), the maker amends a pack in, and resubmits. `ACTIVE` /
  `SUSPENDED`: stay unbound (Q6); an operator binds each through `TenantBindingChangeService`
  (`request` with no date, then `approve` by a second person; route #513). `REJECTED`,
  `DEPROVISIONED`, `ARCHIVED`: never bound. Suspend, reactivate and deprovision do not read or move
  a binding (owner question O9). The `PLATFORM` organisation is refused by every binding act.
- **I. Market checks.** At create and amend, the draft's `country_code` must be in
  `finaxis.deployment.markets` (422 `regulatory.market_not_deployed`) whether or not a pack is
  named (D8: "a tenant outside it is refused at draft"). A named pack must exist (422
  `regulatory.binding_pack_not_found`), be `ACTIVE` (422 `regulatory.binding_pack_retired`) and
  have `market_code = country_code` (422 `regulatory.binding_market_mismatch`). All four are
  re-checked at submit, at tenant approval and at a change's request and approval (the deployment
  or the pack can change in between). An amend that changes `country_code` while a pending binding
  names a pack of the old market is refused `regulatory.binding_market_mismatch` unless the same
  amend names a pack of the new market.
- **J. ADR 0060 open item A: option a, only the binding's requester changes a draft's pack.** An
  amend that names a different pack while a pending binding exists is refused 403
  `regulatory.binding_pack_change_not_requester` (audited `DENIED`) unless the actor is the pending
  binding's `requested_by`; the requester's change withdraws the old binding (`WITHDRAWN`, no
  checker) and inserts a new `PENDING_APPROVAL` one, in the amend's transaction (Q5's
  sub-question). An amend that adds a pack to a draft with **no** pending binding makes the amender
  the requester. Owner question O5.
- **K. ADR 0060 open item B: option a, a pack-change request is rejected, never withdrawn** (Q5).
  `WITHDRAWN` is written only by the draft path. No withdraw method exists on the change service.
  Owner question O6.
- **L. Who checks.** A draft binding inherits #221's tenant checker (W2): its approval and
  rejection are the tenant's, gated by `tenant.approve` / `tenant.reject`, and `TenantCheckerRule`
  already refuses the requester, submitter and amenders, so `approved_by <> requested_by` holds;
  the `CHECK` is the backstop. A change request needs `regulatory_binding.request`; its approval
  and rejection need `regulatory_binding.approve`, by a person who is not the requester (403
  `regulatory.binding_checker_is_requester`, audited `DENIED` through
  `AuditService.recordIndependently`). A system actor passes `RegulatoryPermissionGuard` and is
  then refused 403 `regulatory.binding_system_actor` (#509 decision C's rule), audited `DENIED`.
- **M. What #512 builds versus #513.** #512 builds the services (as #509 did for pack versions)
  and the one API change the issue requires: the tenant draft's `regulatory_pack_code` field on
  `POST /api/v1/platform/tenants` and `PATCH .../{id}` and its echo on the tenant detail. The
  platform routes for binding change requests and approvals, any binding list or detail, and
  `GET /api/v1/tenant/regulatory-profile` are #513's ("Platform routes for binding change requests
  and approvals" is in #513's scope). No `@GatedRead` binding read is added, so
  `PermissionFreeReadRuleTests` is untouched apart from the detail field, which is served by the
  existing gated tenant read.
- **N. Audit and change rows.** Actions `regulatory_binding.request`, `.withdraw`, `.approve`,
  `.reject`, severity `HIGH`, written under the **tenant's** `organisation_id` (the binding is
  tenant configuration), `entity_type` `ORGANISATION_REGULATORY_BINDING`. Metadata keys are closed:
  `bindingId`, `packId`, `packCode`, `origin` (`TENANT_DRAFT` or `CHANGE_REQUEST`),
  `effectiveFrom` (`dd-MM-yyyy`, approve only), `predecessorBindingId` (approve only),
  `reasonLength` (reject only). No reason text, no free text (the #366 rule, applied as #509
  did; there is no amount here). A refusal row carries the refusal code as `reason` and `bindingId`
  or `packCode` only. Change rows (W4, `ConfigurationChangeRecorder`, joining the transaction):
  module `regulatory`, table `organisation_regulatory_binding`, entity the binding id, organisation
  the tenant; `ADD` of `pack_id` and `status` on insert; `MODIFY` of `status` (and `ADD` of
  `effective_from`, `MODIFY` of `effective_to`) on each transition; `approvedBy` set on approve and
  reject rows. The decision reason is never a change value (#509 decision E's rule).
- **O. No snapshot-cache invalidation is needed.** `PolicySnapshotCache` is keyed by pack-version
  id and holds only verified version content (#510 decisions E/F); the binding and the version in
  force are read on every `forTenant` call, so an approved change is seen on the first call dated
  on or after its `effective_from`, on every replica, with no eviction. A test pins it (Task 10).
- **P. `MarketBusinessDates` narrowed to bound tenants** (ERD M9, ADR 0060 Q2's wording "any tenant
  bound to the pack"). The port becomes per pack: the greatest `business_date` of the tenants that
  hold an `ACTIVE` or `ENDED` binding to the pack, whatever its window. Ended bindings are kept on
  purpose: counting a tenant that has left the pack can only make "today" later, which refuses
  more, never rewrites a past. Pending bindings do not count. The business calendar's own market
  read (`JooqCalendarProfileSource`, #507) is **not** changed: holidays are per market, and the
  pack's `weekend_days` is `GAP` in every seeded pack, so there is nothing to read from the pack
  yet.

### Q13 and the start-up guard (not built here; a recommendation for #514)

#512 builds **no** start-up check (the issue puts "Start-up market check" out of scope, E0.13 is
#514). Recommendation recorded for #514 (owner question O7): split Q13's check in two. (1) Market
half, a tenant (not `PLATFORM`, not `DRAFT`/`PENDING_APPROVAL`/`REJECTED`) whose country is outside
`finaxis.deployment.markets`: `FAIL` default, as Q13 decides; it is a configuration fact an operator
fixes without the application. (2) Binding half, such a tenant with no binding in force: **`WARN`
default first**, raised to `FAIL` by a dated ADR 0060 Q13 amendment once operators have bound
every existing tenant. Reason: under Q6 existing tenants (at least `FINAXIS-LOCAL`, in every
database) are bound only through #513's route on a running application, so a `FAIL` binding half
would stop the very application that hosts the bind route, and would stop every local and test
context. Note also for #514: `FINAXIS-LOCAL` is `KE`, so a Tanzania-only deployment trips the
market half on the bootstrap tenant itself (CLAUDE.md's go/no-go condition on bootstrap
identities).

### The deployment-markets property

`finaxis.deployment.markets` is introduced here (the draft refusal needs it; #514 reuses it):
`DeploymentMarketsProperties` in `regulatory.config`, a non-empty list of `^[A-Z]{2}$` codes,
validated at bind time (an `init` block, since Kotlin emits no type-use annotations for
`List<@Pattern String>`). `application.yaml`: `${FINAXIS_DEPLOYMENT_MARKETS:KE,TZ}` for local and
test; `application-production.yaml`: `${FINAXIS_DEPLOYMENT_MARKETS}` with **no default**, so a
production instance without it fails at start with Spring's unresolvable-placeholder error (the
`V61` KEK and ledger-cursor secret precedent). This is a configuration fact an operator sets before
deploying, not data fixed through the application, so the Q6 bind-route risk does not apply.
Owner question O4. The test profile (`src/test/resources/application.yaml`) sets
`KE,TZ,XO,XP,XQ,XR,XS,XT` (market `XW` is deliberately absent, for the refusal tests).

---

## Assumptions (each recorded in the PR body)

1. **`V65` is the next free number.** The branch is stacked on #511 (`V64`). Re-check `main` (epic
   rule) and rename everywhere if `main` has moved; the permission ids `…014`-`…016` are asserted
   free in-file, and `…013` taken.
2. **The tenant approval is the only activation of a draft binding** (ADR 0060 "Assumptions": W2
   activates in #221's approval transaction, as W6 creates key version 1 there).
3. **A tenant's `country_code` does not change after approval** (ADR 0060 "Assumptions"); only the
   draft path re-checks a pending binding against a changed country.
4. **A binding does not require an approved pack version in force on its start date** (owner
   question O8). W3 refuses `regulatory.pack_version_missing` at use. Requiring one would make
   every tenant approval depend on a seeded version's start (2026-01-01) and would refuse a pack's
   first future-dated version's early adopters.
5. **The tenant-draft binding is told apart from a change request by the tenant's state**, not by a
   column: draft acts require the organisation in `DRAFT` or `PENDING_APPROVAL`; change acts require
   `ACTIVE` or `SUSPENDED`. No column is added (the ERD has none).
6. **Lock order is organisation first, then bindings (pending, then the open `ACTIVE` one), then
   the pack (`FOR SHARE`), then `business_date` (`FOR SHARE`)**, on every binding path. The tenant
   approval already holds the organisation `FOR UPDATE` and writes `business_date` before it calls
   the port; it never takes a binding lock before the organisation lock, so the two orders cannot
   deadlock (both start with the organisation row).
7. **Test data.** New test markets `XO`-`XT` (and `XW`, never deployed) and years 2053-2058, outside
   every reservation (`XA`-`XN`, `XY`, `XZ`; 2041-2052, 2094-2099). Tenant fixtures that approve a
   `KE` tenant bind it to the seeded `KE-SASRA-NWDT` (a constant `TestRegulatoryPacks.KENYA`);
   that commits bindings to a seeded pack into the shared database, which is harmless: no test
   proposes a version of a seeded pack, and the narrowed Q2 date (P) for that pack only grows.

## Global Constraints (every task)

- Kotlin only for new code; KDoc on every public class and function (Detekt); lines at most 100
  characters (Markdown table rows excepted); no compiler or Gradle warning.
- No string literal under `src/main` outside `regulatory` may be a country or pack code
  (`MarketCodeLiteralRule`); an OpenAPI `example =` is exempt. Lifecycle never names a pack, market
  or licence class in code.
- Other modules reach `regulatory` only through its base package or `regulatory::policy`
  (`RegulatoryPolicyBoundaryRuleTests`). The new port goes in the base package.
- Hand-written SQL qualifies application tables with `public.` and functions with `pg_catalog.`
  (`RawSqlSchemaQualificationIntegrationTests`); prefer the jOOQ DSL.
- No `UUID.randomUUID()`; ids from `uuidv7()` defaults, read back with `.returning(...)`.
- Every write joins the caller's transaction (`Propagation.MANDATORY` on the port implementation
  and the store); a service entry point is `@Transactional`.
- Errors are `ApplicationException` subclasses with the codes listed in Task 3; details are fixed
  text naming no pack code, date or reason.
- Integration tests use the shared Testcontainers (`PostgresTestConfiguration`); a test that writes
  outside the application role uses the owner DSL (`IsolatedPostgresDatabase.ownerDsl`). Committed
  test rows use only the reserved markets/years above; a test that moves a shared row restores it.
- Do not edit `V1`-`V64`. Do not hand-edit generated jOOQ code (it regenerates from `V65`).
- Run `./gradlew qualityGate` (Docker up) before the final push; one conventional commit
  `feat(regulatory): tenant regulatory binding and deployment-market guard (#512)`.

## File Map

Create:
- `src/main/resources/db/migration/V65__organisation_regulatory_binding.sql`
- `src/main/kotlin/com/finaxis/platform/regulatory/TenantRegulatoryBindings.kt` (base-package port)
- `src/main/kotlin/com/finaxis/platform/regulatory/domain/OrganisationRegulatoryBinding.kt`
- `src/main/kotlin/com/finaxis/platform/regulatory/domain/RegulatoryBindingAuditActions.kt`
- `src/main/kotlin/com/finaxis/platform/regulatory/application/bindings/` :
  `RegulatoryBindingErrors.kt`, `RegulatoryBindingPorts.kt` (store, tenant facts, deployment
  markets), `RegulatoryBindingRules.kt` (shared pack/market checks), `RegulatoryBindingAudit.kt`,
  `RegulatoryBindingChangeRows.kt`, `TenantDraftBindingService.kt`,
  `TenantBindingChangeService.kt`
- `src/main/kotlin/com/finaxis/platform/regulatory/adapter/outbound/persistence/` :
  `JooqOrganisationRegulatoryBindingStore.kt`, `JooqTenantPackBindingLookup.kt`,
  `JooqBindingTenantFacts.kt`
- `src/main/kotlin/com/finaxis/platform/regulatory/config/DeploymentMarketsProperties.kt`
- Tests under `src/test/kotlin/com/finaxis/platform/regulatory/` : `schema/`
  `OrganisationRegulatoryBindingSchemaIntegrationTests.kt`, `bindings/` (fixtures and service
  tests), `adapter/outbound/persistence/JooqTenantPackBindingLookupIntegrationTests.kt`;
  `foundation/RegulatoryBindingPermissionMigrationTests.kt`;
  `lifecycle/TenantApprovalBindingIntegrationTests.kt`,
  `lifecycle/adapter/inbound/web/TenantDraftPackApiIntegrationTests.kt`;
  `src/test/kotlin/com/finaxis/platform/support/TestRegulatoryPacks.kt` (or the existing support
  package the fixtures use).

Modify (main): `TenantPackBindingLookup.kt` (delete the placeholder class),
`MarketBusinessDates.kt`, `JooqMarketBusinessDates.kt`, `PackVersionControls.kt` (and its callers),
`OrganisationProvisioningService.kt`, `OrganisationBranchProvisioningCommands.kt`,
`OrganisationBranchProvisioningPorts.kt` + `JooqOrganisationBranchProvisioningStore.kt`
(`ensureBusinessDate` returns the date), `PlatformTenantController.kt`, `TenantApiDtos.kt`,
`FoundationReadModels.kt` + `JooqFoundationQueryStore.kt` (detail field),
`lifecycle/package-info.java` (`"regulatory"`), `config/NarrowedTablePrivileges.kt`,
`application.yaml`, `application-production.yaml`.

Modify (test): `ApplicationRoleMigrationTests` (`LATEST_VERSION = "65"`),
`ApplicationRolePrivilegesTests`, `PermissionCatalogueMetadataTests`,
`JooqIamPermissionQueriesTests`, `FoundationSeedDataTests`, `HighRiskOperationAuditCoverageTests`,
`RegulatoryPackSeedMigrationIntegrationTests`, `JooqRegulatoryPackVersionInForceIntegrationTests`,
`RegulatoryPolicyServiceIntegrationTests`, `JooqMarketBusinessDatesIntegrationTests`,
`PackVersionTestSupport`, `RegulatoryPolicyBoundaryRuleTests` (KDoc/because text), every
`CreateOrganisationDraftCommand(` call site (about 20 files) and
`TenantAdminOrganisationFixture`, `src/test/resources/application.yaml`, the tenant API tests that
post drafts, `OpenApiWireNamingContractTests` if it lists fields.

Docs (Task 12): `CLAUDE.md`, ADR 0060, `docs/database/regulatory-erd.md`,
`docs/api/foundation-api.md`, `docs/operations/tenant-provisioning.md`,
`docs/operations/regulatory-content-check.md`, `docs/architecture/audit-logging.md`,
`docs/security/authorization-model.md`, `docs/operations/coolify-deployment.md`,
`scripts/local-smoke.sh`.

---

## Adjustments from reviews (apply to the tasks below; they override the task text)

- Store port file is `OrganisationRegulatoryBindingStore.kt` (not `RegulatoryBindingPorts.kt`);
  Task 5 may create `RegulatoryBindingPorts.kt` for `DeploymentMarkets`, `BindingTenant` and
  `BindingTenantFacts` (several declarations, so ktlint's filename rule passes).
- Error properties keep their built names: `bindingStale`, `bindingNotFound`, `bindingRequired`;
  where a task says `stale`, read `RegulatoryBindingErrors.bindingStale`; "404" is `bindingNotFound`
  or `tenantNotFound`.
- Task 7: `refused(...)` takes the `RegulatoryBindingErrors.*` `const val` codes, never text.
  `RegulatoryBindingAudit` itself references `RegulatoryBindingAuditActions.REQUEST`/`APPROVE`/...
  and calls `auditService`, so `HighRiskOperationAuditCoverageTests` turns green at Task 7.
- The store's writes return `Boolean`, not the row: build `after` with `copy(status, effectiveFrom/To,
  approvedBy, rowVersion + 1)` or re-read with `findById`.
- Task 11 lock order is organisation, bindings, pack, business date: in `request` take
  `lockOpenActive` right after `lockShared`, then the pack, then the business date; in `approve`
  take `lockById` then `lockOpenActive` before the pack and the business date.
- `RegulatoryBindingTestSupport` takes `market` (and organisation `status`) parameters (Task 4):
  later tasks use XP (Task 8), XQ (11), XR (4), XS (6).
- The domain has no `requestedAt` or `decisionReason`: tests read them through the owner DSL.
- DSL status literals use `RegulatoryBindingStatus.ACTIVE.name` / `ENDED.name`, never bare strings.
- Lock order everywhere: `lockShared` (organisation) first, then `lockPending`/`lockById`, then
  `lockOpenActive`, then the pack `FOR SHARE`, then `lockBusinessDate` last. Compare
  `BindingTenant.status` with a private object of literal statuses; inject `DeploymentMarkets` by
  its interface; rethrow the store's cause-carrying refusals as they are and never put
  `cause.message` into an audit `reason` or metadata.
- Task 6: the narrowed read is `max(current_business_date)` over tenants with an ACTIVE/ENDED
  binding to the pack (status via `RegulatoryBindingStatus.*.name`); pending bindings do not count;
  rewrite the market-wide cases in `JooqMarketBusinessDatesIntegrationTests` to market XS and
  assert per pack, never by counting all bindings.
- Task 12 docs: rewrite the placeholder text at CLAUDE.md:103, ADR 0060:29,32, regulatory-erd.md
  (~871, 1058, 1229, 1255-1259); `FINAXIS_DEPLOYMENT_MARKETS` must be mentioned in
  `docs/operations/coolify-deployment.md` (env table ~61-65 plus an upgrade warning: set it
  before upgrading), `docs/security/production-hardening.md` (fail-fast list ~265-267),
  CLAUDE.md (production-profile bullet and regulatory status), ADR 0060 D8 "as built", the ERD and
  `docs/operations/tenant-provisioning.md` (draft refusal `regulatory.market_not_deployed`).
  compose.yaml, the workflows and scripts/local-smoke.sh need no change (no production profile).
- Audit/change-row signatures as built (package `...regulatory.application.bindings`):
  `RegulatoryBindingAudit(auditService)`: `requested(actorId, binding, packCode, origin)`,
  `withdrawn(actorId, binding, packCode)`, `approved(actorId, binding, packCode, origin,
  predecessorId: UUID?)` (pass the binding AFTER activation), `rejected(actorId, binding, packCode,
  origin, reasonLength: Int)`, `refused(act, actorId, organisationId, code, bindingId? = null)` where
  `code` is a `RegulatoryBindingErrors.*` const. `RegulatoryBindingChangeRows(recorder)`:
  `added(actorId, binding)`, `transitioned(actorId, before, after, approvedBy: UUID?)`; a change
  approval calls `transitioned` twice: the predecessor (ACTIVE to ENDED plus `effective_to`) first,
  then the successor. `BindingOrigin` is `TENANT_DRAFT` or `CHANGE_REQUEST`; `RegulatoryBindingAct`
  is `REQUEST`, `WITHDRAW`, `APPROVE`, `REJECT`.
- Decision (advisor): never call `refused` with an organisation id that does not exist
  (`audit_event.organisation_id` is a foreign key); an unknown tenant is refused with the named
  404 and no audit row. Keep the organisation locked `FOR SHARE` or `FOR NO KEY UPDATE`, never
  `FOR UPDATE`, because the independent audit write takes `FOR KEY SHARE` on it.
- A refusal row is the code plus an optional `bindingId` only (no pack code: it can be caller
  input). Task 12 documents a `regulatory_binding.*` section in `audit-logging.md` (actions, the
  seven keys, refusals as code only, entity type, organisation) and the Q2 reading: a pack with no
  bound tenant falls back to the UTC date (an unbound tenant has no pack past).
- Once Task 9 binds fixture tenants, `PackVersionTestSupport.withBusinessDate` takes its "move"
  branch; keep its insert branch covered or drop it in Task 9.
- Task 9 call positions (Task 8 review; they override Task 9's text): keep
  `lifecycleStore.lockOrganisation` (`FOR NO KEY UPDATE`) first on every path, never `FOR UPDATE`;
  inject only the `TenantRegulatoryBindings` interface; add `"regulatory"` to lifecycle's
  `allowedDependencies`.
  - createDraft: `requireDeployedMarket(country)` with the other validation before any write;
    `proposeForDraft(orgId, country, packCode, requestedBy)` after `lifecycleStore.createDraft`
    and after the system-actor check.
  - amendDraft: after `lockOrganisation`, the `DRAFT` check, `validateAmend` and the system-actor
    check, and BEFORE `lifecycleStore.amendDraft` (an amend that changes the unique tenant code
    takes a key-update lock, and the independent audit write would self-deadlock), with the amend's
    new country and pack code.
  - submitForApproval: `requireForSubmission(orgId, storedCountry)` after `lockOrganisation` and
    the metadata check, before the SUBMIT transition; country read under the lock.
  - approveProvisioning: `ensureBusinessDate` returns the stored `current_business_date` (a date
    the draft named wins) and that value is the opening date, not the timezone-computed one;
    `activateForApproval(orgId, storedCountry, openingDate, checker)` after START_PROVISIONING and
    `ensureBusinessDate`, before ACTIVATE (status `PROVISIONING`); `checkerRule.require` stays first.
  - rejectProvisioning: `rejectWithDraft(orgId, actor, reason)` after `checkerRule.require` and
    after the REJECT transition (status `REJECTED`).
  - returnForChanges, suspend, reactivate, deprovision: no port call (return leaves the pending
    binding pending; `rejectWithDraft` is never called there).
  - Tenant detail: `packCodeOf(orgId, currentBusinessDateOrNull)` from the existing gated read.
- Note for #514 (PR body): test fixtures write countries `NA`, `ZZ`, `XP` and `XW` into the organisation table;
  a start-up market check that refuses to start would trip on them in the shared test database.

---

## Task 1: `V65`, the table and its privileges

**Files:** create `V65__organisation_regulatory_binding.sql` (the whole file, both parts, so Task 2
only adds tests); modify `NarrowedTablePrivileges.kt`, `ApplicationRolePrivilegesTests.kt`,
`ApplicationRoleMigrationTests.kt`, `RegulatoryPackSeedMigrationIntegrationTests.kt`; create
`OrganisationRegulatoryBindingSchemaIntegrationTests.kt`.

- [ ] **Step 1: Write the migration.** Header comment in `V63`'s style: issue, design authority
  (ERD "Column definitions for the #512 table"), what it adds (two parts), grants, re-runs (part 1
  not re-runnable, part 2 idempotent), "No trigger", "binds no tenant (ADR 0060 Q6)". Then:

```sql
SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V65: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.organisation_regulatory_binding') IS NOT NULL THEN
        RAISE EXCEPTION 'V65: table organisation_regulatory_binding already exists';
    END IF;
    IF pg_catalog.to_regclass('public.regulatory_pack') IS NULL THEN
        RAISE EXCEPTION 'V65: regulatory_pack is missing; V59 creates it';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_opclass oc
        JOIN pg_catalog.pg_namespace ns ON ns.oid = oc.opcnamespace
        JOIN pg_catalog.pg_am am ON am.oid = oc.opcmethod
        WHERE ns.nspname = 'extensions' AND am.amname = 'gist' AND oc.opcname = 'gist_uuid_ops'
    ) THEN
        RAISE EXCEPTION 'V65: gist_uuid_ops is missing from schema extensions (btree_gist, V6)';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.permission
                   WHERE id = '42000000-0000-0000-0000-000000000013'
                     AND permission_code = 'authority_limit.approve') THEN
        RAISE EXCEPTION 'V65: expected V63 (#508) to have taken 42000000-...-013';
    END IF;
    IF EXISTS (SELECT 1 FROM public.permission
               WHERE id IN ('42000000-0000-0000-0000-000000000014',
                            '42000000-0000-0000-0000-000000000015',
                            '42000000-0000-0000-0000-000000000016')
                  OR permission_code IN ('regulatory_policy.view', 'regulatory_binding.request',
                                         'regulatory_binding.approve')) THEN
        RAISE EXCEPTION 'V65: 42000000-...-014 to -016 or a binding code is already taken';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.permission
                   WHERE permission_code = 'regulatory_pack.view') THEN
        RAISE EXCEPTION 'V65: regulatory_pack.view is missing; V59 seeds it';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.role
                   WHERE id = '50000000-0000-0000-0000-000000000001'
                     AND organisation_id = '00000000-0000-0000-0000-000000000000'
                     AND system_role) THEN
        RAISE EXCEPTION 'V65: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
END $$;

CREATE TABLE public.organisation_regulatory_binding (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    pack_id UUID NOT NULL,
    effective_from DATE,
    effective_to DATE,
    status TEXT NOT NULL,
    requested_by UUID NOT NULL,
    requested_at TIMESTAMPTZ NOT NULL,
    approved_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_organisation_regulatory_binding_guid UNIQUE (guid),
    CONSTRAINT uq_organisation_regulatory_binding_organisation_id UNIQUE (organisation_id, id),
    CONSTRAINT fk_organisation_regulatory_binding_organisation
        FOREIGN KEY (organisation_id) REFERENCES public.organisation (id),
    CONSTRAINT fk_organisation_regulatory_binding_pack
        FOREIGN KEY (pack_id) REFERENCES public.regulatory_pack (id),
    CONSTRAINT chk_organisation_regulatory_binding_status CHECK (status IN (
        'PENDING_APPROVAL', 'ACTIVE', 'ENDED', 'REJECTED', 'WITHDRAWN')),
    CONSTRAINT chk_organisation_regulatory_binding_dated CHECK (
        status IN ('PENDING_APPROVAL', 'REJECTED', 'WITHDRAWN') OR effective_from IS NOT NULL),
    CONSTRAINT chk_organisation_regulatory_binding_window CHECK (
        effective_to IS NULL OR (effective_from IS NOT NULL AND effective_to >= effective_from)),
    CONSTRAINT chk_organisation_regulatory_binding_ended_closed CHECK (
        status <> 'ENDED' OR effective_to IS NOT NULL),
    CONSTRAINT chk_organisation_regulatory_binding_decision CHECK (
        ((status = 'PENDING_APPROVAL') = (decided_at IS NULL))
        AND ((status IN ('ACTIVE', 'ENDED', 'REJECTED')) = (approved_by IS NOT NULL))),
    CONSTRAINT chk_organisation_regulatory_binding_second_actor CHECK (
        approved_by IS NULL OR approved_by <> requested_by),
    CONSTRAINT chk_organisation_regulatory_binding_decision_reason CHECK (
        (status = 'REJECTED') = (decision_reason IS NOT NULL)
        AND (decision_reason IS NULL OR (pg_catalog.char_length(decision_reason) BETWEEN 1 AND 500
             AND decision_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_organisation_regulatory_binding_version CHECK (row_version >= 0),
    CONSTRAINT ex_organisation_regulatory_binding_in_force EXCLUDE USING gist (
        organisation_id extensions.gist_uuid_ops WITH =,
        daterange(effective_from, effective_to, '[]') WITH &&
    ) WHERE (status IN ('ACTIVE', 'ENDED'))
);

CREATE UNIQUE INDEX uq_organisation_regulatory_binding_pending
    ON public.organisation_regulatory_binding (organisation_id)
    WHERE status = 'PENDING_APPROVAL';
CREATE INDEX idx_organisation_regulatory_binding_in_force
    ON public.organisation_regulatory_binding (organisation_id, effective_from DESC)
    WHERE status IN ('ACTIVE', 'ENDED');
```

  Note: `daterange` and `char_length` inside DDL: keep `daterange` unqualified only if the
  schema-qualification scan does not read migrations (it scans production Kotlin/SQL in code, not
  Flyway files; `V63` writes `daterange(...)` unqualified, so follow `V63`). Add two `COMMENT ON`
  (table: "A tenant's binding to a regulatory pack, not a version (ADR 0060 D4, W2) ..."; column
  `effective_from`: "First business date bound; NULL while a tenant-draft binding is pending, and
  for one rejected or withdrawn with its draft (ERD #512)").

  Grants (copy `V63`'s two `DO` blocks, adapted): `REVOKE ALL`, `GRANT SELECT, INSERT`, `GRANT
  UPDATE (status, effective_from, effective_to, approved_by, decided_at, decision_reason,
  updated_at, updated_by, row_version)`; post-condition: `SELECT`/`INSERT` held, no table-level
  `UPDATE`/`DELETE`/`TRUNCATE`/`REFERENCES`/`TRIGGER`, and the updatable column set equals exactly
  those nine (sorted array comparison, as `V63`).

  Permission section (copy `V63`'s, adapted; descriptions say what each allows, no country codes):

```sql
INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('42000000-0000-0000-0000-000000000014', 'regulatory_policy.view',
     'View the regulatory policy', 'regulatory',
     'Read the tenant''s regulatory profile: its bound pack and the parameters in force '
     || '(ADR 0060 W3, W7).', 'LOW', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()),
    ('42000000-0000-0000-0000-000000000015', 'regulatory_binding.request',
     'Request a regulatory binding', 'regulatory',
     'Request a tenant''s binding to a regulatory pack, or a future-dated change of it '
     || '(ADR 0060 W2, Q5, Q6).', 'HIGH', 'ACTIVE', 'MUTATION', 'PLATFORM', NOW(), NOW()),
    ('42000000-0000-0000-0000-000000000016', 'regulatory_binding.approve',
     'Approve a regulatory binding', 'regulatory',
     'Approve or reject a binding request another platform person made (ADR 0060 W2, Q5).',
     'HIGH', 'ACTIVE', 'MUTATION', 'PLATFORM', NOW(), NOW())
ON CONFLICT DO NOTHING;
```

  Then `permission_view_requirement` rows (both mutations require `regulatory_pack.view`),
  `PLATFORM_SUPER_ADMIN` gets all three, every `TENANT_ADMIN` system role outside `PLATFORM` and
  the bootstrap `local-admin` (organisation `22222222-2222-2222-2222-222222222222`) get
  `regulatory_policy.view` only. Post-conditions: three rows seeded with the exact kind, scope,
  risk, module and status; exactly two view requirements for the binding codes, both to
  `regulatory_pack.view`; super admin holds 3; every tenant admin and `local-admin` holds the view;
  no role other than super admin holds a binding code; no role other than super admin, the tenant
  admins and `local-admin` holds the view.

- [ ] **Step 2: Privileges.** Add to `NarrowedTablePrivileges` (comment: "V65 (#512): a binding's
  tenant and pack are never rewritten; a change is a successor or a withdraw-and-replace"):
  `"organisation_regulatory_binding" to appendOnly.copy(updatableColumns = setOf("status",
  "effective_from", "effective_to", "approved_by", "decided_at", "decision_reason", "updated_at",
  "updated_by", "row_version"))`. Add the table name to `ApplicationRolePrivilegesTests`' column-ACL
  list next to `authority_limit`. Set `ApplicationRoleMigrationTests.LATEST_VERSION = "65"`.

- [ ] **Step 3: Rewrite the three `V64` binding tests** in
  `RegulatoryPackSeedMigrationIntegrationTests` (decision B). The table now exists in every
  context, and other classes commit rows to it:
  - `a re-run of V64 is refused before it writes anything`: inside the same rolled-back owner
    transaction, first `owner.execute("DELETE FROM public.organisation_regulatory_binding")`, then
    run the migration; assert the pack-exists refusal as today. Update the comment.
  - `V64 refuses to run while organisation_regulatory_binding holds a row`: delete the
    `BINDING_TABLE_DDL` step; in the rolled-back transaction insert one `ACTIVE` binding row as the
    owner for an organisation and pack you create in the same transaction (or the `PLATFORM`
    organisation and a seeded pack: it is rolled back), then run the migration; same assertions.
  - `an empty organisation_regulatory_binding passes V64's binding guard`: replace the DDL with the
    `DELETE`; same assertions. Remove `BINDING_TABLE_DDL` and its KDoc ("this context has none").
  The `DELETE` runs as the owner (the application role has no `DELETE`) and is rolled back.

- [ ] **Step 4: Schema tests** `OrganisationRegulatoryBindingSchemaIntegrationTests` (owner DSL,
  every case in a rolled-back transaction; market `XO`, regulator `R512O`, year 2053). Cases:
  1. two `ACTIVE` open-ended bindings of one organisation fail `ex_..._in_force` (SQLSTATE 23P01);
  2. `ENDED` 2053-01-01..2053-06-30 plus `ACTIVE` from 2053-07-01 both insert (contiguous, inclusive
     end); `ACTIVE` from 2053-06-30 fails the exclusion (the shared day);
  3. two `PENDING_APPROVAL` rows fail `uq_..._pending` (23505); a `PENDING_APPROVAL` beside a
     `WITHDRAWN` one inserts;
  4. `ACTIVE` with `effective_from NULL` fails `chk_..._dated`; `REJECTED` and `WITHDRAWN` without a
     date pass;
  5. `approved_by = requested_by` fails `chk_..._second_actor`;
  6. `REJECTED` without `decision_reason`, and `ACTIVE` with one, fail `chk_..._decision_reason`;
     a blank reason fails; a 501-character reason fails;
  7. `WITHDRAWN` with `approved_by` set fails `chk_..._decision`; `PENDING_APPROVAL` with
     `decided_at` fails it;
  8. `ENDED` without `effective_to` fails `chk_..._ended_closed`;
  9. an unknown pack id fails `fk_..._pack`.
  Assert each by constraint name in the `SQLException` message.

- [ ] **Step 5: Run** `./gradlew test --tests '*OrganisationRegulatoryBindingSchema*'
  --tests '*ApplicationRole*' --tests '*RegulatoryPackSeedMigration*'`. Expected: PASS. (The
  catalogue-count tests are red until Task 2; do not run the full suite yet.)

## Task 2: Permission constants, catalogue counts and audit coverage

**Files:** create `regulatory/domain/RegulatoryBindingAuditActions.kt`; modify
`regulatory/domain/RegulatoryPermissions.kt`, `PermissionCatalogueMetadataTests`,
`JooqIamPermissionQueriesTests`, `FoundationSeedDataTests`, `HighRiskOperationAuditCoverageTests`;
create `foundation/RegulatoryBindingPermissionMigrationTests.kt`.

- [ ] **Step 1:** Add to `RegulatoryPermissions` the three constants `POLICY_VIEW =
  "regulatory_policy.view"`, `BINDING_REQUEST = "regulatory_binding.request"`, `BINDING_APPROVE =
  "regulatory_binding.approve"`, each with KDoc.
- [ ] **Step 2:** `RegulatoryBindingAuditActions` (object, KDoc): `REQUEST =
  "regulatory_binding.request"`, `WITHDRAW = "regulatory_binding.withdraw"`, `APPROVE =
  "regulatory_binding.approve"`, `REJECT = "regulatory_binding.reject"`, `ENTITY_TYPE =
  "ORGANISATION_REGULATORY_BINDING"`. (The literal-reachability scan of
  `HighRiskOperationAuditCoverageTests` reads `src/main/kotlin` text; Task 7 makes them real call
  sites.)
- [ ] **Step 3:** `HighRiskOperationAuditCoverageTests.auditedActionByPermission`: add
  `"regulatory_binding.approve" to "regulatory_binding.approve"` and
  `"regulatory_binding.request" to "regulatory_binding.request"`. Do not raise the pending ceiling.
- [ ] **Step 4:** Counts: `PermissionCatalogueMetadataTests` `CATALOGUE_SIZE = 113`, `VIEW_COUNT =
  26`, `MUTATION_COUNT = 84`, `PLATFORM_SCOPE_COUNT = 23`, `TENANT_SCOPE_COUNT = 90`, and
  `EXPECTED_REQUIREMENTS` gains `"regulatory_binding.request" to setOf("regulatory_pack.view")`
  and `"regulatory_binding.approve" to setOf("regulatory_pack.view")`; any "110"/"109" in its
  messages becomes 113/112. `JooqIamPermissionQueriesTests`: 110 -> 113 (three places, including
  the comment). `FoundationSeedDataTests.EXPECTED_CATALOGUE_SIZE = 113`. Grep the test tree for
  other `110` catalogue assertions (`grep -rn "110\b" src/test/kotlin | grep -i permission`).
- [ ] **Step 5:** `RegulatoryBindingPermissionMigrationTests` modelled on
  `AuthorityLimitPermissionMigrationTests`: re-runs the permission section of `V65` alone as the
  owner (split the file at the marker comment) and asserts it is idempotent; asserts the three
  rows' metadata; asserts `PLATFORM_SUPER_ADMIN` holds all three, `local-admin` holds only the view,
  a seeded `ACCOUNTING_APPROVER` and `PLATFORM_SUPPORT` hold none.
- [ ] **Step 6: Run** `./gradlew test --tests '*PermissionCatalogue*'
  --tests '*Permission*Migration*'
  --tests '*FoundationSeedData*' --tests '*HighRiskOperationAuditCoverage*'
  --tests '*JooqIamPermissionQueries*' --tests '*SeededRolesDrift*'`. Expected: PASS.

## Task 3: Domain, errors and the binding store

**Files:** create `domain/OrganisationRegulatoryBinding.kt`, `application/bindings/
RegulatoryBindingErrors.kt`, `application/bindings/RegulatoryBindingPorts.kt`,
`adapter/outbound/persistence/JooqOrganisationRegulatoryBindingStore.kt`; test
`bindings/JooqOrganisationRegulatoryBindingStoreIntegrationTests.kt` and a fixture
`bindings/RegulatoryBindingTestSupport.kt` (creates an organisation of a market as the owner, a pack
through `RegulatorySchemaFixture.insertPackRow`, and a `business_date` row).

- [ ] **Step 1: Domain.**

```kotlin
/** The statuses of a tenant's regulatory binding (ADR 0060 W2, Q5; ERD #512). */
enum class RegulatoryBindingStatus { PENDING_APPROVAL, ACTIVE, ENDED, REJECTED, WITHDRAWN }

/** One row of `organisation_regulatory_binding`. Immutable; the store returns a fresh copy. */
data class OrganisationRegulatoryBinding(
    val id: UUID,
    val organisationId: UUID,
    val packId: UUID,
    val effectiveFrom: LocalDate?,
    val effectiveTo: LocalDate?,
    val status: RegulatoryBindingStatus,
    val requestedBy: UUID,
    val approvedBy: UUID?,
    val decidedAt: Instant?,
    val rowVersion: Long,
)
```

- [ ] **Step 2: Errors** (`RegulatoryBindingErrors`, the `RegulatoryPackVersionErrors` style:
  `const val` codes plus a property per refusal building a new exception, fixed details):

| Code | Exception | When |
| --- | --- | --- |
| `regulatory.market_not_deployed` | `InvalidOperationException` (422) | country not in `finaxis.deployment.markets` |
| `regulatory.binding_pack_not_found` | `InvalidOperationException` (422) | no pack has the code |
| `regulatory.binding_pack_retired` | `InvalidOperationException` (422) | pack `RETIRED` |
| `regulatory.binding_market_mismatch` | `InvalidOperationException` (422) | pack market differs from the country |
| `regulatory.binding_required` | `ConflictException` (409) | submit or approve a draft with no pending binding |
| `regulatory.binding_pack_change_not_requester` | `ForbiddenOperationException` (403) | open item A |
| `regulatory.binding_not_found` | `ResourceNotFoundException` (404) | change act on an unknown or other-tenant id |
| `regulatory.binding_transition_not_allowed` | `ConflictException` (409) | not `PENDING_APPROVAL` |
| `regulatory.binding_stale` | `ConflictException` (409) | conditional update matched no row |
| `regulatory.binding_pending_exists` | `ConflictException` (409) | `uq_..._pending` |
| `regulatory.binding_dates_overlap` | `ConflictException` (409) | `ex_..._in_force` (race backstop) |
| `regulatory.binding_checker_is_requester` | `ForbiddenOperationException` (403) | approve/reject by the requester |
| `regulatory.binding_system_actor` | `ForbiddenOperationException` (403) | a system actor acts |
| `regulatory.binding_platform_organisation` | `ConflictException` (409) | target is `PLATFORM` |
| `regulatory.binding_tenant_not_found` | `ResourceNotFoundException` (404) | unknown organisation |
| `regulatory.binding_tenant_not_operating` | `ConflictException` (409) | change act on a tenant not `ACTIVE`/`SUSPENDED`, or a draft act on one not `DRAFT`/`PENDING_APPROVAL` |
| `regulatory.binding_effective_from_required` | `InvalidOperationException` (422) | change of a bound tenant without a date |
| `regulatory.binding_effective_from_not_allowed` | `InvalidOperationException` (422) | initial binding of an existing tenant with a date (F) |
| `regulatory.binding_effective_from_not_future` | `InvalidOperationException` (422) | date not after the business date |
| `regulatory.binding_starts_before_predecessor` | `InvalidOperationException` (422) | date not after the open binding's start |
| `regulatory.binding_pack_unchanged` | `InvalidOperationException` (422) | change to the pack already bound |
| `regulatory.binding_reason_invalid` | `InvalidOperationException` (422) | reject reason blank or over 500 code points |

- [ ] **Step 3: Store port** (in `RegulatoryBindingPorts.kt`):

```kotlin
interface OrganisationRegulatoryBindingStore {
    /** Inserts a PENDING_APPROVAL binding; translates the pending index to pendingExists. */
    fun insertPending(organisationId: UUID, packId: UUID, requestedBy: UUID,
        effectiveFrom: LocalDate?, at: Instant): OrganisationRegulatoryBinding
    /** The organisation's pending binding, FOR UPDATE, or null. */
    fun lockPending(organisationId: UUID): OrganisationRegulatoryBinding?
    /** The binding [id] of [organisationId], FOR UPDATE, or null. */
    fun lockById(organisationId: UUID, id: UUID): OrganisationRegulatoryBinding?
    /** The organisation's ACTIVE binding with no end, FOR UPDATE, or null. */
    fun lockOpenActive(organisationId: UUID): OrganisationRegulatoryBinding?
    /** PENDING_APPROVAL -> ACTIVE from [effectiveFrom]; false when the row moved. */
    fun activate(binding: OrganisationRegulatoryBinding, effectiveFrom: LocalDate,
        approvedBy: UUID, at: Instant): Boolean
    /** ACTIVE -> ENDED with [effectiveTo]; false when the row moved. */
    fun end(binding: OrganisationRegulatoryBinding, effectiveTo: LocalDate, actorId: UUID,
        at: Instant): Boolean
    /** PENDING_APPROVAL -> REJECTED by [rejectedBy] with [reason]; false when the row moved. */
    fun reject(binding: OrganisationRegulatoryBinding, rejectedBy: UUID, reason: String,
        at: Instant): Boolean
    /** PENDING_APPROVAL -> WITHDRAWN (no checker); false when the row moved. */
    fun withdraw(binding: OrganisationRegulatoryBinding, actorId: UUID, at: Instant): Boolean
    /** Re-reads one binding, unlocked. */
    fun findById(organisationId: UUID, id: UUID): OrganisationRegulatoryBinding?
}
```

  Every update is `WHERE id = ? AND organisation_id = ? AND status = <from> AND row_version = ?`,
  sets `updated_at`, `updated_by`, `row_version = row_version + 1`. The adapter is a `@Component`
  using the jOOQ DSL over the generated `ORGANISATION_REGULATORY_BINDING` table, asserts an active
  transaction on locking reads (copy `TransactionAssertions.kt`), and translates a
  `DataIntegrityViolationException` whose message names `uq_organisation_regulatory_binding_pending`
  to `pendingExists` and `ex_organisation_regulatory_binding_in_force` to `datesOverlap`; anything
  else is rethrown (#509 decision K's pattern, `PackVersionConstraintViolation.kt`).

- [ ] **Step 4: Store tests** (market `XO`, year 2053; each case in a transaction): insert and read
  back; second pending refused `regulatory.binding_pending_exists`; `activate` then `end` then a
  second `activate` contiguous; an overlapping `activate` refused
  `regulatory.binding_dates_overlap`;
  conditional updates return `false` on a stale `row_version` or wrong status; `lockOpenActive`
  ignores `ENDED`; another organisation's id is not found by `lockById`.
- [ ] **Step 5: Run** the store tests. Expected: PASS.

## Task 4: The real binding lookup; delete the placeholder

**Files:** create `JooqTenantPackBindingLookup.kt`; modify `TenantPackBindingLookup.kt` (delete
`UnboundTenantPackBindingLookup`), `JooqRegulatoryPackVersionInForceIntegrationTests`,
`RegulatoryPolicyServiceIntegrationTests`; create `JooqTenantPackBindingLookupIntegrationTests`.

- [ ] **Step 1:** `JooqTenantPackBindingLookup : TenantPackBindingLookup` (`@Component`):
  `SELECT pack_id FROM organisation_regulatory_binding WHERE organisation_id = ? AND status IN
  ('ACTIVE','ENDED') AND effective_from <= ? AND (effective_to IS NULL OR effective_to >= ?)` via
  the DSL, `fetchOne` (the exclusion constraint makes it at most one). Unlocked; joins the caller's
  transaction or autocommits, as #510 decision E says. KDoc: both ends inclusive (ERD M9).
- [ ] **Step 2:** Delete `UnboundTenantPackBindingLookup` and fix its KDoc mentions (the
  interface's KDoc: "#512 implements this port over `organisation_regulatory_binding`" becomes
  "implemented by `JooqTenantPackBindingLookup`").
- [ ] **Step 3: Rewrite the two "until #512" tests.**
  - `JooqRegulatoryPackVersionInForceIntegrationTests`: delete `the context's binding lookup
    reports no binding` and its now-unused imports and `bindings` constructor parameter (the
    lookup's tests move to Step 4).
  - `RegulatoryPolicyServiceIntegrationTests`: rename `the context's policy refuses every tenant
    until #512 binds them` to `the context's policy refuses a tenant with no binding` (body
    unchanged), and add `the context's policy resolves a bound tenant through the binding table`:
    create an `XR` organisation and pack with an approved version (existing `support` helpers),
    insert an `ACTIVE` binding from 2056-01-01 as the owner in a rolled-back transaction, and assert
    `forTenant(org, 2056-01-01).packVersionId` equals the version.
- [ ] **Step 4:** `JooqTenantPackBindingLookupIntegrationTests` (market `XR`, year 2056): the
  bean in the context is `JooqTenantPackBindingLookup`; no binding gives null; `PENDING_APPROVAL`,
  `REJECTED` and `WITHDRAWN` give null; an `ENDED` 2056-01-01..2056-03-31 binding answers on both
  ends and null on 2056-04-01; its `ACTIVE` successor from 2056-04-01 answers there; a future
  `ACTIVE` binding gives null before its start.
- [ ] **Step 5: Run** `./gradlew test --tests '*regulatory*'`. Expected: PASS.

## Task 5: Deployment markets and tenant facts

**Files:** create `regulatory/config/DeploymentMarketsProperties.kt`,
`adapter/outbound/persistence/JooqBindingTenantFacts.kt`; add ports to `RegulatoryBindingPorts.kt`;
modify `application.yaml`, `application-production.yaml`, `src/test/resources/application.yaml`;
tests `DeploymentMarketsPropertiesTests` (unit) and `JooqBindingTenantFactsIntegrationTests`.

- [ ] **Step 1: Ports.**

```kotlin
/** The markets this deployment serves (ADR 0060 D8). */
fun interface DeploymentMarkets {
    /** Whether [marketCode] is one of `finaxis.deployment.markets`. */
    fun serves(marketCode: String): Boolean
}

/** What the binding rules read about a tenant. */
data class BindingTenant(val organisationId: UUID, val countryCode: String, val status: String)

/** The tenant reads of the binding rules, from `organisation` and `business_date`. */
interface BindingTenantFacts {
    /** The organisation row FOR SHARE, or null when it does not exist. */
    fun lockShared(organisationId: UUID): BindingTenant?
    /** The tenant's current business date FOR SHARE, or null when it has none. */
    fun lockBusinessDate(organisationId: UUID): LocalDate?
}
```

  `status` stays a `String` (the organisation lifecycle enum is lifecycle's; regulatory does not
  depend on lifecycle). Compare against the literal statuses in a private `object` of the services.

- [ ] **Step 2: Properties.**

```kotlin
/**
 * `finaxis.deployment.markets` (ADR 0060 D8): the ISO 3166-1 alpha-2 countries this deployment
 * serves. A tenant draft outside them is refused; #514 adds the start-up check. Not empty, each
 * entry two upper-case letters; validated when bound, so a wrong value stops the start.
 */
@ConfigurationProperties(prefix = "finaxis.deployment")
data class DeploymentMarketsProperties(val markets: List<String>) : DeploymentMarkets {
    init {
        require(markets.isNotEmpty()) { "finaxis.deployment.markets must name a market" }
        require(markets.all { MARKET.matches(it) }) {
            "finaxis.deployment.markets entries must be two upper-case letters"
        }
    }
    override fun serves(marketCode: String): Boolean = marketCode in markets
    private companion object { val MARKET = Regex("^[A-Z]{2}$") }
}
```

  `application.yaml` under `finaxis:` add `deployment: markets:
  ${FINAXIS_DEPLOYMENT_MARKETS:KE,TZ}` with a comment (D8; the production profile has no
  default). `application-production.yaml`: `deployment: markets: ${FINAXIS_DEPLOYMENT_MARKETS}`
  with the comment "No default: a production deployment must declare its markets (ADR 0060 D8)".
  Test profile document: `KE,TZ,XO,XP,XQ,XR,XS,XT`.
- [ ] **Step 3: Adapter** `JooqBindingTenantFacts` (`@Component`): `SELECT id, country_code, status
  FROM organisation WHERE id = ? FOR SHARE`; `SELECT current_business_date FROM business_date WHERE
  organisation_id = ? FOR SHARE`. Transaction asserted.
- [ ] **Step 4: Tests.** Unit: an empty list, `"ke"`, `"KEN"` refuse; `KE,TZ` serves `KE` not
  `UG`. Integration: facts read an `XO` organisation's country and status and its business date;
  an unknown id gives null. A context test that the bound bean serves `XO` and not `XW`.
- [ ] **Step 5: Run** these tests. Expected: PASS.

## Task 6: Narrow `MarketBusinessDates` to bound tenants

**Files:** modify `MarketBusinessDates.kt`, `JooqMarketBusinessDates.kt`, `PackVersionControls.kt`
and its callers in `PackVersionProposalService`/`PackVersionDecisionService`,
`JooqMarketBusinessDatesIntegrationTests`, `PackVersionTestSupport.withBusinessDate`.

- [ ] **Step 1:** Rename the method to `greatestBusinessDateOfBound(packId: UUID): LocalDate?` with
  KDoc citing Q2 and decision P. Query:

```kotlin
dsl.select(DSL.max(BUSINESS_DATE.CURRENT_BUSINESS_DATE))
    .from(BUSINESS_DATE)
    .where(BUSINESS_DATE.ORGANISATION_ID.`in`(
        DSL.select(ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID)
            .from(ORGANISATION_REGULATORY_BINDING)
            .where(ORGANISATION_REGULATORY_BINDING.PACK_ID.eq(packId))
            .and(ORGANISATION_REGULATORY_BINDING.STATUS.`in`("ACTIVE", "ENDED"))))
    .fetchSingle().value1()
```

- [ ] **Step 2:** `PackVersionControls.currentDate(packId)` and `requireFuture(effectiveFrom,
  packId)`; update every caller to pass the pack id it already holds (the compiler lists them).
  Update `ERD`-cited KDoc ("the market's tenants" -> "the tenants bound to the pack").
- [ ] **Step 3: Tests.** `JooqMarketBusinessDatesIntegrationTests` (rename the class to match if
  you rename the port; keep the file otherwise): pack with no bound tenant gives null; a tenant of
  the market with no binding does not count; an `ACTIVE` and an `ENDED` binding count; a
  `PENDING_APPROVAL` one does not; another pack's tenant does not. Use market `XS`, years 2057.
  `PackVersionTestSupport.withBusinessDate(tenants, dsl, packId, date)`: after creating the tenant
  (its fixture approval binds it to `KE-SASRA-NWDT`, Task 9), as the owner `UPDATE
  organisation_regulatory_binding SET pack_id = <packId>` for its `ACTIVE` row and set its country
  to the pack's market; restore pack, country and business date in `finally`. Update the four
  callers (`PackVersion*IntegrationTests`) to pass the pack id.
  **Ordering note:** this task's `withBusinessDate` change needs Task 9's fixture binding; run
  Task 6 after Task 9, or bind the tenant here directly with an owner `INSERT` of an `ACTIVE` row
  if the fixture has none yet (check with a `SELECT` first).
- [ ] **Step 4: Run** `./gradlew test --tests '*PackVersion*' --tests '*MarketBusinessDates*'`.
  Expected: PASS.

## Task 7: Audit and change-row writers

**Files:** create `application/bindings/RegulatoryBindingAudit.kt`,
`application/bindings/RegulatoryBindingChangeRows.kt`; unit tests for both.

- [ ] **Step 1: `RegulatoryBindingAudit`** (copy `AuthorityLimitAudit`'s shape: one typed method
  per act, no open metadata map): `requested(actor, binding, packCode, origin)`,
  `withdrawn(actor, binding, packCode)`, `approved(actor, binding, packCode, origin,
  predecessorId)`, `rejected(actor, binding, packCode, origin, reasonLength)`, and
  `refused(act, actor, organisationId, code, bindingId?)` written through
  `AuditService.recordIndependently` with outcome `DENIED`. Severity `HIGH`; `organisation_id` the
  tenant; `entity_type` `RegulatoryBindingAuditActions.ENTITY_TYPE`; entity id the binding id.
  `BindingOrigin` enum: `TENANT_DRAFT`, `CHANGE_REQUEST`. Each action is a
  `RegulatoryBindingAuditActions` constant at the call site.
- [ ] **Step 2: `RegulatoryBindingChangeRows`** (copy `PackVersionChangeRows`): `added(actor,
  binding)` writes `ADD pack_id`, `ADD status`; `transitioned(actor, before, after, approvedBy)`
  writes `MODIFY status` and, when they differ, `effective_from` (`ADD` when it was null) and
  `effective_to`; organisation the tenant, module `regulatory`, entity type
  `ORGANISATION_REGULATORY_BINDING`, table `organisation_regulatory_binding`. No reason.
- [ ] **Step 3: Unit tests** with a capturing `AuditService`/`ConfigurationChangeRecorder` mock:
  metadata keys are a subset of `{bindingId, packId, packCode, origin, effectiveFrom,
  predecessorBindingId, reasonLength}`; no value equals the reason text; the refusal goes through
  `recordIndependently`; change rows carry no `decision_reason` column and `approvedBy` on
  approve/reject.
- [ ] **Step 4: Run** these tests. Expected: PASS.

## Task 8: The lifecycle-facing port and the draft binding service

**Files:** create `regulatory/TenantRegulatoryBindings.kt`, `application/bindings/
RegulatoryBindingRules.kt`, `application/bindings/TenantDraftBindingService.kt`; test
`bindings/TenantDraftBindingServiceIntegrationTests.kt` (market `XP`, year 2054).

- [ ] **Step 1: The port** (base package; KDoc: called by lifecycle only, inside the tenant
  transaction, after lifecycle's own permission and state checks; the binding inherits the tenant
  checker, W2):

```kotlin
interface TenantRegulatoryBindings {
    /** Refuses `regulatory.market_not_deployed` when [countryCode] is not a deployed market. */
    fun requireDeployedMarket(countryCode: String)

    /**
     * The draft's pack, at create or amend. [packCode] null keeps the pending binding (if any)
     * and re-checks it against [countryCode]. A new code inserts a pending binding requested by
     * [actorId], or replaces the pending one when [actorId] requested it (ADR 0060 open item A).
     */
    fun proposeForDraft(organisationId: UUID, countryCode: String, packCode: String?,
        actorId: UUID)

    /** Refuses `regulatory.binding_required` unless a valid pending binding exists. */
    fun requireForSubmission(organisationId: UUID, countryCode: String)

    /** Activates the pending binding from [openingBusinessDate], approved by [approverId]. */
    fun activateForApproval(organisationId: UUID, countryCode: String,
        openingBusinessDate: LocalDate, approverId: UUID)

    /** Rejects the pending binding with the tenant; a draft with none is left alone. */
    fun rejectWithDraft(organisationId: UUID, rejecterId: UUID, reason: String)

    /** The code of the pending binding's pack, else the pack in force on [date], else null. */
    fun packCodeOf(organisationId: UUID, date: LocalDate?): String?
}
```

  `packCodeOf` exists for the tenant detail (Task 10); it is a read and needs no permission of its
  own because the only caller is the gated tenant read.

- [ ] **Step 2: `RegulatoryBindingRules`** (`@Component`): `requirePackFor(countryCode, packCode):
  RegulatoryPack` (deployed market, pack found, `ACTIVE`, market equals country; looks the pack up
  through `RegulatoryPackStore.findByCode` then takes it `FOR SHARE` through the existing pack lock
  method, or adds `lockShared(id)` to the store if none exists); `requireDeployed(countryCode)`.
- [ ] **Step 3: `TenantDraftBindingService : TenantRegulatoryBindings`** (`@Service`, every method
  `@Transactional(propagation = MANDATORY)`, `Clock` injected). Behaviour, in order:
  - `proposeForDraft`: `requireDeployed(country)`; `pending = store.lockPending(org)`; if
    `packCode == null`: when `pending != null`, re-check its pack against the country
    (`requirePackFor(country, codeOf(pending.packId))`), else nothing; return. Else `pack =
    requirePackFor(country, packCode)`; if `pending == null` -> `insertPending(org, pack.id, actor,
    null)`, audit `requested` (origin `TENANT_DRAFT`), change rows `added`; if `pending.packId ==
    pack.id` -> nothing; else if `pending.requestedBy != actorId` -> audit `refused` (code
    `binding_pack_change_not_requester`) and throw; else `withdraw(pending)` (audit `withdrawn`,
    change rows), then insert the new pending one (audit, change rows).
  - `requireForSubmission`: `pending = lockPending(org) ?: throw bindingRequired`;
    `requirePackFor(country, codeOf(pending.packId))`.
  - `activateForApproval`: `pending = lockPending(org) ?: throw bindingRequired`;
    `requirePackFor(country, codeOf(pending.packId))`; `approverId != pending.requestedBy` else
    audit `refused` and throw `checkerIsRequester` (backstop; #221's rule refuses first);
    `store.activate(pending, openingBusinessDate, approverId, now)` else `stale`; audit `approved`
    (origin `TENANT_DRAFT`, predecessor null); change rows.
  - `rejectWithDraft`: `pending = lockPending(org) ?: return`; `store.reject(...)` else `stale`;
    audit `rejected` with `reasonLength` (code points); change rows.
  - `packCodeOf`: pending pack code if a pending row exists, else the lookup's pack on `date`
    (when not null), mapped to its code, else null. Unlocked reads.
- [ ] **Step 4: Tests** (call the service inside `TransactionTemplate`, owner-created `XP`
  organisations in `DRAFT`): create with pack inserts one pending row, one audit row, two change
  rows; a pack of another market -> 422 `binding_market_mismatch`; country `XW` -> 422
  `market_not_deployed` even with no pack; unknown code -> 422 `binding_pack_not_found`; retired
  pack -> 422 `binding_pack_retired`; amend by requester to another `XP` pack -> old `WITHDRAWN`
  (no `approved_by`, `decided_at` set), new pending; amend by someone else -> 403 and one `DENIED`
  audit row that survives the rollback; amend with null code and a changed country -> 422
  mismatch; submission without pending -> 409 `binding_required`; activation sets `ACTIVE`,
  `effective_from` = the given date, `approved_by`; activation by the requester -> 403; reject
  writes `REJECTED` with the reason on the row and only `reasonLength` in the audit row.
- [ ] **Step 5: Run** these tests. Expected: PASS.

## Task 9: Wire the tenant lifecycle

**Files:** modify `lifecycle/package-info.java`, `OrganisationBranchProvisioningCommands.kt`,
`OrganisationBranchProvisioningPorts.kt`, `JooqOrganisationBranchProvisioningStore.kt` (and any
test fake of `OrganisationBootstrapStore`), `OrganisationProvisioningService.kt`,
`RegulatoryPolicyBoundaryRuleTests.kt` (text only), every `CreateOrganisationDraftCommand(` call
site in tests, `TenantAdminOrganisationFixture.kt`; create `TestRegulatoryPacks.kt`,
`lifecycle/TenantApprovalBindingIntegrationTests.kt`.

- [ ] **Step 1:** Add `"regulatory"` to lifecycle's `allowedDependencies` (alphabetical among
  modules). Update `RegulatoryPolicyBoundaryRuleTests`' KDoc and `because(...)` text: the base
  package holds the permission port **and the binding port** (the rule's logic is unchanged).
- [ ] **Step 2: Commands.** `CreateOrganisationDraftCommand.packCode: String?` and
  `AmendOrganisationDraftCommand.packCode: String?`, **no default** (so the compiler finds every
  call site; production passes the request's value, tests pass `TestRegulatoryPacks.KENYA` or
  `null` deliberately).
- [ ] **Step 3: `ensureBusinessDate` returns the date it leaves stored** (`LocalDate`): the existing
  row's date when kept, the given date when written. Update the jOOQ store and every fake.
- [ ] **Step 4: Service.** Inject `TenantRegulatoryBindings` (the suppression already covers the
  parameter list). Calls, each after the method's existing checks and inside its transaction:
  - `createDraft`: after `validateCreate(...)`: `bindings.requireDeployedMarket(countryCode)`;
    after the draft row exists: `bindings.proposeForDraft(organisationId, countryCode, packCode,
    requestedBy)` when `packCode != null`.
  - `amendDraft`: after `validateAmend` and the lock: `bindings.requireDeployedMarket(country)`;
    after `lifecycleStore.amendDraft`: `bindings.proposeForDraft(org, country, packCode, actorId)`
    (always: a null code re-checks a pending binding against a changed country).
  - `submitForApproval`: after the metadata check: `bindings.requireForSubmission(org,
    country)`; read the country through the existing store (add `countryCode(organisationId)` to
    `OrganisationBootstrapStore` beside `timezone` if no reader exists).
  - `approveProvisioning`: `val opening = bootstrapStore.ensureBusinessDate(...)`; after
    `tenantDataKeys.createInitialKey(...)`: `bindings.activateForApproval(org, country, opening,
    command.actorId)`. KDoc: "no tenant is approved without a binding (ADR 0060 W2)".
  - `rejectProvisioning`: after the `REJECT` transition: `bindings.rejectWithDraft(org,
    command.actorId, command.reason.value)`.
  - `returnForChanges`: no binding call (W2: the pending binding stays).
  The `PLATFORM` organisation never reaches these calls (`requireNotPlatformOrganisation` runs
  first; `createDraft` cannot create it).
- [ ] **Step 5: Test sweep.** Create `TestRegulatoryPacks` (`const val KENYA = "KE-SASRA-NWDT"`,
  KDoc: the seeded pack every `KE` test tenant binds to; Assumption 7). Add `packCode =
  TestRegulatoryPacks.KENYA` to every `CreateOrganisationDraftCommand(` in tests and to
  `TenantAdminOrganisationFixture`; `packCode = null` to every `AmendOrganisationDraftCommand(`
  unless the test is about the pack. Unit tests constructing `OrganisationProvisioningService` get
  a `mock<TenantRegulatoryBindings>()` (or a no-op fake) and their `ensureBusinessDate` stubs
  return a date. Tests that post `/api/v1/platform/tenants` JSON for a draft they later approve
  add `"regulatory_pack_code": "KE-SASRA-NWDT"` (after Task 10 adds the field; until then, those
  API tests are expected red: do Task 10's DTO step before running the API suites).
- [ ] **Step 6: `TenantApprovalBindingIntegrationTests`** (service level, `KE` tenants bound to the
  seeded pack, plus `XT` tenants for the market cases): an approved tenant has exactly one `ACTIVE`
  binding from its opening business date and `RegulatoryPolicy.forTenant(org, opening)` resolves
  `KE-SASRA-NWDT`'s version (`packVersionId` equals the seeded version's id); a draft named with
  `business_date` 18-07-2055 binds from that date; a pending tenant with no binding (insert the
  pending tenant via the service with `packCode = null`, then submit is refused 409
  `binding_required`; for the pre-#512 case, set the organisation to `PENDING_APPROVAL` as the owner
  without a binding) is refused at approval with 409 `regulatory.binding_required` and nothing is
  written (no key, no business date change, still `PENDING_APPROVAL`); return then amend with a
  pack then resubmit then approve succeeds; a rejected tenant's binding is `REJECTED`; a returned
  tenant's binding stays `PENDING_APPROVAL`; the approval rolled back by a later failure (e.g. the
  data-key test's KEK-less setup, if reusable) leaves the binding `PENDING_APPROVAL`; the
  `PLATFORM` organisation's approval is still refused by lifecycle before any binding code runs.
- [ ] **Step 7: Run** `./gradlew test --tests '*lifecycle*' --tests '*Tenant*'
  --tests '*regulatory*'`, then the full `./gradlew test`. Expected: PASS (after Task 10's DTO step
  for the API suites).

## Task 10: The tenant API field, detail echo and smoke script

**Files:** modify `TenantApiDtos.kt`, `PlatformTenantController.kt`, `FoundationReadModels.kt`,
`JooqFoundationQueryStore.kt` (or the query service that builds `TenantDetail`),
`scripts/local-smoke.sh`; create `TenantDraftPackApiIntegrationTests.kt`.

- [ ] **Step 1: Requests.** `CreateTenantDraftRequest.regulatoryPackCode: String? = null` and
  the same on `AmendTenantDraftRequest`, `@field:Size(min = 1, max = 64)`,
  `@field:Pattern(regexp = "^[A-Z]{2}-[A-Z][A-Z0-9]{1,15}-[A-Z][A-Z0-9]{1,15}$")` (the
  `chk_regulatory_pack_code` shape; a wrong shape is a 400 `validation_failed`, an unknown valid
  shape a 422), `@field:Schema(example = "KE-SASRA-NWDT", description = "The regulatory pack the
  tenant binds to (ADR 0060 W2). Optional on create and amend, required before submission. Its
  market must equal country_code and be one of this deployment's markets. On amend, absent or
  null leaves it unchanged; only the person who named it may change it.")`. Map to the command.
- [ ] **Step 2: Detail.** `TenantDetail.regulatoryPackCode: String?` and
  `TenantDetailResponse.regulatoryPackCode` (`@JsonInclude(ALWAYS)`, nullable, required in the
  schema, description "The pending pack of a draft, else the pack bound on the tenant's business
  date, else null"). Fill it in the gated detail read by calling
  `TenantRegulatoryBindings.packCodeOf(id, currentBusinessDate)` after the existing permission
  check (do not add a store join across modules).
- [ ] **Step 3: Tests** `TenantDraftPackApiIntegrationTests` (MockMvc, platform caller as the
  existing tenant API tests do): create with `KE-SASRA-NWDT` -> 201 and the detail shows it; create
  with `TZ-TCDC-TIER3A` and `country_code` `KE` -> 422 `regulatory.binding_market_mismatch`; create
  with `country_code` `XW` -> 422 `regulatory.market_not_deployed`; unknown valid-shape code -> 422
  `regulatory.binding_pack_not_found`; bad shape -> 400; submit without a pack -> 409
  `regulatory.binding_required`; amend by another platform person to another pack -> 403
  `regulatory.binding_pack_change_not_requester`. Update `OpenApiWireNamingContractTests` if it
  enumerates the tenant schemas' properties (`regulatory_pack_code`).
- [ ] **Step 4: Smoke.** `scripts/local-smoke.sh`: add `"regulatory_pack_code": "KE-SASRA-NWDT"`
  to the tenant draft payload(s) next to `"country_code": "KE"`.
- [ ] **Step 5: Run** `./gradlew test --tests '*Tenant*Api*' --tests '*PlatformTenant*'
  --tests '*OpenApi*'`. Expected: PASS.

## Task 11: The pack-change service (request, approve, reject)

**Files:** create `application/bindings/TenantBindingChangeService.kt`; test
`bindings/TenantBindingChangeServiceIntegrationTests.kt` (market `XQ`, years 2055; tenants created
as the owner in `ACTIVE` with a `business_date` row and bound by an owner `INSERT` where a case
needs a predecessor; restore nothing shared).

- [ ] **Step 1: Commands.** `RequestBindingChangeCommand(actorId, organisationId, packCode,
  effectiveFrom: LocalDate?)`, `BindingDecisionCommand(actorId, organisationId, bindingId, reason:
  String? = null)`.
- [ ] **Step 2: `request`** (`@Transactional`), in this order: guard
  `regulatory_binding.request` (`RegulatoryPermissionGuard.requirePlatformPermission`); system actor
  -> refused (audited) 403; `PLATFORM` organisation -> 409; `facts.lockShared(org)` -> 404 when
  null, 409 `tenant_not_operating` unless `ACTIVE`/`SUSPENDED`; `pack = rules.requirePackFor(
  country, packCode)`; `open = store.lockOpenActive(org)`; if `open != null`: date required, `pack
  != open.packId` else `pack_unchanged`, `date > facts.lockBusinessDate(org)` else `not_future`,
  `date > open.effectiveFrom` else `starts_before_predecessor`; if `open == null`: date must be
  null (`effective_from_not_allowed`); `insertPending(org, pack, actor, date)`; audit `requested`
  (origin `CHANGE_REQUEST`); change rows `added`.
- [ ] **Step 3: `approve`**: guard `regulatory_binding.approve`; system actor 403; `PLATFORM` 409;
  `lockShared(org)` (404/409 as above); `pending = store.lockById(org, id)` -> 404;
  `PENDING_APPROVAL` else 409 `transition_not_allowed`; `actor != requestedBy` else audited 403;
  `rules.requirePackFor(country, codeOf(pending.packId))`; `today =
  facts.lockBusinessDate(org)`; `open = store.lockOpenActive(org)`; if `open != null`:
  `pending.effectiveFrom > today` else `not_future`, `> open.effectiveFrom` else
  `starts_before_predecessor`; `store.end(open, pending.effectiveFrom - 1 day)` **first**, then
  `store.activate(pending, pending.effectiveFrom, actor)`; if `open == null`:
  `store.activate(pending, today, actor)` (decision F). Audit `approved` with
  `predecessorBindingId`; change rows for both rows (`approvedBy = actor`).
- [ ] **Step 4: `reject`**: guard `regulatory_binding.approve`; system actor; `PLATFORM`;
  `lockShared` (the tenant must be `ACTIVE`/`SUSPENDED`: a draft binding is rejected only with its
  tenant); `lockById`; pending; not the requester (audited 403); reason 1-500 code points with a
  non-space (`binding_reason_invalid`); `store.reject`; audit `rejected` with `reasonLength`;
  change rows.
- [ ] **Step 5: Tests** (`TestPlatformActors` or the fixture's platform operators with
  `regulatory_binding.*` granted through `grantPlatformPermissionsWithViews`):
  1. initial binding of an unbound `ACTIVE` tenant: request with no date, approve by a second
     person: `ACTIVE` from the business date; a dated initial request -> 422;
  2. change: tenant bound since 2055-01-01, business date 2055-03-10; request from 2055-04-01,
     approve: old `ENDED` to 2055-03-31, new `ACTIVE` from 2055-04-01;
     `TenantPackBindingLookup.boundPackId` answers the old pack on 03-31 and the new on 04-01, and
     every date from 2055-01-01 to 2055-12-31 has exactly one binding in force (loop over the
     lookup) - the acceptance criterion "also across a change";
  3. request dated on the business date, or before it -> 422 `not_future`; dated at the open
     binding's start -> 422 `starts_before_predecessor`; same pack -> 422 `pack_unchanged`;
  4. approval after the business date advanced past the request's date -> 422 `not_future`, nothing
     written; the request can then be rejected;
  5. requester approves -> 403 and one `DENIED` audit row committed despite the rollback; requester
     rejects -> 403;
  6. system actor (`SystemActor.ID` with permissions bypassed by the guard) -> 403
     `binding_system_actor`;
  7. second request while one is pending -> 409 `pending_exists`;
  8. `PLATFORM` organisation -> 409; `DRAFT` tenant -> 409 `tenant_not_operating`;
  9. caller without `regulatory_binding.request` -> 403 naming the code; without
     `regulatory_pack.view` -> 403 naming it (ADR 0030);
  10. reject: `REJECTED`, reason on the row, `reasonLength` only in the audit; blank reason -> 422;
  11. decision O: `RegulatoryPolicy.forTenant` on the day before and the day of the change returns
      the two packs' version ids with no cache eviction (both packs need an approved version in
      force; create them with the #509/#510 test support for market `XQ`);
  12. change rows: one per act per row moved, `approved_by` on approve and reject, no reason.
- [ ] **Step 6: Run** `./gradlew test --tests '*TenantBindingChange*'`. Expected: PASS.

## Task 12: Documentation, then the gate

**Files:** as listed under "Docs" in the File Map.

- [ ] **Step 1: `CLAUDE.md`.** Implementation status ("Partly built"): #512 built `V65`, the
  binding, the draft field and the change services (no routes, #513), and
  `finaxis.deployment.markets`; replace the sentence "The binding port's only implementation
  reports no binding until #512 deletes it ..." with the built state; "the base package holds the
  permission port and the binding port". Migration list: a
  `V65__organisation_regulatory_binding.sql` entry in the house style (table, exclusion
  constraint, grants, the three permissions and their grants, catalogue 113 codes / 112
  `ACTIVE`, E0 block `…001`-`…016` full, binds no tenant (Q6),
  **a test fixture that approves a tenant names a pack (`TestRegulatoryPacks.KENYA`)**, and the
  `V64` test note), and the one-line summary "`V65` is the tenant regulatory binding".
- [ ] **Step 2: ADR 0060.** Status paragraph: add "#512 built `V65` ..." (one sentence like the
  others); under "Open items for the owner" add to A and B "**Built (#512) with option a, pending
  the owner's confirmation**"; add a dated note under Q13 that #512 built no start-up check and
  the recommendation in this plan's "Q13" section is for #514 (no decision changed). Do not
  amend any decision.
- [ ] **Step 3: ERD.** Update the "Migration numbers" row (`V65`, built); add "As built (#512)"
  after "As built (#511)" with decisions A-P above (one bullet each, short), the error table, the
  lock order, the test reservations (`XO`-`XT`, `XW`; 2053-2058), and the owner questions; mark
  M9's checklist items done; update "Cross-links" (#512 built).
- [ ] **Step 4: API and operations docs.** `docs/api/foundation-api.md`: the
  `regulatory_pack_code` field on create, amend and detail, the new error codes on those routes,
  and examples (the three `"country_code": "KE"` examples gain the pack).
  `docs/operations/tenant-provisioning.md`: a section "Regulatory pack" (naming the pack, who may
  change it, submit and approval refusals, what to do with a pre-#512 pending tenant (H), and
  existing active tenants are bound by an operator through #513's route, Q6).
  `docs/operations/regulatory-content-check.md`: rewrite "Binding refusals, after #512 only".
  `docs/architecture/audit-logging.md`: a "Regulatory bindings (#512)" subsection (actions,
  metadata keys, `DENIED` rows). `docs/security/authorization-model.md`: the three codes.
  `docs/operations/coolify-deployment.md`: `FINAXIS_DEPLOYMENT_MARKETS` is required in production.
- [ ] **Step 5: Gate.** `docker ps` answers (start `dockerd` if not), then
  `./gradlew qualityGate --rerun-tasks --no-build-cache --warning-mode all`. Expected: BUILD
  SUCCESSFUL, no warning. Squash to one commit
  `feat(regulatory): tenant regulatory binding and deployment-market guard (#512)`.

---

## Review Focus (for the reviewer of each task and the final review)

1. **Acceptance criteria.** (a) No approval without a binding: `approveProvisioning` refuses
   inside its transaction and leaves nothing written; `PLATFORM` is refused before the port. (b)
   Exactly one in force on any date, across a change: the exclusion constraint plus the
   predecessor-first `end`; Task 11 case 2's day-by-day loop. (c) Named codes for a mismatched or
   undeployed market, at draft and again at submit/approval.
2. **Lock order** organisation -> bindings -> pack -> business date on every path; no binding
   lock before the organisation lock; locking reads assert a transaction.
3. **Separation of duties.** Change approval and rejection refuse the requester and a system actor,
   each with a committed `DENIED` row; the draft binding's `approved_by` is the tenant approver;
   only the requester changes a draft's pack.
4. **No free text in `audit_event`**; reasons only on the binding row; change rows without
   reasons.
5. **Module boundaries.** Lifecycle reaches only `regulatory`'s base package; no country or pack
   literal outside `regulatory` (`MarketCodeLiteralRule`); no `@GatedRead` added; `Modulith verify`
   passes with the new `lifecycle -> regulatory` edge (no cycle: `regulatory` depends on neither
   `lifecycle` nor `iam`).
6. **Migration.** Grants asserted in-file and equal to `NarrowedTablePrivileges`; permission
   metadata and `V23` grants; `LATEST_VERSION = "65"`; `V64` tests rewritten rather than deleted.
7. **Test hygiene.** Committed rows only in `XO`-`XT`/2053-2058 or bound to `KE-SASRA-NWDT`; the
   rolled-back `DELETE` in the `V64` tests; `withBusinessDate` restores pack, country and date.
8. **What is not built** (#513 routes, #514 start-up check, bootstrap binding) is said in the PR
   body, not silently skipped.

## Risks

- **Test churn.** About 20 service-level and 10 API test files create or approve tenants; the
  no-default `packCode` makes the compiler list them. API suites that post drafts break until Task
  10's DTO exists: sequence Task 9 Step 5 with Task 10 Step 1.
- **Shared-database bindings to a seeded pack** (`KE-SASRA-NWDT`). Safe today (no test proposes a
  seeded pack's version); a future test that does must use its own pack.
- **`V64`'s tests** depend on deleting binding rows inside a rolled-back owner transaction; a
  concurrent test in the same fork committing a binding cannot interleave (one transaction), but
  the `DELETE` waits on any row lock held by another fork's open transaction (bounded by the test
  timeouts).
- **Production upgrade needs `FINAXIS_DEPLOYMENT_MARKETS`** or the instance does not start (O4).
  The PR body and `coolify-deployment.md` carry the operator step.
- **Existing `PENDING_APPROVAL` tenants** cannot be approved until returned and amended (H). Low
  volume expected; documented in the runbook.
- **Narrowing Q2** lowers "today" for a pack with no bound tenant to the UTC date, so a version
  proposal for such a pack may now start earlier than before #512; correct by Q2, but it changes
  #509 behaviour that tests pinned (rewritten in Task 6).
- **`ensureBusinessDate`'s signature change** ripples into fakes; compile errors guide it.

## Owner Questions (options and recommendation; for the PR body)

- **O1. Bind the bootstrap tenant in `V65`?** The issue's scope says yes; ADR 0060 Q6 (accepted
  later) says no migration binds an existing tenant, naming `FINAXIS-LOCAL`. (A) Follow Q6, bind
  nothing (**recommended, built**). (B) Amend Q6 first, then `V65` inserts one `ACTIVE` binding for
  organisation `22222222-2222-2222-2222-222222222222` (`KE`) to `KE-SASRA-NWDT` (it has ten seeded
  values against `KE-SASRA-DT`'s four) from that tenant's `business_date.current_business_date`,
  `requested_by` and `approved_by` two new `MIGRATION` sentinels
  (`00000000-0000-0000-0512-000000000001`/`…002`), plus its `ADD` change rows under the tenant.
  B guesses a licence class for a tenant that exists in production databases too, which is what
  Q6 refused; it would help #514 only if #514 keeps Q13's `FAIL` for the binding half (see O7).
- **O2. `regulatory_policy.view` or `regulatory_profile.view`?** ERD (and #513's plan) say
  `regulatory_policy.view`; the issue says `regulatory_profile.view`. **Recommended: the ERD's**
  (built). Renaming after merge costs a migration, so decide before merge.
- **O3. Pack code on the draft: optional until submit (recommended, built), or required on
  create?** Required on create would break existing draft clients and the smoke script for no
  extra guarantee, since approval refuses without one.
- **O4. `finaxis.deployment.markets` in production: no default (fail fast at start,
  recommended, built), or an empty default that starts and refuses every draft?** Fail-fast is the
  KEK/ledger-secret precedent and is fixed by setting an environment variable, not by the
  application.
- **O5. ADR 0060 open item A.** (a) Only the draft binding's requester changes the pack
  (**recommended, built**); (b) any amender withdraws it and becomes the requester.
- **O6. ADR 0060 open item B.** (a) Pack-change requests are rejected only, `WITHDRAWN` is for
  tenant-draft bindings (**recommended, built**); (b) a requester may withdraw a change request.
- **O7. Q13 for #514.** Recommended: market half `FAIL` by default (as decided); binding half
  `WARN` by default until every existing tenant is bound, then raised to `FAIL` by a dated Q13
  amendment. Alternative: Q13 as written (`FAIL` for both), which stops every environment holding
  an unbound tenant, `FINAXIS-LOCAL` included, until #513's route is used on a running instance.
- **O8. Require an approved pack version in force on a binding's start?** Recommended: no (built):
  W3 refuses at use, and a pack's first version may be future-dated.
- **O9. Suspend, reactivate and deprovision ignore the binding.** Recommended: keep for E0 (a
  deprovisioned tenant's binding stays as evidence of what governed it); revisit with #514.
- **O10. Initial binding of an existing tenant starts on its business date at approval** (not at
  request). Recommended (built): it is the date "at which an operator binds" it (ERD), and the
  request may wait days.
