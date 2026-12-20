# E0.8 (#513): Regulatory REST And OpenAPI Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`)
> syntax for tracking.

**Goal:** Expose the regulatory packs to platform operators and each tenant's regulatory profile
to the tenant (ADR 0060 W1, W2, W7): platform reads of packs, versions and a version diff; the
seven pack-version acts #509 built as services (propose, amend, submit, withdraw, return, reject,
approve); the three binding acts #512 built as services (request, approve, reject) with a read of
a tenant's bindings; and `GET /api/v1/tenant/regulatory-profile` with the market, the pack, the
version in force, the effective parameters, `supported_languages` and `default_language`.

**Architecture:** **No migration** (the issue says 0; nothing below needs one). The `regulatory`
module gets its first inbound web adapter, `regulatory.adapter.inbound.web` (four controllers,
DTOs, mappers and a tiny ambient-caller reader), and its first `@GatedRead` query services,
`regulatory.application.query` (packs, bindings, profile), backed by two new read-only ports with
one jOOQ adapter. The existing mutation services are called as they are, with three small
changes: each injects `RegulatoryPermissionGuard` directly (so `ReadGateRules` counts it as a
governed service), each version command may name its pack (a version of another pack is a 404),
and the permission port gains a tenant-scope check for the profile. Every route runs in the
idempotency executor's `DEFAULT` transaction (READ COMMITTED): no regulatory
`IdempotencyTransactionBoundary` is registered, so `IdempotentMutationDeclarationCheck` has
nothing to enforce for this module and the #512 lock protocol keeps its READ COMMITTED
re-evaluation (ERD "Decisions of the #512 fix wave" (d)). Rate limiting reuses the existing
`platform-read`, `platform-command` and `tenant-read` path rules: no property changes.

**Tech Stack:** Kotlin, Spring Boot Web MVC (path-segment API versioning), springdoc, Jackson 3
(`tools.jackson`), jOOQ, PostgreSQL 18, Spring Modulith, ArchUnit, JUnit 5 + kotlin.test, MockMvc,
Testcontainers via `SharedTestContainers`.

**Spec (read all before Task 1; the plan argues from them):**
- Issue #513 (`gh api repos/kevogaba/finaxis-platform/issues/513 --jq .body`).
- `docs/adr/0060-regulatory-packs-and-market-policy.md`: W1, W2, W3, W7, D4, D8, Q2, Q5, Q6,
  "Assumptions", "Open items for the owner".
- `docs/database/regulatory-erd.md`: "As built (#509)", "As built (#510)" (decision Q: "#513 reads
  the snapshot through a `@GatedRead` service of its own"), "As built (#511)", "As built (#512)"
  ("Decisions of the #512 fix wave" (a)-(g)), "Permissions: the `42000000-…` block", "Open items"
  item 4 ("#513's request DTO repeats the cap").
- `CLAUDE.md`: "API governance", "Foundation REST contract", "Authorization" (the `@GatedRead`
  bullet, "A mutation implies its view", "Do not add the view to a mutation route's
  `@PreAuthorize`"), "Security, rate limiting, logging, audit".
- `docs/development/openapi-error-responses.md`, `docs/architecture/api-governance.md`,
  `docs/architecture/api-versioning.md`, `docs/architecture/rate-limiting.md`,
  `docs/api/foundation-api.md` ("Business Calendar (#507)" and "Authority Limits (#508)" are the
  newest section templates).
- Code templates: `lifecycle/adapter/inbound/web/PlatformMarketHolidayController.kt` (a platform
  controller with `@IdempotentMutation(scope = PLATFORM)` and gated reads),
  `lifecycle/application/calendar/MarketHolidayService.kt` (`@GatedRead` platform reads),
  `accounting/adapter/inbound/web/ExchangeRateController.kt` and `dto/ExchangeRateApiDtos.kt`
  (`List<@Valid T>` with a size cap, reason DTOs), `PlatformMarketHolidayApiIntegrationTests.kt`
  (MockMvc, `AppPrincipalAuthenticationToken`, `platformToken`), `ReadGateRules.kt`,
  `IdempotentMutationDeclarationCheck.kt`, `IdempotentMutation.kt`, `ApiPaths.kt`, `ApiPage.kt`,
  `PageRequestValidation.kt`, `ApplicationErrors.kt` (`WrongContext`).
- Regulatory code: `application/packs/*` (both services, `PackVersionTransitions.lockLegal`,
  `PackVersionControls`, `PackVersionLimits`, `RegulatoryPackPorts.kt`,
  `RegulatoryParameterPorts.kt`), `application/catalog/RegulatoryParameterDiff.kt`,
  `application/policy/*`, `application/bindings/*`, `RegulatoryPermissionGuard.kt`,
  `iam/adapter/outbound/authorization/RegulatoryPermissionGuardAdapter.kt`.

---

## Decisions (advisor, on the owner's behalf; each goes in the PR body)

The letters A-R are local to #513. Each open choice is also an owner question (O1-O14 below);
the option built is the recommended one.

- **A. No migration, no new permission.** Every gate already exists (`V59`, `V65`): platform pack
  reads `regulatory_pack.view`; version maker acts `regulatory_pack.propose`; version checker acts
  `regulatory_pack.approve`; binding request `regulatory_binding.request`; binding approve and
  reject `regulatory_binding.approve`; the tenant profile `regulatory_policy.view` (`TENANT`
  scope, held by every seeded `TENANT_ADMIN` and the bootstrap `local-admin`). The catalogue,
  `HighRiskOperationAuditCoverageTests` and `ApplicationRolePrivilegesTests` are untouched. If an
  implementer finds a migration "needed", stop and raise it as an owner question; do not plan one.
- **B. Route table** (all under `/api/v1`; `P` = platform context required, `T` = tenant context
  required; "Idem." = `@IdempotentMutation(scope = PLATFORM)`, `DEFAULT` transaction; "Gated" =
  the handler calls only a `@GatedRead` method):

| # | Method and path | Permission (`@PreAuthorize` + service) | Kind | Success | Paged |
| --- | --- | --- | --- | --- | --- |
| 1 | `GET /platform/regulatory-packs` | `regulatory_pack.view` | Gated, P | 200 | yes |
| 2 | `GET /platform/regulatory-packs/{pack_id}` | `regulatory_pack.view` | Gated, P | 200 | no |
| 3 | `GET /platform/regulatory-packs/{pack_id}/versions` | `regulatory_pack.view` | Gated, P | 200 | yes |
| 4 | `GET .../versions/{version_id}` | `regulatory_pack.view` | Gated, P | 200 | bounded (H) |
| 5 | `GET .../versions/{version_id}/diff` | `regulatory_pack.view` | Gated, P | 200 | bounded (H) |
| 6 | `POST /platform/regulatory-packs/{pack_id}/versions` | `regulatory_pack.propose` | Idem., P | 201 | - |
| 7 | `PATCH .../versions/{version_id}` | `regulatory_pack.propose` | Idem., P | 200 | - |
| 8 | `POST .../versions/{version_id}/submit` | `regulatory_pack.propose` | Idem., P | 200 | - |
| 9 | `POST .../versions/{version_id}/withdraw` | `regulatory_pack.propose` | Idem., P | 200 | - |
| 10 | `POST .../versions/{version_id}/return` | `regulatory_pack.approve` | Idem., P | 200 | - |
| 11 | `POST .../versions/{version_id}/reject` | `regulatory_pack.approve` | Idem., P | 200 | - |
| 12 | `POST .../versions/{version_id}/approve` | `regulatory_pack.approve` | Idem., P | 200 | - |
| 13 | `GET /platform/tenants/{tenant_id}/regulatory-bindings` | `regulatory_pack.view` | Gated, P | 200 | yes |
| 14 | `GET .../regulatory-bindings/{binding_id}` | `regulatory_pack.view` | Gated, P | 200 | no |
| 15 | `POST /platform/tenants/{tenant_id}/regulatory-bindings` | `regulatory_binding.request` | Idem., P | 201 | - |
| 16 | `POST .../regulatory-bindings/{binding_id}/approve` | `regulatory_binding.approve` | Idem., P | 200 | - |
| 17 | `POST .../regulatory-bindings/{binding_id}/reject` | `regulatory_binding.approve` | Idem., P | 200 | - |
| 18 | `GET /tenant/regulatory-profile` | `regulatory_policy.view` | Gated, T | 200 | no |

  `...` abbreviates the row above's prefix. 201 answers carry `Location` (the new version's or
  binding's detail URL). A mutation's `@PreAuthorize` names only the mutation code (the view is
  checked by the service through the catalogue, ADR 0030 decision 4).
- **C. Error responses follow the centralised customizer.** Each controller documents only the
  route-specific errors with a reason and **no `content`**: 404 (unknown pack, version, tenant or
  binding), 409 (transition not allowed, stale, in preparation, content mismatch, pending exists,
  binding missing, pack version missing), 422 (dates, catalogue, reason, binding rules). Never
  401, 403, a mutation's generic 400/409, 413, 415 or 500 (the customizer adds them). A
  `@Parameter` for `Idempotency-Key` on every mutation, as `PlatformTenantController` does.
  `ControllerErrorResponseRuleTests` must pass unchanged.
- **D. Every pack-version route is nested under its pack, and the pack is checked** (O4). The six
  version commands that take only a version id gain `val packId: UUID? = null` (default keeps
  every existing caller compiling); `PackVersionTransitions.lockLegal` takes it and answers 404
  `regulatory.pack_version_not_found` (the existing `versionNotFound`) when the locked version's
  `packId` differs. The check runs after the permission check and the lock, before the legality
  check, so a caller without the code still gets the named 403 first and a wrong pack never
  reveals the version's state.
- **E. The three mutation services inject `RegulatoryPermissionGuard` directly** (O10).
  `ReadGateRules.webAdaptersDependOnlyOnServicesAndValues` trusts a `*Service` only when it
  depends on a `*PermissionGuard` directly or declares a `@GatedRead` method.
  `PackVersionProposalService`, `PackVersionDecisionService` and `TenantBindingChangeService` reach
  the guard only through their `*Controls` components today, so a controller calling them would
  fail the rule. Each service gets `private val permissions: RegulatoryPermissionGuard` and calls
  `permissions.requirePlatformPermission(actor, CODE)` where it called
  `controls.requirePermission(actor, CODE)`; `PackVersionControls.requirePermission` and
  `RegulatoryBindingControls.requirePermission` are then deleted if nothing else calls them
  (`grep -rn 'requirePermission(' src/main/kotlin/com/finaxis/platform/regulatory`). Behaviour is
  unchanged (same port, same call, same position). No `ReadGateRules` allowlist entry is added.
- **F. Isolation: `DEFAULT` everywhere, no regulatory boundary** (O11).
  `IdempotencyTransactionMode.DEFAULT` is the executor's own `@Transactional` at the database
  default (READ COMMITTED); the services' `@Transactional` joins it. The #512 lock protocol and
  #509's decision J were written and tested for READ COMMITTED; under SERIALIZABLE the
  request-after-approve race becomes a `40001` retry, not a clean refusal (ERD #512 fix wave (d)).
  Registering a regulatory `IdempotencyTransactionBoundary` would force every regulatory route
  into its mode (`IdempotentMutationDeclarationCheck`), so none is registered. A `DENIED` row
  written through `AuditService.recordIndependently` survives the executor's rollback as it does
  on every other platform route.
- **G. Version diff semantics** (O5). `GET .../versions/{version_id}/diff[?against={id}]`
  compares the stored parameters of `against` (before) with those of `version_id` (after), each at
  its own current `parameter_revision`, through `RegulatoryParameterDiff.ofStored` (canonicalised;
  a key differs when its type, canonical value or citation differs; sorted by key). Without
  `against`, the baseline is the **predecessor**: the pack's `APPROVED` or `SUPERSEDED` version
  with the greatest `effective_from` strictly before `version_id`'s `effective_from`, the version
  itself excluded. With no predecessor (a first version) every key is `ADDED` and
  `against_version_id` is `null`. `against` must be a version of the same pack (404
  `regulatory.pack_version_not_found` otherwise); `against = version_id` answers an empty list.
  Any status may be diffed (a draft against what it would replace is the checker's main use).
- **H. Bounded arrays are not paginated** (O6). A version's parameters (at most
  `PackVersionLimits.MAX_PARAMETERS` = 100) and a diff (at most the catalogue's keys, 17 in v1,
  and never more than 200) are returned whole, inside a single resource, not as collections. Every
  collection (packs, versions, bindings) is an `ApiPage` with `page` (default 0) and `size`
  (default 25, 1-100, `requireValidPage`).
- **I. DTOs.** Public JSON is snake_case by the global naming strategy (Kotlin camelCase
  properties); dates `dd-MM-yyyy` (`@JsonFormat(pattern = "dd-MM-yyyy")` on request `LocalDate`s,
  the codec serialises responses); datetimes ISO-8601 offset. A parameter value is any JSON value
  on the wire (`tools.jackson.databind.JsonNode`), written to the command as
  `apiJsonCodec.mapper.writeValueAsString(value)` and read back with `mapper.readTree(text)`, so
  `"12.5000"` stays a string and nothing passes through a `Double`. The request cap is repeated:
  `@field:NotNull @field:Size(min = 1, max = PackVersionLimits.MAX_PARAMETERS) val parameters:
  List<@Valid RegulatoryParameterRequest>?` (400 `validation_failed` above 100, before the
  service's own 422 `regulatory.pack_version_too_many_parameters`). Reasons are optional on the
  wire (`String?`); the services own "required" and "at most 500" and answer their codes.
- **J. Binding routes live under the tenant** (O3): `/platform/tenants/{tenant_id}/regulatory-
  bindings`, served by a regulatory controller (Spring maps a sub-path of another controller's
  prefix without conflict). The binding list and detail need `regulatory_pack.view` in the
  platform organisation (O2): every holder of either binding mutation holds it by the view rule,
  and `tenant.view` would show bindings to platform support staff who cannot see packs. An unknown
  tenant is 404 `regulatory.binding_tenant_not_found`; the `PLATFORM` organisation lists an empty
  page (it has no binding; the mutations refuse it with 409, #512). Mutation answers re-read the
  written binding through the gated detail (by key, the row just written) so the response carries
  `regulatory_pack_code`; this is the ordinary `@GatedRead` method, not a
  `get...AfterAuthorizedMutation` helper.
- **K. The tenant profile** (O1, O7, O8, O12). Tenant context only; the organisation is the
  caller's active one, never a parameter, so another tenant's profile cannot even be named. Order:
  `permissions.requireTenantPermission(actor, org, regulatory_policy.view)` (a new port method,
  `requirePermissionWithViews` at tenant scope), then the tenant's current business date (no row:
  409 `regulatory.binding_missing`), then `RegulatoryPolicy.forTenant(org, date)` (verified,
  cached snapshot; 409 `regulatory.binding_missing` or `regulatory.pack_version_missing`), then
  the version and pack rows and the version's stored parameters at its `parameter_revision`. It
  answers `organisation_id`, `business_date`, `market_code`, `pack` (code, name, regulator,
  licence class), `version` (id, number, effective from/to), `supported_languages`,
  `default_language` (from the snapshot's accessors, W7: `["en","sw"]`/`"en"` for both TZ packs,
  `["en"]`/`"en"` for both KE packs) and `parameters` (key, value type, value, citation; every
  stored key, `GAP` keys absent because they are not stored). An unbound tenant gets the 409, not
  a 200 with nulls: W3 has no default market and no default language. No pending or scheduled
  change is shown (the tenant detail does not show one either, #512 fix wave (a)).
- **L. Caller resolution.** The regulatory web package reads the ambient
  `RequestContexts.current()` (installed by `SecurityConfiguration` from the
  `AppPrincipalAuthenticationToken`, in MockMvc too) through one `internal object
  RegulatoryCaller`: `platformActorId()` (needs `tenant.organisationId == PlatformOrganisation.ID`,
  else `WrongContext.platformRequired()`) and `tenant()` (needs an organisation other than
  `PLATFORM`, else `WrongContext.tenantRequired()` / `tenantNotPlatform()`). It is a Kotlin
  `object`, neither a bean nor an interface, so `ReadGateRules` admits it without an allowlist
  entry. Lifecycle's `CallerContextResolver` is `internal` to lifecycle and cannot be reused.
- **M. Module descriptor.** `regulatory/package-info.java` adds `"common::web-api"`,
  `"common::web-idempotency"` and `"common::web-versioning"` to `allowedDependencies` (the names
  accounting uses). No new named interface: nothing outside `regulatory` uses the new types. The
  web adapter and query services stay inside `regulatory`, so `RegulatoryPolicyBoundaryRuleTests`
  is untouched.
- **N. Rate limiting: no change** (O9). Rows 1-5, 13, 14 hit `GET /api/v1/platform/**` ->
  `platform-read`; 6-12, 15-17 hit `POST`/`PATCH /api/v1/platform/**` -> `platform-command`; 18
  hits `GET /api/v1/**` -> `tenant-read`. The properties-first rule is met by the existing
  `finaxis.rate-limit.paths.rules`; no new policy id, no bean.
- **O. Statuses and enums on the wire** are the domain enum names (`DRAFT`, `PENDING_APPROVAL`,
  ...; `ADDED`, `REMOVED`, `CHANGED`; `PENDING_APPROVAL`, `ACTIVE`, `ENDED`, `REJECTED`,
  `WITHDRAWN`; value types). A `status` or `market_code` query filter that does not parse is 400
  `invalid_parameter` (as `PlatformMarketHolidayController.parseStatus`).
- **P. What a platform reader sees.** Version detail shows `status_reason` (a return, rejection
  or withdrawal reason), `content_digest` and the actor ids; binding detail shows
  `decision_reason`. They are platform-only data behind `regulatory_pack.view`, never written to
  `audit_event` (#366's rule is about the audit table). The transition log of a version has no
  route in #513 (O14).
- **Q. Amend is `PATCH`** (O13), the tenant draft's verb: the body carries the whole new parameter
  set (a new revision), which `PackVersionProposalService.amend` already defines; an unchanged set
  answers 200 with the version unchanged.
- **R. No audit, change-row or telemetry change.** The routes call services that already write
  them; reads audit nothing (only `audit.export` audits a read).

## Assumptions (each recorded in the PR body)

1. **#512's branch is the base** (HEAD `817d4bf`, `V65` present). Re-check `main` before the PR;
   with no migration, a moved `main` needs only a rebase.
2. **Seeded version 1 of every pack is in force from 2026-01-01, open-ended** (`V64`), so a tenant
   bound to a seeded pack from today resolves a snapshot today.
3. **`RequestContexts` is installed for every authenticated MockMvc request** that uses
   `authentication(AppPrincipalAuthenticationToken(...))`, as the accounting controllers' tests
   already rely on. If a test proves otherwise, copy lifecycle's reflective principal fallback into
   `RegulatoryCaller` and say so in the PR body.
4. **Test data hygiene.** Reserved by earlier tests: markets `XA`-`XT` and `XW` (`XW` is never
   deployed); years 2041-2058 and 2094-2099. #513 uses **`XU` (pack-version routes) and `XV`
   (bindings and profile)** and **years 2059-2064**. `src/test/resources/application.yaml` adds
   `XU,XV` to `finaxis.deployment.markets` (binding requests check the market is deployed). Every
   test pack is fresh (its own licence class), so Q2's "current date" is per pack and no class
   moves another's. A licence class is `"L" + <base-36 of a process-wide AtomicLong seeded from
   System.currentTimeMillis()>` uppercased (at most 16 characters, `^[A-Z][A-Z0-9]{1,15}$`):
   **never truncate a UUIDv7** to make one. The database is shared per JVM and per context, so
   every assertion narrows to the test's own ids (a pack filter by `market_code` must also filter
   to the test's own pack codes, since other classes in the context add `XU`/`XV` packs).
   Seeded-pack tenants (the TZ and KE language tests) are created through
   `TenantAdminOrganisationFixture`, whose approval binds from the opening business date (today),
   so the seeded packs' current date never moves beyond the UTC date; never commit a binding to a
   seeded pack dated in a reserved year.

## Global Constraints (every task)

- Kotlin only; KDoc on every public class and function (Detekt); lines at most 100 characters
  (Markdown table rows excepted); no compiler or Gradle warning (check with `--rerun-tasks
  --no-build-cache --warning-mode all` before the final push).
- Controllers are thin: resolve the caller (`RegulatoryCaller`), map the DTO to a command or query,
  call one service, map the result. No permission logic, no store, no port in a controller; GET
  handlers call only `@GatedRead` methods.
- A `@GatedRead` method's first statement is the guard call; every `@GatedRead` service lives in
  `regulatory.application.query` and is named `*QueryService`.
- Hand-written SQL is not needed; use the jOOQ DSL. Do not reference the generated
  `REGULATORY_PACK_VERSION` or `REGULATORY_PARAMETER` tables outside
  `regulatory.adapter.outbound.persistence` (`PackVersionWritePathRuleTests`).
- No `UUID.randomUUID()`; test ids from `uuidV7()`; never truncate one.
- Errors are existing `ApplicationException`s with the existing codes; add no new code unless a
  task says so.
- Integration tests: `@Import(PostgresTestConfiguration::class) @SpringBootTest
  @AutoConfigureMockMvc`; owner writes through `IsolatedPostgresDatabase.ownerDsl` (copy how
  `PackVersionAuthorizationIntegrationTests` gets it); reserved markets and years only.
- Do not edit `V1`-`V65`. Do not hand-edit generated jOOQ code.
- One conventional commit for the PR: `feat(regulatory): regulatory REST routes and tenant
  profile (#513)`; `./gradlew qualityGate` (Docker up: check `docker ps`) before the push.

## File Map

Create (main, under `src/main/kotlin/com/finaxis/platform/regulatory/`):
- `application/query/RegulatoryReadPorts.kt` (`PackQueryStore`, `BindingQueryStore`, read models)
- `application/query/RegulatoryPackQueryService.kt`
- `application/query/RegulatoryBindingQueryService.kt`
- `application/query/RegulatoryProfileQueryService.kt`
- `adapter/outbound/persistence/JooqRegulatoryQueryStores.kt` (implements both ports)
- `adapter/inbound/web/RegulatoryCaller.kt`
- `adapter/inbound/web/PlatformRegulatoryPackController.kt` (rows 1-5)
- `adapter/inbound/web/PlatformRegulatoryPackVersionController.kt` (rows 6-12)
- `adapter/inbound/web/PlatformRegulatoryBindingController.kt` (rows 13-17)
- `adapter/inbound/web/TenantRegulatoryProfileController.kt` (row 18)
- `adapter/inbound/web/dto/RegulatoryPackApiDtos.kt`, `dto/RegulatoryBindingApiDtos.kt`,
  `dto/RegulatoryProfileApiDtos.kt`, `dto/RegulatoryApiMappers.kt`

Modify (main): `RegulatoryPermissionGuard.kt`, `iam/.../RegulatoryPermissionGuardAdapter.kt`,
`application/packs/PackVersionCommands.kt`, `PackVersionTransitions.kt`,
`PackVersionProposalService.kt`, `PackVersionDecisionService.kt`, `PackVersionControls.kt`,
`application/bindings/TenantBindingChangeService.kt`, `RegulatoryBindingControls.kt`,
`src/main/java/com/finaxis/platform/regulatory/package-info.java`,
`common/web/versioning/ApiPaths.kt`.

Create (test, under `src/test/kotlin/com/finaxis/platform/regulatory/`):
- `adapter/inbound/web/RegulatoryApiTestSupport.kt` (tokens, packs, bodies, licence classes)
- `adapter/inbound/web/PlatformRegulatoryPackApiIntegrationTests.kt`
- `adapter/inbound/web/PlatformRegulatoryPackVersionApiIntegrationTests.kt`
- `adapter/inbound/web/PlatformRegulatoryBindingApiIntegrationTests.kt`
- `adapter/inbound/web/TenantRegulatoryProfileApiIntegrationTests.kt`
- `adapter/inbound/web/dto/RegulatoryApiDtoValidationTests.kt` (unit, `Validator`)
- `adapter/inbound/web/RegulatoryOpenApiContractTests.kt`
- `adapter/outbound/persistence/JooqRegulatoryQueryStoresIntegrationTests.kt`
- `application/query/RegulatoryPackQueryServiceIntegrationTests.kt`,
  `RegulatoryBindingQueryServiceIntegrationTests.kt`,
  `RegulatoryProfileQueryServiceIntegrationTests.kt`
- `application/packs/PackVersionPackScopeIntegrationTests.kt`

Modify (test): `src/test/resources/application.yaml` (markets), `TestRegulatoryPacks.kt`
(`TANZANIA`), `TenantAdminOrganisationFixture.kt` (pack/country/currency/timezone parameters with
the current KE values as defaults), `RegulatoryPermissionGuardAdapterIntegrationTests.kt`.

Docs (Task 10): `docs/api/foundation-api.md`, `scripts/local-smoke.sh`, `CLAUDE.md`, ADR 0060
(status lines only), `docs/database/regulatory-erd.md` ("As built (#513)"),
`docs/operations/tenant-provisioning.md` (the operator binding runbook now names the routes),
`docs/security/authorization-model.md` (the route-to-permission rows).

---

## Adjustments from reviews (apply to the tasks below; they override the task text)

_None yet._

---

## Task 1: Service seams (guard, pack scope, tenant permission)

**Files:** modify `RegulatoryPermissionGuard.kt`, `RegulatoryPermissionGuardAdapter.kt`,
`PackVersionCommands.kt`, `PackVersionTransitions.kt`, `PackVersionProposalService.kt`,
`PackVersionDecisionService.kt`, `PackVersionControls.kt`, `TenantBindingChangeService.kt`,
`RegulatoryBindingControls.kt`; tests `RegulatoryPermissionGuardAdapterIntegrationTests.kt`
(modify), `PackVersionPackScopeIntegrationTests.kt` (create).

**Interfaces:**

```kotlin
// RegulatoryPermissionGuard (base package), new method:
/**
 * Requires [actorId] to hold [permissionCode] tenant-wide in [organisationId], with the views the
 * catalogue pairs with it (ADR 0030 decision 4). For the tenant profile (#513). A system actor
 * passes, as in [requirePlatformPermission]; no web route acts as one.
 */
fun requireTenantPermission(actorId: UUID, organisationId: UUID, permissionCode: String)

// PackVersionCommands.kt: each of Amend/Submit/Withdraw/Return/Reject/ApprovePackVersionCommand
// gains, as its LAST property:
val packId: UUID? = null   // KDoc: "The pack the route names; a version of another pack is 404."

// PackVersionTransitions:
fun lockLegal(
    versionId: UUID,
    transition: RegulatoryPackVersionTransition,
    expectedPackId: UUID? = null,
): RegulatoryPackVersion
```

- [ ] **Step 1: Port.** Add `requireTenantPermission` to `RegulatoryPermissionGuard`; implement it
  in `RegulatoryPermissionGuardAdapter` as
  `authorizationService.requirePermissionWithViews(actorId, organisationId, permissionCode)`.
- [ ] **Step 2: Adapter test.** In `RegulatoryPermissionGuardAdapterIntegrationTests` add
  `a tenant holder of regulatory_policy view passes in its own tenant` (a tenant created by
  `TenantAdminOrganisationFixture.createActiveOrganisation`, whose admin holds it since `V65`) and
  `a holder in another tenant is refused with the named code` (same user, second tenant where it
  holds nothing: `MissingPermissionException` whose detail names `regulatory_policy.view`).
- [ ] **Step 3: Pack scope.** Add `packId` to the six commands; `lockLegal` throws
  `RegulatoryPackVersionErrors.versionNotFound` when `expectedPackId != null &&
  version.packId != expectedPackId`, **before** the `GRAPH.isAllowed` check. Pass
  `command.packId` from each service call site of `lockLegal`.
- [ ] **Step 4: Guard injection (decision E).** Add `private val permissions:
  RegulatoryPermissionGuard` to `PackVersionProposalService`, `PackVersionDecisionService` and
  `TenantBindingChangeService`; replace every `controls.requirePermission(a, c)` with
  `permissions.requirePlatformPermission(a, c)`. Delete the two `requirePermission` functions in
  the controls classes if the grep finds no other caller (`TenantDraftBindingService` included);
  keep the guard field in a controls class only if another method still uses it, else drop the
  field too (Detekt `UnusedPrivateProperty`).
- [ ] **Step 5: Test** `PackVersionPackScopeIntegrationTests` (market `XU`, 2059): with two fresh
  packs A and B and a `DRAFT` of A, `submit` with `packId = B` -> 404
  `regulatory.pack_version_not_found` and the version is still `DRAFT` (owner DSL read);
  `submit` with `packId = A` -> `PENDING_APPROVAL`; `approve` with `packId = B` by a second person
  -> 404; a caller without `regulatory_pack.propose` and `packId = B` -> the named 403 (permission
  first). Reuse `PackVersionTestSupport.everyClassSet` and the fresh-pack helper pattern of
  `PackVersionAuthorizationIntegrationTests`.
- [ ] **Step 6: Run** `./gradlew test --tests '*PackVersion*' --tests '*TenantBinding*'
  --tests '*RegulatoryPermissionGuardAdapter*' --tests '*PermissionFreeReadRuleTests*'`.
  Expected: PASS (the existing #509/#512 suites prove behaviour is unchanged).

## Task 2: Read ports and their jOOQ adapter

**Files:** create `application/query/RegulatoryReadPorts.kt`,
`adapter/outbound/persistence/JooqRegulatoryQueryStores.kt`,
`JooqRegulatoryQueryStoresIntegrationTests.kt`.

**Interfaces:**

```kotlin
/** A page request already validated by the service (`requireValidPage`). */
data class RegulatoryPageRequest(val page: Int, val size: Int)

/** Filters of the pack list; null means any. */
data class PackFilter(val marketCode: String?, val status: RegulatoryPackStatus?)

/** One page of rows and the total the filter matches. */
data class RegulatoryPage<T>(val items: List<T>, val totalItems: Long)

/** A binding as a platform reader sees it, with its pack code and decision text. */
data class BindingView(
    val id: UUID, val organisationId: UUID, val packId: UUID, val packCode: String,
    val status: RegulatoryBindingStatus, val effectiveFrom: LocalDate?, val effectiveTo: LocalDate?,
    val requestedBy: UUID, val requestedAt: OffsetDateTime, val approvedBy: UUID?,
    val decidedAt: OffsetDateTime?, val decisionReason: String?,
)

/** Read-only queries over packs and versions for the platform routes (#513). No locks. */
interface PackQueryStore {
    fun listPacks(filter: PackFilter, page: RegulatoryPageRequest): RegulatoryPage<RegulatoryPack>
    fun findPack(packId: UUID): RegulatoryPack?
    fun listVersions(packId: UUID, status: RegulatoryPackVersionStatus?,
        page: RegulatoryPageRequest): RegulatoryPage<RegulatoryPackVersion>
    fun findVersion(packId: UUID, versionId: UUID): RegulatoryPackVersion?
    fun findVersionById(versionId: UUID): RegulatoryPackVersion?
    /** APPROVED or SUPERSEDED, effective_from < [before], not [excludingId], latest first. */
    fun findPredecessor(packId: UUID, before: LocalDate, excludingId: UUID): RegulatoryPackVersion?
}

/** Read-only queries over bindings and the tenant facts the routes need (#513). No locks. */
interface BindingQueryStore {
    fun organisationExists(organisationId: UUID): Boolean
    fun listBindings(organisationId: UUID, status: RegulatoryBindingStatus?,
        page: RegulatoryPageRequest): RegulatoryPage<BindingView>
    fun findBinding(organisationId: UUID, bindingId: UUID): BindingView?
    fun currentBusinessDate(organisationId: UUID): LocalDate?
}
```

(Format the signatures one parameter per line in the real code; ktlint will.) Orders: packs by
`pack_code`; versions by `version_number DESC`; bindings by `created_at DESC, id DESC`. Offsets
are `page * size`; totals are `count(*)` with the same predicate. `findVersion` filters by both
ids. `BindingView.packCode` is a join to `regulatory_pack`. Map rows with the same field order as
`JooqRegulatoryPackStore`/`JooqRegulatoryPackVersionStore` (extract their private `toPack` /
`toVersion` into `internal` top-level functions in the persistence package if reuse avoids
duplication; keep them `internal`).

- [ ] **Step 1: Write the failing test** `JooqRegulatoryQueryStoresIntegrationTests` (market
  `XU` packs and `XV` tenants, owner inserts via `RegulatoryBindingTestSupport` and
  `RegulatorySchemaFixture`): `listPacks filters by market and status and pages by code`
  (three fresh XU packs, one `RETIRED` by owner update; assert on the test's own codes only);
  `listVersions pages newest number first and filters by status`; `findVersion of another pack is
  null`; `findPredecessor picks the latest approved or superseded start before the date and skips
  drafts and the version itself`; `listBindings pages newest first, filters by status and carries
  the pack code`; `findBinding of another tenant is null`; `currentBusinessDate is null for a
  tenant without one`; `organisationExists is false for a fresh uuidV7`.
- [ ] **Step 2: Implement** the ports and `JooqRegulatoryQueryStores` (`@Repository`, one class
  implementing both interfaces, jOOQ DSL only, `transactional readOnly` not needed: callers own
  the transaction).
- [ ] **Step 3: Run** `./gradlew test --tests '*JooqRegulatoryQueryStores*'
  --tests '*PackVersionWritePathRuleTests*' --tests '*ApplicationModuleTests*'
  --tests '*ModulithArchitectureTest*'`. Expected: PASS.

## Task 3: The `@GatedRead` query services

**Files:** create the three `*QueryService.kt` files and their integration tests.

**Interfaces:**

```kotlin
data class PackVersionDetail(val version: RegulatoryPackVersion, val pack: RegulatoryPack,
    val parameters: List<RegulatoryParameter>)
data class PackVersionDiff(val versionId: UUID, val againstVersionId: UUID?,
    val differences: List<ParameterDifference>)
data class RegulatoryProfile(
    val organisationId: UUID, val businessDate: LocalDate, val pack: RegulatoryPack,
    val version: RegulatoryPackVersion, val supportedLanguages: List<String>,
    val defaultLanguage: String, val parameters: List<RegulatoryParameter>,
)

@Service class RegulatoryPackQueryService(permissions: RegulatoryPermissionGuard,
    packs: PackQueryStore, parameters: RegulatoryParameterStore) {
    @GatedRead @Transactional(readOnly = true)
    fun listPacks(actorId: UUID, filter: PackFilter, page: Int, size: Int):
        RegulatoryPage<RegulatoryPack>
    @GatedRead @Transactional(readOnly = true) fun pack(actorId: UUID, packId: UUID): RegulatoryPack
    @GatedRead @Transactional(readOnly = true)
    fun versions(actorId: UUID, packId: UUID, status: RegulatoryPackVersionStatus?, page: Int,
        size: Int): RegulatoryPage<RegulatoryPackVersion>
    @GatedRead @Transactional(readOnly = true)
    fun version(actorId: UUID, packId: UUID, versionId: UUID): PackVersionDetail
    @GatedRead @Transactional(readOnly = true)
    fun diff(actorId: UUID, packId: UUID, versionId: UUID, againstId: UUID?): PackVersionDiff
}

@Service class RegulatoryBindingQueryService(permissions: RegulatoryPermissionGuard,
    bindings: BindingQueryStore) {
    @GatedRead @Transactional(readOnly = true)
    fun list(actorId: UUID, organisationId: UUID, status: RegulatoryBindingStatus?, page: Int,
        size: Int): RegulatoryPage<BindingView>
    @GatedRead @Transactional(readOnly = true)
    fun get(actorId: UUID, organisationId: UUID, bindingId: UUID): BindingView
}

@Service class RegulatoryProfileQueryService(permissions: RegulatoryPermissionGuard,
    policy: RegulatoryPolicy, bindings: BindingQueryStore, packs: PackQueryStore,
    packStore: RegulatoryPackStore, parameters: RegulatoryParameterStore) {
    @GatedRead @Transactional(readOnly = true)
    fun profile(actorId: UUID, organisationId: UUID): RegulatoryProfile
}
```

Rules: every method's first statement is the guard call (`PACK_VIEW` platform for the pack and
binding services, `POLICY_VIEW` tenant for the profile); then `requireValidPage(page, size)` for
pages. Refusals: unknown pack `RegulatoryPackVersionErrors.packNotFound`; version not of the pack
`versionNotFound`; unknown tenant `RegulatoryBindingErrors.tenantNotFound`; binding not of the
tenant `bindingNotFound`; no business date `RegulatoryPolicyErrors.bindingMissing`. `version`
reads parameters with `findByRevision(version.id, version.parameterRevision)`; `diff` per
decision G with `RegulatoryParameterDiff.ofStored(before, after)`; `profile` per decision K
(`snapshot.supportedLanguages()`, `snapshot.defaultLanguage()`; the version from
`packs.findVersionById(snapshot.packVersionId)`, then `packStore.findById(version.packId)`; a
missing row there is an invariant break: `checkNotNull` with a message naming no id).

- [ ] **Step 1: Write the failing tests.**
  `RegulatoryPackQueryServiceIntegrationTests` (XU, 2059-2060): `a caller without the view is
  refused before any read` (unknown pack id still gives the named 403, not 404);
  `listPacks and versions page`; `version returns the parameters of its current revision` (amend a
  draft once, assert revision 2's values); `diff against the predecessor` (v1 approved 2059-01-01,
  v2 draft 2060-01-01 with one changed value -> one `CHANGED` entry with both sides);
  `diff of a first version is all ADDED with no baseline`; `diff against another pack's version is
  404`; `diff against itself is empty`.
  `RegulatoryBindingQueryServiceIntegrationTests` (XV): `list and get show the tenant's own
  bindings only` (two tenants, one binding each; tenant A's list holds none of B's ids; `get` of
  B's id under A -> 404 `regulatory.binding_not_found`); `unknown tenant is 404`; `named 403
  first`.
  `RegulatoryProfileQueryServiceIntegrationTests`: `a Tanzanian tenant sees two languages` and
  `a Kenyan tenant sees one` (fixture tenants on `TZ-TCDC-TIER3A` and `KE-SASRA-NWDT`: languages
  `["en","sw"]`/`"en"` and `["en"]`/`"en"`, `market_code` `TZ`/`KE`, the seeded version 1);
  `an unbound tenant is 409 binding_missing` (owner-inserted `XV` `ACTIVE` tenant with a 2061
  business date and no binding); `a binding with no version in force is 409
  pack_version_missing` (`XV` tenant bound by owner insert to a fresh `XV` pack, 2061);
  `a member without the code is refused with the named 403`.
- [ ] **Step 2: Fixture support.** `TestRegulatoryPacks.TANZANIA = "TZ-TCDC-TIER3A"`.
  `TenantAdminOrganisationFixture.createActiveOrganisation(labelPrefix, actorId, market:
  TenantMarket = TenantMarket.KENYA)` with `data class TenantMarket(packCode, countryCode,
  currencyCode, timezone)` and two constants (`KENYA`: `KE-SASRA-NWDT`, `KE`, `KES`,
  `Africa/Nairobi`; `TANZANIA`: `TZ-TCDC-TIER3A`, `TZ`, `TZS`, `Africa/Dar_es_Salaam`) in the
  test tree (country literals in tests are allowed); thread it through
  `provisionActiveOrganisation`. Every existing caller keeps KE by default.
- [ ] **Step 3: Implement** the three services.
- [ ] **Step 4: Run** `./gradlew test --tests '*Regulatory*QueryService*'
  --tests '*PermissionFreeReadRuleTests*' --tests '*TenantAdminOrganisationFixture*'`.
  Expected: PASS.

## Task 4: Web scaffolding (descriptor, paths, caller, DTOs, test config)

**Files:** modify `package-info.java`, `ApiPaths.kt`, `src/test/resources/application.yaml`;
create `RegulatoryCaller.kt`, the four DTO files, `RegulatoryApiDtoValidationTests.kt`,
`RegulatoryApiTestSupport.kt`.

**Interfaces:**

```kotlin
// ApiPaths.Routes
const val PLATFORM_REGULATORY_PACKS = "$PLATFORM/regulatory-packs"
const val PLATFORM_TENANT_REGULATORY_BINDINGS = "$PLATFORM_TENANTS/{tenant_id}/regulatory-bindings"
const val TENANT_REGULATORY_PROFILE = "$TENANT/regulatory-profile"
// ApiPaths (absolute), beside the others:
const val PLATFORM_REGULATORY_PACKS = "$API_V1${Routes.PLATFORM_REGULATORY_PACKS}"
const val TENANT_REGULATORY_PROFILE = "$API_V1${Routes.TENANT_REGULATORY_PROFILE}"
/** The absolute bindings URL of [tenantId]. */
fun platformTenantRegulatoryBindings(tenantId: UUID): String

// RegulatoryCaller.kt (internal object, regulatory.adapter.inbound.web)
internal data class TenantCallerIds(val actorId: UUID, val organisationId: UUID)
internal object RegulatoryCaller {
    fun platformActorId(): UUID      // WrongContext.platformRequired() otherwise
    fun tenant(): TenantCallerIds    // tenantRequired() / tenantNotPlatform() otherwise
}
```

DTOs (`dto` package; KDoc and `@field:Schema(description, example)` on every field):

```kotlin
data class RegulatoryParameterRequest(
    @field:NotBlank @field:Size(max = 100) val parameterKey: String?,
    val valueType: RegulatoryParameterValueType? = null,
    @field:NotNull @field:Schema(implementation = Any::class) val value: JsonNode?,
    @field:NotBlank @field:Size(max = 500) val sourceCitation: String?,
)
data class ProposePackVersionRequest(
    @field:NotNull @field:JsonFormat(pattern = "dd-MM-yyyy") val effectiveFrom: LocalDate?,
    @field:NotBlank @field:Size(max = PackVersionLimits.MAX_SUMMARY) val changeSummary: String?,
    @field:NotNull @field:Size(min = 1, max = PackVersionLimits.MAX_PARAMETERS)
    val parameters: List<@Valid RegulatoryParameterRequest>?,
)
data class AmendPackVersionRequest(
    @field:NotNull @field:Size(min = 1, max = PackVersionLimits.MAX_PARAMETERS)
    val parameters: List<@Valid RegulatoryParameterRequest>?,
)
data class RegulatoryReasonRequest(val reason: String? = null)
data class RequestRegulatoryBindingRequest(
    @field:NotBlank
    @field:Pattern(regexp = "^[A-Z]{2}-[A-Z][A-Z0-9]{1,15}-[A-Z][A-Z0-9]{1,15}$")
    val regulatoryPackCode: String?,
    @field:JsonFormat(pattern = "dd-MM-yyyy") val effectiveFrom: LocalDate? = null,
)
// Responses: RegulatoryPackResponse(id, packCode, marketCode, regulator, licenceClass, name,
//   status); RegulatoryPackVersionResponse(id, packId, versionNumber, status, statusReason,
//   effectiveFrom, effectiveTo, changeSummary, parameterRevision, contentDigest, proposedBy,
//   submittedBy, submittedAt, approvedBy, approvedAt);
//   RegulatoryPackVersionDetailResponse(version fields as above flattened + parameters:
//   List<RegulatoryParameterResponse>); RegulatoryParameterResponse(parameterKey, valueType,
//   @Schema(implementation = Any::class) value: JsonNode, sourceCitation);
//   RegulatoryPackVersionDiffResponse(versionId, againstVersionId, differences:
//   List<ParameterDifferenceResponse(parameterKey, kind, before: CitedValueResponse?, after)>),
//   CitedValueResponse(valueType, value: JsonNode, sourceCitation);
//   RegulatoryBindingResponse(id, organisationId, packId, regulatoryPackCode, status,
//   effectiveFrom, effectiveTo, requestedBy, requestedAt, approvedBy, decidedAt, decisionReason);
//   RegulatoryProfileResponse(organisationId, businessDate, marketCode,
//   pack: RegulatoryProfilePackResponse(code, name, regulator, licenceClass),
//   version: RegulatoryProfileVersionResponse(id, versionNumber, effectiveFrom, effectiveTo),
//   supportedLanguages, defaultLanguage, parameters: List<RegulatoryParameterResponse>).
// Nullable response fields carry @JsonInclude(ALWAYS) as TenantDetailResponse does.
```

`RegulatoryApiMappers.kt`: `internal` extension functions `toResponse(...)` and
`RegulatoryParameterRequest.toProposed(codec: ApiJsonCodec): ProposedParameter`. Bean Validation
has already refused nulls, so map nullable fields the way `ExchangeRateApiDtos.toProposed` does
(no `!!`; Detekt forbids it).

- [ ] **Step 1: Descriptor and paths.** Add the three named interfaces to `allowedDependencies`
  (decision M); add the `ApiPaths` constants and function; if an `ApiPaths` test enumerates the
  constants, extend it.
- [ ] **Step 2: Test markets.** `src/test/resources/application.yaml`:
  `markets: KE,TZ,XO,XP,XQ,XR,XS,XT,XU,XV` and the comment "(XO-XV; XW is deliberately absent,
  for the refusal tests)".
- [ ] **Step 3: DTOs, mappers, caller.** As above.
- [ ] **Step 4: Validation test** `RegulatoryApiDtoValidationTests` (plain
  `Validation.buildDefaultValidatorFactory()`): `100 parameters pass and 101 are refused on the
  list` (violation path `parameters`); `an empty list is refused`; `a blank key in the second
  element is refused at parameters[1].parameterKey` (proves `List<@Valid T>` reaches elements);
  `a malformed pack code is refused`; `a missing effective date is refused`.
- [ ] **Step 5: Test support** `RegulatoryApiTestSupport` (class taking `dsl`, `ownerDsl`,
  `ApiJsonCodec`, the fixture): `platformToken(userId, vararg codes)` and
  `tenantToken(userId, organisationId, vararg codes)` (copy `PlatformMarketHolidayApiIntegration
  Tests.platformToken`); `freshPack(market: String): RegulatoryPackRef(id, code, licenceClass)`
  via `RegulatorySchemaFixture.insertPackRow`, regulator `R513`, licence class from
  `nextLicenceClass()` (Assumption 4); `parametersJson(licenceClass, override: Pair<String,
  String>? = null)` from `PackVersionTestSupport.everyClassSet`; `seedPlatformPerson(label)` that
  seeds a user and grants `PLATFORM_SUPER_ADMIN` through the fixture.
- [ ] **Step 6: Run** `./gradlew test --tests '*RegulatoryApiDtoValidation*'
  --tests '*ModulithArchitectureTest*' --tests '*RequestBodyValidationArchitectureTest*'`.
  Expected: PASS.

## Task 5: Pack read routes (rows 1-5)

**Files:** create `PlatformRegulatoryPackController.kt`,
`PlatformRegulatoryPackApiIntegrationTests.kt`.

**Interfaces:** `@RestController @RequestMapping(ApiPaths.Routes.PLATFORM_REGULATORY_PACKS,
version = ApiPaths.VERSION) @Tag(name = "Platform Regulatory Packs") @SecurityRequirement(name =
"bearer-key") @Validated class PlatformRegulatoryPackController(queries:
RegulatoryPackQueryService, codec: ApiJsonCodec)`; handlers `listPacks(market_code?, status?,
page, size)`, `getPack(pack_id)`, `listVersions(pack_id, status?, page, size)`,
`getVersion(pack_id, version_id)`, `diff(pack_id, version_id, against?)`, each
`@PreAuthorize("hasAuthority('${RegulatoryPermissions.PACK_VIEW}')")`, each calling
`RegulatoryCaller.platformActorId()` then exactly one `@GatedRead` method. `market_code` must
match `^[A-Z]{2}$` and `status` must parse, else `InvalidRequestException` (400
`invalid_parameter`).

- [ ] **Step 1: Failing tests** (`XU`, 2059-2060; every test seeds its own pack(s)):
  - `lists packs filtered by market and pages` (two fresh XU packs; `market_code=XU&size=100`;
    assert both own codes present and `page.size` echoes; `size=101` -> 400).
  - `pack detail and unknown pack` (200 fields snake_case: `pack_code`, `market_code`,
    `licence_class`; fresh `uuidV7()` -> 404 `regulatory.pack_not_found`).
  - `versions list newest first, version detail with parameters, diff against predecessor`
    (drive v1 propose/submit/approve and v2 propose through the services or the Task 6 routes once
    built; until then, through the services with two seeded platform persons): `parameters` has
    every key with `value` as JSON (a decimal is a JSON string); diff of v2 shows one `CHANGED`
    with `before` and `after`; diff of v1 has `against_version_id: null` and only `ADDED`.
  - `a version of another pack is 404` on detail and diff.
  - **Refusal:** a platform token without the authority -> 403 (`@PreAuthorize`); a token with the
    authority but no database grant -> 403 `forbidden` naming `regulatory_pack.view` (service).
  - **Cross-tenant:** a tenant-context token (organisation = a fixture tenant) carrying the
    authority -> 403 `platform_context_required` on every one of rows 1-5.
  - `a seeded Tanzanian pack lists two languages in its version 1` (read-only on seeded data:
    `market_code=TZ`, `TZ-TCDC-TIER3A` version 1 has `supported_languages` `["en","sw"]`).
- [ ] **Step 2: Implement** the controller with `@Operation` summaries/descriptions and the
  route-specific `@ApiResponse`s (decision C).
- [ ] **Step 3: Run** `./gradlew test --tests '*PlatformRegulatoryPackApi*'
  --tests '*PermissionFreeReadRuleTests*' --tests '*ControllerErrorResponseRuleTests*'
  --tests '*OpenApiWireNamingContractTests*'`. Expected: PASS. If the wire-naming test lists
  camelCase properties under a `JsonNode` schema, the `@Schema(implementation = Any::class)` is
  missing on that field.

## Task 6: Pack-version mutation routes (rows 6-12)

**Files:** create `PlatformRegulatoryPackVersionController.kt`,
`PlatformRegulatoryPackVersionApiIntegrationTests.kt`.

**Interfaces:** same class annotations as Task 5 (tag "Platform Regulatory Pack Versions",
`@RequestMapping(ApiPaths.Routes.PLATFORM_REGULATORY_PACKS + "/{pack_id}/versions")`);
constructor `(proposals: PackVersionProposalService, decisions: PackVersionDecisionService,
codec: ApiJsonCodec)`. Every handler: `@IdempotentMutation(scope = IdempotencyScopeKind.PLATFORM)`
(no `transaction` argument: `DEFAULT`), `@PreAuthorize` with the mutation code only, the
`Idempotency-Key` `@Parameter`, `RegulatoryCaller.platformActorId()`, one service call with
`packId` from the path, `toResponse()` of the returned version. `propose` answers
`ResponseEntity.created(URI("${ApiPaths.PLATFORM_REGULATORY_PACKS}/$packId/versions/$id"))`.

- [ ] **Step 1: Failing tests** (`XU`, 2061-2062; maker and checker are two seeded platform
  persons, a third for the "neither" cases):
  - `the whole lifecycle over HTTP`: propose (201, `Location`, `status` `DRAFT`, `version_number`
    1) -> PATCH amend (200, `parameter_revision` 2) -> submit (`PENDING_APPROVAL`, non-null
    `content_digest`) -> return with reason (`DRAFT`, `status_reason` echoed) -> submit -> approve
    by the checker (`APPROVED`, `approved_by` = checker); then v2 propose, submit, reject
    (`REJECTED`); v3 propose, withdraw with reason (`CANCELLED`).
  - `a replayed propose with the same Idempotency-Key answers the same body and creates one
    version` (count by owner DSL for the pack).
  - `101 parameters are a 400 validation_failed` and `an unknown key is the catalogue's 422`.
  - `an effective date not in the future is 422 regulatory.pack_version_effective_from_not_future`.
  - **Refusal:** author approves -> 403 `regulatory.pack_version_checker_is_author` with one
    committed `DENIED` audit row (owner DSL, by `entity_id`); non-author amends -> 403
    `regulatory.pack_version_not_author`; reject without reason -> 422
    `regulatory.pack_version_reason_required`; a token without the authority -> 403; a token with
    the authority but no grant -> named 403; approve of a `DRAFT` -> 409
    `regulatory.pack_version_transition_not_allowed`.
  - **Pack scope:** submit through another pack's path -> 404 and the version unchanged.
  - **Cross-tenant:** a tenant-context token carrying the authority -> 403
    `platform_context_required` on each of rows 6-12 (the idempotency scope check or
    `RegulatoryCaller`; assert the code, not which).
- [ ] **Step 2: Implement** the controller (`@Suppress("LargeClass")` only if Detekt asks, with
  the `PlatformTenantController` comment).
- [ ] **Step 3: Run** `./gradlew test --tests '*PlatformRegulatoryPackVersionApi*'
  --tests '*IdempotentMutationDeclaration*' --tests '*ControllerErrorResponseRuleTests*'
  --tests '*RequestBodyValidationArchitectureTest*' --tests '*PermissionFreeReadRuleTests*'`.
  Expected: PASS.

## Task 7: Binding routes (rows 13-17)

**Files:** create `PlatformRegulatoryBindingController.kt`,
`PlatformRegulatoryBindingApiIntegrationTests.kt`.

**Interfaces:** `@RequestMapping(ApiPaths.Routes.PLATFORM_TENANT_REGULATORY_BINDINGS, version =
ApiPaths.VERSION)`, tag "Platform Tenant Regulatory Bindings", constructor
`(changes: TenantBindingChangeService, queries: RegulatoryBindingQueryService)`. Reads call
`queries.list` / `queries.get`. Mutations: `request` -> `RequestBindingChangeCommand(actor,
tenantId, packCode, effectiveFrom)`, 201 with `Location` to the detail; `approve` ->
`BindingDecisionCommand(actor, tenantId, bindingId)`; `reject` -> the same with `reason`. Each
mutation answers `queries.get(actor, tenantId, written.id).toResponse()` (decision J).

- [ ] **Step 1: Failing tests** (`XV`, 2063-2064; requester and checker are two seeded platform
  persons):
  - `initial binding of an unbound operating tenant`: owner-insert an `ACTIVE` `XV` tenant with
    business date 2063-03-01 and a fresh `XV` pack; POST without `effective_from` -> 201
    `PENDING_APPROVAL`, `regulatory_pack_code` echoed; approve by the checker -> `ACTIVE`,
    `effective_from` `01-03-2063`; GET list shows it; GET detail by id.
  - `a pack change ends the predecessor the day before` (tenant bound `ACTIVE` from 2063-01-01 to
    pack P1 by owner insert, business date 2063-06-01; request P2 from `01-01-2064`; approve; the
    list shows P1 `ENDED` to `31-12-2063` and P2 `ACTIVE` from `01-01-2064`).
  - `reject keeps the tenant on its pack` (reason required: without it 422
    `regulatory.binding_reason_invalid`; with it `REJECTED`, `decision_reason` echoed).
  - `status filter and pagination of the list` (`status=ACTIVE`, `size=1&page=1`).
  - **Refusal:** the requester approves -> 403 `regulatory.binding_checker_is_requester` with a
    committed `DENIED` row; a market not deployed or another market's pack -> 422 codes from #512;
    a second request while one is pending -> 409 `regulatory.binding_pending_exists`; a change
    dated on or before the business date -> 422 `regulatory.binding_effective_from_not_future`;
    unknown tenant -> 404 `regulatory.binding_tenant_not_found` on rows 13 and 15; the `PLATFORM`
    organisation's id on row 15 -> 409 `regulatory.binding_platform_organisation`; a token without
    the authority -> 403; with the authority and no grant -> named 403.
  - **Cross-tenant:** tenant A's binding id under tenant B's path -> 404
    `regulatory.binding_not_found` on rows 14, 16 and 17, and A's binding is unchanged; tenant B's
    list contains none of A's ids; a tenant-context token carrying the authorities -> 403
    `platform_context_required` on rows 13-17.
  - `a replayed request with the same Idempotency-Key creates one pending binding`.
- [ ] **Step 2: Implement** the controller.
- [ ] **Step 3: Run** `./gradlew test --tests '*PlatformRegulatoryBindingApi*'
  --tests '*TenantBindingChangeService*' --tests '*PermissionFreeReadRuleTests*'
  --tests '*ControllerErrorResponseRuleTests*'`. Expected: PASS.

## Task 8: The tenant profile route (row 18)

**Files:** create `TenantRegulatoryProfileController.kt`,
`TenantRegulatoryProfileApiIntegrationTests.kt`.

**Interfaces:** `@RequestMapping(ApiPaths.Routes.TENANT_REGULATORY_PROFILE, version =
ApiPaths.VERSION)`, tag "Tenant Regulatory Profile", constructor
`(profiles: RegulatoryProfileQueryService, codec: ApiJsonCodec)`, one `@GetMapping`
`@PreAuthorize("hasAuthority('${RegulatoryPermissions.POLICY_VIEW}')")` handler
`profile(): RegulatoryProfileResponse`; `@ApiResponse` 409 "The tenant has no binding in force on
its business date, or its pack has no version in force (`regulatory.binding_missing`,
`regulatory.pack_version_missing`)".

- [ ] **Step 1: Failing tests** (fixture tenants on seeded packs, Assumption 4):
  - `a Tanzanian tenant's profile offers English and Kiswahili, English by default`
    (`supported_languages` `["en","sw"]`, `default_language` `"en"`, `market_code` `TZ`,
    `pack.code` `TZ-TCDC-TIER3A`, `version.version_number` 1, `business_date` `dd-MM-yyyy`,
    `parameters` holds `supported_languages` with value `["en","sw"]`).
  - `a Kenyan tenant's profile offers English only` (`["en"]`, `"en"`, `KE-SASRA-NWDT`).
  - **Refusal:** an unbound `XV` tenant (owner-inserted `ACTIVE`, business date 2064-01-01, its
    member's token) -> 409 `regulatory.binding_missing`; a bound tenant whose fresh `XV` pack has
    no version -> 409 `regulatory.pack_version_missing`; a member without the authority -> 403; a
    token carrying the authority whose user has no grant in the tenant -> 403 naming
    `regulatory_policy.view`.
  - **Cross-tenant:** two tenants (TZ and KE), one admin each; each token sees only its own
    `organisation_id`, pack and languages; the TZ admin's user id with a token whose organisation
    is the KE tenant (no grant there) -> named 403, never the KE profile; a platform-context token
    -> 403 `tenant_context_required`.
- [ ] **Step 2: Implement** the controller.
- [ ] **Step 3: Run** `./gradlew test --tests '*TenantRegulatoryProfileApi*'
  --tests '*PermissionFreeReadRuleTests*' --tests '*TargetAwareReadGateRuleTests*'`.
  Expected: PASS.

## Task 9: Rule and OpenAPI contract tests

**Files:** create `RegulatoryOpenApiContractTests.kt`; no production change unless a rule fails.

- [ ] **Step 1: Contract test** (`@SpringBootTest`, MockMvc on `/v3/api-docs`, as
  `OpenApiWireNamingContractTests` does): `every regulatory path is published under v1` (the 11
  distinct paths of decision B exist with their methods); `each mutation documents the
  Idempotency-Key header`; `no regulatory route declares 401, 403 or 500 itself beyond the shared
  customizer's` (compare with a foundation route's shape); `the parameter value schema is free
  form` (`RegulatoryParameterResponse.value` has no `properties`); `the propose request caps
  parameters at 100` (`maxItems: 100` on `ProposePackVersionRequest.parameters`).
- [ ] **Step 2: Run the arch and rule suites named by the issue and CLAUDE.md**:
  `./gradlew test --tests '*PermissionFreeReadRuleTests*' --tests
  '*ControllerErrorResponseRuleTests*' --tests '*RequestBodyValidationArchitectureTest*'
  --tests '*OpenApiWireNamingContractTests*' --tests '*RegulatoryOpenApiContract*'
  --tests '*ModulithArchitectureTest*' --tests '*HexagonalArchitectureTest*'
  --tests '*ModuleDependencyRuleTests*' --tests '*RegulatoryPolicyBoundaryRuleTests*'
  --tests '*PackVersionWritePathRuleTests*' --tests '*MarketCodeLiteralRuleTests*'
  --tests '*IdentifierGenerationRuleTests*' --tests '*BianModuleMappingTests*'`.
  Expected: PASS. A failure is fixed in production code, never by an allowlist entry, unless the
  owner is asked first (PR body).

## Task 10: Documentation, smoke script, then the gate

**Files:** `docs/api/foundation-api.md`, `scripts/local-smoke.sh`, `CLAUDE.md`, ADR 0060,
`docs/database/regulatory-erd.md`, `docs/operations/tenant-provisioning.md`,
`docs/security/authorization-model.md`.

- [ ] **Step 1: `foundation-api.md`.** New sections after "Authority Limits (#508)":
  "Regulatory Packs (Platform, #513)", "Tenant Regulatory Bindings (Platform, #513)" and, after
  "Current Tenant", "Regulatory Profile (#513)". Each: the route table rows of decision B,
  permission, idempotency, pagination, the error codes (decision C), one request and one response
  example (snake_case, `dd-MM-yyyy`), the diff semantics (decision G), the language rule (W7:
  show a choice only when `supported_languages` has more than one entry) and the unbound answer
  (409). Note "no new rate-limit policy" with the three policies used.
- [ ] **Step 2: Smoke** `scripts/local-smoke.sh`, with real calls and status checks in the
  script's existing style (`curl -s -o ... -w '%{http_code}'`, `FAIL:` lines):
  - Tenant section (after the business-date readiness call, `BRANCH_CONTEXT_TOKEN`):
    `GET /api/v1/tenant/regulatory-profile`; accept 200 (print `default_language` and
    `supported_languages`) or 409 with code `regulatory.binding_missing` (the bootstrap tenant is
    unbound by ADR 0060 Q6 until an operator binds it); anything else fails.
  - Platform section (after the tenant onboarding block, `PLATFORM_CONTEXT_TOKEN`):
    `GET /api/v1/platform/regulatory-packs?market_code=TZ` (assert `total_items` is 2);
    the first item's versions, version 1's detail (assert a `supported_languages` parameter) and
    its diff (assert `against_version_id` is null);
    `POST /api/v1/platform/tenants/$ORGANISATION_ID/regulatory-bindings` with
    `{"regulatory_pack_code":"KE-SASRA-NWDT"}`: accept 201 or 409
    `regulatory.binding_pending_exists` (a rerun); then approving it as the same actor must be
    403 `regulatory.binding_checker_is_requester` (only one platform identity exists locally:
    reuse the script's NOTE wording); `GET .../regulatory-bindings?page=0&size=5`.
- [ ] **Step 3: `CLAUDE.md`.** In the module list and "Partly built": the routes of #513 exist
  (platform pack reads and version acts, the tenant binding routes, the tenant profile under
  `regulatory_policy.view`); remove "The change services have **no routes until #513**" and "the
  REST routes (#513)" from "Still planned"; keep #514 as planned. One sentence in "FSM / events" is
  not needed. Keep lines at most 100 characters.
- [ ] **Step 4: ADR 0060 and the ERD.** ADR status lines (around lines 29-34): #513 routes built,
  no decision changed. ERD: a new "As built (#513)" section listing decisions A-R in one line each,
  the test reservations (`XU`, `XV`, 2059-2064, regulator `R513`), the owner questions O1-O14,
  and replace "(**no routes: #513**)" and "route #513" mentions with the built route paths.
- [ ] **Step 5: Runbooks.** `tenant-provisioning.md`: the "Active and suspended tenants" binding
  steps now name `POST /api/v1/platform/tenants/{tenant_id}/regulatory-bindings` and its approve
  and reject. `authorization-model.md`: the route-to-permission rows of decision B.
- [ ] **Step 6: Gate.** `docker ps` answers; then `./gradlew qualityGate`. Then
  `./gradlew compileKotlin compileTestKotlin --rerun-tasks --no-build-cache --warning-mode all`
  and confirm no warning. Expected: BUILD SUCCESSFUL. Squash to the one commit (Global
  Constraints) and stop: the coordinator pushes and opens the PR.

---

## Review Focus (for the reviewer of each task and the final review)

1. **Acceptance criteria.** (a) `PermissionFreeReadRuleTests`, `ControllerErrorResponseRuleTests`
   and `RequestBodyValidationArchitectureTest` pass with **no new allowlist entry**. (b) Every
   route (18 rows) has a success, a refusal and a cross-tenant test; check the matrix row by row.
   (c) Languages: two for both TZ packs, one for both KE packs, from the snapshot, not from a
   literal.
2. **Gates.** Each GET handler calls one `@GatedRead`; each `@GatedRead` calls the guard first;
   mutation `@PreAuthorize` names only the mutation code; the tenant route takes the organisation
   from the context only.
3. **Isolation.** No route declares `SERIALIZABLE`; no regulatory
   `IdempotencyTransactionBoundary` exists; services unchanged apart from decision D and E.
4. **Pack scope.** A version id under another pack's path is 404 for reads and mutations, after
   the named 403, before any state is revealed.
5. **Wire contract.** snake_case everywhere (`OpenApiWireNamingContractTests`), `dd-MM-yyyy`
   dates, decimals as JSON strings, the 100 cap in both DTO and service.
6. **Test hygiene.** Only `XU`/`XV`, 2059-2064 and fixture tenants on seeded packs bound from
   today; no truncated UUIDv7; assertions narrowed to own ids; `XW` still absent from the test
   markets.
7. **Docs and smoke** match the code (paths, codes, examples), and the smoke script's checks are
   real HTTP calls with status assertions.

## Risks

- **`JsonNode` in springdoc.** If springdoc introspects `JsonNode` as a bean, the OpenAPI document
  gains camelCase properties and `OpenApiWireNamingContractTests` fails. Mitigation: the
  `@Schema(implementation = Any::class)` on every `JsonNode` field (Task 9 pins it).
- **The guard refactor (decision E)** touches three audited services. It is a mechanical
  replacement of one call by the same port call; the #509 and #512 suites are the regression net
  (Task 1 Step 6).
- **Fixture change** (`TenantAdminOrganisationFixture`'s market parameter) is used by many suites;
  the default keeps them on KE.
- **Shared-context pack lists.** Other classes add `XU`/`XV` packs to the same database; a list
  assertion that counts the market's packs is flaky. Assert own codes only.
- **The bootstrap tenant stays unbound** (ADR 0060 Q6): the smoke script tolerates the 409 and a
  pending request left by an earlier run.

## Owner Questions (options and recommendation; for the PR body)

- **O1. Profile of an unbound tenant.** (A) 409 `regulatory.binding_missing`, as W3 refuses
  (**recommended, built**). (B) 200 with null pack, version and languages. B invents a "no market"
  state W3 rules out, and a frontend would need a language default that W7 puts in the pack.
- **O2. Who reads a tenant's bindings.** (A) `regulatory_pack.view` in the platform organisation
  (**recommended, built**). (B) `tenant.view`. (C) Either binding mutation code. A keeps bindings
  with the packs they name; B widens to platform support staff.
- **O3. Binding paths.** (A) `/platform/tenants/{tenant_id}/regulatory-bindings`
  (**recommended, built**). (B) `/platform/regulatory-bindings?organisation_id=`. A matches the
  service, which acts per tenant, and needs no unbounded cross-tenant list.
- **O4. Version paths.** (A) Nested under the pack, the pack checked (404 on a mismatch;
  **recommended, built**, decision D). (B) Flat `/platform/regulatory-pack-versions/{id}`, no
  check needed. The issue places the routes under `/regulatory-packs`.
- **O5. Diff baseline.** (A) Default to the predecessor (latest approved or superseded start
  before the version's), `against` optional (**recommended, built**). (B) `against` required.
- **O6. Unpaginated bounded arrays** (a version's at most 100 parameters, a diff's at most the
  catalogue's keys). (A) Returned whole inside the resource (**recommended, built**). (B) Paged.
  CLAUDE.md's rule is about collections; these are parts of one resource with a hard cap.
- **O7. Show a scheduled pack change on the tenant profile?** (A) No (**recommended, built**); the
  tenant detail does not either. (B) Add `next_binding` (pack code, effective from).
- **O8. Which parameters the tenant sees.** (A) Every stored key of the version in force, with
  citations (**recommended, built**): W7 says the profile returns the policy, and citations are
  public law. (B) Only the languages and the identity facts.
- **O9. Rate limits.** (A) Reuse `platform-read`, `platform-command`, `tenant-read`
  (**recommended, built**: low-volume administrative routes). (B) A new `regulatory` policy id
  (an enum entry, properties, docs).
- **O10. Making the mutation services governed for `ReadGateRules`.** (A) Inject the permission
  port into the three services (**recommended, built**). (B) Allowlist them in
  `ReadGateRules.WEB_DEPENDENCY_ALLOWLIST`. A keeps the structural rule meaningful without a list.
- **O11. Isolation of the regulatory routes.** (A) `DEFAULT` (READ COMMITTED), no regulatory
  boundary (**recommended, built**; ERD #512 fix wave (d)). (B) A regulatory `SERIALIZABLE`
  boundary, which would turn the binding races into retries and needs the lock protocol re-proved.
- **O12. Profile date.** (A) The tenant's current business date only (**recommended, built**).
  (B) An `as_of` query parameter (a tenant could read a future pack before it binds; nothing needs
  it yet).
- **O13. Amend verb.** (A) `PATCH .../versions/{id}` with the whole parameter set
  (**recommended, built**, the tenant draft's verb). (B) `PUT .../versions/{id}/parameters`.
- **O14. A version's transition history.** (A) No route in #513 (**recommended**; the issue does
  not list it; `RegulatoryPackVersionTransitionLog` exists for a later one). (B) Add
  `GET .../versions/{id}/transitions`.
