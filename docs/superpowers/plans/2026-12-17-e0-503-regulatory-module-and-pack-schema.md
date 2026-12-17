# E0.2 (#503): Regulatory Module, Permissions and Pack Schema Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`)
> syntax for tracking.

**Goal:** Create the `regulatory` Spring Modulith module, the one migration (`V59`) that builds the
four pack tables with their narrowed grants and the three `regulatory_pack.*` permissions, and the
jOOQ stores (behind application ports) for those four tables.

**Architecture:** A Java `package-info.java` declares the module (the repository's existing practice:
Kotlin has no package-level annotation, so every module descriptor is Java); everything else is
Kotlin under `com.finaxis.platform.regulatory` in the hexagonal layout (`domain`, `application`,
`adapter.outbound.persistence`). The migration transcribes the ERD's "#503 tables" section
verbatim. Stores are thin jOOQ adapters writing only the columns the application role is granted;
the transition-log store is a `common.transitions.TransitionLogWriter`, the shape the shared FSM
executor that #509 will use already dispatches to.

**Tech Stack:** Kotlin, Java 25, Spring Boot, Spring Modulith, jOOQ (codegen from Flyway
migrations), PostgreSQL 18 (`uuidv7()`, `btree_gist` in schema `extensions`), JUnit 5,
Testcontainers via `SharedTestContainers`.

**Spec (read both; the plan argues from them):**
- `docs/adr/0060-regulatory-packs-and-market-policy.md` (Accepted with the recommended options):
  D1, D2 (amended by Q10), D3, D13, W1 (state set only), Q1.
- `docs/database/regulatory-erd.md`: "Column definitions for the #503 tables", "Permissions: the
  `42000000-…` block", "Database privileges, summary", "Departures from the epic's diagram".
- Issue #503 (`gh api repos/kevogaba/finaxis-platform/issues/503 --jq .body`) and epic #501.
  **ADR 0060 and the ERD win over the issue/epic text where they differ.**

### Where ADR 0060 / the ERD differ from the issue and epic text (the ADR/ERD wins)

1. **Four packs, not three.** The epic's D2 names `TZ-TCDC-TIER3`; Q10 amends it to
   `TZ-TCDC-TIER3A`, `TZ-TCDC-TIER3B`, `KE-SASRA-DT`, `KE-SASRA-NWDT`. #503 seeds no pack (that is
   #511), and the licence-class CHECK is shape-only, so this changes no SQL here; do not write
   `TIER3` anywhere.
2. **`regulatory_pack` has its own grant**, which the issue does not mention: `SELECT` and
   `UPDATE (status, updated_at, updated_by, row_version)`, **no `INSERT`**, no `DELETE` (ERD,
   "decided here"). It is in `NarrowedTablePrivileges` too.
3. **Risk levels and ids** the issue omits: `regulatory_pack.view` `LOW` (`42000000-…-001`),
   `regulatory_pack.propose` and `regulatory_pack.approve` `HIGH` (`…-002`, `…-003`), module code
   `regulatory`, both mutations requiring `regulatory_pack.view`, granted to `PLATFORM_SUPER_ADMIN`
   only (no tenant administrator: they are `PLATFORM` scope; no non-admin bundle; not
   `PLATFORM_SUPPORT`).
4. **Columns the epic's diagram omits** (ERD "Departures"): on the version `proposed_by`,
   `submitted_at`, `approved_at`, `status_reason`, `parameter_revision` (Q1); on the parameter
   `parameter_revision`, with the unique key `(pack_version_id, parameter_revision, parameter_key)`
   instead of the epic's key-only `UK`; the version number is unique per pack, not globally.
5. **`uq_regulatory_pack_version_open`** (at most one `DRAFT`/`PENDING_APPROVAL` version per pack)
   is not in the epic; a `CANCELLED` version requires a reason.
6. **The transition log keeps `updated_*` and `row_version`** and has no `organisation_id`, against
   the epic's "append-only tables carry no `updated_*` or `row_version`" (ERD: "Owner may refuse
   this row"). Its grant is still `SELECT, INSERT`.
7. **"In-force statuses"** of the exclusion constraint are exactly `APPROVED` and `SUPERSEDED`.
8. CLAUDE.md still calls ADR 0060 "Proposed"; it is Accepted (Task 5 fixes the sentence).

### Decisions this plan takes that the coordinator must confirm (see the hand-off)

- **D-A (HIGH codes with no audit call site yet).** The ERD makes `propose`/`approve` `HIGH`, and
  `HighRiskOperationAuditCoverageTests` requires a production audit call site for every HIGH code,
  but the audited lifecycle is #509's. **Default in this plan (Task 3):** seed `HIGH`, map them to
  the FSM-derived actions `regulatory_pack_version.propose` / `regulatory_pack_version.approve`,
  declare those action strings in a `RegulatoryAuditActions` constants object, and park both in the
  test's `pendingEnforcement` against #509, raising `MAXIMUM_PENDING_ENFORCEMENT` from 0 to 2 (the
  precedent is #34, which seeded the accounting catalogue ahead of its behaviour). #509 must lower
  it back to 0. **Alternative:** seed both `MEDIUM` now (as `V54` did for `fx_revaluation.run`) and
  raise them to `HIGH` in #509, which then needs a migration the ERD says it does not have, and an
  ERD amendment first.
- **D-B (migration number).** `V59` assumes #504 and #505 stack **above** #503 and take `V60`+.

## Global Constraints

- **Migration:** exactly one, `src/main/resources/db/migration/V59__regulatory_pack_schema.sql`.
  Verified 2026-12-17 in this worktree: `ls src/main/resources/db/migration | sort -V | tail`
  ends at `V58__accounting_year_end_close.sql(.conf)`, so `V59` is next. **Re-check before
  writing; if `V59` is taken, use the next free number everywhere this plan says `V59`.**
  Never edit `V1`-`V58`. One transaction (no `.sql.conf`), `SET LOCAL lock_timeout = '5s'`,
  `CREATE TABLE` without `IF NOT EXISTS`, pre- and post-conditions asserted in-file, not
  idempotent, no trigger (ADR 0024 does not apply).
- **Grants (ERD "Database privileges, summary"), after a `REVOKE ALL` from `${app-role}`:**
  - `regulatory_pack`: `SELECT`; `UPDATE (status, updated_at, updated_by, row_version)`.
  - `regulatory_pack_version`: `SELECT, INSERT`; `UPDATE (status, status_reason, effective_to,
    parameter_revision, content_digest, submitted_by, submitted_at, approved_by, approved_at,
    updated_at, updated_by, row_version)`. **Not** `pack_id`, `version_number`, `proposed_by`,
    `effective_from`, `change_summary`.
  - `regulatory_parameter`: `SELECT, INSERT`.
  - `regulatory_pack_version_transition_log`: `SELECT, INSERT`.
  - No table: `DELETE`, `TRUNCATE`, `REFERENCES`, `TRIGGER`.
- **Permissions (block `42000000-0000-0000-0000-0000000000NN`):**

  | Id | Code | Kind | Scope | Risk | Requires view | Module |
  | --- | --- | --- | --- | --- | --- | --- |
  | `42000000-0000-0000-0000-000000000001` | `regulatory_pack.view` | `VIEW` | `PLATFORM` | `LOW` | | `regulatory` |
  | `42000000-0000-0000-0000-000000000002` | `regulatory_pack.propose` | `MUTATION` | `PLATFORM` | `HIGH` | `regulatory_pack.view` | `regulatory` |
  | `42000000-0000-0000-0000-000000000003` | `regulatory_pack.approve` | `MUTATION` | `PLATFORM` | `HIGH` | `regulatory_pack.view` | `regulatory` |

  Granted to `PLATFORM_SUPER_ADMIN` (`role.id 50000000-0000-0000-0000-000000000001`, organisation
  `00000000-0000-0000-0000-000000000000`) and to no other role. Catalogue after `V59`: **100 codes,
  99 `ACTIVE`; 21 `VIEW`, 3 `CONTEXT`, 76 `MUTATION`; 18 `PLATFORM`, 82 `TENANT`.** The
  effective-permission cache is namespaced by schema version and cleared at start: no operator step.
- **Names are the ERD's, character for character** (constraint, index and column names are the
  contract #509-#515 and the readiness gate #515 re-read).
- **Identifiers:** `id UUID PRIMARY KEY DEFAULT uuidv7()`, `guid UUID NOT NULL DEFAULT uuidv7()`
  with `uq_<table>_guid`; stores read ids back with `.returning()`; never `UUID.randomUUID()` in
  production code (tests use `uuidV7()` from `com.finaxis.platform.common.id`).
- **Module:** `com.finaxis.platform.regulatory`, descriptor
  `src/main/java/com/finaxis/platform/regulatory/package-info.java`, `displayName = "Regulatory"`,
  `allowedDependencies = {"common::transitions", "jooq"}`, Javadoc line
  `BIAN: Regulatory Compliance (adapted)`. Kotlin-first for everything else.
- **Layers:** `domain` depends on nothing Spring/jOOQ; `application` ports depend on `domain` only;
  only `adapter.outbound.persistence` touches `com.finaxis.platform.jooq`. Never hand-edit
  generated jOOQ (`build/generated-src/jooq/main`); it regenerates from the migration on compile.
- **Out of scope (do not leak in):** the pack-version lifecycle, FSM, services, audit rows,
  separation-of-duty refusals (#509, E0.3); the parameter catalogue and value validation (#506,
  E0.4); `RegulatoryPolicy`/`PolicySnapshot`, digest computation, the daily content check (#510);
  seeded packs (#511); bindings (#512); REST routes (#513, E0.8). No store method beyond those named
  in the Interfaces blocks.
- **Tests:** integration tests use `@Import(PostgresTestConfiguration::class) @SpringBootTest
  @TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)`; the application's `DSLContext`
  connects as the non-owner `finaxis_app_login`; anything the application may not do (insert a pack)
  goes through `IsolatedPostgresDatabase.ownerDsl`. Constraint refusals use
  `JournalSchemaFixture.assertViolates(name) { }` and privilege refusals
  `JournalSchemaFixture.assertPrivilegeRefused(what) { }` (companion functions in
  `com.finaxis.platform.accounting.schema.JournalSchemaFixture`). Packs are global and the context's
  database is shared between test classes: every test pack gets a unique licence class.
- **Quality:** zero compiler/Gradle warnings; Detekt zero findings with KDoc on every public
  production class and function; max line length 100; `./gradlew qualityGate` green locally (Docker
  daemon up: `docker ps` must answer) before any push.
- **Commits:** each task commits as it goes with a conventional message ending in the two trailer
  lines `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>` and
  `Claude-Session: https://claude.ai/code/session_01BmAN9msZ3fkw7g93pyNwGp`; the controller
  squashes the branch to **one** conventional commit
  (`feat(regulatory): add the regulatory module, pack schema and permissions (#503)`) before push.
  Never push from a task.

## Review Focus

1. **The application role holds more than the ERD grants** (V42's `ALTER DEFAULT PRIVILEGES`
   hands every new table full DML; a missing `REVOKE ALL`, an `INSERT` on `regulatory_pack`, or a
   version column such as `effective_from` in the `UPDATE` list). Pinned by the in-file
   post-condition (Task 2), `the application role may not insert or delete a pack and updates only
   its status columns` and `the application role updates a version's lifecycle columns only`
   (Task 2), and `ApplicationRolePrivilegesTests` via `NarrowedTablePrivileges` (Task 2).
2. **The exclusion constraint is subtly wrong**: operator class not qualified
   `extensions.gist_uuid_ops` (fails to build), `'[)'` instead of `'[]'` (a shared last/first day
   accepted), or a `WHERE` that includes `DRAFT`/`PENDING_APPROVAL`. Pinned by `approved versions of
   one pack never govern the same date` (Task 2): same-day boundary refused, next day accepted, a
   draft and a rejected version over the same dates accepted, another pack accepted.
3. **A permission without its metadata, view pairing or exact grant set** (granted to a tenant
   administrator, `PLATFORM_SUPPORT` or a bundle; an id outside `…001`-`…003`; a HIGH code the audit
   ratchet does not know). Pinned by `RegulatoryPackPermissionsIntegrationTests` and the edited
   catalogue/drift/audit-coverage tests (Task 3).
4. **A Modulith `allowedDependencies` gap**: the transition-log writer needs `common::transitions`,
   the stores `jooq`. Pinned by `ModulithArchitectureTest` run in Tasks 1, 5 and 6.
5. **Enum/CHECK or generated-name drift**: a Kotlin enum constant the CHECK refuses (or vice versa),
   a jOOQ field name assumed rather than read (the parameter's `value` column), a JSONB value or a
   timestamp that does not round-trip. Pinned by `every enum matches its database check` (Task 2)
   and the store round-trip tests (Tasks 4 and 5).

Also watch: the ERD names the pack table's row-version CHECK `chk_regulatory_pack_version`, which
is a **prefix** of every version-table CHECK name. It is transcribed as is; `assertViolates` matches
by substring, so no test asserts that name through `assertViolates` (Task 2 asserts it by catalogue
lookup instead).

---

## File map

| File | Task | Responsibility |
| --- | --- | --- |
| `src/main/java/com/finaxis/platform/regulatory/package-info.java` | 1 | Module descriptor |
| `src/main/kotlin/com/finaxis/platform/regulatory/domain/RegulatoryPack.kt` | 1 | `RegulatoryPack`, `RegulatoryPackStatus` |
| `src/main/kotlin/com/finaxis/platform/regulatory/domain/RegulatoryPackVersion.kt` | 1 | `RegulatoryPackVersion`, `RegulatoryPackVersionStatus`, `AGGREGATE_TYPE` |
| `src/main/kotlin/com/finaxis/platform/regulatory/domain/RegulatoryParameter.kt` | 1 | `RegulatoryParameter`, `RegulatoryParameterValueType` |
| `docs/architecture/bian-service-landscape.md` | 1 | Real `### regulatory` section |
| `src/test/kotlin/com/finaxis/platform/architecture/ModulithArchitectureTest.kt` | 1 | Module presence test |
| `src/main/resources/db/migration/V59__regulatory_pack_schema.sql` | 2, 3 | Tables, grants (2); permissions (3) |
| `src/main/kotlin/com/finaxis/platform/config/NarrowedTablePrivileges.kt` | 2 | Four entries |
| `src/test/kotlin/com/finaxis/platform/regulatory/schema/RegulatorySchemaFixture.kt` | 2 | Test fixture |
| `src/test/kotlin/com/finaxis/platform/regulatory/schema/RegulatoryPackSchemaIntegrationTests.kt` | 2 | Constraints, exclusion, privileges |
| `src/test/kotlin/com/finaxis/platform/foundation/ApplicationRolePrivilegesTests.kt` | 2 | Column-ACL set |
| `src/test/kotlin/com/finaxis/platform/foundation/FoundationApplicationTables.kt` | 2 | Four table names |
| `CLAUDE.md`, `docs/database/regulatory-erd.md` | 2, 3, 5 | `V59` entry, build status |
| `src/main/kotlin/com/finaxis/platform/regulatory/domain/RegulatoryPermissions.kt` | 3 | Code constants |
| `src/main/kotlin/com/finaxis/platform/regulatory/domain/RegulatoryAuditActions.kt` | 3 | Action constants (D-A) |
| `src/test/kotlin/com/finaxis/platform/regulatory/schema/RegulatoryPackPermissionsIntegrationTests.kt` | 3 | Permission rows and grants |
| `PermissionCatalogueMetadataTests`, `FoundationSeedDataTests`, `JooqIamPermissionQueriesTests`, `HighRiskOperationAuditCoverageTests`, `docs/security/authorization-model.md` | 3 | Catalogue counts and registry |
| `src/main/kotlin/com/finaxis/platform/regulatory/application/packs/RegulatoryPackPorts.kt` | 4 | Pack and version ports |
| `src/main/kotlin/com/finaxis/platform/regulatory/adapter/outbound/persistence/TransactionAssertions.kt` | 4 | `requireActiveTransaction` |
| `.../adapter/outbound/persistence/JooqRegulatoryPackStore.kt`, `JooqRegulatoryPackVersionStore.kt` | 4 | Adapters |
| `src/test/kotlin/com/finaxis/platform/regulatory/adapter/outbound/persistence/JooqRegulatoryPackStoreIntegrationTests.kt`, `JooqRegulatoryPackVersionStoreIntegrationTests.kt` | 4 | Store tests |
| `src/main/kotlin/com/finaxis/platform/regulatory/application/packs/RegulatoryParameterPorts.kt` | 5 | Parameter and log ports |
| `.../adapter/outbound/persistence/JooqRegulatoryParameterStore.kt`, `JooqRegulatoryTransitionLogWriter.kt` | 5 | Adapters |
| `.../persistence/JooqRegulatoryParameterStoreIntegrationTests.kt`, `JooqRegulatoryTransitionLogWriterIntegrationTests.kt` | 5 | Store tests |

Task-size note: the suggested shape's "domain types" task is folded into Task 1 (the module needs
classes for Modulith to describe it, and Task 2's enum-versus-CHECK test consumes them), and the
four stores are split two and two (Tasks 4 and 5) so each review sees one port file.

---

### Task 1: The module descriptor, its domain types and its BIAN section

**Files:**
- Create: `src/main/java/com/finaxis/platform/regulatory/package-info.java`
- Create: `src/main/kotlin/com/finaxis/platform/regulatory/domain/RegulatoryPack.kt`,
  `RegulatoryPackVersion.kt`, `RegulatoryParameter.kt`
- Modify: `docs/architecture/bian-service-landscape.md`
- Test: `src/test/kotlin/com/finaxis/platform/architecture/ModulithArchitectureTest.kt`

**Interfaces:**
- Produces (package `com.finaxis.platform.regulatory.domain`):
  - `enum class RegulatoryPackStatus { ACTIVE, RETIRED }`
  - `data class RegulatoryPack(val id: UUID, val packCode: String, val marketCode: String,
    val regulator: String, val licenceClass: String, val name: String,
    val status: RegulatoryPackStatus, val rowVersion: Long)`
  - `enum class RegulatoryPackVersionStatus { DRAFT, PENDING_APPROVAL, APPROVED, REJECTED,
    CANCELLED, SUPERSEDED }`
  - `data class RegulatoryPackVersion(val id: UUID, val packId: UUID, val versionNumber: Int,
    val status: RegulatoryPackVersionStatus, val statusReason: String?,
    val effectiveFrom: LocalDate, val effectiveTo: LocalDate?, val changeSummary: String,
    val parameterRevision: Int, val contentDigest: String?, val proposedBy: UUID,
    val submittedBy: UUID?, val submittedAt: OffsetDateTime?, val approvedBy: UUID?,
    val approvedAt: OffsetDateTime?, val rowVersion: Long)` with
    `companion object { const val AGGREGATE_TYPE = "REGULATORY_PACK_VERSION" }`
  - `enum class RegulatoryParameterValueType { BOOLEAN, INTEGER, DECIMAL, PERCENT, MONEY,
    MONTH_DAY, LANGUAGE, LANGUAGE_LIST, CURRENCY, TIMEZONE, ENUM }`
  - `data class RegulatoryParameter(val id: UUID, val packVersionId: UUID,
    val parameterRevision: Int, val parameterKey: String,
    val valueType: RegulatoryParameterValueType, val valueJson: String,
    val sourceCitation: String, val createdAt: OffsetDateTime, val createdBy: UUID?)`
    (`valueJson` is PostgreSQL's JSONB text; the domain never sees jOOQ's `JSONB`).

- [ ] **Step 1: Write the failing test** (append to `ModulithArchitectureTest`)

```kotlin
@Test
fun `the regulatory module is declared and owns its domain types`() {
    val module =
        ApplicationModules
            .of(PlatformApplication::class.java)
            .getModuleByName("regulatory")
            .orElseThrow()

    assertEquals("Regulatory", module.displayName)
    assertTrue(module.contains(RegulatoryPackVersionStatus::class.java))
    assertTrue(module.contains(RegulatoryPack::class.java))
}
```

- [ ] **Step 2: Run it to verify it fails**

Run: `./gradlew test --tests 'com.finaxis.platform.architecture.ModulithArchitectureTest'`
Expected: FAIL at compile, `Unresolved reference 'RegulatoryPackVersionStatus'`.

- [ ] **Step 3: Write the domain types** listed under Interfaces, each with a KDoc citing the ERD
  table it mirrors and the ADR decision (D2 for the pack, W1 for the version states, D5 for the
  value types; say the value types mirror `chk_regulatory_parameter_value_type` and that catalogue
  validation is #506's). No behaviour, no validation.

- [ ] **Step 4: Write the descriptor** `package-info.java`, formatted like
  `accounting/package-info.java`:

```java
/**
 * Regulatory foundation (epic #501, ADR 0060): the market packs (a market, a regulator and a
 * licence class), their effective-dated versions and the cited parameters each version holds.
 * Packs are global platform reference data with no tenant (ADR 0060 D1); the pack-version
 * lifecycle, the parameter catalogue and the read port other modules use arrive with #509, #506
 * and #510.
 *
 * <p>BIAN: Regulatory Compliance (adapted) — BIAN's Service Domain interprets regulatory
 * requirements and runs compliance tests; Finaxis holds the interpreted requirements as
 * versioned, cited parameters per pack and serves them to other modules, running no compliance
 * tests of its own. See docs/architecture/bian-service-landscape.md.
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "Regulatory",
    allowedDependencies = {"common::transitions", "jooq"})
package com.finaxis.platform.regulatory;
```

- [ ] **Step 5: Update `docs/architecture/bian-service-landscape.md`** (the descriptor now exists,
  and `BianModuleMappingTests` reads the heading by exact match):
  - "Current modules" line: insert `` `regulatory`, `` after `` `notifications`, ``.
  - "Planned modules": replace the paragraph beginning `` `regulatory` (epic #501, E0) comes before
    them`` with: `` `regulatory` (epic #501, E0) is now a module; see [its mapping](#regulatory). ``
  - Rename `### regulatory (planned, not yet a module)` to `### regulatory` and replace its first
    paragraph ("**Planned by epic #501 ... `### regulatory`.") with: "Declared by #503 (epic #501,
    [ADR 0060](../adr/0060-regulatory-packs-and-market-policy.md)): the module descriptor, the pack
    schema (`V59`) and its stores. The lifecycle, catalogue, policy port, seeded packs, bindings and
    routes follow in #506, #509-#513." In its table change the row label
    `Planned \`package-info.java\` BIAN line` to `\`package-info.java\` BIAN line`.
  - In the mermaid diagram's `found` subgraph add the node line
    `regulatory["regulatory<br/>BIAN: Regulatory Compliance (adapted)<br/>market packs"]`.

- [ ] **Step 6: Run the tests to verify they pass**

Run: `./gradlew test --tests 'com.finaxis.platform.architecture.ModulithArchitectureTest'
--tests 'com.finaxis.platform.architecture.BianModuleMappingTests'
--tests 'com.finaxis.platform.architecture.ModuleDependencyRuleTests'
--tests 'com.finaxis.platform.architecture.HexagonalArchitectureTest'`
Expected: PASS (all four classes, no failures).

- [ ] **Step 7: Commit**

```bash
git add src/main/java/com/finaxis/platform/regulatory src/main/kotlin/com/finaxis/platform/regulatory \
  docs/architecture/bian-service-landscape.md \
  src/test/kotlin/com/finaxis/platform/architecture/ModulithArchitectureTest.kt
git commit -m "feat(regulatory): declare the regulatory module and its pack domain types (#503)"
```

---

### Task 2: `V59`, the four tables and their grants

**Files:**
- Create: `src/main/resources/db/migration/V59__regulatory_pack_schema.sql`
- Create: `src/test/kotlin/com/finaxis/platform/regulatory/schema/RegulatorySchemaFixture.kt`
- Create: `src/test/kotlin/com/finaxis/platform/regulatory/schema/RegulatoryPackSchemaIntegrationTests.kt`
- Modify: `src/main/kotlin/com/finaxis/platform/config/NarrowedTablePrivileges.kt`
- Modify: `src/test/kotlin/com/finaxis/platform/foundation/ApplicationRolePrivilegesTests.kt`
- Modify: `src/test/kotlin/com/finaxis/platform/foundation/FoundationApplicationTables.kt`
- Modify: `CLAUDE.md`, `docs/database/regulatory-erd.md`

**Interfaces:**
- Consumes: Task 1's `RegulatoryPackStatus`, `RegulatoryPackVersionStatus`,
  `RegulatoryParameterValueType`.
- Produces: the tables (generated jOOQ `REGULATORY_PACK`, `REGULATORY_PACK_VERSION`,
  `REGULATORY_PARAMETER`, `REGULATORY_PACK_VERSION_TRANSITION_LOG` in
  `com.finaxis.platform.jooq.tables.references`), and the test fixture used by Tasks 3-5:
  - `class RegulatorySchemaFixture(private val dsl: DSLContext, private val ownerDsl: DSLContext)`
  - `data class InsertedPack(val id: UUID, val packCode: String, val licenceClass: String)`
  - `fun insertPack(status: String = "ACTIVE"): InsertedPack` — as the **owner**; market `TZ`,
    regulator `TST`, licence class `"L" + uuidV7().toString().takeLast(12).uppercase()`, code
    `"TZ-TST-$licenceClass"`, name `"Test pack $licenceClass"`, `created_at`/`updated_at` `now()`.
  - `data class VersionRow(val versionNumber: Int = 1, val status: String = "DRAFT",
    val statusReason: String? = null, val effectiveFrom: LocalDate = LocalDate.of(2027, 1, 1),
    val effectiveTo: LocalDate? = null, val changeSummary: String = "Initial version",
    val parameterRevision: Int = 1, val contentDigest: String? = null,
    val proposedBy: UUID = MAKER, val submittedBy: UUID? = null,
    val submittedAt: OffsetDateTime? = null, val approvedBy: UUID? = null,
    val approvedAt: OffsetDateTime? = null)` with `fun asStatus(status: String): VersionRow`
    returning a row valid for that status: `PENDING_APPROVAL` sets `submittedBy = MAKER`,
    `submittedAt = now`, `contentDigest = DIGEST`; `APPROVED` adds `approvedBy = CHECKER`,
    `approvedAt = now`; `SUPERSEDED` is `APPROVED`'s plus `effectiveTo =
    effectiveTo ?: effectiveFrom.plusMonths(6)`; `REJECTED` is `PENDING_APPROVAL`'s plus
    `statusReason = "Not cited"`; `CANCELLED` sets `statusReason = "Withdrawn"`; `DRAFT` is the
    receiver unchanged.
  - `fun insertVersion(packId: UUID, row: VersionRow = VersionRow()): UUID` — as the
    **application** role, raw `INSERT INTO public.regulatory_pack_version (...) VALUES (...)
    RETURNING id` with every column of `VersionRow` plus `pack_id`, `created_at`, `updated_at`.
  - `fun insertParameter(versionId: UUID, revision: Int = 1, key: String = "default_language",
    valueType: String = "LANGUAGE", valueJson: String = "\"en\"",
    citation: String = "ADR 0060 D12"): UUID` — application role, `?::jsonb` for the value.
  - `fun insertLogRow(versionId: UUID, transition: String = "PROPOSE"): UUID` — application role,
    `status_from`/`status_to` `DRAFT`, `created_at`/`updated_at` `now()`, `created_by` `MAKER`.
  - `companion object { val MAKER = UUID.fromString("00000000-0000-0000-0000-0000000000a1");
    val CHECKER = UUID.fromString("00000000-0000-0000-0000-0000000000b2");
    val DIGEST = "a".repeat(64) }`

- [ ] **Step 1: Write the fixture and the failing schema test class**
  `RegulatoryPackSchemaIntegrationTests(private val dsl: DSLContext, database:
  IsolatedPostgresDatabase)`, with `fixture = RegulatorySchemaFixture(dsl, database.ownerDsl)`.
  Every refused row starts from a valid row and changes **one** column, so exactly one constraint
  can fire. Tests and their assertions:

```kotlin
@Test
fun `a pack's code agrees with its parts and each shape check refuses its row`() {
    val pack = fixture.insertPack()
    // ownerInsertPack(code, market, regulator, licenceClass, name, status): a private helper
    // writing exactly those values as the owner.
    assertViolates("chk_regulatory_pack_code") { ownerInsertPack(code = "TZ-TST-OTHER", licenceClass = "LX1") }
    assertViolates("chk_regulatory_pack_market") { ownerInsertPack(market = "tz", licenceClass = "LX2", code = "tz-TST-LX2") }
    assertViolates("chk_regulatory_pack_regulator") { ownerInsertPack(regulator = "T", licenceClass = "LX3", code = "TZ-T-LX3") }
    assertViolates("chk_regulatory_pack_licence_class") { ownerInsertPack(licenceClass = "1A", code = "TZ-TST-1A") }
    assertViolates("chk_regulatory_pack_name") { ownerInsertPack(licenceClass = "LX4", code = "TZ-TST-LX4", name = "   ") }
    assertViolates("chk_regulatory_pack_status") { ownerInsertPack(licenceClass = "LX5", code = "TZ-TST-LX5", status = "DRAFT") }
    // Same parts means the same code, so uq_regulatory_pack_code and uq_regulatory_pack_identity
    // both refuse it; which index reports first is PostgreSQL's choice, so match the shared prefix.
    // (Both constraints' existence is asserted by V59's post-condition.)
    assertViolates("uq_regulatory_pack_") { ownerInsertPack(licenceClass = pack.licenceClass, code = pack.packCode) }
}
```

  (Give each `LX…` class a unique suffix per run, e.g. `"LX1" + suffix` where
  `suffix = uuidV7().toString().takeLast(6).uppercase()`, because the database is shared.)

```kotlin
@Test
fun `each version status is accepted with its recorded columns and the checks refuse the rest`() {
    RegulatoryPackVersionStatus.entries.forEach { status ->
        fixture.insertVersion(fixture.insertPack().id, VersionRow().asStatus(status.name))
    }
    val packId = fixture.insertPack().id
    fun refused(constraint: String, row: VersionRow) =
        assertViolates(constraint) { fixture.insertVersion(packId, row) }
    val approved = VersionRow().asStatus("APPROVED")
    refused("chk_regulatory_pack_version_number", VersionRow(versionNumber = 0))
    refused("chk_regulatory_pack_version_status", VersionRow(status = "RETIRED"))
    refused("chk_regulatory_pack_version_window", VersionRow(effectiveTo = LocalDate.of(2026, 12, 31)))
    refused("chk_regulatory_pack_version_closed_when_superseded",
        VersionRow().asStatus("SUPERSEDED").copy(effectiveTo = null))
    refused("chk_regulatory_pack_version_approval", approved.copy(approvedAt = null))
    refused("chk_regulatory_pack_version_second_actor", approved.copy(approvedBy = MAKER))
    refused("chk_regulatory_pack_version_second_actor",
        approved.copy(proposedBy = CHECKER, submittedBy = MAKER, approvedBy = MAKER))
    refused("chk_regulatory_pack_version_submission",
        VersionRow().asStatus("PENDING_APPROVAL").copy(contentDigest = null))
    refused("chk_regulatory_pack_version_digest", VersionRow(contentDigest = "A".repeat(64)))
    refused("chk_regulatory_pack_version_reason",
        VersionRow().asStatus("REJECTED").copy(statusReason = null))
    refused("chk_regulatory_pack_version_reason", VersionRow(status = "CANCELLED", statusReason = "  "))
    refused("chk_regulatory_pack_version_summary", VersionRow(changeSummary = " "))
    refused("chk_regulatory_pack_version_revision", VersionRow(parameterRevision = 0))
    // A returned DRAFT may keep the return's reason.
    fixture.insertVersion(packId, VersionRow(statusReason = "Returned: cite reg 46"))
}
```

```kotlin
@Test
fun `approved versions of one pack never govern the same date`() {
    val packId = fixture.insertPack().id
    val first = VersionRow(versionNumber = 1, effectiveFrom = LocalDate.of(2027, 1, 1),
        effectiveTo = LocalDate.of(2027, 6, 30)).asStatus("APPROVED")
    fixture.insertVersion(packId, first)

    assertViolates("ex_regulatory_pack_version_no_overlap") {   // the inclusive last day
        fixture.insertVersion(packId, VersionRow(versionNumber = 2,
            effectiveFrom = LocalDate.of(2027, 6, 30)).asStatus("APPROVED"))
    }
    assertViolates("ex_regulatory_pack_version_no_overlap") {   // SUPERSEDED is in force too
        fixture.insertVersion(packId, VersionRow(versionNumber = 3,
            effectiveFrom = LocalDate.of(2027, 3, 1),
            effectiveTo = LocalDate.of(2027, 3, 31)).asStatus("SUPERSEDED"))
    }
    fixture.insertVersion(packId, VersionRow(versionNumber = 4,
        effectiveFrom = LocalDate.of(2027, 7, 1)).asStatus("APPROVED"))   // the next day
    fixture.insertVersion(packId, VersionRow(versionNumber = 5,
        effectiveFrom = LocalDate.of(2027, 2, 1)).asStatus("REJECTED"))    // not in force
    fixture.insertVersion(packId, VersionRow(versionNumber = 6,
        effectiveFrom = LocalDate.of(2027, 2, 1)))                         // DRAFT, not in force
    fixture.insertVersion(fixture.insertPack().id, first)                 // another pack
}

@Test
fun `at most one version in preparation per pack and version numbers do not repeat`() {
    val packId = fixture.insertPack().id
    val draft = fixture.insertVersion(packId, VersionRow(versionNumber = 1))
    assertViolates("uq_regulatory_pack_version_open") {
        fixture.insertVersion(packId, VersionRow(versionNumber = 2).asStatus("PENDING_APPROVAL"))
    }
    dsl.execute("UPDATE public.regulatory_pack_version SET status = 'CANCELLED', " +
        "status_reason = 'Withdrawn', updated_at = now() WHERE id = ?", draft)
    fixture.insertVersion(packId, VersionRow(versionNumber = 2))
    assertViolates("uq_regulatory_pack_version_number") {
        fixture.insertVersion(packId, VersionRow(versionNumber = 2).asStatus("REJECTED"))
    }
}

@Test
fun `a parameter is cited, shaped and unique per version revision and key`() {
    val versionId = fixture.insertVersion(fixture.insertPack().id)
    fixture.insertParameter(versionId)
    fixture.insertParameter(versionId, revision = 2)              // same key, next revision
    assertViolates("uq_regulatory_parameter_key") { fixture.insertParameter(versionId) }
    assertViolates("chk_regulatory_parameter_key") { fixture.insertParameter(versionId, key = "Bad_key") }
    assertViolates("chk_regulatory_parameter_value_type") {
        fixture.insertParameter(versionId, key = "other_key", valueType = "TEXT") }
    assertViolates("chk_regulatory_parameter_citation") {
        fixture.insertParameter(versionId, key = "blank_cited", citation = "  ") }
    assertViolates("chk_regulatory_parameter_citation") {
        fixture.insertParameter(versionId, key = "long_cited", citation = "x".repeat(501)) }
    assertViolates("chk_regulatory_parameter_revision") {
        fixture.insertParameter(versionId, key = "zero_revision", revision = 0) }
    assertViolates("fk_regulatory_parameter_version") { fixture.insertParameter(uuidV7(), key = "orphan") }
}

@Test
fun `a transition-log row names an existing version and defaults its metadata`() {
    val versionId = fixture.insertVersion(fixture.insertPack().id)
    val id = fixture.insertLogRow(versionId)
    assertEquals("{}", dsl.fetchValue(
        "SELECT metadata_jsonb::text FROM public.regulatory_pack_version_transition_log WHERE id = ?", id))
    assertViolates("fk_regulatory_pack_version_transition_log_version") { fixture.insertLogRow(uuidV7()) }
}

@Test
fun `every enum matches its database check`() {
    fun literals(constraint: String): Set<String> =
        Regex("'([A-Z_]+)'::text").findAll(
            dsl.fetchValue("SELECT pg_catalog.pg_get_constraintdef(oid) FROM pg_catalog.pg_constraint " +
                "WHERE conname = ?", constraint) as String,
        ).map { it.groupValues[1] }.toSet()
    assertEquals(RegulatoryPackStatus.entries.map { it.name }.toSet(), literals("chk_regulatory_pack_status"))
    assertEquals(RegulatoryPackVersionStatus.entries.map { it.name }.toSet(),
        literals("chk_regulatory_pack_version_status"))
    assertEquals(RegulatoryParameterValueType.entries.map { it.name }.toSet(),
        literals("chk_regulatory_parameter_value_type"))
    // chk_regulatory_pack_version (the pack's row_version CHECK) is a prefix of every version
    // CHECK name, so it is asserted by lookup, not through assertViolates.
    assertEquals("CHECK ((row_version >= 0))", dsl.fetchValue(
        "SELECT pg_catalog.pg_get_constraintdef(oid) FROM pg_catalog.pg_constraint " +
            "WHERE conname = 'chk_regulatory_pack_version' " +
            "AND conrelid = 'public.regulatory_pack'::regclass"))
}

@Test
fun `the application role may not insert or delete a pack and updates only its status columns`() {
    val pack = fixture.insertPack()
    assertPrivilegeRefused("inserting a pack") {
        dsl.execute("INSERT INTO public.regulatory_pack (pack_code, market_code, regulator, " +
            "licence_class, name, status, created_at, updated_at) VALUES ('TZ-TST-APP1', 'TZ', " +
            "'TST', 'APP1', 'App pack', 'ACTIVE', now(), now())")
    }
    listOf("name = 'Renamed'", "pack_code = 'TZ-TST-X'", "market_code = 'KE'").forEach {
        assertPrivilegeRefused("updating $it") {
            dsl.execute("UPDATE public.regulatory_pack SET $it WHERE id = ?", pack.id) }
    }
    assertPrivilegeRefused("deleting a pack") {
        dsl.execute("DELETE FROM public.regulatory_pack WHERE id = ?", pack.id) }
    assertEquals(1, dsl.execute("UPDATE public.regulatory_pack SET status = 'RETIRED', " +
        "updated_at = now(), row_version = row_version + 1 WHERE id = ?", pack.id))
}

@Test
fun `the application role updates a version's lifecycle columns only`() {
    val id = fixture.insertVersion(fixture.insertPack().id)
    listOf("pack_id = pack_id", "version_number = 9", "proposed_by = '$CHECKER'",
        "effective_from = DATE '2028-01-01'", "change_summary = 'Rewritten'").forEach {
        assertPrivilegeRefused("updating $it") {
            dsl.execute("UPDATE public.regulatory_pack_version SET $it WHERE id = ?", id) }
    }
    assertPrivilegeRefused("deleting a version") {
        dsl.execute("DELETE FROM public.regulatory_pack_version WHERE id = ?", id) }
    assertEquals(1, dsl.execute("UPDATE public.regulatory_pack_version SET status = " +
        "'PENDING_APPROVAL', submitted_by = ?, submitted_at = now(), content_digest = ?, " +
        "parameter_revision = 2, updated_at = now(), row_version = row_version + 1 WHERE id = ?",
        MAKER, DIGEST, id))
}

@Test
fun `parameters and transition-log rows are insert-only for the application role`() {
    val versionId = fixture.insertVersion(fixture.insertPack().id)
    val parameter = fixture.insertParameter(versionId)
    val log = fixture.insertLogRow(versionId)
    assertPrivilegeRefused("updating a parameter") {
        dsl.execute("UPDATE public.regulatory_parameter SET value = '\"sw\"' WHERE id = ?", parameter) }
    assertPrivilegeRefused("deleting a parameter") {
        dsl.execute("DELETE FROM public.regulatory_parameter WHERE id = ?", parameter) }
    assertPrivilegeRefused("updating a log row") {
        dsl.execute("UPDATE public.regulatory_pack_version_transition_log SET reason = 'x' WHERE id = ?", log) }
    assertPrivilegeRefused("deleting a log row") {
        dsl.execute("DELETE FROM public.regulatory_pack_version_transition_log WHERE id = ?", log) }
}
```

  (The code above fixes names, values and assertions; format it to ktlint and 100 columns.)

- [ ] **Step 2: Run it to verify it fails**

Run: `./gradlew test --tests 'com.finaxis.platform.regulatory.schema.RegulatoryPackSchemaIntegrationTests'`
Expected: FAIL, every test, with `relation "public.regulatory_pack" does not exist`.

- [ ] **Step 3: Write `V59__regulatory_pack_schema.sql`.** Transcribe this text exactly (comments
  may be reflowed to 100 columns; SQL may not change). The ERD lines each statement implements are
  in the comments.

```sql
-- Issue #503 (E0.2, epic #501): the regulatory pack schema and its permissions.
-- Design authority: docs/database/regulatory-erd.md ("Column definitions for the #503 tables",
-- "Permissions: the 42000000-... block", "Database privileges, summary") and ADR 0060 (D1, D2 as
-- amended by Q10, D3, D13, Q1). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS.
--   * regulatory_pack: a market + regulator + licence class (D2). Global platform reference data,
--     no organisation_id (D1). Rows are seeded by migration only (#511); none here.
--   * regulatory_pack_version: an effective-dated version of a pack (D3, W1's six states). Approved
--     and superseded versions of one pack never govern the same date
--     (ex_regulatory_pack_version_no_overlap); at most one version per pack is in preparation.
--   * regulatory_parameter: the cited values of a version, per parameter_revision (Q1).
--   * regulatory_pack_version_transition_log: the version's FSM log, gl_account_transition_log's
--     shape without the tenant (the shared transition executor writes it, #509).
--   * three permissions in the new E0 block 42000000-...-001 to -003 (added by Task 3 below).
--
-- GRANTS (V42's rule for a new table; ERD "Database privileges, summary"), each after a REVOKE ALL
-- so the grant holds whichever owner runs it: the pack SELECT and UPDATE of its status columns
-- (no INSERT: packs are migration-seeded); the version SELECT, INSERT and UPDATE of its lifecycle
-- columns only; parameters and the log SELECT, INSERT. No DELETE, TRUNCATE, REFERENCES or TRIGGER.
-- The grants do not make approved content immutable (Q1): #510's content check detects a change.
--
-- No trigger (ADR 0024 does not apply), no data. One transaction under a 5 s lock timeout.
-- CREATE TABLE without IF NOT EXISTS on purpose (V43's precedent). Not idempotent. Pre- and
-- post-conditions are asserted in-file.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V59: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.regulatory_pack') IS NOT NULL
        OR pg_catalog.to_regclass('public.regulatory_pack_version') IS NOT NULL
        OR pg_catalog.to_regclass('public.regulatory_parameter') IS NOT NULL
        OR pg_catalog.to_regclass('public.regulatory_pack_version_transition_log') IS NOT NULL
    THEN
        RAISE EXCEPTION 'V59: a regulatory pack table already exists; it was not created by this '
            'migration';
    END IF;
    -- ERD: "btree_gist is V6's, in schema extensions".
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_extension e
        JOIN pg_catalog.pg_namespace n ON n.oid = e.extnamespace
        WHERE e.extname = 'btree_gist' AND n.nspname = 'extensions'
    ) THEN
        RAISE EXCEPTION 'V59: btree_gist is not installed in schema extensions; V6 installs it';
    END IF;
END $$;

-- ERD "regulatory_pack": columns and the constraint table, in order.
CREATE TABLE public.regulatory_pack (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    pack_code TEXT NOT NULL,
    market_code CHAR(2) NOT NULL,
    regulator TEXT NOT NULL,
    licence_class TEXT NOT NULL,
    name TEXT NOT NULL,
    status TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_regulatory_pack_guid UNIQUE (guid),
    CONSTRAINT uq_regulatory_pack_code UNIQUE (pack_code),
    CONSTRAINT uq_regulatory_pack_identity UNIQUE (market_code, regulator, licence_class),
    CONSTRAINT chk_regulatory_pack_code
        CHECK (pack_code = market_code || '-' || regulator || '-' || licence_class),
    CONSTRAINT chk_regulatory_pack_market CHECK (market_code ~ '^[A-Z]{2}$'),
    CONSTRAINT chk_regulatory_pack_regulator CHECK (regulator ~ '^[A-Z][A-Z0-9]{1,15}$'),
    CONSTRAINT chk_regulatory_pack_licence_class
        CHECK (licence_class ~ '^[A-Z][A-Z0-9]{1,15}$'),
    CONSTRAINT chk_regulatory_pack_name
        CHECK (char_length(name) BETWEEN 1 AND 200 AND name ~ '[^[:space:]]'),
    CONSTRAINT chk_regulatory_pack_status CHECK (status IN ('ACTIVE', 'RETIRED')),
    CONSTRAINT chk_regulatory_pack_version CHECK (row_version >= 0)
);

COMMENT ON TABLE public.regulatory_pack IS
    'A market, regulator and licence class whose rules the platform holds as versioned, cited '
    'parameters (ADR 0060 D2). Global platform reference data with no tenant (D1), seeded only '
    'by migration. Issue #503.';

-- ERD "regulatory_pack_version": columns, the constraint table and the index table, in order.
CREATE TABLE public.regulatory_pack_version (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    pack_id UUID NOT NULL,
    version_number INTEGER NOT NULL,
    status TEXT NOT NULL,
    status_reason TEXT,
    effective_from DATE NOT NULL,
    effective_to DATE,
    change_summary TEXT NOT NULL,
    parameter_revision INTEGER NOT NULL,
    content_digest CHAR(64),
    proposed_by UUID NOT NULL,
    submitted_by UUID,
    submitted_at TIMESTAMPTZ,
    approved_by UUID,
    approved_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_regulatory_pack_version_guid UNIQUE (guid),
    CONSTRAINT uq_regulatory_pack_version_number UNIQUE (pack_id, version_number),
    CONSTRAINT fk_regulatory_pack_version_pack
        FOREIGN KEY (pack_id) REFERENCES public.regulatory_pack (id),
    CONSTRAINT chk_regulatory_pack_version_number CHECK (version_number > 0),
    CONSTRAINT chk_regulatory_pack_version_status CHECK (status IN ('DRAFT', 'PENDING_APPROVAL',
        'APPROVED', 'REJECTED', 'CANCELLED', 'SUPERSEDED')),
    CONSTRAINT chk_regulatory_pack_version_window
        CHECK (effective_to IS NULL OR effective_to >= effective_from),
    CONSTRAINT chk_regulatory_pack_version_closed_when_superseded
        CHECK (status <> 'SUPERSEDED' OR effective_to IS NOT NULL),
    CONSTRAINT chk_regulatory_pack_version_approval
        CHECK ((status IN ('APPROVED', 'SUPERSEDED'))
            = (approved_by IS NOT NULL AND approved_at IS NOT NULL)),
    CONSTRAINT chk_regulatory_pack_version_second_actor
        CHECK (approved_by IS NULL OR (approved_by <> proposed_by
            AND approved_by IS DISTINCT FROM submitted_by)),
    CONSTRAINT chk_regulatory_pack_version_submission
        CHECK (status NOT IN ('PENDING_APPROVAL', 'APPROVED', 'SUPERSEDED', 'REJECTED')
            OR (submitted_by IS NOT NULL AND submitted_at IS NOT NULL
                AND content_digest IS NOT NULL)),
    CONSTRAINT chk_regulatory_pack_version_digest
        CHECK (content_digest IS NULL OR content_digest ~ '^[0-9a-f]{64}$'),
    CONSTRAINT chk_regulatory_pack_version_reason
        CHECK (((status IN ('REJECTED', 'CANCELLED')) <= (status_reason IS NOT NULL))
            AND (status_reason IS NULL OR (char_length(status_reason) BETWEEN 1 AND 500
                AND status_reason ~ '[^[:space:]]'))),
    CONSTRAINT chk_regulatory_pack_version_summary
        CHECK (char_length(change_summary) BETWEEN 1 AND 2000
            AND change_summary ~ '[^[:space:]]'),
    CONSTRAINT chk_regulatory_pack_version_revision CHECK (parameter_revision > 0),
    CONSTRAINT chk_regulatory_pack_version_version CHECK (row_version >= 0),
    CONSTRAINT ex_regulatory_pack_version_no_overlap EXCLUDE USING gist (
        pack_id extensions.gist_uuid_ops WITH =,
        daterange(effective_from, effective_to, '[]') WITH &&
    ) WHERE (status IN ('APPROVED', 'SUPERSEDED'))
);

CREATE UNIQUE INDEX uq_regulatory_pack_version_open
    ON public.regulatory_pack_version (pack_id)
    WHERE status IN ('DRAFT', 'PENDING_APPROVAL');

CREATE INDEX idx_regulatory_pack_version_in_force
    ON public.regulatory_pack_version (pack_id, effective_from DESC)
    WHERE status IN ('APPROVED', 'SUPERSEDED');

COMMENT ON TABLE public.regulatory_pack_version IS
    'An effective-dated version of a regulatory pack, proposed by one platform person and '
    'approved by another (ADR 0060 D3, W1). A correction is a new version. Issue #503.';
COMMENT ON COLUMN public.regulatory_pack_version.content_digest IS
    'Lower-case hex SHA-256 of the canonical content, set at submission; compared on first load '
    'and daily with the APPROVE transition-log row (ADR 0060 Q1, #510).';
COMMENT ON CONSTRAINT ex_regulatory_pack_version_no_overlap ON public.regulatory_pack_version IS
    'Approved and superseded versions of one pack never govern the same date (ADR 0060 D3).';

-- ERD "regulatory_parameter".
CREATE TABLE public.regulatory_parameter (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    pack_version_id UUID NOT NULL,
    parameter_revision INTEGER NOT NULL,
    parameter_key TEXT NOT NULL,
    value_type TEXT NOT NULL,
    value JSONB NOT NULL,
    source_citation TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    CONSTRAINT uq_regulatory_parameter_guid UNIQUE (guid),
    CONSTRAINT uq_regulatory_parameter_key
        UNIQUE (pack_version_id, parameter_revision, parameter_key),
    CONSTRAINT fk_regulatory_parameter_version
        FOREIGN KEY (pack_version_id) REFERENCES public.regulatory_pack_version (id),
    CONSTRAINT chk_regulatory_parameter_key CHECK (parameter_key ~ '^[a-z][a-z0-9_]{1,63}$'),
    CONSTRAINT chk_regulatory_parameter_value_type CHECK (value_type IN ('BOOLEAN', 'INTEGER',
        'DECIMAL', 'PERCENT', 'MONEY', 'MONTH_DAY', 'LANGUAGE', 'LANGUAGE_LIST', 'CURRENCY',
        'TIMEZONE', 'ENUM')),
    CONSTRAINT chk_regulatory_parameter_citation
        CHECK (char_length(source_citation) BETWEEN 1 AND 500
            AND source_citation ~ '[^[:space:]]'),
    CONSTRAINT chk_regulatory_parameter_revision CHECK (parameter_revision > 0)
);

COMMENT ON TABLE public.regulatory_parameter IS
    'One cited value of a pack version''s parameter_revision (ADR 0060 D5, Q1). Insert-only: a '
    'correction is a new revision or a new version. Issue #503.';

-- ERD "regulatory_pack_version_transition_log": gl_account_transition_log (V6) without the tenant.
CREATE TABLE public.regulatory_pack_version_transition_log (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    entity_id UUID NOT NULL,
    transition_name TEXT NOT NULL,
    status_from TEXT NOT NULL,
    status_to TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    metadata_jsonb JSONB NOT NULL DEFAULT '{}'::JSONB,
    reason TEXT,
    CONSTRAINT uq_regulatory_pack_version_transition_log_guid UNIQUE (guid),
    CONSTRAINT fk_regulatory_pack_version_transition_log_version
        FOREIGN KEY (entity_id) REFERENCES public.regulatory_pack_version (id),
    CONSTRAINT chk_regulatory_pack_version_transition_log_version CHECK (row_version >= 0)
);

CREATE INDEX idx_regulatory_pack_version_transition_log_entity
    ON public.regulatory_pack_version_transition_log (entity_id, created_at DESC);

COMMENT ON TABLE public.regulatory_pack_version_transition_log IS
    'Append-only history of pack-version transitions, written by the common transition '
    'executor. The APPROVE row''s metadata carries the approved digest and parameter_revision '
    '(ADR 0060 Q1). Issue #503.';

-- ERD "Database privileges, summary".
DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.regulatory_pack, public.regulatory_pack_version, '
        'public.regulatory_parameter, public.regulatory_pack_version_transition_log FROM %I',
        app_role);
    EXECUTE format('GRANT SELECT ON TABLE public.regulatory_pack TO %I', app_role);
    EXECUTE format('GRANT UPDATE (status, updated_at, updated_by, row_version) '
        'ON TABLE public.regulatory_pack TO %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.regulatory_pack_version TO %I',
        app_role);
    EXECUTE format('GRANT UPDATE (status, status_reason, effective_to, parameter_revision, '
        'content_digest, submitted_by, submitted_at, approved_by, approved_at, updated_at, '
        'updated_by, row_version) ON TABLE public.regulatory_pack_version TO %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.regulatory_parameter TO %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.regulatory_pack_version_transition_log '
        'TO %I', app_role);
END $$;

-- ---------------------------------------------------------------------------------------------
-- Post-conditions: the schema and the grants
-- ---------------------------------------------------------------------------------------------

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    tbl text;
    col text;
    con text;
BEGIN
    FOREACH tbl IN ARRAY ARRAY['regulatory_pack', 'regulatory_pack_version',
        'regulatory_parameter', 'regulatory_pack_version_transition_log'] LOOP
        IF NOT pg_catalog.has_table_privilege(app_role, 'public.' || tbl, 'SELECT')
            OR pg_catalog.has_table_privilege(app_role, 'public.' || tbl, 'UPDATE')
            OR pg_catalog.has_table_privilege(app_role, 'public.' || tbl, 'DELETE')
            OR pg_catalog.has_table_privilege(app_role, 'public.' || tbl, 'TRUNCATE')
            OR pg_catalog.has_table_privilege(app_role, 'public.' || tbl, 'REFERENCES')
            OR pg_catalog.has_table_privilege(app_role, 'public.' || tbl, 'TRIGGER')
            OR pg_catalog.has_table_privilege(app_role, 'public.' || tbl, 'INSERT')
                <> (tbl <> 'regulatory_pack')
        THEN
            RAISE EXCEPTION 'V59 post-condition failed: % holds the wrong table privileges on %',
                app_role, tbl;
        END IF;
    END LOOP;

    FOR tbl, col IN
        SELECT c.relname::text, a.attname::text
        FROM pg_catalog.pg_attribute a
        JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
        JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public' AND a.attnum > 0 AND NOT a.attisdropped
          AND c.relname IN ('regulatory_pack', 'regulatory_pack_version',
              'regulatory_parameter', 'regulatory_pack_version_transition_log')
    LOOP
        IF pg_catalog.has_column_privilege(app_role, 'public.' || tbl, col, 'UPDATE') <> (
            (tbl = 'regulatory_pack'
                AND col IN ('status', 'updated_at', 'updated_by', 'row_version'))
            OR (tbl = 'regulatory_pack_version'
                AND col IN ('status', 'status_reason', 'effective_to', 'parameter_revision',
                    'content_digest', 'submitted_by', 'submitted_at', 'approved_by',
                    'approved_at', 'updated_at', 'updated_by', 'row_version'))
        ) THEN
            RAISE EXCEPTION 'V59 post-condition failed: % UPDATE on %.% is not the documented '
                'grant', app_role, tbl, col;
        END IF;
    END LOOP;

    FOREACH con IN ARRAY ARRAY['uq_regulatory_pack_guid', 'uq_regulatory_pack_code',
        'uq_regulatory_pack_identity', 'chk_regulatory_pack_code', 'chk_regulatory_pack_market',
        'chk_regulatory_pack_regulator', 'chk_regulatory_pack_licence_class',
        'chk_regulatory_pack_name', 'chk_regulatory_pack_status', 'chk_regulatory_pack_version']
    LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
            WHERE conname = con AND conrelid = 'public.regulatory_pack'::regclass) THEN
            RAISE EXCEPTION 'V59 post-condition failed: regulatory_pack lacks %', con;
        END IF;
    END LOOP;
    FOREACH con IN ARRAY ARRAY['uq_regulatory_pack_version_guid',
        'uq_regulatory_pack_version_number', 'fk_regulatory_pack_version_pack',
        'chk_regulatory_pack_version_number', 'chk_regulatory_pack_version_status',
        'chk_regulatory_pack_version_window', 'chk_regulatory_pack_version_closed_when_superseded',
        'chk_regulatory_pack_version_approval', 'chk_regulatory_pack_version_second_actor',
        'chk_regulatory_pack_version_submission', 'chk_regulatory_pack_version_digest',
        'chk_regulatory_pack_version_reason', 'chk_regulatory_pack_version_summary',
        'chk_regulatory_pack_version_revision', 'chk_regulatory_pack_version_version',
        'ex_regulatory_pack_version_no_overlap']
    LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
            WHERE conname = con AND conrelid = 'public.regulatory_pack_version'::regclass) THEN
            RAISE EXCEPTION 'V59 post-condition failed: regulatory_pack_version lacks %', con;
        END IF;
    END LOOP;
    FOREACH con IN ARRAY ARRAY['uq_regulatory_parameter_guid', 'uq_regulatory_parameter_key',
        'fk_regulatory_parameter_version', 'chk_regulatory_parameter_key',
        'chk_regulatory_parameter_value_type', 'chk_regulatory_parameter_citation',
        'chk_regulatory_parameter_revision']
    LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint
            WHERE conname = con AND conrelid = 'public.regulatory_parameter'::regclass) THEN
            RAISE EXCEPTION 'V59 post-condition failed: regulatory_parameter lacks %', con;
        END IF;
    END LOOP;
    FOREACH con IN ARRAY ARRAY['uq_regulatory_pack_version_transition_log_guid',
        'fk_regulatory_pack_version_transition_log_version',
        'chk_regulatory_pack_version_transition_log_version']
    LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint WHERE conname = con
            AND conrelid = 'public.regulatory_pack_version_transition_log'::regclass) THEN
            RAISE EXCEPTION 'V59 post-condition failed: the transition log lacks %', con;
        END IF;
    END LOOP;
    IF pg_catalog.to_regclass('public.uq_regulatory_pack_version_open') IS NULL
        OR pg_catalog.to_regclass('public.idx_regulatory_pack_version_in_force') IS NULL
        OR pg_catalog.to_regclass('public.idx_regulatory_pack_version_transition_log_entity')
            IS NULL
    THEN
        RAISE EXCEPTION 'V59 post-condition failed: a regulatory pack index is missing';
    END IF;
    IF (SELECT contype FROM pg_catalog.pg_constraint
        WHERE conname = 'ex_regulatory_pack_version_no_overlap') <> 'x' THEN
        RAISE EXCEPTION 'V59 post-condition failed: ex_regulatory_pack_version_no_overlap is not '
            'an exclusion constraint';
    END IF;
END $$;
```

- [ ] **Step 4: Regenerate jOOQ and read the generated names**

Run: `./gradlew compileKotlin` then
`ls build/generated-src/jooq/main/com/finaxis/platform/jooq/tables/ | grep Regulatory` and
`grep -n "val VALUE\b\|val VALUE_" build/generated-src/jooq/main/com/finaxis/platform/jooq/tables/RegulatoryParameter.kt`
Expected: `RegulatoryPack.kt`, `RegulatoryPackVersion.kt`,
`RegulatoryPackVersionTransitionLog.kt`, `RegulatoryParameter.kt`; the parameter's JSON field is
`VALUE`. **If jOOQ named it differently, Tasks 4-5 use the generated name; never rename the
column.** Note the name in the task report.

- [ ] **Step 5: Register the tables in the privilege maps and the table list**
  - `NarrowedTablePrivileges.TABLES`, with a `// V59 (#503): ...` comment like `V56`'s:
    `"regulatory_pack" to Narrowed(setOf("SELECT"), setOf("status", "updated_at", "updated_by",
    "row_version"))`; `"regulatory_pack_version" to appendOnly.copy(updatableColumns =` the twelve
    lifecycle columns of Global Constraints`)`; `"regulatory_parameter" to appendOnly`;
    `"regulatory_pack_version_transition_log" to appendOnly`.
  - `ApplicationRolePrivilegesTests.\`column-level update grants exist on the tables that need them
    and nowhere else\``: add `"regulatory_pack"` and `"regulatory_pack_version"` to the expected set.
  - `FoundationApplicationTables.APPLICATION_TABLES`: insert, after `"reference_sequence",`,
    `"regulatory_pack", "regulatory_pack_version", "regulatory_pack_version_transition_log",
    "regulatory_parameter",` (C-collation order) and add "`V59` the four regulatory pack tables"
    to the KDoc's list.

- [ ] **Step 6: Run the tests to verify they pass**

Run: `./gradlew test --tests 'com.finaxis.platform.regulatory.schema.RegulatoryPackSchemaIntegrationTests'
--tests 'com.finaxis.platform.foundation.ApplicationRolePrivilegesTests'
--tests 'com.finaxis.platform.foundation.FoundationSchemaGuidTests'
--tests 'com.finaxis.platform.foundation.FoundationSchemaMigrationTests'
--tests 'com.finaxis.platform.config.DatabaseApplicationRolePrivilegeCheckTests'`
Expected: PASS. (A Flyway failure naming `V59 post-condition failed` means the SQL drifted from
Step 3: fix the SQL, not the assertion.)

- [ ] **Step 7: Documentation**
  - `CLAUDE.md` "Database and identifiers": add after the `V58` entry a `V59__regulatory_pack_schema.sql`
    entry in the house style: four global tables (no `organisation_id`, D1), the exclusion
    constraint over `APPROVED`/`SUPERSEDED`, `uq_regulatory_pack_version_open`, the four grants
    exactly as Global Constraints, `NarrowedTablePrivileges` and `ApplicationRolePrivilegesTests`,
    one transaction, `lock_timeout` 5 s, asserts in-file, not idempotent, no trigger; "**A test
    fixture that inserts a `regulatory_pack` does it as the owner** (`IsolatedPostgresDatabase.ownerDsl`):
    the application role has no `INSERT` on it." In the closing summary paragraph add
    "`V59` is the regulatory pack schema (four tables, the first `regulatory` migration)."
  - `docs/database/regulatory-erd.md`: change "**Nothing here is built.** No E0 migration exists,
    the `regulatory` module does not exist yet, and every table below is designed, not built." to
    "**#503's four tables are built** (`V59`) and the `regulatory` module exists; every other table
    below is designed, not built."; in "Migration numbers" change #503's "one, next free" to
    "`V59`"; in the transition-log paragraph name the index
    `idx_regulatory_pack_version_transition_log_entity` `(entity_id, created_at DESC)`.

- [ ] **Step 8: Commit**

```bash
git add src/main/resources/db/migration/V59__regulatory_pack_schema.sql \
  src/main/kotlin/com/finaxis/platform/config/NarrowedTablePrivileges.kt \
  src/test/kotlin/com/finaxis/platform/regulatory/schema \
  src/test/kotlin/com/finaxis/platform/foundation/ApplicationRolePrivilegesTests.kt \
  src/test/kotlin/com/finaxis/platform/foundation/FoundationApplicationTables.kt \
  CLAUDE.md docs/database/regulatory-erd.md
git commit -m "feat(regulatory): add the pack schema with narrowed grants in V59 (#503)"
```

---

### Task 3: The three `regulatory_pack.*` permissions

**Files:**
- Modify: `src/main/resources/db/migration/V59__regulatory_pack_schema.sql`
- Create: `src/main/kotlin/com/finaxis/platform/regulatory/domain/RegulatoryPermissions.kt`
- Create: `src/main/kotlin/com/finaxis/platform/regulatory/domain/RegulatoryAuditActions.kt`
- Create: `src/test/kotlin/com/finaxis/platform/regulatory/schema/RegulatoryPackPermissionsIntegrationTests.kt`
- Modify: `src/test/kotlin/com/finaxis/platform/iam/PermissionCatalogueMetadataTests.kt`,
  `src/test/kotlin/com/finaxis/platform/foundation/FoundationSeedDataTests.kt`,
  `src/test/kotlin/com/finaxis/platform/iam/adapter/outbound/persistence/JooqIamPermissionQueriesTests.kt`,
  `src/test/kotlin/com/finaxis/platform/common/audit/HighRiskOperationAuditCoverageTests.kt`
- Modify: `docs/security/authorization-model.md`, `CLAUDE.md`

**Interfaces:**
- Produces (package `com.finaxis.platform.regulatory.domain`):
  - `object RegulatoryPermissions { const val PACK_VIEW = "regulatory_pack.view";
    const val PACK_PROPOSE = "regulatory_pack.propose"; const val PACK_APPROVE =
    "regulatory_pack.approve"; val ALL: Set<String> = setOf(PACK_VIEW, PACK_PROPOSE,
    PACK_APPROVE) }`
  - `object RegulatoryAuditActions { const val PACK_VERSION_PROPOSE =
    "regulatory_pack_version.propose"; const val PACK_VERSION_APPROVE =
    "regulatory_pack_version.approve" }` — KDoc: the actions `AuditService.lifecycleTransitionCommand`
    will derive from aggregate type `REGULATORY_PACK_VERSION` and transitions `PROPOSE`/`APPROVE`
    once #509 builds the FSM; declared now so the audit-coverage registry can name them (decision
    D-A). **Only under D-A's default; drop this file if the coordinator chooses the `MEDIUM`
    alternative.**

- [ ] **Step 1: Write the failing test** `RegulatoryPackPermissionsIntegrationTests(private val
  jdbcTemplate: JdbcTemplate)`:

```kotlin
@Test
fun `the three codes are the regulatory module's, with their exact metadata`() {
    val rows = jdbcTemplate.queryForList(
        "SELECT id::text AS id, permission_code, module_code, risk_level, status, kind, " +
            "grant_scope FROM permission WHERE module_code = 'regulatory' ORDER BY id")
    assertEquals(
        listOf(
            listOf(ID_VIEW, "regulatory_pack.view", "LOW", "VIEW"),
            listOf(ID_PROPOSE, "regulatory_pack.propose", "HIGH", "MUTATION"),
            listOf(ID_APPROVE, "regulatory_pack.approve", "HIGH", "MUTATION"),
        ),
        rows.map { listOf(it["id"], it["permission_code"], it["risk_level"], it["kind"]) },
    )
    assertTrue(rows.all { it["status"] == "ACTIVE" && it["grant_scope"] == "PLATFORM" })
    assertEquals(RegulatoryPermissions.ALL, rows.map { it["permission_code"] }.toSet())
    assertEquals(listOf(ID_VIEW, ID_PROPOSE, ID_APPROVE), jdbcTemplate.queryForList(
        "SELECT id::text FROM permission WHERE id::text LIKE '42000000-%' ORDER BY id",
        String::class.java))
}

@Test
fun `each mutation requires the pack view and the view requires nothing`() {
    // requiredViews(code): the permission_view_requirement codes for `code`.
    assertEquals(setOf("regulatory_pack.view"), requiredViews("regulatory_pack.propose"))
    assertEquals(setOf("regulatory_pack.view"), requiredViews("regulatory_pack.approve"))
    assertEquals(emptySet(), requiredViews("regulatory_pack.view"))
}

@Test
fun `only the platform super admin holds a regulatory pack code`() {
    val holders = jdbcTemplate.queryForList(
        "SELECT DISTINCT rp.role_id::text FROM role_permission rp " +
            "JOIN permission p ON p.id = rp.permission_id WHERE p.module_code = 'regulatory'",
        String::class.java)
    assertEquals(listOf(PLATFORM_SUPER_ADMIN), holders)
    assertEquals(3L, jdbcTemplate.queryForObject(
        "SELECT COUNT(*) FROM role_permission rp JOIN permission p ON p.id = rp.permission_id " +
            "WHERE p.module_code = 'regulatory' AND rp.role_id = ?::uuid",
        Long::class.java, PLATFORM_SUPER_ADMIN))
    assertEquals(0L, jdbcTemplate.queryForObject(
        "SELECT COUNT(*) FROM membership_permission mp JOIN permission p " +
            "ON p.id = mp.permission_id WHERE p.module_code = 'regulatory'", Long::class.java))
}
```

  with `ID_VIEW = "42000000-0000-0000-0000-000000000001"`, `ID_PROPOSE = "…-000000000002"`,
  `ID_APPROVE = "…-000000000003"`, `PLATFORM_SUPER_ADMIN = "50000000-0000-0000-0000-000000000001"`.

- [ ] **Step 2: Run it to verify it fails**

Run: `./gradlew test --tests 'com.finaxis.platform.regulatory.schema.RegulatoryPackPermissionsIntegrationTests'`
Expected: FAIL at compile (`Unresolved reference 'RegulatoryPermissions'`); after Step 3's object
exists, FAIL with `expected:<[[42000000-…-001, …]]> but was:<[]>`.

- [ ] **Step 3: Write `RegulatoryPermissions` and (D-A) `RegulatoryAuditActions`** as under
  Interfaces, each with KDoc citing the ERD's permission table.

- [ ] **Step 4: Extend `V59`.** (a) Append to the **first** `DO` block, before its `END $$;`:

```sql
    IF NOT EXISTS (
        SELECT 1 FROM role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V59: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM permission WHERE permission_code = 'tenant.view') THEN
        RAISE EXCEPTION 'V59: the permission catalogue is not seeded (V2)';
    END IF;
    -- ERD: "each migration asserts in-file that the ids it takes are free". #503 opens the block.
    IF EXISTS (
        SELECT 1 FROM permission
        WHERE id::text LIKE '42000000-%' OR permission_code LIKE 'regulatory\_pack.%'
    ) THEN
        RAISE EXCEPTION 'V59: the E0 permission block 42000000-... or a regulatory_pack code is '
            'already taken';
    END IF;
```

  (b) Append to the end of the file:

```sql
-- ---------------------------------------------------------------------------------------------
-- The permissions (ERD "Permissions: the 42000000-... block", ids 001-003)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('42000000-0000-0000-0000-000000000001', 'regulatory_pack.view', 'View regulatory packs',
     'regulatory',
     'Read the regulatory packs, their versions, parameters and transition history: a platform '
     || 'read, held by PLATFORM_SUPER_ADMIN.',
     'LOW', 'ACTIVE', 'VIEW', 'PLATFORM', NOW(), NOW()),
    ('42000000-0000-0000-0000-000000000002', 'regulatory_pack.propose',
     'Propose a regulatory pack version', 'regulatory',
     'Propose, amend, submit and withdraw a version of a regulatory pack: the platform maker '
     || '(ADR 0060 W1).',
     'HIGH', 'ACTIVE', 'MUTATION', 'PLATFORM', NOW(), NOW()),
    ('42000000-0000-0000-0000-000000000003', 'regulatory_pack.approve',
     'Approve a regulatory pack version', 'regulatory',
     'Approve, return or reject a regulatory pack version that another platform person proposed '
     || 'and submitted: the platform checker (ADR 0060 W1).',
     'HIGH', 'ACTIVE', 'MUTATION', 'PLATFORM', NOW(), NOW());

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'regulatory_pack.view'
WHERE mutation.permission_code IN ('regulatory_pack.propose', 'regulatory_pack.approve');

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23). The three are PLATFORM scope, so no
-- tenant administrator receives them, and no other seeded role does (ERD: "No non-admin seeded
-- bundle gets any E0 code").
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.module_code = 'regulatory';

DO $$
DECLARE
    seeded BIGINT;
    paired BIGINT;
    held BIGINT;
    elsewhere BIGINT;
BEGIN
    SELECT COUNT(*) INTO seeded FROM permission
    WHERE module_code = 'regulatory' AND status = 'ACTIVE' AND grant_scope = 'PLATFORM'
      AND ((id = '42000000-0000-0000-0000-000000000001' AND permission_code = 'regulatory_pack.view'
              AND kind = 'VIEW' AND risk_level = 'LOW')
        OR (id = '42000000-0000-0000-0000-000000000002'
              AND permission_code = 'regulatory_pack.propose'
              AND kind = 'MUTATION' AND risk_level = 'HIGH')
        OR (id = '42000000-0000-0000-0000-000000000003'
              AND permission_code = 'regulatory_pack.approve'
              AND kind = 'MUTATION' AND risk_level = 'HIGH'));
    IF seeded <> 3 THEN
        RAISE EXCEPTION 'V59 post-condition failed: expected three regulatory_pack permissions '
            'but found % matching', seeded;
    END IF;

    SELECT COUNT(*) INTO paired
    FROM permission_view_requirement r
    JOIN permission m ON m.id = r.permission_id
    JOIN permission v ON v.id = r.required_view_permission_id
    WHERE m.module_code = 'regulatory';
    IF paired <> 2 OR EXISTS (
        SELECT 1 FROM permission_view_requirement r
        JOIN permission m ON m.id = r.permission_id
        JOIN permission v ON v.id = r.required_view_permission_id
        WHERE m.module_code = 'regulatory' AND v.permission_code <> 'regulatory_pack.view'
    ) THEN
        RAISE EXCEPTION 'V59 post-condition failed: each regulatory_pack mutation must require '
            'exactly regulatory_pack.view';
    END IF;

    SELECT COUNT(*) INTO held FROM role_permission rp JOIN permission p ON p.id = rp.permission_id
    WHERE p.module_code = 'regulatory' AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    SELECT COUNT(*) INTO elsewhere FROM role_permission rp
    JOIN permission p ON p.id = rp.permission_id
    WHERE p.module_code = 'regulatory' AND rp.role_id <> '50000000-0000-0000-0000-000000000001';
    IF held <> 3 OR elsewhere <> 0 THEN
        RAISE EXCEPTION 'V59 post-condition failed: PLATFORM_SUPER_ADMIN holds % of 3 '
            'regulatory_pack codes and % other grant(s) exist', held, elsewhere;
    END IF;
END $$;
```

- [ ] **Step 5: Update the catalogue tests** (exact edits):
  - `PermissionCatalogueMetadataTests`: `CATALOGUE_SIZE = 100`, `VIEW_COUNT = 21`,
    `MUTATION_COUNT = 76`, `PLATFORM_SCOPE_COUNT = 18` (`TENANT_SCOPE_COUNT` stays 82); the message
    `"the live catalogue is 97 codes"` → `"the live catalogue is 100 codes"`; rename the two
    count-bearing tests to `` `the catalogue holds twenty one views, three context codes and seventy
    six mutations` `` and `` `eighteen codes are platform scope and eighty two are tenant scope` ``;
    add the three codes to `PLATFORM_CODES`; add
    `"regulatory_pack.propose" to setOf("regulatory_pack.view")` and
    `"regulatory_pack.approve" to setOf("regulatory_pack.view")` to `EXPECTED_REQUIREMENTS`
    (`MUTATION_COUNT + 4` stays correct: one view each).
  - `FoundationSeedDataTests`: `EXPECTED_CATALOGUE_SIZE = 100`; add `"regulatory_pack.approve"`,
    `"regulatory_pack.propose"`, `"regulatory_pack.view"` to `expectedPermissionCodes` in its sort
    position.
  - `JooqIamPermissionQueriesTests` `searchPermissions keeps paging and sorting on the catalogue`:
    `97` → `100`, `assertEquals(7, last.items.size)` → `assertEquals(10, last.items.size)`; in the
    risk-level test `< 97` → `< 100`.
  - `HighRiskOperationAuditCoverageTests` (D-A default): add to `auditedActionByPermission`
    `"regulatory_pack.approve" to "regulatory_pack_version.approve"` and
    `"regulatory_pack.propose" to "regulatory_pack_version.propose"`; set
    `pendingEnforcement = mapOf("regulatory_pack_version.approve" to "#509",
    "regulatory_pack_version.propose" to "#509")` and `MAXIMUM_PENDING_ENFORCEMENT = 2`; amend the
    `pendingEnforcement` KDoc: "#503 seeds the two HIGH `regulatory_pack` codes ahead of #509's
    pack-version lifecycle, as #34 seeded the accounting catalogue; #509 wires both and returns this
    to empty and the ceiling to 0."

- [ ] **Step 6: Run the tests to verify they pass**

Run: `./gradlew test --tests 'com.finaxis.platform.regulatory.schema.RegulatoryPackPermissionsIntegrationTests'
--tests 'com.finaxis.platform.iam.PermissionCatalogueMetadataTests'
--tests 'com.finaxis.platform.iam.SeededRolesDriftTests'
--tests 'com.finaxis.platform.foundation.FoundationSeedDataTests'
--tests 'com.finaxis.platform.iam.adapter.outbound.persistence.JooqIamPermissionQueriesTests'
--tests 'com.finaxis.platform.common.audit.HighRiskOperationAuditCoverageTests'
--tests 'com.finaxis.platform.foundation.PermissionCatalogueMetadataMigrationTests'`
Expected: PASS.

- [ ] **Step 7: Documentation**
  - `docs/security/authorization-model.md` "Permission catalogue and roles": append a sentence
    after the module-code list: "`V59` (#503, ADR 0060) opens the E0 block `42000000-…` with three
    `PLATFORM`-scope codes under the new module code `regulatory`: `regulatory_pack.view` (`LOW`),
    `regulatory_pack.propose` and `regulatory_pack.approve` (`HIGH`), held by
    `PLATFORM_SUPER_ADMIN` only; no route checks them until #509 and #513." Add the table row
    `` | `regulatory_pack.propose`, `approve` | `regulatory_pack.view` | `` to "Catalogue metadata".
  - `CLAUDE.md` `V59` entry: append "Seeds `regulatory_pack.view` (`VIEW`, `LOW`, `…001`),
    `regulatory_pack.propose` and `regulatory_pack.approve` (`MUTATION`, `HIGH`, `…002`, `…003`,
    each requiring `regulatory_pack.view`), all `PLATFORM` scope, module `regulatory`, granted to
    `PLATFORM_SUPER_ADMIN` only; the catalogue is now 100 codes, 99 `ACTIVE`; the E0 block is
    `…001`-`…003`. The two HIGH codes are in `HighRiskOperationAuditCoverageTests`'
    `pendingEnforcement` until #509 audits them."

- [ ] **Step 8: Commit**

```bash
git add src/main/resources/db/migration/V59__regulatory_pack_schema.sql \
  src/main/kotlin/com/finaxis/platform/regulatory/domain \
  src/test/kotlin/com/finaxis/platform/regulatory/schema/RegulatoryPackPermissionsIntegrationTests.kt \
  src/test/kotlin/com/finaxis/platform/iam src/test/kotlin/com/finaxis/platform/foundation \
  src/test/kotlin/com/finaxis/platform/common/audit/HighRiskOperationAuditCoverageTests.kt \
  docs/security/authorization-model.md CLAUDE.md
git commit -m "feat(regulatory): seed the regulatory_pack permissions in the 42000000 block (#503)"
```

---

### Task 4: Pack and version ports and their jOOQ stores

**Files:**
- Create: `src/main/kotlin/com/finaxis/platform/regulatory/application/packs/RegulatoryPackPorts.kt`
- Create: `src/main/kotlin/com/finaxis/platform/regulatory/adapter/outbound/persistence/TransactionAssertions.kt`
- Create: `.../adapter/outbound/persistence/JooqRegulatoryPackStore.kt`
- Create: `.../adapter/outbound/persistence/JooqRegulatoryPackVersionStore.kt`
- Test: `src/test/kotlin/com/finaxis/platform/regulatory/adapter/outbound/persistence/JooqRegulatoryPackStoreIntegrationTests.kt`,
  `JooqRegulatoryPackVersionStoreIntegrationTests.kt`

**Interfaces:**
- Consumes: Task 1's domain types; Task 2's tables and `RegulatorySchemaFixture`.
- Produces (package `com.finaxis.platform.regulatory.application.packs`):

```kotlin
interface RegulatoryPackStore {
    /** The pack by id, without locking; null when none. */
    fun findById(packId: UUID): RegulatoryPack?
    /** The pack by its code (`uq_regulatory_pack_code`), without locking; null when none. */
    fun findByCode(packCode: String): RegulatoryPack?
    /** Takes the row `FOR SHARE` (a version proposal's and a binding's lock); needs a transaction. */
    fun lockForShare(packId: UUID): RegulatoryPack?
}

data class NewRegulatoryPackVersion(
    val packId: UUID,
    val versionNumber: Int,
    val effectiveFrom: LocalDate,
    val changeSummary: String,
    val proposedBy: UUID,
)

/** Every column the application role may update on a version (ERD grant), as a whole state. */
data class RegulatoryPackVersionLifecycleChange(
    val status: RegulatoryPackVersionStatus,
    val statusReason: String?,
    val effectiveTo: LocalDate?,
    val parameterRevision: Int,
    val contentDigest: String?,
    val submittedBy: UUID?,
    val submittedAt: OffsetDateTime?,
    val approvedBy: UUID?,
    val approvedAt: OffsetDateTime?,
    val updatedBy: UUID,
) {
    companion object {
        /** [current]'s lifecycle columns unchanged, attributed to [updatedBy]; callers `copy` it. */
        fun from(current: RegulatoryPackVersion, updatedBy: UUID): RegulatoryPackVersionLifecycleChange
    }
}

interface RegulatoryPackVersionStore {
    /** Inserts a `DRAFT` at `parameter_revision` 1; needs a transaction. */
    fun insert(version: NewRegulatoryPackVersion): RegulatoryPackVersion
    fun findById(versionId: UUID): RegulatoryPackVersion?
    /** Takes the row `FOR UPDATE`; needs a transaction. */
    fun lockForUpdate(versionId: UUID): RegulatoryPackVersion?
    /**
     * Writes [change] to [current], conditional on its id and [RegulatoryPackVersion.rowVersion];
     * stamps `updated_at` and `row_version + 1`. Null when the condition no longer held.
     */
    fun updateLifecycle(
        current: RegulatoryPackVersion,
        change: RegulatoryPackVersionLifecycleChange,
    ): RegulatoryPackVersion?
}
```

- Adapters: `@Component class JooqRegulatoryPackStore(private val dsl: DSLContext) :
  RegulatoryPackStore` and `@Component class JooqRegulatoryPackVersionStore(private val dsl:
  DSLContext, private val clock: Clock) : RegulatoryPackVersionStore`; `internal fun
  requireActiveTransaction(operation: String)` in `TransactionAssertions.kt`, the same body and
  message as accounting's (`TransactionSynchronizationManager.isActualTransactionActive()`), KDoc
  saying it mirrors `accounting.adapter.outbound.persistence.requireActiveTransaction` because
  that one is module-internal.

- [ ] **Step 1: Write the failing tests.** Both classes take `(store, dsl: DSLContext, database:
  IsolatedPostgresDatabase, transactionManager: PlatformTransactionManager)`, a
  `RegulatorySchemaFixture(dsl, database.ownerDsl)` and a `TransactionTemplate`. Assertions:

```kotlin
// JooqRegulatoryPackStoreIntegrationTests
@Test
fun `a pack is read by id and by code`() {
    val pack = fixture.insertPack()
    val read = assertNotNull(store.findById(pack.id))
    assertEquals(pack.packCode, read.packCode)
    assertEquals("TZ", read.marketCode)
    assertEquals("TST", read.regulator)
    assertEquals(pack.licenceClass, read.licenceClass)
    assertEquals(RegulatoryPackStatus.ACTIVE, read.status)
    assertEquals(0L, read.rowVersion)
    assertEquals(read, store.findByCode(pack.packCode))
    assertNull(store.findById(uuidV7()))
    assertNull(store.findByCode("ZZ-NONE-X1"))
}

@Test
fun `the application role can take the pack's share lock inside a transaction only`() {
    val pack = fixture.insertPack()
    assertEquals(pack.id, transactions.execute { store.lockForShare(pack.id) }?.id)
    assertFailsWith<IllegalStateException> { store.lockForShare(pack.id) }
}

// JooqRegulatoryPackVersionStoreIntegrationTests
@Test
fun `a proposed version is a revision one draft and round-trips`() {
    val packId = fixture.insertPack().id
    val inserted = inTransaction { store.insert(NewRegulatoryPackVersion(packId, 1,
        LocalDate.of(2027, 1, 1), "First version", MAKER)) }
    assertEquals(RegulatoryPackVersionStatus.DRAFT, inserted.status)
    assertEquals(1, inserted.parameterRevision)
    assertEquals(MAKER, inserted.proposedBy)
    assertNull(inserted.contentDigest); assertNull(inserted.submittedBy); assertNull(inserted.approvedBy)
    assertEquals(0L, inserted.rowVersion)
    assertEquals(inserted, store.findById(inserted.id))
}

@Test
fun `a lifecycle change writes only granted columns and a stale one writes nothing`() {
    val packId = fixture.insertPack().id
    val draft = inTransaction { store.insert(NewRegulatoryPackVersion(packId, 1,
        LocalDate.of(2027, 1, 1), "First version", MAKER)) }
    val submittedAt = OffsetDateTime.parse("2026-12-17T10:00:00Z")
    val submitted = inTransaction {
        val locked = assertNotNull(store.lockForUpdate(draft.id))
        store.updateLifecycle(locked, RegulatoryPackVersionLifecycleChange.from(locked, MAKER)
            .copy(status = RegulatoryPackVersionStatus.PENDING_APPROVAL, parameterRevision = 2,
                contentDigest = DIGEST, submittedBy = MAKER, submittedAt = submittedAt))
    }
    assertNotNull(submitted)
    assertEquals(RegulatoryPackVersionStatus.PENDING_APPROVAL, submitted.status)
    assertEquals(2, submitted.parameterRevision)
    assertEquals(DIGEST, submitted.contentDigest)
    assertEquals(submittedAt.toInstant(), submitted.submittedAt?.toInstant())
    assertEquals(1L, submitted.rowVersion)
    assertEquals(draft.effectiveFrom, submitted.effectiveFrom)       // untouched
    assertEquals(draft.changeSummary, submitted.changeSummary)       // untouched

    val stale = inTransaction { store.updateLifecycle(draft, RegulatoryPackVersionLifecycleChange
        .from(draft, MAKER).copy(status = RegulatoryPackVersionStatus.CANCELLED,
            statusReason = "Withdrawn")) }
    assertNull(stale)
    assertEquals(submitted, store.findById(draft.id))
}

@Test
fun `writing and locking need a transaction`() {
    val packId = fixture.insertPack().id
    assertFailsWith<IllegalStateException> {
        store.insert(NewRegulatoryPackVersion(packId, 1, LocalDate.of(2027, 1, 1), "x", MAKER)) }
    assertFailsWith<IllegalStateException> { store.lockForUpdate(uuidV7()) }
}
```

- [ ] **Step 2: Run them to verify they fail**

Run: `./gradlew test --tests 'com.finaxis.platform.regulatory.adapter.outbound.persistence.JooqRegulatoryPack*'`
Expected: FAIL at compile, `Unresolved reference 'RegulatoryPackStore'` (and the version types).

- [ ] **Step 3: Write the ports** (`RegulatoryPackPorts.kt`, as under Interfaces, KDoc on each
  member) **and the two adapters.** Mirror `JooqExchangeRateStore`: `selectFrom(...).where(id)
  .fetchOne()?.let(::toDomain)`; `forShare()` / `forUpdate()` after `requireActiveTransaction`;
  `insert` sets `STATUS = DRAFT`, `PARAMETER_REVISION = 1`, `CREATED_AT = UPDATED_AT =
  OffsetDateTime.now(clock)`, `CREATED_BY = UPDATED_BY = proposedBy`, then `.returning()
  .fetchSingle()`; `updateLifecycle` is one `UPDATE ... SET` of exactly the twelve granted columns
  (the ten in the change, `UPDATED_AT = now`, `ROW_VERSION = current.rowVersion + 1`) `WHERE ID =
  current.id AND ROW_VERSION = current.rowVersion` `.returning().fetchOne()`. Statuses map with
  `enumValueOf`/`.name`. Class KDoc states the grant it writes within (ERD) and that no method
  inserts a pack (the application role cannot).

- [ ] **Step 4: Run them to verify they pass**

Run: `./gradlew test --tests 'com.finaxis.platform.regulatory.adapter.outbound.persistence.JooqRegulatoryPack*'`
Expected: PASS (two classes).

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/com/finaxis/platform/regulatory src/test/kotlin/com/finaxis/platform/regulatory
git commit -m "feat(regulatory): add the pack and pack-version stores (#503)"
```

---

### Task 5: Parameter store and the transition-log writer; module status in CLAUDE.md

**Files:**
- Create: `src/main/kotlin/com/finaxis/platform/regulatory/application/packs/RegulatoryParameterPorts.kt`
- Create: `.../adapter/outbound/persistence/JooqRegulatoryParameterStore.kt`
- Create: `.../adapter/outbound/persistence/JooqRegulatoryTransitionLogWriter.kt`
- Test: `.../persistence/JooqRegulatoryParameterStoreIntegrationTests.kt`,
  `.../persistence/JooqRegulatoryTransitionLogWriterIntegrationTests.kt`
- Modify: `CLAUDE.md`

**Interfaces:**
- Consumes: Task 1 domain (`RegulatoryParameter`, `RegulatoryParameterValueType`,
  `RegulatoryPackVersion.AGGREGATE_TYPE`), Task 4's `requireActiveTransaction` and
  `RegulatoryPackVersionStore` (tests create versions through it or the fixture),
  `com.finaxis.platform.common.transitions.TransitionLog`, `TransitionLogWriter`,
  `TransitionLogRepository`.
- Produces (package `com.finaxis.platform.regulatory.application.packs`):

```kotlin
data class NewRegulatoryParameter(
    val packVersionId: UUID,
    val parameterRevision: Int,
    val parameterKey: String,
    val valueType: RegulatoryParameterValueType,
    val valueJson: String,
    val sourceCitation: String,
    val createdBy: UUID,
)

interface RegulatoryParameterStore {
    /** Inserts every row in one statement; empty in, empty out; needs a transaction. Sorted by key. */
    fun insertAll(parameters: List<NewRegulatoryParameter>): List<RegulatoryParameter>
    /** Every parameter of one version and revision, sorted by `parameter_key`. */
    fun findByRevision(packVersionId: UUID, parameterRevision: Int): List<RegulatoryParameter>
}

data class RegulatoryPackVersionTransitionLogEntry(
    val id: UUID,
    val packVersionId: UUID,
    val transitionName: String,
    val statusFrom: String,
    val statusTo: String,
    val reason: String?,
    val metadataJson: String,
    val createdAt: OffsetDateTime,
    val createdBy: UUID?,
)

/** The read side of the version's transition log (the write side is the shared executor's). */
interface RegulatoryPackVersionTransitionLog {
    /** Every row of [packVersionId], oldest first (`created_at`, then `id`). */
    fun listForVersion(packVersionId: UUID): List<RegulatoryPackVersionTransitionLogEntry>
}
```

- Adapters: `@Component class JooqRegulatoryParameterStore(private val dsl: DSLContext, private
  val clock: Clock) : RegulatoryParameterStore`; `@Component class
  JooqRegulatoryTransitionLogWriter(private val dsl: DSLContext, private val clock: Clock, private
  val objectMapper: com.fasterxml.jackson.databind.ObjectMapper) : TransitionLogWriter,
  RegulatoryPackVersionTransitionLog` with `supports(aggregateType) = aggregateType ==
  RegulatoryPackVersion.AGGREGATE_TYPE`.

- [ ] **Step 1: Write the failing tests**

```kotlin
// JooqRegulatoryParameterStoreIntegrationTests
@Test
fun `a revision's parameters round-trip sorted by key`() {
    val versionId = fixture.insertVersion(fixture.insertPack().id)
    val inserted = inTransaction { store.insertAll(listOf(
        NewRegulatoryParameter(versionId, 1, "supported_languages",
            RegulatoryParameterValueType.LANGUAGE_LIST, "[\"en\", \"sw\"]", "ADR 0060 D12", MAKER),
        NewRegulatoryParameter(versionId, 1, "default_language",
            RegulatoryParameterValueType.LANGUAGE, "\"en\"", "ADR 0060 D12", MAKER),
    )) }
    assertEquals(listOf("default_language", "supported_languages"), inserted.map { it.parameterKey })
    // JSONB renders `["en", "sw"]` with one space after the comma: the input above is already
    // in that canonical text, so equality is exact.
    assertEquals("[\"en\", \"sw\"]", inserted.last().valueJson)
    assertEquals(RegulatoryParameterValueType.LANGUAGE_LIST, inserted.last().valueType)
    assertEquals(MAKER, inserted.first().createdBy)
    assertEquals(inserted, store.findByRevision(versionId, 1))
    assertEquals(emptyList(), store.findByRevision(versionId, 2))
    assertEquals(emptyList(), inTransaction { store.insertAll(emptyList()) })
}

@Test
fun `inserting parameters needs a transaction`() {
    assertFailsWith<IllegalStateException> { store.insertAll(listOf(NewRegulatoryParameter(
        uuidV7(), 1, "default_language", RegulatoryParameterValueType.LANGUAGE, "\"en\"",
        "ADR 0060 D12", MAKER))) }
}

// JooqRegulatoryTransitionLogWriterIntegrationTests(repository: TransitionLogRepository,
//   reader: RegulatoryPackVersionTransitionLog, writers: List<TransitionLogWriter>, ...)
@Test
fun `exactly one writer owns the pack-version aggregate`() {
    assertEquals(1, writers.count { it.supports("REGULATORY_PACK_VERSION") })
    assertTrue(writers.single { it.supports("REGULATORY_PACK_VERSION") }
        is JooqRegulatoryTransitionLogWriter)
}

@Test
fun `a transition dispatched by the shared repository is read back with its metadata`() {
    val versionId = fixture.insertVersion(fixture.insertPack().id)
    inTransaction { repository.save(log(versionId, "PROPOSE", MAKER.toString(),
        mapOf("parameterRevision" to 1))) }
    inTransaction { repository.save(log(versionId, "SUBMIT", MAKER.toString(),
        mapOf("parameterRevision" to 1, "contentDigest" to DIGEST))) }

    val entries = reader.listForVersion(versionId)
    assertEquals(listOf("PROPOSE", "SUBMIT"), entries.map { it.transitionName })
    assertEquals(MAKER, entries.first().createdBy)
    assertEquals(versionId, entries.first().packVersionId)
    assertEquals(objectMapper.readTree("""{"parameterRevision":1,"contentDigest":"$DIGEST"}"""),
        objectMapper.readTree(entries.last().metadataJson))
    assertEquals(emptyList(), reader.listForVersion(uuidV7()))
}

@Test
fun `a non-UUID actor is refused rather than stored as nobody`() {
    val versionId = fixture.insertVersion(fixture.insertPack().id)
    val failure = assertFailsWith<IllegalStateException> {
        inTransaction { repository.save(log(versionId, "PROPOSE", "system", emptyMap())) } }
    assertTrue("UUID actor id" in failure.message.orEmpty())
}
```

  `log(...)` builds a `TransitionLog(aggregateType = "REGULATORY_PACK_VERSION", aggregateId =
  versionId.toString(), transition = name, fromState = "DRAFT", toState = "DRAFT" (or
  `"PENDING_APPROVAL"` for `SUBMIT`), actorType = "USER", actorId = actor, reason = null, comment =
  null, metadata = metadata, occurredAt = now, createdAt = now, correlationId = null, requestId =
  null)` with the two `now`s one second apart between the two calls so the order is by
  `created_at`.

- [ ] **Step 2: Run them to verify they fail**

Run: `./gradlew test --tests 'com.finaxis.platform.regulatory.adapter.outbound.persistence.JooqRegulatoryParameterStoreIntegrationTests'
--tests 'com.finaxis.platform.regulatory.adapter.outbound.persistence.JooqRegulatoryTransitionLogWriterIntegrationTests'`
Expected: FAIL at compile, `Unresolved reference 'NewRegulatoryParameter'`.

- [ ] **Step 3: Write the ports and the two adapters.**
  - Parameter store: `requireActiveTransaction("Recording regulatory parameters")`; empty list
    returns `emptyList()` with no statement; otherwise one multi-row `insertInto(REGULATORY_PARAMETER)`
    with `VALUE = JSONB.jsonb(valueJson)`, `CREATED_AT = OffsetDateTime.now(clock)`, `.returning()`,
    mapped and sorted by key; `findByRevision` orders by `PARAMETER_KEY`; `valueJson =
    record.value!!.data()` (use the generated field name Task 2 Step 4 recorded).
  - Writer: mirror `JooqAccountingTransitionLogWriter.save` without the organisation:
    `ENTITY_ID = UUID.fromString(log.aggregateId)`, `TRANSITION_NAME`, `STATUS_FROM`, `STATUS_TO`,
    `REASON = log.reason`, `CREATED_AT = log.createdAt.atOffset(ZoneOffset.UTC)`, `CREATED_BY =
    UPDATED_BY = actor UUID`, `UPDATED_AT = OffsetDateTime.now(clock)`, `METADATA_JSONB =
    JSONB.jsonb(objectMapper.writeValueAsString(log.metadata))`. A non-UUID `actorId` throws via
    `error("A regulatory pack-version transition needs a UUID actor id; '$actorId' is not one, and
    storing null here would disable the different-actor control that reads it.")`. `save` calls
    `check(supports(log.aggregateType))` first. `listForVersion` orders by `CREATED_AT`, `ID`.
  - Class KDocs: the writer is the module's slice of the shared transition persistence
    (`DispatchingTransitionLogRepository`), the table is insert-only for the application role, and
    #509's FSM is what will call it.

- [ ] **Step 4: Run them to verify they pass, with the module and ownership rules**

Run: `./gradlew test --tests 'com.finaxis.platform.regulatory.*'
--tests 'com.finaxis.platform.lifecycle.FoundationTransitionLogOwnershipTests'
--tests 'com.finaxis.platform.architecture.ModulithArchitectureTest'
--tests 'com.finaxis.platform.architecture.HexagonalArchitectureTest'
--tests 'com.finaxis.platform.architecture.ModuleDependencyRuleTests'`
Expected: PASS.

- [ ] **Step 5: `CLAUDE.md` implementation status** (now true of the branch):
  - In "Modules (`com.finaxis.platform`)", after the `notifications` entry add: "`regulatory`
    (epic #501, ADR 0060: the pack, version, parameter and transition-log schema of `V59`, its
    `regulatory_pack.*` permissions and the jOOQ stores behind its ports; no service yet),".
  - Replace the paragraph starting "**Planned, not built:** a `regulatory` module" with:
    "**Partly built:** the `regulatory` module (epic #501, E0). #503 built its descriptor, the pack
    schema (`V59`), the `regulatory_pack.*` permissions and the stores. The pack-version lifecycle
    (#509), the parameter catalogue (#506), `RegulatoryPolicy` and the content check (#510), the
    seeded packs (#511), the tenant binding (#512), the routes (#513), the configuration change log
    (#504), the tenant data keys (#505), the calendar (#507) and authority limits (#508) are not
    built. Its design is `docs/adr/0060-regulatory-packs-and-market-policy.md` (Accepted) and
    `docs/database/regulatory-erd.md`. No product module posts until E0's policy port and binding
    exist."

- [ ] **Step 6: Commit**

```bash
git add src/main/kotlin/com/finaxis/platform/regulatory src/test/kotlin/com/finaxis/platform/regulatory CLAUDE.md
git commit -m "feat(regulatory): add the parameter store and the pack-version transition log (#503)"
```

---

### Task 6: Full verification

**Files:** none new; fix whatever the commands report in the file that owns it, and amend that
task's commit scope with a new commit (the controller squashes).

- [ ] **Step 1: Docker is up**

Run: `docker ps`
Expected: a header line (`CONTAINER ID ...`), no `Cannot connect to the Docker daemon`. If it
fails, start `dockerd` in the background and wait until `docker ps` answers.

- [ ] **Step 2: Formatting and static analysis**

Run: `./gradlew spotlessCheck detekt checkstyleMain checkstyleTest pmdMain pmdTest spotbugsMain spotbugsTest`
Expected: `BUILD SUCCESSFUL`, zero Detekt findings (if Spotless fails, run `./gradlew spotlessApply`
and re-run).

- [ ] **Step 3: Architecture rules**

Run: `./gradlew test --tests 'com.finaxis.platform.architecture.*'`
Expected: PASS, including `ModulithArchitectureTest`, `BianModuleMappingTests`,
`HexagonalArchitectureTest`, `ModuleDependencyRuleTests`, `IdentifierGenerationRuleTests`,
`PermissionFreeReadRuleTests`.

- [ ] **Step 4: No warnings**

Run: `./gradlew compileKotlin compileTestKotlin compileJava compileTestJava --rerun-tasks
--no-build-cache --warning-mode all 2>&1 | grep -E '^w: |warning:|Deprecated Gradle features' || echo CLEAN`
Expected: `CLEAN`.

- [ ] **Step 5: The quality gate**

Run: `./gradlew qualityGate`
Expected: `BUILD SUCCESSFUL` (static analysis, every test, both JaCoCo verifications, `bootJar`).

- [ ] **Step 6: Report** the generated jOOQ field name for `regulatory_parameter.value`, the
  migration number actually used, and the D-A option applied, for the controller's squash message.

---

## Self-review

- **Spec coverage.** Module + `@ApplicationModule` + `allowedDependencies` + BIAN line and landscape
  rename: Task 1. One migration with the four tables, exclusion constraint, indexes, CHECKs from the
  ERD: Task 2. Privileges for all four tables (including the ERD's pack grant the issue omits),
  `NarrowedTablePrivileges`, `ApplicationRolePrivilegesTests`: Task 2. Three permissions with kind,
  scope, risk, views, `PLATFORM_SUPER_ADMIN` grant, catalogue/drift/audit tests: Task 3. Domain
  types for pack, version, status (plus the parameter and its value type): Task 1. jOOQ stores for
  the four tables: Tasks 4-5. "Overlapping in-force version refused by the database": Task 2.
  In-file pre/post-conditions tested on PostgreSQL: Task 2 and 3 (Flyway runs them in every test
  context; the post-conditions fail the context if wrong). Q1's `parameter_revision` and
  `content_digest` columns exist and are in the grant; their behaviour is #509/#510's.
- **Out of scope kept out:** no service, FSM, audit row, catalogue, policy port, REST, seed data.
- **Type consistency:** `RegulatoryPackVersion.AGGREGATE_TYPE = "REGULATORY_PACK_VERSION"` (Task 1)
  is what Task 5's writer supports and what the audit actions `regulatory_pack_version.*` (Task 3)
  derive from; `RegulatorySchemaFixture.MAKER/CHECKER/DIGEST` are used by Tasks 2, 4, 5;
  `RegulatoryPackVersionLifecycleChange.from` (Task 4) is used only in Task 4's tests.
- **Proportion:** the migration is given in full because its names are the contract; Kotlin is
  given as signatures and test assertions only.
