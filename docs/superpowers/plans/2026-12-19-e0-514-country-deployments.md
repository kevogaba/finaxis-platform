# E0.13 (#514): Country Deployments And The Tenant-Segregation Suite Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`)
> syntax for tracking.

**Goal:** Make a per-country deployment safe to operate and prove tenant segregation every build,
as SASRA asks of a shared core system (ADR 0060 D8, D11, W6 step 4, Q13; SASRA draft 4.2.k):
(1) a start-up check that refuses to start while a live tenant's market is outside
`finaxis.deployment.markets`, with a separate binding check that warns first; (2) an automated
tenant-segregation suite, run by `qualityGate`, that tries every tenant-scoped route as tenant A
with tenant B's identifiers and fails on any cross-tenant read, write or data in a response,
proves data keys unusable across tenants and exports and reports scoped, and is itself proven by
a planted leak; (3) a generated segregation report for SASRA's annual test; (4) the runbook
`docs/operations/country-deployments.md`.

**Architecture:** **No migration, no table, no grant, no permission, no route** (issue: 0
migrations; decision A). Production code is small and lives in `regulatory`: the two check modes
join `DeploymentMarketsProperties`; `regulatory.application.deployment.DeploymentTenantReport`
(`@Service`) computes findings from a read-only port `DeploymentTenantStore`, implemented by
`regulatory.adapter.outbound.persistence.JooqDeploymentTenantStore` (jOOQ DSL); and
`regulatory.adapter.inbound.startup.DeploymentTenantStartupCheck` (`SmartInitializingSingleton`,
the `StoredTimeZoneStartupWarning` / `DatabaseApplicationRoleCheck` shape) logs or refuses. It runs
after Flyway and before the web server, the AMQP listeners and JobRunr start (they start in the
`SmartLifecycle` phase, after `afterSingletonsInstantiated`). Everything else is **test code** in a
new test-only package `com.finaxis.platform.segregation`: a machine-driven route inventory
(`RequestMappingHandlerMapping`, filtered to production handler classes, with parameters and body
schemas read from `/v3/api-docs`), registries whose completeness the build enforces, a seeder that
builds two real tenants with one row of every tenant resource kind, a probe engine with five
oracles, a planted-leak controller that proves the engine fails, data-key and auth probes, and a
report writer (`build/reports/tenant-segregation/`). The suite runs in one dedicated Spring context
(its own database), so it adds one context to the test JVM that runs it.

**Tech Stack:** Kotlin, Spring Boot Web MVC (path-segment API versioning), springdoc, Jackson 3
(`tools.jackson`), jOOQ, PostgreSQL 18, Spring Modulith, ArchUnit, JUnit 5 + kotlin.test, MockMvc,
`ApplicationContextRunner`, Testcontainers via `SharedTestContainers`, GitHub Actions (one
artifact step).

**Spec (read all before Task 1; the plan argues from them):**
- Issue #514 (`gh api repos/kevogaba/finaxis-platform/issues/514 --jq .body`); its acceptance
  criteria are binding: the suite runs in `qualityGate` and fails on a planted cross-tenant leak;
  the start-up check is tested both ways; the runbook is reviewed by the owner.
- `docs/adr/0060-regulatory-packs-and-market-policy.md`: D8 (and "As built (#512)"), D11, W6, Q6,
  Q13 (decision A and the #512 note), "Consequences" ("the segregation suite proves it each
  build").
- `docs/database/regulatory-erd.md`: "Column definitions for the #512 table", "As built (#512)"
  (decisions A, H, I; "Plan and code" > "Start-up"; owner question O7), "As built (#513)" (route
  table, "Tests and reservations"), "Cross-links" (#514 row).
- `docs/superpowers/plans/2026-12-18-e0-512-tenant-binding.md`, section "Q13 and the start-up
  guard" (the recommendation this plan builds).
- `CLAUDE.md`: "Configuration" (properties first, bean justified in KDoc and inventory), "Testing"
  (shared server, one context per configuration, owner DSL, `ProductionClasses.all`), "Security,
  rate limiting, logging, audit", "Static analysis & quality gates", "Pull requests and commits".
- `docs/development/test-performance.md`, `docs/development/configuration-properties.md`,
  `docs/operations/tenant-data-keys.md`, `docs/operations/coolify-deployment.md` ("Required
  environment variables", "Database roles"), `docs/operations/tenant-provisioning.md`.
- Code templates: `config/DatabaseApplicationRoleCheck.kt` and
  `DatabaseApplicationRoleProperties.kt` (FAIL/WARN/OFF, OFF touches nothing),
  `config/DatabaseApplicationRoleCheckIntegrationTests.kt`
  and `DatabaseApplicationRoleCheckOffTests.kt` (`ApplicationContextRunner`, startup failure),
  `config/ProductionDatabaseStartupTests.kt` (a Flyway-migrated scratch database),
  `lifecycle/adapter/inbound/startup/StoredTimeZoneStartupWarning.kt` and
  `lifecycle/application/StoredTimeZoneReport.kt` (counts and up to ten ids),
  `regulatory/config/DeploymentMarketsProperties.kt` and its tests,
  `regulatory/bindings/RegulatoryBindingTestSupport.kt` (owner inserts of organisation, business
  date, binding), `common/web/api/OpenApiWireNamingContractTests.kt` (reading `/v3/api-docs` and
  the handler mapping),
  `regulatory/adapter/inbound/web/TenantRegulatoryProfileApiIntegrationTests.kt`
  (`AppPrincipalAuthenticationToken` in MockMvc),
  `iam/adapter/inbound/web/AuthFlowIntegrationTests.kt`
  (JWT-authenticated auth routes), `lifecycle/TenantAdminOrganisationFixture.kt`,
  `common/datakeys/TenantDataCipherIntegrationTests.kt`,
  `common/web/idempotency/IdempotencyExactResponseIntegrationTests.kt` (a test-only controller,
  imported explicitly), `CapturedLogEvents.kt`, `architecture/ProductionClasses.kt`.

**Global Constraints:** see the section below; every task obeys it.

**Review Focus:** see the section at the end; the reviewer of each task reads it first.

---

## Decisions (advisor, on the owner's behalf; each goes in the PR body)

The letters A-R are local to #514. Each open choice is also an owner question (O1-O12); the
option built is the recommended one.

- **A. No migration, permission, route or production table change.** The check reads
  `organisation`, `business_date` and `organisation_regulatory_binding`, which exist (`V1`, `V65`).
  The report is test output, not an API. `ApplicationRolePrivilegesTests`, the permission catalogue
  and `HighRiskOperationAuditCoverageTests` are untouched. If an implementer finds a migration or
  permission "needed", stop and report it; do not add one.
- **B. What the market check refuses (O1, O11).** The tenant's market is
  `organisation.country_code` (every organisation has one; a binding's pack market equals it by the
  service rule, ERD #512 decision I). `PLATFORM` (`PlatformOrganisation.ID`, `ZZ`) is always
  exempt. A tenant outside the markets in a **live** status, `PROVISIONING`, `ACTIVE`, `SUSPENDED`
  or `DEPROVISIONING`, is the wrong database and **refuses** the start under `FAIL`. One in
  `DRAFT`, `PENDING_APPROVAL`, `REJECTED`, `DEPROVISIONED` or `ARCHIVED` is only **warned**
  (`WARN` line in every mode but `OFF`): a draft cannot go live outside the markets (create, amend,
  submit and approval re-check them, #512 decision I), and a terminated tenant is never served;
  its retained data is a residency matter for the operator (runbook), not a start refusal. This
  matches the issue ("an active tenant's market") and #512's recommendation, and narrows Q13's
  literal "any tenant" (recorded in the Q13 amendment, decision Q).
- **C. What the binding check reports (O2).** A tenant in `ACTIVE` or `SUSPENDED` (ERD #512
  decision H: the statuses an operator binds by hand) with **no binding in force on its current
  business date**: no `organisation_regulatory_binding` row in `ACTIVE` or `ENDED` whose
  `[effective_from, effective_to]` (inclusive, `effective_to` null = open) contains
  `business_date.current_business_date`; a tenant with no `business_date` row counts as unbound.
  `PLATFORM` is exempt. Default **`WARN`** (Q13 note, #512 O7): under Q6 an existing tenant is
  bound only through #513's route on a running application, so a `FAIL` default would stop the
  application that hosts that route (and every local and test context, whose bootstrap tenant is
  unbound). Raising it to `FAIL` is a later dated Q13 amendment once every tenant is bound.
- **D. Properties (properties first).** Two new fields on the existing
  `DeploymentMarketsProperties` (`finaxis.deployment.*`), each a new enum
  `regulatory.config.DeploymentCheckMode { FAIL, WARN, OFF }` (not `config`'s
  `DatabaseApplicationRoleProperties.Mode`: `regulatory` may not depend on `config`):
  `marketCheck` = `finaxis.deployment.market-check` (`${FINAXIS_DEPLOYMENT_MARKET_CHECK:FAIL}`) and
  `bindingCheck` = `finaxis.deployment.binding-check` (`${FINAXIS_DEPLOYMENT_BINDING_CHECK:WARN}`),
  both in `src/main/resources/application.yaml` under the existing `finaxis.deployment` block, with
  Kotlin defaults equal to them (so every existing `DeploymentMarketsProperties(listOf(...))` call
  compiles). No production-profile override. The check itself is a bean because no property can
  compare stored tenants with configuration; its KDoc says so and the inventory in
  `docs/development/configuration-properties.md` gains its row (Task 7).
- **E. Mechanics.** `DeploymentTenantStartupCheck.afterSingletonsInstantiated()`: with both modes
  `OFF` it returns before touching the report (a unit test proves the store is never called). The
  market half runs unless its mode is `OFF`, then the binding half unless its mode is `OFF`. A
  refusal is `check(false) { message }` (an `IllegalStateException`, which fails
  `SpringApplication.run`); `WARN` logs the same message at `ERROR` (market) or `WARN` (binding).
  **A `DataAccessException` while reading** refuses the start under that half's `FAIL` (message
  names the exception's simple class name only, never its message) and logs it under `WARN` (O10):
  the check is the proof that the database belongs to this deployment, and a database it cannot
  read at start is not one to serve from.
- **F. What the lines say (O4).** Each line names the property and its override, the served
  markets, counts per country code and status (for example `QM ACTIVE: 2`), up to **ten
  organisation ids** (sorted, the `StoredTimeZoneStartupWarning` precedent: ids are not personal
  data and let an operator act) and the runbook section
  (`docs/operations/country-deployments.md`, "Start-up checks"). Never a tenant code, a display
  or legal name, a registration number, an email or a URL.
- **G. The bootstrap tenant is not exempt (O3).** `FINAXIS-LOCAL` (`V3`, id
  `22222222-2222-2222-2222-222222222222`) is a live `KE` tenant in every database. In a Kenyan
  deployment it passes the market check and is reported unbound; in a deployment that does not
  serve `KE` (Tanzania) it **refuses the first start**. The runbook's onboarding procedure covers
  it: first start with `FINAXIS_DEPLOYMENT_MARKET_CHECK=WARN`, deprovision the bootstrap tenant
  through `POST /api/v1/platform/tenants/{tenant_id}/deprovision` (it then moves to a warned
  status), restart with the default `FAIL`. This also discharges the accounting readiness report's
  condition on bootstrap identities for that deployment. No code exemption: a permanent hole for a
  known, credentialed tenant is worse than one documented `WARN` start.
- **H. "Tested both ways" without a second platform JVM.** Unit tests drive the check with a fake
  store (each mode, each half, OFF never reads). The integration test migrates a **scratch
  database** on the shared server once per class (`ProductionDatabaseStartupTests`' Flyway call)
  and starts, per case, an `ApplicationContextRunner` holding only the check, the report, the jOOQ
  store, the properties and a `DSLContext` over that database as the application login role. It
  asserts `context.startupFailure` is null (starts) or carries the message (refused). The scratch
  database holds only `PLATFORM` and `FINAXIS-LOCAL` plus what the case plants, so codes never
  collide with other classes; planted markets are `QM` and `QN` (ISO 3166 user-assigned, used
  nowhere else; grep confirms in Task 1).
- **I. The suite's context.** One test configuration,
  `segregation.SegregationTestConfiguration` (`@TestConfiguration(proxyBeanMethods = false)`,
  importing `PostgresTestConfiguration` and, from Task 5, the planted controller), and every
  segregation class carries the same annotations:
  `@Import(SegregationTestConfiguration::class)`,
  `@SpringBootTest(properties = ["finaxis.rate-limit.enabled=false"])`, `@AutoConfigureMockMvc`,
  `@TestConstructor(autowireMode = ALL)`, so they share **one** cached context with its own
  database. Rate limiting is off because the suite sends ~600 requests from one principal and a
  `429` would mask a probe; segregation, not throttling, is under test.
- **J. The inventory is machine-driven.** Routes come from the `requestMappingHandlerMapping` bean:
  every `RequestMappingInfo` whose handler bean's user class is a **production class**
  (`ProductionClasses.all.contain(name)`), so test controllers in other suites never enter it and
  the planted controller enters only when asked. Scope by path pattern: `INFRASTRUCTURE` (not
  under `api/`), `AUTH` (`api/{version}/auth/**`), `PLATFORM` (`api/{version}/platform/**`),
  `TENANT` (every other `api/**`). Query parameters (name, required, `format: uuid`) and the
  request-body schema name and its `format: uuid` property paths come from `/v3/api-docs` (the
  wire names; `OpenApiWireNamingContractTests` keeps them snake_case). The only hand inputs are
  **registries the build checks for completeness and staleness** (decision K); a new route needs no
  edit unless it brings a new identifier, a new required parameter or a new body.
- **K. Registries (`segregation.SegregationRegistry`).** (1) `PATH_VARIABLE_KINDS`, keyed by
  `"<literal segment before the variable>/{var}"` first, then `"{var}"`, to a `PathKind`
  (`Resource(kind)` or `NotAnId(reason)`); (2) `QUERY_PARAMETER_KINDS`, a uuid query parameter's
  wire name to a `ResourceKind`; (3) `QUERY_SAMPLES`, a required non-uuid query parameter's wire
  name to a sample (placeholders `{{TODAY}}`, `{{TODAY_ISO}}`, `{{B_MARKER}}`);
  (4) `BODY_SAMPLES`, an OpenAPI request schema name to a JSON template whose uuid fields are
  `"{{KIND}}"` placeholders; (5) `NOT_EXERCISED`, route key to reason; (6)
  `INFRASTRUCTURE_ROUTES`, (7) `AUTH_ROUTES` (hand-probed), (8) `UNSEEDED_TENANT_TABLES` and
  (9) `DIGEST_EXEMPT_TABLES`, each table to a reason; (10) `MUST_SHOW_TENANT_DATA`, the export,
  report and list routes whose positive control is mandatory (decision L). A route key is
  `"<METHOD> <pattern>"`, for example `GET api/{version}/accounting/journals/{id}`. Rule tests fail
  on a missing entry (naming it and the registry to edit) and on an unused entry.
- **L. Five oracles.** For tenant A (caller) and tenant B (target), each a real `ACTIVE` tenant
  with its own administrator holding every `ACTIVE` `TENANT`-scope code:
  1. **Differential.** A request naming one of B's ids and the same request naming a fresh
     `uuidV7()` must answer the same status and the same body after normalisation (the probe value
     replaced by `<probe>`, JSON fields `request_id`, `instance`, `timestamp`, `trace_id`,
     `span_id` removed). "Refused identically to an unknown id."
  2. **Foreign data.** No response A receives contains any of B's ids (lower-case canonical) or B's
     marker text.
  3. **Positive control.** B's administrator, on a GET route with B's own ids, gets `2xx` (the
     probe's id is real and resolvable, so the differential is not vacuous); for a route in
     `MUST_SHOW_TENANT_DATA` B's own response contains B's data (an id or the marker), so the
     absence in A's response means something.
  4. **B untouched.** A digest of B's rows in every `public` table with an `organisation_id` column
     (and `organisation` by `id`), taken as the owner before and after the sweep, is unchanged;
     `md5(string_agg(t::text, '|' ORDER BY t::text))` and a row count per table. It catches a
     cross-tenant write through any route or store, whether or not a response shows it.
  5. **Platform routes refuse a tenant.** Every `PLATFORM` route called with A's tenant token
     answers `403`, or `400` with code `validation_failed`; any `2xx`, `404`, `409` or `422` means a
     platform service ran in a tenant context.
  A probe pair whose unknown-id answer is `400` (`validation_failed`, `invalid_parameter`), `403`
  (`forbidden`, or a context code), `405` or `415` is **not exercised**; it must be listed in
  `NOT_EXERCISED` with a reason, and an entry whose route is now exercised fails as stale.
- **M. Probes per tenant route.** Path probe (each resource path variable in turn = B's id, the
  others A's own); query probe (each uuid query parameter = B's id, the rest A's own); body probe
  (each uuid field of the body sample = B's id, the rest A's own); collection probe (every GET,
  with A's own ids: foreign-data oracle plus B's positive control). A mutation with no identifier
  anywhere is `CONTEXT_ONLY`: the organisation comes from the caller's context, nothing can name
  another tenant, and it is **not sent** (it would create A data for nothing); the report lists
  it. `NotAnId` path variables (a setting key, an entry number, a catalogue permission id) get the
  foreign-data oracle only.
- **N. Stores (O6).** No structural rule can prove an `organisation_id` predicate: jOOQ builds
  conditions at runtime, some SQL is hand-written text, and ArchUnit sees calls, not predicates. A
  store is proven where it is reachable, through the routes (oracles 1-3), and every cross-tenant
  write through any store is caught by oracle 4. The table ratchet makes it machine-driven: every
  `public` table with `organisation_id` must hold at least one row of B's after seeding, or be in
  `UNSEEDED_TENANT_TABLES` with a reason; a new tenant table fails the build until seeded or
  listed. A store no route reaches (jobs, the proof sweep) is outside the HTTP attack surface; the
  report says so. A reflective probe of every `(organisationId, id)` store-port method, a jOOQ
  execute listener and PostgreSQL row-level security are alternatives (O6).
- **O. Data keys.** `DataKeySegregationTests`: (1) an ArchUnit rule over `ProductionClasses.all`:
  the classes that depend on `TenantDataCipher` are exactly a pinned set, each with a probe or a
  reason (a new cipher user fails the build); (2) B's envelope does not decrypt in A's scope
  (`TenantDataDecryptionException`) and B's key is refused in A's scope
  (`TenantDataContextException`); (3) **transplant**: B's envelope, encrypted under B with the
  setting store's context for a catalogue key, planted by the owner into an
  `organisation_setting` row of A marked `is_sensitive = true`, then read as A through
  `GET /api/v1/tenant/settings/{key}`: not `2xx` and no plaintext in the body; the row is removed
  in `finally`. #505's `TenantDataCipherIntegrationTests` stay as they are; this class adds the
  through-the-route proof and the ratchet. No sensitive catalogue key exists yet, so (3) plants the
  row directly (the runbook's "dormant path").
- **P. The planted leak.** `segregation.planted.PlantedLeakController`, in **test sources only**,
  `@TestComponent` (excluded from component scanning) plus `@RestController`, imported by
  `SegregationTestConfiguration`, mapped under `/segregation-probe` with
  `version = ApiPaths.VERSION`, three deliberate leaks reading and writing `branch` **without** an
  organisation filter: `GET /branches/{branch_id}` (by-id read), `GET /branches` (collection) and
  `POST /branches/{branch_id}/rename` (write). `TenantSegregationSuiteTests` runs the same engine
  over exactly those routes and asserts it reports `DIFFERENTIAL_MISMATCH` and `FOREIGN_DATA` on
  the read, `FOREIGN_DATA` on the list, `DIFFERENTIAL_MISMATCH` and `TENANT_DATA_CHANGED`
  (`branch`) on the write, then restores B's branch name. An ArchUnit rule refuses any production
  class in `com.finaxis.platform.segregation..`.
- **R. The report (O7, O8).** `TenantSegregationSuiteTests` writes
  `build/reports/tenant-segregation/segregation-report.json` and `segregation-report.md` from the
  same run: generated at (UTC), git commit and a dirty flag (`git rev-parse HEAD`,
  `git status --porcelain`, five-second timeout, `unknown` on failure), the latest applied Flyway
  version, route counts by scope and probe kind, every tenant route with its probes and outcome,
  the not-exercised routes with reasons, the platform refusals, the per-table digest result (table
  name, B row count, unchanged), the data-key and auth classes (by name; their results are in the
  JUnit report beside it) and the planted-leak result. **No ids, markers, tenant codes, names or
  emails.** Not committed (`build/` is ignored). CI uploads the directory as an artifact from every
  test shard, `if: always()`, `if-no-files-found: ignore`, `retention-days: 90`; the annual SASRA
  test files the report of the release commit's CI run (runbook).
- **Q. Documents.** A dated **Q13 amendment** in ADR 0060 records B, C and G (the epic's rule: a
  design change amends ADR 0060 first; the binding half's `WARN` default departs from Q13's
  decision A text) and waits for the owner's confirmation (O2); the status gains "Built status
  (#514)"; the ERD gains "As built (#514)"; `CLAUDE.md`, `coolify-deployment.md`,
  `tenant-provisioning.md`, `tenant-data-keys.md` and `configuration-properties.md` gain their
  lines; the runbook is new. #515 stays planned everywhere.

## Conflicts between the issue and the code as built (each resolved here; PR body)

1. **"Active tenant" (issue) against "any tenant" (Q13 decision A).** Resolved by decision B (live
   statuses refuse, the rest warn) and recorded in the Q13 amendment.
2. **Q13 decision A refuses an unbound tenant; the ERD's #512 O7 recommends `WARN` first.**
   Resolved by decision C and the amendment; the owner confirms (O2). Until then the PR says the
   amendment is proposed.
3. **The bootstrap tenant is `KE`** (`V3`), so a Tanzania deployment refuses its first start under
   `FAIL`. Resolved by decision G (documented first start), not by code.
4. **"For every tenant-scoped route and store".** Every route is enumerated by machine; stores are
   proven where reachable and by the digest (decision N), not by a predicate rule, which cannot be
   built. Stated in the report and the ERD.
5. **"Data keys are unusable across tenants".** #505 already proves the cipher; the dormant
   sensitive-setting path has no catalogue key, so decision O plants the row by hand.
6. **"One deployment per country" against `finaxis.deployment.markets` being a list (D8 as built,
   `KE,TZ` locally).** The property stays a list (development and test serve both); the runbook
   requires exactly one market per production deployment, and the start line logs the served list
   (O5 offers enforcing it in the `production` profile).
7. **The issue's "Rules" allow one migration; the issue itself says 0.** None is needed (A).

## Assumptions (each recorded in the PR body)

1. **The base is #513's branch** (`claude/e0-513-regulatory-rest`, HEAD `c35a7cb`). Re-check
   `main` before the PR; with no migration a moved `main` needs only a rebase.
2. **Every application test context starts on a fresh database** holding only `PLATFORM` (`ZZ`)
   and `FINAXIS-LOCAL` (`KE`, `ACTIVE`, unbound): `SharedTestContainers` creates one per context
   (`docs/development/test-performance.md`). So the market check (`FAIL`) passes at every test
   context's start under the test markets (`KE` is listed) and the binding check logs one `WARN`.
   No test starts the full application on a database another test populated (grep in Task 1:
   `deployment.markets=` appears only in `DeploymentMarketsPropertiesTests`, whose context does not
   load the check).
3. **springdoc serves `/v3/api-docs` in the test profile** (the OpenAPI contract tests read it).
4. **MockMvc installs `RequestContexts`** from an `AppPrincipalAuthenticationToken`, as #513's
   tests rely on; auth routes need a JWT (`AuthFlowIntegrationTests`).
5. **The handler mapping's patterns carry the `api/{version}` prefix**
   (`ApiVersioningConfiguration`
   adds it); Task 2 prints a sample and adapts the scope rule if the prefix is absent.
6. **A real leak found by the suite is a security defect, not a registry entry.** The implementer
   stops, does not allowlist it, and reports the route and the finding to the coordinator, who
   decides the fix (it may need its own issue).

## Global Constraints (every task)

- Kotlin only; KDoc on every public class and function, production **and** test (Detekt);
  lines at most 100 characters (Markdown table rows excepted); no compiler or Gradle warning; no
  `@Suppress` without the owner's leave. Keep functions short and classes focused (Detekt's
  `LongMethod`, `CyclomaticComplexMethod`, `LargeClass`, `TooManyFunctions`): the engine is several
  small classes, not one.
- Production code stays in `regulatory` (decision A, D, E); the module descriptor needs no change
  (it already allows `jooq`; `config` and `iam` are not dependencies, so status names are local
  string constants and the mode enum is local).
- jOOQ DSL only in the new store (no hand-written SQL string); if one is unavoidable it qualifies
  `public.` tables and `pg_catalog.` functions (`RawSqlSchemaQualificationIntegrationTests`).
- Test code: ids from `uuidV7()`, never `UUID.randomUUID()` (the fixtures' existing uses are not
  copied) and never a truncated UUIDv7; owner writes through `IsolatedPostgresDatabase.ownerDsl`;
  every assertion on shared rows narrowed to the test's own ids; a test that changes a row it did
  not create restores it in `finally`.
- No new `@SpringBootTest` configuration other than the segregation one (decision I); no container
  declared as a `@Bean`.
- Do not edit `V1`-`V65`, generated jOOQ code, `ReadGateRules`' allowlists or any existing rule
  test's allowlist.
- One conventional commit for the PR: `feat(regulatory): country deployment checks and the
  tenant-segregation suite (#514)`; `./gradlew qualityGate` (Docker up: `docker ps`) before the
  push.

## File Map

Create (main, under `src/main/kotlin/com/finaxis/platform/regulatory/`):
- `config/DeploymentCheckMode.kt`
- `application/deployment/DeploymentTenantPorts.kt` (`DeploymentTenantStore`, the row and findings
  types)
- `application/deployment/DeploymentTenantReport.kt`
- `adapter/outbound/persistence/JooqDeploymentTenantStore.kt`
- `adapter/inbound/startup/DeploymentTenantStartupCheck.kt`

Modify (main): `regulatory/config/DeploymentMarketsProperties.kt`,
`src/main/resources/application.yaml`.

Create (test):
- `regulatory/application/deployment/DeploymentTenantReportTests.kt` (unit)
- `regulatory/adapter/inbound/startup/DeploymentTenantStartupCheckTests.kt` (unit)
- `regulatory/adapter/inbound/startup/DeploymentTenantStartupCheckIntegrationTests.kt`
- `regulatory/adapter/outbound/persistence/JooqDeploymentTenantStoreIntegrationTests.kt`
- `segregation/SegregationTestConfiguration.kt`, `SegregationRegistry.kt`, `RouteInventory.kt`,
  `OpenApiIndex.kt`, `RouteInventoryRuleTests.kt`
- `segregation/SegregationTenants.kt` (types, tokens, markers), `SegregationSeeder.kt`,
  `LifecycleResourceSeeder.kt`, `AccountingResourceSeeder.kt`,
  `SegregationSeederIntegrationTests.kt`
- `segregation/engine/ProbeRequestFactory.kt`, `ResponseNormaliser.kt`, `ProbeEngine.kt`,
  `TenantDataDigest.kt`, `SegregationFindings.kt`, `SegregationReportWriter.kt`
- `segregation/planted/PlantedLeakController.kt`
- `segregation/TenantSegregationSuiteTests.kt`, `AuthRouteSegregationTests.kt`,
  `DataKeySegregationTests.kt`, `SegregationPackageRuleTests.kt`

Modify (test): `regulatory/config/DeploymentMarketsPropertiesTests.kt`.

Docs and CI (Task 7): `docs/operations/country-deployments.md` (new), ADR 0060, the ERD,
`CLAUDE.md`, `docs/development/configuration-properties.md`,
`docs/operations/coolify-deployment.md`,
`docs/operations/tenant-provisioning.md`, `docs/operations/tenant-data-keys.md`,
`docs/development/test-performance.md` (one paragraph),
`.github/workflows/static-analysis-and-tests.yml`.

---

## Adjustments from reviews (apply to the tasks below; they override the task text)

1. **Rate limiting stays ON in the segregation context** (Task 2 as built, advisor decision on the
   owner's behalf). `finaxis.rate-limit.enabled=false` does not boot (`SecurityConfiguration`
   requires the `RateLimitFilter` bean, which exists only while the limiter is on). The
   `@SegregationTest` meta-annotation raises the capacity and refill of all 8 policies instead.
   Wherever this plan says "rate limiting off", read "capacities raised". A rule test (Task 4
   Part 0) asserts every `RateLimitPolicyId` is raised.
2. **Route keys keep the real leading slash**: a key is `"<METHOD> <pattern>"` where the pattern
   starts with the slash, the `api` segment and the `{version}` segment (the plan prints it without
   the first slash only because a docs rule scans markdown). Registries, `MUST_SHOW_TENANT_DATA`
   and Task 6's expected lines use the keys exactly as `RouteInventory` prints them.
3. `organisation_id` was dropped from `QUERY_PARAMETER_KINDS` (only a platform route takes it).
4. `entity_id` maps to a GL account on the audit routes (a coverage limit: the audit probe covers
   GL-account entities only); `ConfigurationChangeController` also takes `entity_id`: give it a
   route-specific override key `"<route key>|<param>"` looked up before the bare name, pointing at
   a regulatory kind, and document the limit in the KDoc.
5. The inventory covers MVC routes only: the RFC 9728 well-known route (a filter) and actuator
   routes are outside it, so `INFRASTRUCTURE_ROUTES` being empty proves nothing about them (say
   so in its KDoc and in the Task 7 runbook).
6. Task 7 runbook: after deprovisioning the bootstrap tenant, wait for `DEPROVISIONED` (a
   `DEPROVISIONING` tenant counts as live) before restarting under `FAIL`.
7. **Out of scope, found on the way (PR body and final report, not fixed here):**
   `FINAXIS_RATE_LIMIT_ENABLED=false` is documented but the application cannot start with it
   (missing `RateLimitFilter` bean); and `ExchangeRateController` publishes its `@ModelAttribute
   filters` as a required `filters` query parameter in OpenAPI (`@ParameterObject` is missing).

---

## Task 1: The start-up checks (properties, report, store, check) tested both ways

**Files:** create `config/DeploymentCheckMode.kt`,
`application/deployment/DeploymentTenantPorts.kt`,
`application/deployment/DeploymentTenantReport.kt`,
`adapter/outbound/persistence/JooqDeploymentTenantStore.kt`,
`adapter/inbound/startup/DeploymentTenantStartupCheck.kt`; modify
`DeploymentMarketsProperties.kt`, `application.yaml`, `DeploymentMarketsPropertiesTests.kt`;
create the four test classes of the file map's first block.

**Interfaces:**

```kotlin
// regulatory.config
/** What a deployment start-up check does with what it finds (ADR 0060 D8, Q13; #514). */
enum class DeploymentCheckMode { FAIL, WARN, OFF }   // one KDoc line per constant

// DeploymentMarketsProperties gains (after `markets`, with KDoc):
val marketCheck: DeploymentCheckMode = DeploymentCheckMode.FAIL,
val bindingCheck: DeploymentCheckMode = DeploymentCheckMode.WARN,

// regulatory.application.deployment (DeploymentTenantPorts.kt)
/** Tenants of one country in one status that the market check found. */
data class TenantGroup(val countryCode: String, val status: String, val count: Long)

/** Read-only queries of the deployment checks (#514). Every query excludes `PLATFORM`. */
interface DeploymentTenantStore {
    /** Tenants whose `country_code` is not in [markets], counted by country and status. */
    fun countOutside(markets: Set<String>): List<TenantGroup>
    /** Up to [limit] ids, ascending, of tenants outside [markets] in one of [statuses]. */
    fun sampleOutside(markets: Set<String>, statuses: Set<String>, limit: Int): List<UUID>
    /** How many tenants in [statuses] have no binding in force on their business date. */
    fun countUnbound(statuses: Set<String>): Long
    /** Up to [limit] ids, ascending, of those tenants. */
    fun sampleUnbound(statuses: Set<String>, limit: Int): List<UUID>
}

/** What the market check found: groups that refuse, groups that only warn, sample ids. */
data class MarketFindings(
    val refused: List<TenantGroup>, val refusedSample: List<UUID>,
    val warned: List<TenantGroup>, val warnedSample: List<UUID>,
)
/** What the binding check found. */
data class BindingFindings(val unbound: Long, val sample: List<UUID>)

// DeploymentTenantReport (@Service): constructor(store, properties: DeploymentMarketsProperties)
fun markets(): MarketFindings   // splits countOutside by LIVE_STATUSES
fun bindings(): BindingFindings // BOUND_STATUSES
companion: LIVE_STATUSES = setOf("PROVISIONING", "ACTIVE", "SUSPENDED", "DEPROVISIONING"),
           BOUND_STATUSES = setOf("ACTIVE", "SUSPENDED"), SAMPLE_SIZE = 10

// DeploymentTenantStartupCheck (@Component, SmartInitializingSingleton):
// constructor(report: DeploymentTenantReport, properties: DeploymentMarketsProperties)
```

(Format the signatures one parameter per line in real code.)

- [ ] **Step 1: Hygiene grep.** `grep -rn '"QM"\|"QN"' src` answers nothing;
  `grep -rn 'deployment.markets=' src/test` answers only `DeploymentMarketsPropertiesTests`
  (Assumption 2). If either differs, stop and report.
- [ ] **Step 2: Properties.** Add the enum and the two fields (decision D) with KDoc naming the
  property, the environment variable and the default; update the class KDoc ("#514 adds the
  start-up check" becomes a description of the three properties). `application.yaml`, under
  `finaxis.deployment`, after `markets`, with a comment each:
  `market-check: ${FINAXIS_DEPLOYMENT_MARKET_CHECK:FAIL}` and
  `binding-check: ${FINAXIS_DEPLOYMENT_BINDING_CHECK:WARN}`. Add to
  `DeploymentMarketsPropertiesTests`: `the checks default to FAIL for the market and WARN for the
  binding` (constructor defaults and `context(BASE_LOCATION)`), `the environment overrides each
  check` (`context(BASE_LOCATION, "finaxis.deployment.market-check=WARN",
  "finaxis.deployment.binding-check=FAIL")`), `an unknown mode is refused` (`...=MAYBE` fails the
  start and the causes name `market-check` or `marketCheck`).
- [ ] **Step 3: Store.** `JooqDeploymentTenantStore` (`@Component`), jOOQ DSL over `ORGANISATION`,
  `BUSINESS_DATE`, `ORGANISATION_REGULATORY_BINDING`; every query has
  `ORGANISATION.ID.ne(PlatformOrganisation.ID)`. `countOutside`: `select country_code, status,
  count(*) ... where country_code not in (:markets) group by 1, 2 order by 1, 2`. `sampleOutside`:
  `... and status in (:statuses) order by id limit :limit`. Unbound: organisations in `statuses`
  left-joined to `business_date` on `organisation_id`, filtered by `notExists(select 1 from binding
  b where b.organisation_id = o.id and b.status in ('ACTIVE','ENDED') and bd.current_business_date
  is not null and b.effective_from <= bd.current_business_date and (b.effective_to is null or
  b.effective_to >= bd.current_business_date))`. No transaction annotation needed (single reads);
  KDoc says it reads no tenant text.
- [ ] **Step 4: Store test** `JooqDeploymentTenantStoreIntegrationTests`
  (`@Import(PostgresTestConfiguration::class) @SpringBootTest`, owner inserts through
  `RegulatoryBindingTestSupport(dsl, database.ownerDsl)`; markets `QM`, `QN` only):
  `countOutside counts each country and status once` (three `QM` `ACTIVE`, one `QM` `ARCHIVED`:
  the `QM` groups are exactly `ACTIVE 3`, `ARCHIVED 1`, with markets = every country in the
  context database except `QM` read first by the test, so the result is exact; assert only the
  `QM` groups); `the platform organisation is never counted` (markets = the
  context's distinct countries minus `ZZ`: no `ZZ` group); `sampleOutside is ascending, bounded and
  filtered by status`; `an active tenant with a binding in force is bound` (business date
  2026-06-01, `ACTIVE` binding from 2026-01-01 open-ended to a pack inserted with
  `insertPack("QM")`);
  `a binding that ended before the business date leaves the tenant unbound`; `a tenant without a
  business date is unbound`; `a pending binding does not bind`. Assert unbound results by
  membership of own ids in `sampleUnbound(statuses, 10_000)`, never by the count.
- [ ] **Step 5: Report and its unit test.** `DeploymentTenantReport` per the interface.
  `DeploymentTenantReportTests` (fake store in the test file): `live statuses refuse and the rest
  warn` (groups `ACTIVE`, `SUSPENDED`, `PROVISIONING`, `DEPROVISIONING` in `refused`; `DRAFT`,
  `PENDING_APPROVAL`, `REJECTED`, `DEPROVISIONED`, `ARCHIVED` in `warned`), `the store is asked
  for the configured markets and the live statuses`, `bindings asks for ACTIVE and SUSPENDED with
  a sample of ten`.
- [ ] **Step 6: The check.** `DeploymentTenantStartupCheck` per decisions E and F. KDoc: why it
  is a bean (no Spring Boot, Flyway or HikariCP property compares stored tenants with
  configuration), when it runs (after Flyway, before the web server, listeners and jobs), the
  modes, what the lines carry and never carry, the runbook section. Message templates (exact
  wording is the implementer's; these fragments are asserted):
  market refusal: `"... outside finaxis.deployment.markets [<sorted list>]: <CC STATUS: n, ...>;
  first ids <ids>. ... docs/operations/country-deployments.md, \"Start-up checks\".
  finaxis.deployment.market-check=WARN or OFF overrides this check."`; market warning (terminal
  or draft): same counts, "not served; their retained data is still in this database";
  binding: `"<n> active or suspended tenant(s) have no regulatory binding in force on their
  business date; first ids <ids>. Bind each ... (POST /api/v1/platform/tenants/{tenant_id}/
  regulatory-bindings) ... finaxis.deployment.binding-check ..."`.
- [ ] **Step 7: Unit test** `DeploymentTenantStartupCheckTests` (fake store, `ListAppender` on the
  check's logger, as `StoredTimeZoneStartupWarningTests` does): `both OFF never reads the store`;
  `a clean deployment starts silently`; `FAIL refuses a live tenant outside the markets and the
  message names the override, the counts and the runbook`; `WARN logs the same at ERROR and
  returns`; `a warned-only tenant never refuses`; `the binding half warns by default and refuses
  under FAIL`; `a database error refuses under FAIL with the class name only` (the fake throws
  `DataAccessResourceFailureException("secret-text")`; the message contains
  `DataAccessResourceFailureException` and not `secret-text`); `a database error under WARN is
  logged and the start goes on`; `no line carries a tenant code or name` (fake ids only; assert no
  `FINAXIS-LOCAL`).
- [ ] **Step 8: Both ways, integration** `DeploymentTenantStartupCheckIntegrationTests`
  (no Spring context of its own; `@TestInstance(PER_CLASS)`; `@BeforeAll` creates
  `SharedTestContainers.newDatabase()` and migrates it with Flyway exactly as
  `ProductionDatabaseStartupTests.migratedDatabase` does; `@AfterAll` closes it). Each case plants
  with `RegulatoryBindingTestSupport(appDsl, scratch.ownerDsl)` (or plain owner inserts), runs, and
  removes what it planted in `finally`. The runner:
  `ApplicationContextRunner().withUserConfiguration(DeploymentCheckOnly::class.java)
  .withBean(DSLContext::class.java, { DSL.using(DriverManagerDataSource(scratch.jdbcUrl,
  scratch.username, scratch.password), SQLDialect.POSTGRES) })
  .withPropertyValues("finaxis.deployment.markets=...", ...)`, where `DeploymentCheckOnly` is a
  non-`@Configuration` class with
  `@EnableConfigurationProperties(DeploymentMarketsProperties::class)`
  and `@Import(DeploymentTenantStartupCheck::class, DeploymentTenantReport::class,
  JooqDeploymentTenantStore::class)` (the `CheckOnly` pattern; a KDoc says why it is not a
  `@Configuration`). Cases:
  1. `a deployment that serves the bootstrap tenant's market starts` (`markets=KE`):
     `startupFailure` null.
  2. `a deployment that does not serve a live tenant's market refuses to start` (`markets=QM`, the
     bootstrap `KE` tenant is live): failure chain contains `market-check`, `KE ACTIVE: 1`,
     `country-deployments.md`; does not contain `FINAXIS-LOCAL` or `Finaxis Local`.
  3. `WARN starts the same deployment` and `OFF starts it`.
  4. `a deprovisioned tenant outside the markets does not refuse the start` (plant a `QN`
     `DEPROVISIONED` organisation; `markets=KE`): starts.
  5. `the unbound bootstrap tenant warns by default` (`markets=KE`): starts; and
     `binding-check FAIL refuses while it is unbound` (failure names `binding-check`).
  6. `binding-check FAIL starts once every live tenant is bound`: plant a business date (if
     `FINAXIS-LOCAL` has none in the scratch database, insert one; read first) and an `ACTIVE`
     binding of `FINAXIS-LOCAL` to the seeded `KE-SASRA-NWDT` pack (id read by code from
     `regulatory_pack`) from that date; `markets=KE`, `binding-check=FAIL`: starts. Delete the
     binding (and the business date if planted) in `finally`.
  These six are "tested both ways" (acceptance criterion 2): each half is shown to refuse and to
  start.
- [ ] **Step 9: Run** `./gradlew test --tests '*DeploymentMarketsProperties*' --tests
  '*DeploymentTenant*' --tests '*JooqDeploymentTenantStore*' --tests '*HexagonalArchitectureTest*'
  --tests '*ModulithArchitectureTest*' --tests '*MarketCodeLiteralRuleTests*'
  --tests '*RegulatoryPolicyBoundaryRuleTests*' --tests '*PlatformApplicationTests*'`.
  Expected: PASS, and `PlatformApplicationTests`' context logs one binding `WARN` and no refusal.

## Task 2: The segregation context, route inventory and registries

**Files:** create `segregation/SegregationTestConfiguration.kt`, `SegregationRegistry.kt`,
`RouteInventory.kt`, `OpenApiIndex.kt`, `RouteInventoryRuleTests.kt`.

**Interfaces:**

```kotlin
/** Where a route sits, by its path (decision J). */
enum class RouteScope { TENANT, PLATFORM, AUTH, INFRASTRUCTURE }

/** One handler method and HTTP method; [key] is `"<METHOD> <pattern>"`. */
data class RouteInfo(
    val method: HttpMethod, val pattern: String, val handler: String, // "Class#method"
    val scope: RouteScope, val pathVariables: List<String>,
) { val key: String get() = "${method.name()} $pattern" }

object SegregationRouteInventory {
    /** Every route of [mapping] whose handler's user class passes [include], sorted by key. */
    fun collect(mapping: RequestMappingHandlerMapping, include: (Class<*>) -> Boolean):
        List<RouteInfo>
    /** The production filter: `ProductionClasses.all.contain(type.name)`. */
    val production: (Class<*>) -> Boolean
}

/** A query parameter as the OpenAPI document publishes it. */
data class QueryParameter(val name: String, val required: Boolean, val uuid: Boolean)
/** What the document says about one operation. */
data class OperationInfo(
    val queryParameters: List<QueryParameter>,
    val bodySchema: String?,           // component name of the JSON request body, if any
    val bodyRequired: Boolean,
    val bodyUuidPaths: List<String>,   // e.g. "role_id", "lines[].gl_account_id"
)
class OpenApiIndex(document: JsonNode) {
    /** The operation of [route] (`{version}` replaced by `v1`), or fails naming the route. */
    fun operation(route: RouteInfo): OperationInfo
    companion object { fun load(mockMvc: MockMvc, codec: ApiJsonCodec): OpenApiIndex }
}

/** A tenant resource the seeder creates once per tenant (decision K). */
enum class ResourceKind {
    ORGANISATION, BRANCH, USER, MEMBERSHIP, ROLE, ROLE_PERMISSION, ROLE_ASSIGNMENT,
    BRANCH_ASSIGNMENT, CLOSURE, AUTHORITY_LIMIT, AUDIT_EVENT, GL_ACCOUNT, CONTROL_ACCOUNT,
    FISCAL_YEAR, FISCAL_PERIOD, CLOSE_REQUEST, POSTING_RULE, POSTING_RULE_VERSION,
    MANUAL_JOURNAL, JOURNAL, RECONCILIATION_RUN, EXCHANGE_RATE, EXCHANGE_RATE_TOLERANCE,
    BALANCE_WATCH_THRESHOLD, FX_REVALUATION_RUN,
}
sealed interface PathKind {
    data class Resource(val kind: ResourceKind) : PathKind
    data class NotAnId(val reason: String) : PathKind
}
object SegregationRegistry { /* the ten maps and sets of decision K */ }
```

`collect`: for each `(info, handlerMethod)` of `mapping.handlerMethods`, the user class is
`ClassUtils.getUserClass(handlerMethod.beanType)`; patterns from
`info.pathPatternsCondition!!.patternValues`; methods from `info.methodsCondition.methods`; the
path variables are the `{name}` tokens of the pattern other than `version`. Scope: pattern not
starting `api/` -> `INFRASTRUCTURE`; then `api/{version}/auth` -> `AUTH`;
`api/{version}/platform` -> `PLATFORM`; else `TENANT`. `OpenApiIndex` follows `$ref`s into
`components.schemas` (objects, arrays as `[]`, nested objects) to list `format: uuid` paths.

Seed the registry with what is known today (the rule tests then name what is missing):

| `PATH_VARIABLE_KINDS` key | Kind |
| --- | --- |
| `gl-accounts/{id}` | `GL_ACCOUNT` (also `reports/gl-accounts/{id}/ledger`) |
| `control-accounts/{id}` | `CONTROL_ACCOUNT` |
| `exchange-rates/{id}` | `EXCHANGE_RATE` |
| `exchange-rate-tolerances/{id}` | `EXCHANGE_RATE_TOLERANCE` |
| `balance-watch-thresholds/{id}` | `BALANCE_WATCH_THRESHOLD` |
| `fiscal-years/{id}` | `FISCAL_YEAR` |
| `fiscal-periods/{id}` | `FISCAL_PERIOD` |
| `fiscal-period-close-requests/{id}` | `CLOSE_REQUEST` |
| `journals/{id}` | `JOURNAL` |
| `manual-journals/{id}` | `MANUAL_JOURNAL` |
| `posting-rules/{id}` | `POSTING_RULE` |
| `posting-rule-versions/{id}` | `POSTING_RULE_VERSION` |
| `reconciliation-runs/{id}` | `RECONCILIATION_RUN` |
| `fx-revaluations/{id}` | `FX_REVALUATION_RUN` |
| `role-assignments/{assignment_id}` | `ROLE_ASSIGNMENT` |
| `branch-assignments/{assignment_id}` | `BRANCH_ASSIGNMENT` |
| `{branch_id}` | `BRANCH` |
| `{membership_id}` | `MEMBERSHIP` |
| `{user_id}` | `USER` |
| `{role_id}` | `ROLE` |
| `{role_permission_id}` | `ROLE_PERMISSION` |
| `{closure_id}` | `CLOSURE` |
| `{limit_id}` | `AUTHORITY_LIMIT` |
| `{event_id}` | `AUDIT_EVENT` |
| `{key}` | `NotAnId("a catalogue setting key; the organisation is the caller's context")` |
| `{entry_number}` | `NotAnId("numbers repeat per tenant; the foreign-data oracle applies")` |
| `{permission_id}` | `NotAnId("the permission catalogue is platform reference data")` |

`QUERY_PARAMETER_KINDS` starts with `branch_id` -> `BRANCH`, `account_id` and `root_account_id`
-> `GL_ACCOUNT`, `fiscal_period_id` -> `FISCAL_PERIOD`, `fiscal_year_id` -> `FISCAL_YEAR`,
`role_id` -> `ROLE`, `user_id`, `subject_user_id` and `actor_id` -> `USER`, `entity_id` ->
`GL_ACCOUNT`, `organisation_id` -> `ORGANISATION`; correct each against the document. `AUTH_ROUTES`
is the five auth routes (`GET .../auth/me`, `GET .../auth/organisations`, `GET .../auth/branches`,
`POST .../auth/select-organisation`, `POST .../auth/select-branch`; confirm by printing).
`INFRASTRUCTURE_ROUTES` is what the inventory prints outside `api/` (springdoc's `/v3/api-docs*`,
`/error`, ...). `BODY_SAMPLES`, `NOT_EXERCISED`, `UNSEEDED_TENANT_TABLES`,
`DIGEST_EXEMPT_TABLES` and `MUST_SHOW_TENANT_DATA` start empty (Tasks 5-6 fill them).

- [ ] **Step 1: Configuration** per decision I (Task 5 adds the planted controller's import).
- [ ] **Step 2: Inventory and index**, then **print** once (a temporary `println` in a scratch test,
  removed before the commit) the route count per scope and the tenant keys, and fix the registry.
- [ ] **Step 3: Rule tests** `RouteInventoryRuleTests` (segregation context; constructor-injected
  `MockMvc`, `ApiJsonCodec` and `@Qualifier("requestMappingHandlerMapping")
  RequestMappingHandlerMapping`):
  `every production controller contributes a route` (each class in `ProductionClasses.all`
  annotated `@RestController` has at least one route in the inventory);
  `every route outside the API is a known infrastructure route` (equality with
  `INFRASTRUCTURE_ROUTES`); `the auth routes are the hand-probed set` (equality with
  `AUTH_ROUTES`); `every tenant path variable has a kind`; `every uuid query parameter of a tenant
  route has a kind`; `every required non-uuid query parameter of a tenant route has a sample`;
  `every path-variable and query-parameter entry is used` (stale entries fail); `every tenant route
  has an OpenAPI operation`. Each failure message lists the offenders as route key -> missing key
  and names the registry map to edit.
- [ ] **Step 4: Run** `./gradlew test --tests '*RouteInventoryRuleTests*'`. Expected: PASS.

## Task 3: Two tenants and the lifecycle, IAM and regulatory resources

**Files:** create `segregation/SegregationTenants.kt`, `SegregationSeeder.kt`,
`LifecycleResourceSeeder.kt`, `SegregationSeederIntegrationTests.kt`.

**Interfaces:**

```kotlin
/** One seeded tenant: its administrator, one id per kind, and its marker text. */
data class SegregationTenant(
    val organisationId: UUID, val adminUserId: UUID, val adminMembershipId: UUID,
    val adminSubject: String, val marker: String, // "SEGA<base36>" or "SEGB<base36>"
    val ids: Map<ResourceKind, UUID>,
    val values: Map<String, String>,              // e.g. "entry_number" -> "JE-1"
) { fun id(kind: ResourceKind): UUID; val allIds: Set<UUID> }

/** The pair every segregation class probes: A acts, B is the target. */
data class SegregationTenants(val a: SegregationTenant, val b: SegregationTenant) {
    /** A's administrator token: every ACTIVE TENANT-scope code, no branch. */
    fun tokenOf(tenant: SegregationTenant, codes: Set<String>): AppPrincipalAuthenticationToken
}

/** Seeds the pair once per context and caches it (the context is shared, decision I). */
@Component-free class SegregationSeeder(/* beans it needs */) {
    fun tenants(): SegregationTenants   // synchronized, lazy, seeds on first call
}
```

The seeder lives in test sources as a plain class built by the test classes from injected beans
(a companion-level cache keyed by the `DSLContext` instance, so every segregation class in the
context reuses one pair). Markers come from a process-wide `AtomicLong` seeded from
`System.currentTimeMillis()`, base 36, upper case; never a truncated UUIDv7.

- [ ] **Step 1: Tenants.** Each tenant: a fresh administrator user (as
  `TenantAdminOrganisationFixtureTests` creates one), then
  `TenantAdminOrganisationFixture.createActiveOrganisation("<marker>", adminId,
  TenantMarket.KENYA)` (seeded `KE-SASRA-NWDT` pack, bound from today, business date, data key,
  head office, seeded roles). Set the organisation's display name to contain the marker if the
  fixture's label does not already put it there. Read the admin's membership id and keycloak subject
  with the owner DSL. The token's codes: `select code from permission where status = 'ACTIVE' and
  grant_scope = 'TENANT'`.
- [ ] **Step 2: Lifecycle and IAM kinds** (`LifecycleResourceSeeder`): `ORGANISATION` (the org),
  `BRANCH` (the head office), `USER` and `MEMBERSHIP` (the admin's), `ROLE` (the tenant's
  `TENANT_ADMIN` role), `ROLE_PERMISSION` (one `role_permission` row of that role),
  `ROLE_ASSIGNMENT` (the admin's `user_role_assignment`), `BRANCH_ASSIGNMENT` (assign the admin to
  the head office through the branch-assignment service as the admin, or insert the row as the
  owner per `V1` if the service refuses a self-assignment; the admin holds `user.assign_self`),
  `CLOSURE` (a `PENDING` business-calendar closure proposed through its service as the admin, dated
  inside the next month, reason containing the marker), `AUTHORITY_LIMIT` (a `PENDING` limit
  proposed through its service), `AUDIT_EVENT` (any `audit_event` id of the organisation, read after
  the above). Every service call runs inside `RequestContexts.with(RequestContext(tenant =
  TenantContext(org), ...))` exactly as the existing service-level tests of that service do (find
  one with `grep -rln '<ServiceName>' src/test`).
- [ ] **Step 3: Test** `SegregationSeederIntegrationTests` (segregation context):
  `each tenant has one id per lifecycle kind and each row belongs to it` (a `KIND_TABLE` map in the
  test: kind -> table and organisation column; `USER` is checked through its membership);
  `the two tenants share no id`; `the markers differ and appear in their own organisation's
  display name`; `seeding twice in one context returns the same pair`. (Task 4 extends the first
  test to the accounting kinds.)
- [ ] **Step 4: Run** `./gradlew test --tests '*SegregationSeeder*' --tests
  '*RouteInventoryRuleTests*'`. Expected: PASS.

## Task 4: The accounting resources

**Files:** create `segregation/AccountingResourceSeeder.kt`; modify `SegregationSeeder.kt`,
`SegregationSeederIntegrationTests.kt`.

For each kind, **prefer the application service as the tenant's administrator** inside the
accounting request context (copy the call shape from the named fixture); where the service needs a
second actor, a sub-ledger provider or an engine path the context lacks, **insert the row as the
owner**, satisfying every CHECK of its migration (read it), and say so in a one-line comment.

| Kind | Table | Suggested way (template) |
| --- | --- | --- |
| `FISCAL_YEAR`, `FISCAL_PERIOD` | `accounting_fiscal_year`, `accounting_fiscal_period` | the period covering the business date: as `PostingTenantFixture.openPeriodCovering` / `ManualJournalFixture.openPeriodCovering` |
| `GL_ACCOUNT` | `gl_account` | an `ACTIVE` postable `ASSET` account and a second one, names containing the marker: as `ManualJournalFixture.manualAccount` |
| `CONTROL_ACCOUNT` | `gl_account` | as `JournalSchemaFixture.insertControlAccount`, adapted to the tenant |
| `JOURNAL` | `journal_entry`, `journal_line`, `posting_request` | one balanced journal between the two accounts through the engine (`PostingTenantFixture.post` shape) or `JournalSchemaFixture.insertBalancedJournal` in one transaction; record its entry number in `values["entry_number"]`; narrative contains the marker |
| `MANUAL_JOURNAL` | `manual_journal` | a `DRAFT` through `ManualJournalService.create` (`ManualJournalFixture.create`) |
| `POSTING_RULE`, `POSTING_RULE_VERSION` | `posting_rule`, `posting_rule_version` | a rule and a `DRAFT` version (`PostingRuleFixture.createRule`, `draftVersion`) |
| `CLOSE_REQUEST` | `fiscal_period_close_request` | a `PENDING` request on the open period through `FiscalPeriodCloseRequestService` |
| `EXCHANGE_RATE` | `exchange_rate` | a `PENDING` `DAILY` `USD` rate through `ExchangeRateService` (`ExchangeRateTenantFixture`) |
| `EXCHANGE_RATE_TOLERANCE` | `exchange_rate_tolerance` | a `PENDING` default tolerance through its service |
| `BALANCE_WATCH_THRESHOLD` | `balance_watch_threshold` | a `PENDING` threshold through its service |
| `RECONCILIATION_RUN` | `control_account_reconciliation_run` | owner insert on the control account (production has no sub-ledger provider bean) |
| `FX_REVALUATION_RUN` | `fx_revaluation_run` | owner insert on the period (or `FxRevaluationRunFixture` if it fits one tenant) |

- [ ] **Step 1: Seed** the kinds above for both tenants (A's own ids are needed for the body
  probes, decision M).
- [ ] **Step 2: Extend the test** `each tenant has one id per kind and each row belongs to it` to
  every `ResourceKind`; add `B's journal is on B's account and carries B's marker`.
- [ ] **Step 3: Run** `./gradlew test --tests '*SegregationSeeder*'`. Expected: PASS.

## Task 5: The probe engine, the oracles, the report writer and the planted leak

**Files:** create `segregation/engine/ProbeRequestFactory.kt`, `ResponseNormaliser.kt`,
`ProbeEngine.kt`, `TenantDataDigest.kt`, `SegregationFindings.kt`, `SegregationReportWriter.kt`,
`segregation/planted/PlantedLeakController.kt`, `segregation/TenantSegregationSuiteTests.kt`,
`segregation/SegregationPackageRuleTests.kt`; modify `SegregationTestConfiguration.kt`.

**Interfaces:**

```kotlin
enum class FindingType {
    DIFFERENTIAL_MISMATCH, FOREIGN_DATA, POSITIVE_CONTROL_FAILED, TENANT_DATA_CHANGED,
    PLATFORM_ROUTE_REACHED, NOT_EXERCISED_UNLISTED, NOT_EXERCISED_STALE, UNSEEDED_TABLE,
    UNSEEDED_STALE,
}
/** One failure of an oracle; [detail] holds no id, marker or body text. */
data class Finding(val type: FindingType, val route: String?, val probe: String?,
    val detail: String)

enum class ProbeKind { PATH, QUERY, BODY, COLLECTION, PLATFORM_CONTEXT }
enum class ProbeOutcome { REFUSED_IDENTICALLY, NO_FOREIGN_DATA, NOT_EXERCISED, FAILED }
// target: "{id}", "branch_id", "lines[].gl_account_id", ...
data class ProbeResult(val route: String, val kind: ProbeKind, val target: String,
    val status: Int, val outcome: ProbeOutcome)
// classification: ID_ROUTE, COLLECTION, CONTEXT_ONLY, PLATFORM, ...
data class RouteResult(val route: RouteInfo, val classification: String,
    val probes: List<ProbeResult>)
data class SegregationRun(val routes: List<RouteResult>, val findings: List<Finding>,
    val tables: List<TableDigestResult>)
data class TableDigestResult(val table: String, val rowsOfB: Long, val unchanged: Boolean)

class TenantDataDigest(private val ownerDsl: DSLContext) {
    /** `table -> (count, md5)` of [organisationId]'s rows in every public tenant table. */
    fun take(organisationId: UUID, exempt: Set<String>): Map<String, Pair<Long, String>>
}
class ProbeEngine(
    mockMvc: MockMvc, index: OpenApiIndex, tenants: SegregationTenants,
    tenantCodes: Set<String>, digest: TenantDataDigest,
) {
    /** Probes [routes] (decisions L, M), digests B before and after; returns every finding. */
    fun run(routes: List<RouteInfo>): SegregationRun
}
object SegregationReportWriter {
    fun write(run: SegregationRun, planted: SegregationRun?, dir: Path, meta: ReportMeta)
}
```

Engine details (each a small function or class): `ProbeRequestFactory` builds a MockMvc request
from a route, a variable binding (`name -> value`), query values and a body string: URI from the
pattern (`{version}` -> `v1`), `Accept: */*`, `Content-Type: application/json` when a body is sent,
a fresh `Idempotency-Key` (`IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER`, `uuidV7()`) on every
non-GET, `authentication(token)`. Placeholders in samples: `{{<KIND>}}` -> the tenant's own id of
that kind, `{{TODAY}}` -> today `dd-MM-yyyy`, `{{TODAY_ISO}}` -> ISO date, `{{B_MARKER}}` -> B's
marker. `ResponseNormaliser`: replace every occurrence of the probe value with `<probe>` in the raw
body, parse JSON when the content type is JSON and drop the volatile fields (decision L),
compare `status` + normalised body. Foreign data: the raw body (lower-cased) contains any
`b.allIds` string or `b.marker` lower-cased. Not exercised: decision L's status and code set (read
`code` from a JSON problem body). The digest: tables from `information_schema.columns` where
`table_schema = 'public' and column_name = 'organisation_id'`, plus `organisation` by `id`;
per table `select count(*), md5(coalesce(string_agg(t::text, '|' order by t::text), ''))` with
the table named through `DSL.name("public", table)`, run on the owner DSL. Before and after;
differences -> `TENANT_DATA_CHANGED` naming the table; B row count 0 and not in
`UNSEEDED_TENANT_TABLES` -> `UNSEEDED_TABLE`; listed but seeded -> `UNSEEDED_STALE`.

The planted controller (decision P), complete:

```kotlin
/**
 * Three deliberate cross-tenant leaks for the segregation suite's self-test (#514): it reads and
 * writes `branch` by id with no organisation filter. Test sources only, excluded from component
 * scanning (`@TestComponent`) and imported by [SegregationTestConfiguration] alone. Never copy it.
 */
@TestComponent
@RestController
@RequestMapping("/segregation-probe", version = ApiPaths.VERSION)
class PlantedLeakController(private val dsl: DSLContext) {
    @GetMapping("/branches/{branch_id}")   // returns {id, name} or 404, no organisation filter
    @GetMapping("/branches")               // every branch's name, no organisation filter
    @PostMapping("/branches/{branch_id}/rename") // sets display_name = 'renamed', no filter
}
```

Write each handler with the real column names of `branch` (read `V1`), a `ResponseEntity` 404
when the row is absent (problem body not needed), and whatever annotation the idempotency filter
requires on a POST (copy `ExactResponseTestController`'s, e.g. `@IdempotentMutation(...)`).

- [ ] **Step 1: Engine, oracles, digest, findings, normaliser, request factory** as above, each
  with KDoc.
- [ ] **Step 2: Report writer** per decision R. `ReportMeta(generatedAt, commit, dirty,
  flywayVersion)`; JSON through `ApiJsonCodec.mapper` (pretty-printed), Markdown with one table of
  routes (method, pattern, scope, probes, outcome) and one per-table digest table. The writer has
  a unit test `SegregationReportWriterTests`: `the report holds no id, marker or tenant code` (a
  run built in the test with a known id and marker in a finding's input; assert neither appears in
  either file) and `the Markdown lists every route once`.
- [ ] **Step 3: Planted controller and import.** Add it to `SegregationTestConfiguration`'s
  `@Import`. Confirm it is invisible elsewhere: `./gradlew test --tests
  '*OpenApiDocumentIntegrityTests*' --tests '*FoundationOpenApiContractTests*'` still pass.
- [ ] **Step 4: Rule** `SegregationPackageRuleTests`: `no production class lives in the
  segregation packages` (`ProductionClasses.all` has no class in
  `com.finaxis.platform.segregation..`).
- [ ] **Step 5: Suite, first cut** `TenantSegregationSuiteTests` (segregation context):
  `the detector reports every planted leak`: routes = inventory with
  `include = { it.packageName.endsWith(".segregation.planted") }`; run; assert the findings by
  `(type, route)` equal exactly the five of decision P; then restore B's head-office name with the
  owner DSL in `finally`. And `the branch routes are segregated`: routes = the production
  inventory filtered to handler class `BranchController`; run; assert no finding (fill the
  registry entries this needs: bodies of the branch mutations, any `NOT_EXERCISED` entry with its
  reason). Write the report in both tests to a temp directory only; Task 6 writes the real one.
- [ ] **Step 6: Run** `./gradlew test --tests '*segregation*'`. Expected: PASS. If the planted
  read is **not** reported, the engine is wrong: fix the engine, never the expectation.

## Task 6: The full sweep, auth and data-key probes, and the report

**Files:** modify `SegregationRegistry.kt`, `TenantSegregationSuiteTests.kt`,
`RouteInventoryRuleTests.kt`; create `AuthRouteSegregationTests.kt`, `DataKeySegregationTests.kt`.

- [ ] **Step 1: Body rule** in `RouteInventoryRuleTests`: `every probed tenant mutation with a
  body has a sample` (a tenant non-GET route with a resource path variable or a uuid body field
  whose operation has a JSON body needs `BODY_SAMPLES[schema]`) and `every uuid field of a sampled
  body is a placeholder` (`bodyUuidPaths` of the schema all hold a `"{{KIND}}"` in the sample), and
  `every body sample is used`. Fill `BODY_SAMPLES` until it passes: the smallest JSON that passes
  bean validation for each schema (read the DTO's constraints), dates and amounts as strings, ids
  as placeholders.
- [ ] **Step 2: Full sweep.** Replace the branch-only test with
  `no tenant route lets one tenant reach another's data`: routes = the whole production
  inventory; run; write the real report (decision R) to `build/reports/tenant-segregation`
  (`Paths.get("build", "reports", "tenant-segregation")`, created if absent); assert no finding,
  the failure message listing each finding on one line. Keep the planted test.
- [ ] **Step 3: Iterate to green, honestly.** For each finding: a registry gap (missing sample,
  kind, query sample) -> fill it; an unexercised route -> exercise it (a better sample) or list it
  in `NOT_EXERCISED` with a precise reason (for example "needs an active branch context"); a table
  with no row of B -> seed it (Tasks 3-4) or list it in `UNSEEDED_TENANT_TABLES` with a reason; a
  table whose B rows legitimately change during the sweep -> `DIGEST_EXEMPT_TABLES` with the exact
  cause (expected: none); a `POSITIVE_CONTROL_FAILED` -> the kind mapping or the seed is wrong, fix
  it. Fill `MUST_SHOW_TENANT_DATA` with at least: the audit search and
  `GET .../tenant/audit-events/export`, `GET .../accounting/reports/trial-balance` and
  `.../trial-balance/export`, the account ledger, the balance sheet, `GET .../accounting/journals`,
  `GET .../accounting/gl-accounts`, `GET .../branches`, `GET .../tenant/memberships`, and the
  search route with `q = {{B_MARKER}}`; make each pass by seeding (a report needs B's journal in
  the reported window; the query samples choose that window). **A `DIFFERENTIAL_MISMATCH`,
  `FOREIGN_DATA`, `TENANT_DATA_CHANGED` or `PLATFORM_ROUTE_REACHED` on a production route is a real
  leak: stop, do not list it, report it (Assumption 6).**
- [ ] **Step 4: Auth probes** `AuthRouteSegregationTests` (segregation context; JWT as
  `AuthFlowIntegrationTests` builds it for A's administrator's keycloak subject):
  `the organisations list holds only the caller's`, `selecting another tenant's organisation is
  refused as an unknown one is` (differential on the body's organisation id),
  `selecting another tenant's branch is refused as an unknown one is` (after selecting A),
  `the branch list and the profile hold no data of another tenant`. Five routes, matching
  `AUTH_ROUTES`.
- [ ] **Step 5: Data keys** `DataKeySegregationTests` (segregation context), decision O:
  `only the pinned classes use the tenant data cipher` (ArchUnit:
  `classes().that().dependOnClassesThat().areAssignableTo(TenantDataCipher::class.java)` collected
  from `ProductionClasses.all`, equal to a pinned set read from the code: run once, pin, each entry
  with a one-line reason); `a tenant's envelope does not decrypt in another tenant's scope`;
  `a tenant's key is refused in another tenant's scope`; `another tenant's envelope planted in a
  setting is never served` (decision O (3); pick a catalogue key A has not set, read
  `TenantSettingCatalog`; delete the planted row in `finally`).
- [ ] **Step 6: Run** `./gradlew test --tests '*segregation*'`, then open
  `build/reports/tenant-segregation/segregation-report.md` and check it reads correctly and holds
  no id (grep it for the pattern `[0-9a-f]{8}-[0-9a-f]{4}-`). Expected: PASS, the report written.
  Record the suite's wall time (Gradle's test report) for the PR body.
- [ ] **Step 7: Mutation check (local, reverted, not committed).** Remove the organisation filter
  from one production branch lookup (for example the branch detail read in the lifecycle store),
  run `./gradlew test --tests '*TenantSegregationSuiteTests*'`, confirm it fails with a
  `DIFFERENTIAL_MISMATCH` or `FOREIGN_DATA` on `GET api/{version}/branches/{branch_id}`, restore
  the file (`git diff` empty for `src/main`), and paste the failing line into the task report for
  the PR body.

## Task 7: Runbook, ADR, ERD, CLAUDE.md, inventories and CI

**Files:** `docs/operations/country-deployments.md` (new), ADR 0060,
`docs/database/regulatory-erd.md`,
`CLAUDE.md`, `docs/development/configuration-properties.md`,
`docs/operations/coolify-deployment.md`, `docs/operations/tenant-provisioning.md`,
`docs/operations/tenant-data-keys.md`, `docs/development/test-performance.md`,
`.github/workflows/static-analysis-and-tests.yml`.

- [ ] **Step 1: Runbook** `docs/operations/country-deployments.md`, in the style of
  `tenant-data-keys.md` (purpose line, design references, then sections), lines at most 100:
  1. **Purpose and sources.** One deployment per country (ADR 0060 D8), per-tenant data keys under
     a per-deployment KEK (D11), the segregation suite (W6 step 4). SASRA draft 4.2.k (segregation
     of each tenant's data; the annual test), 12.3.4 and Tanzania's Personal Data Protection Act
     2022 (cross-border transfer) **as the epic reads them; the texts were not re-read here**
     (ADR 0060 "What could not be verified").
  2. **Topology.** Per country: the application, its PostgreSQL, Redis, RabbitMQ and Keycloak
     realm, its secret store, its backups, all in-country; nothing shared between countries but
     the image. `FINAXIS_DEPLOYMENT_MARKETS` names **exactly one** market in production (`KE` or
     `TZ`); the two-market default is for development and tests.
  3. **In-country data.** What holds personal or tenant data and where it must live: the database
     and its backups and WAL archive, Redis (sessions, permission cache), RabbitMQ (integration
     events), JobRunr's tables (`platform_runtime`, job inputs hold emails), logs, Sentry and OTLP
     telemetry, the mail provider. Telemetry and Sentry destinations must be in-country or
     confirmed to carry no personal data (owner question).
  4. **Backups and restores.** In-country, encrypted, retention per owner decision, restore tested
     per quarter into the **same** country's environment; a restore into another country's
     deployment is refused at start by the market check and its encrypted data does not unwrap
     (a different KEK). Never point two deployments at one database.
  5. **The key-encryption key per deployment.** A distinct `FINAXIS_DATA_KEYS_KEK_ID` (for example
     `ke1`, `tz1`) and `FINAXIS_DATA_KEYS_KEK` per deployment, generated in and held by that
     country's secret store, never copied to another; rotation by `tenant-data-keys.md`.
  6. **Start-up checks.** The two properties, their defaults and modes, what each line says, and
     the operator action for each: a live tenant outside the markets (wrong database or wrong
     `FINAXIS_DEPLOYMENT_MARKETS`: fix the variable or move the tenant; never set `OFF` in
     production), a warned tenant (decide its retained data's residency), an unbound tenant (bind
     through `POST /api/v1/platform/tenants/{tenant_id}/regulatory-bindings`, then a second person
     approves), the database-error refusal. An operator SQL to list the tenants (ids, codes,
     statuses) for the operator's own eyes, run as a read-only role, in the runbook text (no new
     file under `docs/operations/sql` needed).
  7. **Onboarding a country.** Ordered steps: provision in-country infrastructure (out of scope
     here), set the variables (table: markets, KEK pair, database roles per
     `coolify-deployment.md`, Keycloak issuer, ledger-cursor and active-organisation secrets, the
     two check modes), first start (for a non-`KE` deployment with
     `FINAXIS_DEPLOYMENT_MARKET_CHECK=WARN`, decision G), deal with the bootstrap identities
     (deprovision `FINAXIS-LOCAL` and retire `local.admin`/`local.checker`, accounting readiness
     report), restart with the defaults, create and approve each tenant (`tenant-provisioning.md`),
     confirm each is bound, run the smoke checks.
  8. **Upgrades and rollback.** One country at a time; the forward-only migrations; a rollback is
     a redeploy of the previous image against the migrated database (never a down-migration);
     the checks run on every start.
  9. **The annual segregation test (SASRA 4.2.k).** Run on the release commit:
     `./gradlew test --tests '*TenantSegregationSuiteTests*' --tests '*AuthRouteSegregationTests*'
     --tests '*DataKeySegregationTests*'`, or take the `tenant-segregation-report-shard-*` artifact
     of that commit's CI run; file `segregation-report.md` with the JUnit results; what the report
     proves and what it does not (stores reached only by jobs; infrastructure outside the
     application).
  10. **Owner review.** A checklist of O3, O5, O7, O8 and O9 for the owner's sign-off (acceptance
      criterion 3).
- [ ] **Step 2: ADR 0060.** Under Q13, a dated amendment `**Amended (2026-12-19, #514), pending the
  owner's confirmation.**` stating decisions B, C and G and why (the bind route lives in the
  running application; drafts and terminated tenants cannot be served); D8 gains `*As built
  (#514)*` (the start-up half, the two properties); the status gains `**Built status (#514).**`
  (the checks, the suite, the report, the runbook; no migration; #515 still planned). Nothing else
  changes.
- [ ] **Step 3: ERD.** `"As built (#514)"` after "As built (#513)": no migration; decisions A-R in
  one line each; conflicts 1-7 with their resolutions; the test markets of the start-up tests (`QM`,
  `QN`, scratch database only) and that the segregation suite uses its own context; owner questions
  O1-O12; in "Plan and code" of #512 the "Start-up" bullet points to this section; the cross-link
  row for #514 says "built".
- [ ] **Step 4: CLAUDE.md.** In the regulatory paragraph replace "The start-up check (Q13) is #514,
  still planned." with one or two sentences: #514 built the start-up checks
  (`finaxis.deployment.market-check`, `FAIL` default; `finaxis.deployment.binding-check`, `WARN`
  default; `docs/operations/country-deployments.md`) and the tenant-segregation suite
  (`segregation.TenantSegregationSuiteTests`, report under `build/reports/tenant-segregation`).
  Change "no product module posts until E0 is complete (#514)" to name #515. In "Testing", one
  bullet: a new tenant route, query parameter, request body or tenant table needs its
  `SegregationRegistry` entry, and a segregation finding on a production route is a defect, never
  an allowlist entry. Lines at most 100.
- [ ] **Step 5: Inventories and runbooks.** `configuration-properties.md`: one row for
  `DeploymentTenantStartupCheck` (`regulatory`), the properties and why no property can express it.
  `coolify-deployment.md`, "Required environment variables": rows for
  `FINAXIS_DEPLOYMENT_MARKET_CHECK` and `FINAXIS_DEPLOYMENT_BINDING_CHECK`, and the
  `FINAXIS_DEPLOYMENT_MARKETS` row gains "exactly one market per production deployment; see
  country-deployments.md". `tenant-provisioning.md`: the binding steps cross-link the start-up
  line. `tenant-data-keys.md`: one line, the KEK is per deployment (link). `test-performance.md`:
  one paragraph on the segregation context (one extra context, its wall time from Task 6).
- [ ] **Step 6: CI.** In the `tests` job of `static-analysis-and-tests.yml`, after "Run tests":

```yaml
      # The tenant-segregation report (#514, SASRA 4.2.k): written by the shard that ran
      # TenantSegregationSuiteTests; kept for the annual test
      # (docs/operations/country-deployments.md).
      - name: Upload the tenant-segregation report
        if: always()
        uses: actions/upload-artifact@v7
        with:
          name: tenant-segregation-report-shard-${{ matrix.shard }}
          path: build/reports/tenant-segregation/
          if-no-files-found: ignore
          retention-days: 90
```

- [ ] **Step 7: Check** every edited Markdown line is at most 100 characters (tables excepted):
  `awk 'length > 100 && !/^\|/ {print FILENAME": "FNR}'` over the edited files answers nothing.

## Task 8: The gate

- [ ] **Step 1:** `docker ps` answers (start `dockerd` in the background and wait if not).
- [ ] **Step 2:** `./gradlew qualityGate`. Expected: BUILD SUCCESSFUL, the segregation report
  present under `build/reports/tenant-segregation/`.
- [ ] **Step 3:** `./gradlew compileKotlin compileTestKotlin --rerun-tasks --no-build-cache
  --warning-mode all`; confirm no Kotlin, Java or Gradle warning in the output.
- [ ] **Step 4:** `git diff --stat` shows no file under `src/main/resources/db/migration` and no
  generated jOOQ file; no `UUID.randomUUID()` added (`git diff | grep randomUUID` empty).
- [ ] **Step 5:** Squash to the one commit (Global Constraints), message body listing decisions
  A-R, the conflicts, the owner questions and the Task 6 mutation-check line; stop. The
  coordinator pushes and opens the PR.

---

## Review Focus (for the reviewer of each task and the final review)

1. **Acceptance criteria.** (a) The planted-leak test asserts the exact five findings and the
   full sweep asserts none; the suite is a plain test, so `qualityGate` runs it. (b) The start-up
   check refuses and starts for each half (Task 1 Step 8, six cases). (c) The runbook's owner
   checklist exists; the PR states the review is pending.
2. **No vacuous proof.** Every GET id probe has a passing positive control; every not-exercised
   route has a reason a reviewer can verify; `MUST_SHOW_TENANT_DATA` routes show B's data to B.
3. **No hand list that rots.** Routes, parameters and bodies come from the handler mapping and
   the document; every registry has a missing-entry and a stale-entry test.
4. **Start-up check.** `OFF` reads nothing; lines carry counts, codes and ids only; a database
   error never leaks its message; the live/warned status split matches decision B exactly.
5. **Isolation of test-only code.** The planted controller is `@TestComponent`, imported once, and
   absent from the OpenAPI document of every other context; no production class in
   `..segregation..`; the report holds no id or marker.
6. **Hygiene.** One new context for the suite, no new container bean, owner writes only through
   `ownerDsl`, shared rows restored, `QM`/`QN` only in scratch databases.
7. **Docs** match the code: property names, defaults, environment variables, route paths, the
   Q13 amendment marked pending.

## Risks

- **Suite runtime.** ~600 requests, many `SERIALIZABLE`, plus seeding. Mitigation: one context,
  rate limiting off, mutations without identifiers not sent; measured in Task 6 and recorded.
- **Body samples.** About thirty JSON templates are hand-written; the rule tests force each to
  exist and to carry every uuid field, but a sample that fails validation makes its route "not
  exercised", which the ratchet surfaces. A reviewer checks the reasons.
- **Real leaks.** The sweep may find one; Assumption 6 stops the task rather than hiding it.
- **The check in every test context.** Every application context now reads `organisation` at
  start; a context whose database is not migrated would fail under `FAIL` (decision E). Every
  application context runs Flyway first (Assumption 2); `PlatformApplicationTests` in Task 1 Step 9
  is the canary.
- **springdoc gaps.** A route whose parameters are missing from the document is seen by the
  inventory but not probed correctly; `every tenant route has an OpenAPI operation` catches a
  missing operation, not a missing parameter; `OpenApiDocumentIntegrityTests` covers the rest.
- **The binding `WARN` line** appears at every test and local start until the bootstrap tenant is
  bound or deprovisioned; accepted (it is the truth).

## Owner Questions (options and recommendation; for the PR body)

- **O1. Which tenants refuse the start.** (A) Live statuses refuse (`PROVISIONING`, `ACTIVE`,
  `SUSPENDED`, `DEPROVISIONING`), the rest warn (**recommended, built**, decision B). (B) Every
  tenant but `PLATFORM`, as Q13's text reads. (C) `ACTIVE` only, as the issue's word reads. B stops
  a deployment for an archived tenant's history; C lets a suspended tenant of another country run.
- **O2. The binding half's default.** (A) `WARN` now, `FAIL` by a later dated amendment once every
  tenant is bound (**recommended, built**; the Q13 amendment is marked pending your
  confirmation). (B) `FAIL` now, per Q13 decision A: the bootstrap tenant is unbound in every
  database, so every deployment, local start and test context would refuse to start until bound,
  and the bind route is on the application that would not start.
- **O3. The bootstrap tenant in a non-`KE` deployment.** (A) No exemption; first start under
  `WARN`, deprovision it, restart (**recommended, built**, decision G). (B) Exempt
  `FINAXIS-LOCAL` by id. (C) A migration that deprovisions it everywhere (the issue allows 0).
- **O4. Ids in the start-up lines.** (A) Counts, country codes and up to ten organisation ids
  (**recommended, built**). (B) Counts and codes only; the operator runs the runbook SQL.
- **O5. One market per production deployment.** (A) A runbook rule, the property stays a list
  (**recommended, built**). (B) The `production` profile refuses a list of more than one.
- **O6. Store coverage.** (A) Through the routes, the B-untouched digest and the table ratchet
  (**recommended, built**, decision N). (B) Add a reflective probe of every store-port method
  taking an organisation and an id. (C) A jOOQ execute listener asserting an `organisation_id`
  predicate on every tenant-table statement (noisy: lookups by primary key that check the tenant
  in code). (D) PostgreSQL row-level security per tenant (a design change and migrations; a later
  epic).
- **O7. The report's home.** (A) A build artifact, generated each run and uploaded by CI
  (**recommended, built**). (B) Committed per release under `docs/`. (C) A platform route.
- **O8. CI retention.** (A) 90 days, the annual report taken from the release tag's run or
  regenerated from the tag (**recommended, built**). (B) Longer retention, or an attached release
  asset.
- **O9. The runbook's operational facts** (acceptance criterion 3): the in-country hosting of
  Sentry, OTLP/Grafana and the mail provider; backup retention and restore-test cadence; who holds
  each KEK and how it is escrowed; whether Keycloak is one realm per country; and confirmation of
  SASRA 4.2.k, 12.3.4 and the Tanzania PDPA 2022 readings, which were not re-read here.
- **O10. A database error at start under `FAIL`.** (A) Refuse (**recommended, built**). (B) Log
  and start, as `StoredTimeZoneStartupWarning` does.
- **O11. Terminated tenants outside the markets.** (A) Warn at every start (**recommended,
  built**). (B) Refuse until their data is moved. (C) Ignore.
- **O12. Real leaks found by the sweep** (if any, from Task 6): fix in this PR, or a separate issue
  per leak with the route listed as a known failure (the suite would then be red: not allowed by
  `qualityGate`, so A is fix here or B is block the PR). Recommended: fix in a separate PR stacked
  below this one, so this PR's suite is green on its own base.
