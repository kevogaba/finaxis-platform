# E0.10 (#504): Configuration Change Log Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`)
> syntax for tracking.

**Goal:** Record every configuration write with its old and new values per changed column in an
append-only `configuration_change` table (SASRA App. 7), outside `audit_event`, through one
`common` port called inside the writer's own transaction; adopt it in tenant settings, GL accounts
and posting rules; and serve it on `GET /api/v1/tenant/configuration-changes` under the new
`config_change.view` permission.

**Architecture:** One migration (`V60`) creates the table (append-only grant) and seeds
`config_change.view`. The port `ConfigurationChangeRecorder` and its value model live in
`com.finaxis.platform.common.audit` (the existing `common::audit` named interface, which
accounting, lifecycle and iam already depend on, so no `allowedDependencies` change); its
implementation is `MANDATORY`-propagation, so the change rows commit or roll back with the write
they describe. Each adopter gets a small module-local mapper (`GlAccountChangeRecorder`,
`PostingRuleChangeRecorder`, inline for tenant settings) that diffs before/after and calls the port.
The read side mirrors the audit search: `ConfigurationChangeQueryService` (`@GatedRead`, checks
through the existing `AuditPermissionGuard`) in `common.audit`, a thin controller in `lifecycle`.

**Tech Stack:** Kotlin, Java 25, Spring Boot (Web MVC, transactions), Spring Modulith, jOOQ
(codegen from Flyway), PostgreSQL 18, Jackson 2 `com.fasterxml.jackson.databind.ObjectMapper` (the
bean `JooqAuditEventRepository` already injects), JUnit 5, MockMvc, Testcontainers via
`SharedTestContainers`.

**Spec (read both; the plan argues from them):**
- `docs/adr/0060-regulatory-packs-and-market-policy.md`: D9, D13, W4 (and its "Consequences"),
  Q4, "Assumptions" (transaction reading, no retention).
- `docs/database/regulatory-erd.md`: "Column definitions for the #504 table", "Departures from the
  epic's diagram" (`configuration_change` row), "Permissions: the `42000000-…` block" (`…004`),
  "Database privileges, summary".
- Issue #504 and epic #501 (`gh api repos/kevogaba/finaxis-platform/issues/504 --jq .body`).
  **ADR 0060 and the ERD win where they differ** (list below).

### Where ADR 0060 / the ERD differ from the issue and epic text (the ADR/ERD wins)

1. **Permission block.** The issue says `config_change.view` goes "in the foundation block"
   (`40000000-…`); the ERD allocates `42000000-0000-0000-0000-000000000004` in the E0 block, risk
   `MEDIUM`, module code `audit`. This plan uses the ERD.
2. **Columns the issue/epic omit:** `guid`, `created_at`, `actor_type` (a system write has no user),
   `value_masked` (masking visible to the reader) — ERD "Departures".
3. **Global writes** (a pack version, a market holiday) record under the `PLATFORM` organisation
   (Q4); `organisation_id` stays `NOT NULL`. No #504 adopter is global; the tenant route never shows
   `PLATFORM` rows (a platform reader is later work).
4. **"Inside its own transaction"** (W4) means inside the transaction of the write it records
   (ADR "Assumptions"), so the recorder joins (`MANDATORY`) and never opens one.
5. **Value representation:** `old_value`/`new_value` are `JSONB`; SQL `NULL` means "no side", JSON
   `null` means the column held SQL `NULL` (ERD). `chk_configuration_change_sides` ties sides to
   `ADD`/`MODIFY`/`DELETE`.
6. **D9's "an E0 write writes both rows (audit row, no values)"** applies to E0's own writes
   (#509 onwards). The three adopters here keep their existing audit rows unchanged (decision A).
7. **No retention or deletion path** (ADR "Assumptions"): `SELECT, INSERT` only, kept for good.
8. **Epic dependency table** says #504 depends only on #502; this branch is stacked on #503
   because `…004` follows `…001`-`…003`, and `V60` asserts `V59`'s permissions exist.
9. **W4 lists packs, bindings, limits and closures** as recorded writes; those adopt in #509, #512,
   #508 and #507 (issue "Out of scope").

### Decisions this plan takes on the owner's behalf (advisor recommendations; record in the PR)

- **A. Tenant-setting audit rows keep their `before`/`after`.** `TenantSettingsService` already
  writes the (sensitivity-redacted) values into its `settings.update` audit row. The issue's "No
  old or new value reaches `audit_event`" is read as: the change log adds no value to
  `audit_event`. Stripping the settings audit row's values changes an existing contract
  (`settings.update` rows, their tests and audit search output) and is left to a follow-up issue.
  Alternative: strip them now (behaviour change, more tests touched).
- **B. Configuration text is stored in clear in the change log.** GL account name/description,
  posting-rule name/description and leg narratives are configuration, which App. 7 asks to keep
  with old and new values; D9 is the reason the log exists. Readers need `config_change.view`
  (administrators only). Only catalogue-sensitive values are masked. Never recorded: reasons
  (`status_reason`, rejection/withdrawal reasons), row versions, audit columns.
- **C. A child collection replaced whole is one row.** Posting-rule legs are deleted and re-inserted
  on every amendment (`replaceLegs`) and have no stable identity, so a version's leg set is one row:
  `table_affected = 'posting_rule_leg'`, `column_affected = 'legs'`, value = the ordered array of
  legs keyed by physical column names. Written into the ERD (Task 3) as the one non-physical column
  name. Alternative: one row per leg column per leg number (many rows, no physical leg id to key).
- **D. The port lives in `common::audit`**, not a new named interface: every recording module of
  this issue already depends on it; `regulatory` adds `common::audit` when #509 adopts.
- **E. `approved_by`** is set on rows written by an approval act (GL `APPROVE`; posting-rule
  `APPROVE` and the `SUPERSEDE` it causes) and equals the approving actor, who is also
  `actor_user_id`; the maker stays in the transition log.
- **F. Value encoding** (Task 3): strings, booleans, integers as numbers, decimals as plain strings
  (`stripTrailingZeros().toPlainString()`), UUIDs as strings, dates `dd-MM-yyyy` (the public API
  date format), enums by name, lists and string-keyed maps recursively; anything else is refused.
  The API returns each side as JSON text (`old_value_json`, `new_value_json`), as the audit search
  returns `before_json`.

## Global Constraints

- **Base.** Branch `claude/e0-504-configuration-change-log`, stacked on the **final** #503. Before
  Task 1: `grep -c "regulatory_pack.approve" src/main/resources/db/migration/V59__regulatory_pack_schema.sql`
  must be ≥ 1 and `PermissionCatalogueMetadataTests.CATALOGUE_SIZE` must be `100`. If not, stop and
  report: the controller rebases onto #503 first. All counts below assume that base.
- **Migration:** exactly one, `src/main/resources/db/migration/V60__configuration_change_log.sql`.
  Verified 2026-12-17: the directory ends at `V59__regulatory_pack_schema.sql`. Re-check with
  `ls src/main/resources/db/migration | sort -V | tail -3`; if `V60` is taken, use the next free
  number everywhere this plan says `V60`. One transaction (no `.sql.conf`), `SET LOCAL lock_timeout =
  '5s'`, `CREATE TABLE` without `IF NOT EXISTS`, pre- and post-conditions in-file, not idempotent,
  no trigger. Never edit `V1`-`V59`.
- **Names are the ERD's, character for character** (table, columns, constraints, indexes).
- **Grant:** `configuration_change` — `SELECT, INSERT` only for `${app-role}`, after `REVOKE ALL`.
- **Permission:** `42000000-0000-0000-0000-000000000004`, `config_change.view`, `VIEW`, `TENANT`,
  `MEDIUM`, module `audit`, `ACTIVE`, no view requirement; granted to `PLATFORM_SUPER_ADMIN`
  (`50000000-0000-0000-0000-000000000001`), every seeded `TENANT_ADMIN` outside the `PLATFORM`
  organisation, and the bootstrap `local-admin` (organisation
  `22222222-2222-2222-2222-222222222222`); no other role. Catalogue after `V60`: **101 codes, 100
  `ACTIVE`; 22 `VIEW`, 3 `CONTEXT`, 76 `MUTATION`; 18 `PLATFORM`, 83 `TENANT`.** `MEDIUM`, so
  `HighRiskOperationAuditCoverageTests` is untouched.
- **Mask:** the literal `***REDACTED***` (the value `TenantSettingsService` already shows).
- **Package:** recorder, value model, read model and query service in
  `com.finaxis.platform.common.audit`; jOOQ adapter in
  `com.finaxis.platform.common.audit.adapter.outbound.persistence`; controller and DTO in
  `com.finaxis.platform.lifecycle.adapter.inbound.web(.dto)`. No `package-info.java` changes.
- **Identifiers:** ids by the database default; never `UUID.randomUUID()` in production; tests use
  `uuidV7()`.
- **Hand-written SQL** (only in the migration and tests here): qualify application tables with
  `public.` and functions with `pg_catalog.` in the migration's `DO` blocks.
- **Tests:** integration classes use `@Import(PostgresTestConfiguration::class) @SpringBootTest
  @TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)` (MockMvc classes add
  `@AutoConfigureMockMvc` and use `@Autowired constructor`, as `AuditEventFilterIntegrationTests`).
  Constraint refusals use `JournalSchemaFixture.assertViolates(name) { }`, privilege refusals
  `JournalSchemaFixture.assertPrivilegeRefused(what) { }` (companions in
  `com.finaxis.platform.accounting.schema.JournalSchemaFixture`). Rollback tests wrap the service
  call in `TransactionTemplate(transactionManager).execute { service(...); it.setRollbackOnly() }`
  with the injected `PlatformTransactionManager`. Service calls run inside `withRequestContext { }`
  (`com.finaxis.platform.lifecycle.withRequestContext`). The shared database accumulates rows:
  every assertion filters by the test's own entity id or organisation.
- **Quality:** zero compiler/Gradle warnings; Detekt zero findings, KDoc on every public production
  class and function; max line 100; `./gradlew qualityGate` green locally (`docker ps` must answer)
  before any push. Never push from a task.
- **Commits:** each task commits with a conventional message ending in
  `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>` and
  `Claude-Session: https://claude.ai/code/session_01BmAN9msZ3fkw7g93pyNwGp`. The controller
  squashes to one commit, `feat(common): record configuration changes with old and new values
  (#504)`, before push.
- **Out of scope:** the App. 7 extract (E8); a platform reader of `PLATFORM` rows; adoption by packs,
  bindings, limits, closures; retention; stripping values from existing audit rows (decision A).

## Review Focus

1. **A change row that commits apart from its write** (recorder opening `REQUIRES_NEW`, called
   after commit, or tolerated outside a transaction). Pinned by `outside a transaction the recorder
   refuses and writes nothing` and `a rolled-back caller leaves no row` (Task 3) and each adopter's
   rollback test (Tasks 5-7).
2. **A sensitive value in clear** (masked on one side only, masked after serialising the raw, or
   unmasked in the API). Pinned by `a sensitive change is masked on every side and flagged` (Task 3)
   and `a masked change is served masked` (Task 4).
3. **A cross-tenant or unauthorised read** (filter without `organisation_id`, or relying on
   `@PreAuthorize` alone). Pinned by `another tenant's changes are never returned` and `a member
   without config_change view is refused by the service` (Task 4).
4. **A no-op write that logs rows** (same setting value rewritten, `100` versus `100.000000`, an
   amendment that changes nothing). Pinned by `a decimal's scale is not a change` (Task 3),
   `rewriting the same value records nothing` (Task 5), `amending a draft records only what
   changed` (Task 7).
5. **A value reaching `audit_event` through an accounting writer.** Pinned by `renaming an approved
   account records one row and puts neither name in audit_event` (Task 6) and
   `AccountingAuditFreeTextRuleTests` (Tasks 6, 7, 8).

---

## File map

| File | Task | Responsibility |
| --- | --- | --- |
| `src/main/resources/db/migration/V60__configuration_change_log.sql` | 1, 2 | Table, grant (1); permission (2) |
| `src/main/kotlin/com/finaxis/platform/config/NarrowedTablePrivileges.kt` | 1 | `configuration_change` entry |
| `src/test/kotlin/com/finaxis/platform/foundation/FoundationApplicationTables.kt`, `ApplicationRoleMigrationTests.kt` | 1 | Table name, latest version |
| `src/test/kotlin/com/finaxis/platform/common/audit/schema/ConfigurationChangeSchemaIntegrationTests.kt` | 1 | Constraints, privileges |
| `src/test/kotlin/com/finaxis/platform/common/audit/schema/ConfigChangePermissionIntegrationTests.kt` | 2 | Permission row and grants |
| `PermissionCatalogueMetadataTests`, `FoundationSeedDataTests`, `JooqIamPermissionQueriesTests` | 2 | Catalogue counts |
| `src/main/kotlin/com/finaxis/platform/common/audit/ConfigurationChange.kt` | 3 | Value model, `ConfigurationValues`, port, store port |
| `src/main/kotlin/com/finaxis/platform/common/audit/ConfigurationChangeService.kt` | 3 | `MANDATORY` recorder |
| `src/main/kotlin/com/finaxis/platform/common/audit/adapter/outbound/persistence/JooqConfigurationChangeStore.kt` | 3, 4 | Insert (3), search (4) |
| `src/test/kotlin/com/finaxis/platform/common/audit/ConfigurationValuesTests.kt`, `ConfigurationChangeRecorderIntegrationTests.kt`, `ConfigurationChangeRows.kt` | 3 | Tests and shared reader |
| `src/main/kotlin/com/finaxis/platform/common/audit/ConfigurationChangeQueryService.kt` | 4 | Gated read |
| `src/main/kotlin/com/finaxis/platform/common/web/versioning/ApiPaths.kt` | 4 | Route constants |
| `src/main/kotlin/com/finaxis/platform/lifecycle/adapter/inbound/web/ConfigurationChangeController.kt`, `dto/ConfigurationChangeApiDtos.kt` | 4 | Route |
| `src/test/kotlin/com/finaxis/platform/lifecycle/adapter/inbound/web/ConfigurationChangeApiIntegrationTests.kt` | 4 | Route tests |
| `src/main/kotlin/com/finaxis/platform/lifecycle/application/TenantSettingsService.kt` (+ its unit test) | 5 | Adopter |
| `src/test/kotlin/com/finaxis/platform/lifecycle/application/TenantSettingsConfigurationChangeIntegrationTests.kt` | 5 | Adopter tests |
| `src/main/kotlin/com/finaxis/platform/accounting/application/GlAccountChangeRecorder.kt`, `ChartOfAccountsService.kt`, `GlAccountLifecycleService.kt` | 6 | Adopter |
| `src/test/kotlin/com/finaxis/platform/accounting/GlAccountConfigurationChangeIntegrationTests.kt` | 6 | Adopter tests |
| `src/main/kotlin/com/finaxis/platform/accounting/application/rules/PostingRuleChangeRecorder.kt`, `PostingRuleService.kt` | 7 | Adopter |
| `src/test/kotlin/com/finaxis/platform/accounting/PostingRuleConfigurationChangeIntegrationTests.kt` | 7 | Adopter tests |
| `CLAUDE.md`, `docs/database/regulatory-erd.md`, `docs/security/authorization-model.md`, `docs/architecture/audit-logging.md`, `docs/api/foundation-api.md` | 1-4 | Documentation |

---

### Task 1: `V60`, the table and its grant

**Files:**
- Create: `src/main/resources/db/migration/V60__configuration_change_log.sql`
- Create: `src/test/kotlin/com/finaxis/platform/common/audit/schema/ConfigurationChangeSchemaIntegrationTests.kt`
- Modify: `src/main/kotlin/com/finaxis/platform/config/NarrowedTablePrivileges.kt`,
  `src/test/kotlin/com/finaxis/platform/foundation/FoundationApplicationTables.kt`,
  `src/test/kotlin/com/finaxis/platform/foundation/ApplicationRoleMigrationTests.kt`, `CLAUDE.md`

**Interfaces:**
- Produces: table `public.configuration_change` (generated jOOQ
  `com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE`, fields `ID`, `GUID`,
  `ORGANISATION_ID`, `ACTOR_TYPE`, `ACTOR_USER_ID`, `APPROVED_BY`, `BRANCH_ID`, `MODULE`,
  `ENTITY_TYPE`, `ENTITY_ID`, `TABLE_AFFECTED`, `COLUMN_AFFECTED`, `CHANGE_KIND`, `OLD_VALUE`,
  `NEW_VALUE` (`JSONB`), `VALUE_MASKED`, `OCCURRED_AT`, `REQUEST_ID`, `CREATED_AT`).

- [ ] **Step 1: Write the failing test** `ConfigurationChangeSchemaIntegrationTests(private val dsl:
  DSLContext)`. A private helper `insert(kind: String, old: String?, new: String?, actorType: String
  = "USER", actorUserId: UUID? = uuidV7(), names: String = "lifecycle", requestId: String? = null,
  organisationId: UUID = PlatformOrganisation.ID, branchId: UUID? = null)` inserts one row through
  the application `DSLContext` (columns `organisation_id, actor_type, actor_user_id, module,
  entity_type, entity_id, table_affected, column_affected, change_kind, old_value, new_value,
  value_masked, occurred_at, request_id, created_at, branch_id`; `module`, `entity_type`,
  `table_affected`, `column_affected` all `names`; JSON via `JSONB.valueOf(...)`; times
  `OffsetDateTime.now()`). Tests:

```kotlin
@Test
fun `each change kind carries exactly its sides`() {
    insert("ADD", old = null, new = "\"x\"")
    insert("MODIFY", old = "null", new = "1")
    insert("DELETE", old = "true", new = null)
    JournalSchemaFixture.assertViolates("chk_configuration_change_sides") {
        insert("ADD", old = "\"x\"", new = "\"y\"")
    }
    JournalSchemaFixture.assertViolates("chk_configuration_change_sides") {
        insert("MODIFY", old = null, new = "1")
    }
    JournalSchemaFixture.assertViolates("chk_configuration_change_sides") {
        insert("DELETE", old = "1", new = "2")
    }
    JournalSchemaFixture.assertViolates("chk_configuration_change_kind") {
        insert("RENAME", old = "1", new = "2")
    }
}

@Test
fun `names are identifiers and a user actor names the user`() {
    JournalSchemaFixture.assertViolates("chk_configuration_change_names") {
        insert("ADD", old = null, new = "1", names = "free text")
    }
    JournalSchemaFixture.assertViolates("chk_configuration_change_names") {
        insert("ADD", old = null, new = "1", names = "a".repeat(129))
    }
    insert("ADD", old = null, new = "1", names = "a".repeat(128))
    JournalSchemaFixture.assertViolates("chk_configuration_change_actor") {
        insert("ADD", old = null, new = "1", actorUserId = null)
    }
    insert("ADD", old = null, new = "1", actorType = "SYSTEM", actorUserId = null)
    JournalSchemaFixture.assertViolates("chk_configuration_change_actor_type") {
        insert("ADD", old = null, new = "1", actorType = "ROBOT")
    }
    JournalSchemaFixture.assertViolates("chk_configuration_change_request_id") {
        insert("ADD", old = null, new = "1", requestId = "")
    }
}

@Test
fun `a branch must belong to the row's organisation`() {
    val localBranch = dsl.select(BRANCH.ID).from(BRANCH)
        .where(BRANCH.ORGANISATION_ID.eq(LOCAL_TENANT)).limit(1).fetchSingle(BRANCH.ID)
    insert("ADD", old = null, new = "1", organisationId = LOCAL_TENANT, branchId = localBranch)
    JournalSchemaFixture.assertViolates("fk_configuration_change_branch") {
        insert("ADD", old = null, new = "1", branchId = localBranch) // PLATFORM organisation
    }
}

@Test
fun `the application role may insert and read but never update or delete`() {
    val id = insert("ADD", old = null, new = "1")
    JournalSchemaFixture.assertPrivilegeRefused("UPDATE configuration_change") {
        dsl.update(CONFIGURATION_CHANGE).set(CONFIGURATION_CHANGE.VALUE_MASKED, true)
            .where(CONFIGURATION_CHANGE.ID.eq(id)).execute()
    }
    JournalSchemaFixture.assertPrivilegeRefused("DELETE configuration_change") {
        dsl.deleteFrom(CONFIGURATION_CHANGE).where(CONFIGURATION_CHANGE.ID.eq(id)).execute()
    }
}
```

  (`insert` returns the id via `.returning(CONFIGURATION_CHANGE.ID).fetchSingle()`;
  `LOCAL_TENANT = UUID.fromString("22222222-2222-2222-2222-222222222222")`. If
  `assertPrivilegeRefused`'s parameter means something else, read its KDoc and pass what it wants.)

- [ ] **Step 2: Run it to verify it fails**

Run: `./gradlew test --tests 'com.finaxis.platform.common.audit.schema.ConfigurationChangeSchemaIntegrationTests'`
Expected: FAIL at compile, `Unresolved reference 'CONFIGURATION_CHANGE'`.

- [ ] **Step 3: Write `V60`** (the permission section is appended by Task 2):

```sql
-- Issue #504 (E0.10, epic #501): the configuration change log and its read permission.
-- Design authority: docs/database/regulatory-erd.md ("Column definitions for the #504 table",
-- "Permissions: the 42000000-... block", "Database privileges, summary") and ADR 0060 (D9, W4,
-- Q4). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS.
--   * configuration_change: one row per changed column of a configuration write, with the old and
--     new values (SASRA App. 7), written in the transaction of the write it records. Not
--     audit_event (D9): #366's no-free-text rule for audit_event stands. A global write is recorded
--     under the PLATFORM organisation (Q4). A sensitive value is stored masked (value_masked).
--   * config_change.view, 42000000-...-004 (added by Task 2 below).
--
-- GRANTS (V42's rule for a new table): SELECT, INSERT only, after a REVOKE ALL. Append-only: no
-- UPDATE, DELETE, TRUNCATE, REFERENCES or TRIGGER. No retention path (ADR 0060 "Assumptions").
--
-- No trigger (ADR 0024 does not apply), no data. One transaction under a 5 s lock timeout. The
-- table starts empty, so its two indexes are built here, in the transaction. CREATE TABLE without
-- IF NOT EXISTS on purpose (V43's precedent). Not idempotent. Pre- and post-conditions in-file.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V60: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.configuration_change') IS NOT NULL THEN
        RAISE EXCEPTION 'V60: table configuration_change already exists';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.organisation WHERE id = '00000000-0000-0000-0000-000000000000'
    ) THEN
        RAISE EXCEPTION 'V60: the PLATFORM organisation (V2) is missing; global writes record '
            'under it (ADR 0060 Q4)';
    END IF;
END $$;

CREATE TABLE configuration_change (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    actor_type TEXT NOT NULL,
    actor_user_id UUID,
    approved_by UUID,
    branch_id UUID,
    module TEXT NOT NULL,
    entity_type TEXT NOT NULL,
    entity_id UUID NOT NULL,
    table_affected TEXT NOT NULL,
    column_affected TEXT NOT NULL,
    change_kind TEXT NOT NULL,
    old_value JSONB,
    new_value JSONB,
    value_masked BOOLEAN NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL,
    request_id TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_configuration_change_guid UNIQUE (guid),
    CONSTRAINT fk_configuration_change_organisation
        FOREIGN KEY (organisation_id) REFERENCES organisation (id),
    CONSTRAINT fk_configuration_change_branch
        FOREIGN KEY (organisation_id, branch_id) REFERENCES branch (organisation_id, id),
    CONSTRAINT chk_configuration_change_kind CHECK (change_kind IN ('ADD', 'MODIFY', 'DELETE')),
    CONSTRAINT chk_configuration_change_sides CHECK (
        (change_kind = 'ADD' AND old_value IS NULL AND new_value IS NOT NULL)
        OR (change_kind = 'MODIFY' AND old_value IS NOT NULL AND new_value IS NOT NULL)
        OR (change_kind = 'DELETE' AND old_value IS NOT NULL AND new_value IS NULL)
    ),
    CONSTRAINT chk_configuration_change_actor CHECK (
        actor_type <> 'USER' OR actor_user_id IS NOT NULL
    ),
    CONSTRAINT chk_configuration_change_actor_type CHECK (
        actor_type IN ('USER', 'SYSTEM', 'SERVICE_ACCOUNT', 'INTEGRATION', 'MIGRATION', 'SCHEDULER')
    ),
    CONSTRAINT chk_configuration_change_names CHECK (
        module ~ '^[A-Za-z][A-Za-z0-9_.]{0,127}$'
        AND entity_type ~ '^[A-Za-z][A-Za-z0-9_.]{0,127}$'
        AND table_affected ~ '^[A-Za-z][A-Za-z0-9_.]{0,127}$'
        AND column_affected ~ '^[A-Za-z][A-Za-z0-9_.]{0,127}$'
    ),
    CONSTRAINT chk_configuration_change_request_id CHECK (
        request_id IS NULL OR char_length(request_id) BETWEEN 1 AND 128
    )
);

CREATE INDEX idx_configuration_change_organisation_time
    ON configuration_change (organisation_id, occurred_at DESC);
CREATE INDEX idx_configuration_change_entity
    ON configuration_change (organisation_id, entity_type, entity_id, occurred_at DESC);

COMMENT ON TABLE public.configuration_change IS
    'Append-only log of configuration writes with old and new values per changed column (ADR '
    '0060 D9, W4; SASRA App. 7), written in the transaction of the write it records. Not '
    'audit_event. A global write is recorded under the PLATFORM organisation (Q4).';
COMMENT ON COLUMN public.configuration_change.old_value IS
    'The value before; SQL NULL means no side (ADD), JSON null means the column held NULL. '
    'The mask "***REDACTED***" when value_masked.';
COMMENT ON COLUMN public.configuration_change.column_affected IS
    'Physical column, a catalogue key for a JSON-valued row, or the name of a child collection '
    'replaced whole (posting_rule_leg: legs).';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.configuration_change FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.configuration_change TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    privilege text;
BEGIN
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.configuration_change', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.configuration_change', 'INSERT')
    THEN
        RAISE EXCEPTION 'V60 post-condition failed: % must hold SELECT, INSERT on '
            'configuration_change', app_role;
    END IF;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER'] LOOP
        IF pg_catalog.has_table_privilege(app_role, 'public.configuration_change', privilege) THEN
            RAISE EXCEPTION 'V60 post-condition failed: % holds % on configuration_change',
                app_role, privilege;
        END IF;
    END LOOP;
    IF pg_catalog.has_any_column_privilege(app_role, 'public.configuration_change', 'UPDATE') THEN
        RAISE EXCEPTION 'V60 post-condition failed: % may update a configuration_change column',
            app_role;
    END IF;
END $$;
```

- [ ] **Step 4: Register the table.**
  - `NarrowedTablePrivileges`: after the `V59` entries add
    `// V60 (#504): the configuration change log is append-only evidence.` and
    `"configuration_change" to appendOnly,`.
  - `FoundationApplicationTables`: add `"configuration_change"` in sort order and append to the
    KDoc's list "; `V60` the configuration change log".
  - `ApplicationRoleMigrationTests`: `LATEST_VERSION = "60"`.
  - `ApplicationRolePrivilegesTests`' column-ACL set is unchanged (no column grant).
  - `CLAUDE.md`, after the `V59` bullet:
    "- `V60__configuration_change_log.sql` — **one table and one permission, no trigger** (#504,
    ADR 0060 D9/W4): `configuration_change`, one row per changed column of a configuration write
    with its old and new values as `JSONB` (SQL `NULL` no side, JSON `null` a `NULL` value),
    `ADD`/`MODIFY`/`DELETE`, the actor, an approver, the request id and `value_masked`; written only
    through `ConfigurationChangeRecorder` in the transaction of the write it records; **`SELECT,
    INSERT` only** (`NarrowedTablePrivileges`), no retention path. Global writes record under the
    `PLATFORM` organisation (Q4). One transaction, `lock_timeout` 5 s; not idempotent."
    Also append "`V60` is the configuration change log." to the per-version sentence list.

- [ ] **Step 5: Run the tests to verify they pass**

Run: `./gradlew test --tests 'com.finaxis.platform.common.audit.schema.ConfigurationChangeSchemaIntegrationTests'
--tests 'com.finaxis.platform.foundation.ApplicationRolePrivilegesTests'
--tests 'com.finaxis.platform.foundation.ApplicationRoleMigrationTests'`
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add src/main/resources/db/migration/V60__configuration_change_log.sql \
  src/main/kotlin/com/finaxis/platform/config/NarrowedTablePrivileges.kt \
  src/test/kotlin/com/finaxis/platform/common/audit/schema \
  src/test/kotlin/com/finaxis/platform/foundation CLAUDE.md
git commit -m "feat(common): add the append-only configuration_change table in V60 (#504)"
```

---

### Task 2: `config_change.view`

**Files:**
- Modify: `src/main/resources/db/migration/V60__configuration_change_log.sql`
- Create: `src/test/kotlin/com/finaxis/platform/common/audit/schema/ConfigChangePermissionIntegrationTests.kt`
- Modify: `src/test/kotlin/com/finaxis/platform/iam/PermissionCatalogueMetadataTests.kt`,
  `src/test/kotlin/com/finaxis/platform/foundation/FoundationSeedDataTests.kt`,
  `src/test/kotlin/com/finaxis/platform/iam/adapter/outbound/persistence/JooqIamPermissionQueriesTests.kt`,
  `docs/security/authorization-model.md`, `CLAUDE.md`

**Interfaces:**
- Produces: permission code `config_change.view` (Task 4's service checks it).

- [ ] **Step 1: Write the failing test** `ConfigChangePermissionIntegrationTests(private val
  jdbcTemplate: JdbcTemplate)`:

```kotlin
@Test
fun `config change view is a medium tenant view in the audit module`() {
    val row = jdbcTemplate.queryForMap(
        "SELECT id::text AS id, module_code, risk_level, status, kind, grant_scope " +
            "FROM permission WHERE permission_code = 'config_change.view'")
    assertEquals(
        mapOf("id" to "42000000-0000-0000-0000-000000000004", "module_code" to "audit",
            "risk_level" to "MEDIUM", "status" to "ACTIVE", "kind" to "VIEW",
            "grant_scope" to "TENANT"),
        row,
    )
    assertEquals(0L, jdbcTemplate.queryForObject(
        "SELECT COUNT(*) FROM permission_view_requirement r JOIN permission p " +
            "ON p.id = r.permission_id WHERE p.permission_code = 'config_change.view'",
        Long::class.java))
}

@Test
fun `only the administrators hold config change view`() {
    val holders = jdbcTemplate.queryForList(
        "SELECT DISTINCT r.role_code FROM role_permission rp JOIN role r ON r.id = rp.role_id " +
            "JOIN permission p ON p.id = rp.permission_id " +
            "WHERE p.permission_code = 'config_change.view' AND r.system_role",
        String::class.java).toSet()
    assertEquals(setOf("PLATFORM_SUPER_ADMIN", "TENANT_ADMIN", "local-admin"), holders)
    assertEquals(0L, jdbcTemplate.queryForObject(
        "SELECT COUNT(*) FROM role r WHERE r.system_role AND r.role_code = 'TENANT_ADMIN' " +
            "AND r.organisation_id <> '00000000-0000-0000-0000-000000000000' " +
            "AND NOT EXISTS (SELECT 1 FROM role_permission rp JOIN permission p " +
            "ON p.id = rp.permission_id WHERE rp.role_id = r.id " +
            "AND p.permission_code = 'config_change.view')",
        Long::class.java))
}
```

  (Holders are filtered on `system_role`; a custom role created by another test may legitimately
  hold the code.)

- [ ] **Step 2: Run it to verify it fails**

Run: `./gradlew test --tests 'com.finaxis.platform.common.audit.schema.ConfigChangePermissionIntegrationTests'`
Expected: FAIL, `EmptyResultDataAccessException` (no `config_change.view` row).

- [ ] **Step 3: Extend `V60`.** (a) In the **first** `DO` block, before `END $$;`:

```sql
    IF NOT EXISTS (
        SELECT 1 FROM public.permission
        WHERE id = '42000000-0000-0000-0000-000000000003'
          AND permission_code = 'regulatory_pack.approve'
    ) THEN
        RAISE EXCEPTION 'V60: expected V59 to have opened the E0 block 42000000-... (#503)';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id = '42000000-0000-0000-0000-000000000004'
           OR permission_code = 'config_change.view'
    ) THEN
        RAISE EXCEPTION 'V60: 42000000-...-004 or config_change.view is already taken';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V60: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
```

  (b) Append to the end of the file:

```sql
-- ---------------------------------------------------------------------------------------------
-- The permission (ERD "Permissions: the 42000000-... block", id 004)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES (
    '42000000-0000-0000-0000-000000000004', 'config_change.view', 'View configuration changes',
    'audit',
    'Read the tenant''s configuration change log, with old and new values (sensitive values '
    || 'masked): held by the administrator roles only (ADR 0060 D9).',
    'MEDIUM', 'ACTIVE', 'VIEW', 'TENANT', NOW(), NOW()
);

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23).
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code = 'config_change.view';

-- Every seeded tenant administrator holds every ACTIVE tenant-scope code (V23). No other seeded
-- role: the ERD gives no E0 code to a non-admin bundle.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT r.organisation_id, r.id, p.id, NOW(), NOW(), NOW()
FROM role r
CROSS JOIN permission p
WHERE r.system_role
  AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
  AND (
      r.role_code = 'TENANT_ADMIN'
      OR (r.role_code = 'local-admin'
          AND r.organisation_id = '22222222-2222-2222-2222-222222222222')
  )
  AND p.permission_code = 'config_change.view';

DO $$
DECLARE
    missing BIGINT;
    widened BIGINT;
BEGIN
    IF (SELECT COUNT(*) FROM public.permission
        WHERE id = '42000000-0000-0000-0000-000000000004'
          AND permission_code = 'config_change.view' AND module_code = 'audit'
          AND kind = 'VIEW' AND grant_scope = 'TENANT' AND risk_level = 'MEDIUM'
          AND status = 'ACTIVE') <> 1 THEN
        RAISE EXCEPTION 'V60 post-condition failed: config_change.view is not seeded as planned';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.role_permission rp JOIN public.permission p ON p.id = rp.permission_id
        WHERE p.permission_code = 'config_change.view'
          AND rp.role_id = '50000000-0000-0000-0000-000000000001'
    ) THEN
        RAISE EXCEPTION 'V60 post-condition failed: PLATFORM_SUPER_ADMIN lacks config_change.view';
    END IF;
    SELECT COUNT(*) INTO missing
    FROM public.role r
    WHERE r.system_role
      AND r.organisation_id <> '00000000-0000-0000-0000-000000000000'
      AND (r.role_code = 'TENANT_ADMIN'
           OR (r.role_code = 'local-admin'
               AND r.organisation_id = '22222222-2222-2222-2222-222222222222'))
      AND NOT EXISTS (
          SELECT 1 FROM public.role_permission rp JOIN public.permission p
            ON p.id = rp.permission_id
          WHERE rp.role_id = r.id AND p.permission_code = 'config_change.view'
      );
    IF missing > 0 THEN
        RAISE EXCEPTION 'V60 post-condition failed: % tenant administrator role(s) lack '
            'config_change.view', missing;
    END IF;
    SELECT COUNT(*) INTO widened
    FROM public.role_permission rp
    JOIN public.role r ON r.id = rp.role_id
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code = 'config_change.view'
      AND r.system_role
      AND r.role_code NOT IN ('TENANT_ADMIN', 'local-admin', 'PLATFORM_SUPER_ADMIN');
    IF widened > 0 THEN
        RAISE EXCEPTION 'V60 post-condition failed: % non-administrator role(s) hold '
            'config_change.view', widened;
    END IF;
END $$;
```

- [ ] **Step 4: Update the catalogue tests** (exact edits, from the #503 base):
  - `PermissionCatalogueMetadataTests`: `CATALOGUE_SIZE = 101`, `VIEW_COUNT = 22`,
    `TENANT_SCOPE_COUNT = 83` (`MUTATION_COUNT` 76, `CONTEXT_COUNT` 3, `PLATFORM_SCOPE_COUNT` 18
    unchanged); message `"the live catalogue is 100 codes"` → `"... 101 codes"`; rename the two
    count-bearing tests to `` `the catalogue holds twenty two views, three context codes and seventy
    six mutations` `` and `` `eighteen codes are platform scope and eighty three are tenant scope` ``.
    `PLATFORM_CODES` and `EXPECTED_REQUIREMENTS` unchanged (a view requires nothing).
  - `FoundationSeedDataTests`: `EXPECTED_CATALOGUE_SIZE = 101`; add `"config_change.view"` to
    `expectedPermissionCodes` in sort position.
  - `JooqIamPermissionQueriesTests`: `100` → `101` in `searchPermissions keeps paging and sorting on
    the catalogue`, the last page (page 3, size 30) `10` → `11`; `< 100` → `< 101`.

- [ ] **Step 5: Run the tests to verify they pass**

Run: `./gradlew test --tests 'com.finaxis.platform.common.audit.schema.ConfigChangePermissionIntegrationTests'
--tests 'com.finaxis.platform.iam.PermissionCatalogueMetadataTests'
--tests 'com.finaxis.platform.iam.SeededRolesDriftTests'
--tests 'com.finaxis.platform.foundation.FoundationSeedDataTests'
--tests 'com.finaxis.platform.iam.adapter.outbound.persistence.JooqIamPermissionQueriesTests'
--tests 'com.finaxis.platform.common.audit.HighRiskOperationAuditCoverageTests'
--tests 'com.finaxis.platform.foundation.PermissionCatalogueMetadataMigrationTests'`
Expected: PASS. If another test pins the catalogue size, `grep -rn "CATALOGUE_SIZE\|totalItems)" src/test`
and move it by one.

- [ ] **Step 6: Documentation**
  - `docs/security/authorization-model.md` "Permission catalogue and roles", after the `V59`
    sentence: "`V60` (#504) adds `config_change.view` (`VIEW`, `TENANT`, `MEDIUM`, module `audit`,
    `42000000-…-004`), the read of the configuration change log, held by `PLATFORM_SUPER_ADMIN`, every
    seeded `TENANT_ADMIN` and the bootstrap `local-admin` only; `TENANT_AUDITOR` does not hold it."
  - `CLAUDE.md` `V60` bullet: append "Seeds `config_change.view` (`…004`) for the administrators
    (V23's rule) and no other role; the catalogue is now 101 codes, 100 `ACTIVE`; the E0 block is
    `…001`-`…004`."

- [ ] **Step 7: Commit**

```bash
git add src/main/resources/db/migration/V60__configuration_change_log.sql \
  src/test/kotlin/com/finaxis/platform/common/audit/schema src/test/kotlin/com/finaxis/platform/iam \
  src/test/kotlin/com/finaxis/platform/foundation docs/security/authorization-model.md CLAUDE.md
git commit -m "feat(common): seed config_change.view for the administrators (#504)"
```

---

### Task 3: The recorder port, its value model and its store

**Files:**
- Create: `src/main/kotlin/com/finaxis/platform/common/audit/ConfigurationChange.kt`
- Create: `src/main/kotlin/com/finaxis/platform/common/audit/ConfigurationChangeService.kt`
- Create: `src/main/kotlin/com/finaxis/platform/common/audit/adapter/outbound/persistence/JooqConfigurationChangeStore.kt`
- Create: `src/test/kotlin/com/finaxis/platform/common/audit/ConfigurationValuesTests.kt`,
  `ConfigurationChangeRecorderIntegrationTests.kt`, `ConfigurationChangeRows.kt`
- Modify: `docs/database/regulatory-erd.md`, `docs/architecture/audit-logging.md`, `CLAUDE.md`

**Interfaces:**
- Produces (package `com.finaxis.platform.common.audit`, all in `ConfigurationChange.kt` except the
  service):
  - `enum class ConfigurationChangeKind { ADD, MODIFY, DELETE }`
  - `enum class ConfigurationChangeActorType { USER, SYSTEM, SERVICE_ACCOUNT, INTEGRATION,
    MIGRATION, SCHEDULER }`
  - `object ConfigurationValues { const val MASK = "***REDACTED***"; fun normalise(value: Any?):
    Any? }` — rules of decision F: `null`→`null`; `String`, `Boolean` as is; `Int`/`Long`/`Short`→
    `Long`; `BigDecimal`→`stripTrailingZeros().toPlainString()`; `UUID`→`toString()`;
    `LocalDate`→`dd-MM-yyyy`; `Enum`→`name`; `Collection`→`List` of normalised; `Map` with `String`
    keys→`LinkedHashMap` of normalised (insertion order kept); anything else →
    `IllegalArgumentException("Unsupported configuration value type: ${value::class.simpleName}")`
    (never the value).
  - `class ColumnChange private constructor(val column: String, val kind: ConfigurationChangeKind,
    val oldValue: Any?, val newValue: Any?, val sensitive: Boolean)` with companion factories
    `added(column: String, value: Any?, sensitive: Boolean = false)`, `modified(column: String,
    oldValue: Any?, newValue: Any?, sensitive: Boolean = false)`, `deleted(column: String, oldValue:
    Any?, sensitive: Boolean = false)` and `diff(column: String, oldValue: Any?, newValue: Any?,
    sensitive: Boolean = false): ColumnChange?` (a `MODIFY`, or `null` when the **normalised**
    values are equal). Values are stored normalised. Not a data class (a `copy` would expose the
    private constructor).
  - `data class ConfigurationChange(val organisationId: UUID, val actorId: UUID?, val module:
    String, val entityType: String, val entityId: UUID, val tableAffected: String, val columns:
    List<ColumnChange>, val approvedBy: UUID? = null, val branchId: UUID? = null)`
  - `interface ConfigurationChangeRecorder { fun record(change: ConfigurationChange) }` — KDoc: one
    row per column, in the caller's transaction (`MANDATORY`), nothing for an empty list.
  - `data class NewConfigurationChangeRow(val organisationId: UUID, val actorType:
    ConfigurationChangeActorType, val actorUserId: UUID?, val approvedBy: UUID?, val branchId:
    UUID?, val module: String, val entityType: String, val entityId: UUID, val tableAffected:
    String, val columnAffected: String, val changeKind: ConfigurationChangeKind, val oldValueJson:
    String?, val newValueJson: String?, val valueMasked: Boolean, val requestId: String?)`
  - `interface ConfigurationChangeStore { fun insert(rows: List<NewConfigurationChangeRow>) }`
    (Task 4 adds `search`).
  - `@Service class ConfigurationChangeService(store: ConfigurationChangeStore, objectMapper:
    com.fasterxml.jackson.databind.ObjectMapper) : ConfigurationChangeRecorder` with
    `@Transactional(propagation = Propagation.MANDATORY) override fun record(change:
    ConfigurationChange)`.
- Test helper (Tasks 4-7 use it), `src/test/kotlin/com/finaxis/platform/common/audit/ConfigurationChangeRows.kt`:
  `data class RecordedChange(val module: String, val entityType: String, val tableAffected: String,
  val columnAffected: String, val changeKind: String, val oldJson: String?, val newJson: String?,
  val oldText: String?, val newText: String?, val valueMasked: Boolean, val actorType: String, val
  actorUserId: UUID?, val approvedBy: UUID?, val requestId: String?, val occurredAt:
  OffsetDateTime)` and `class ConfigurationChangeRows(private val dsl: DSLContext) { fun
  forEntity(organisationId: UUID, entityId: UUID): List<RecordedChange> }`, ordered by `id`
  (`uuidv7()` is monotonic per session). `oldJson` is `old_value::text` (SQL `NULL` → `null`, JSON
  null → `"null"`); `oldText` is `old_value #>> '{}'` (a scalar's text).

Recorder behaviour (the body is the implementer's; these rules are fixed):
1. Empty `columns` → return without touching the store.
2. Each of `module`, `entityType`, `tableAffected` and every `column` must match
   `^[A-Za-z][A-Za-z0-9_.]{0,127}$`, else `IllegalArgumentException("Not an identifier: <field
   name>")`, before any insert.
3. `actorType` is `SYSTEM` with `actorUserId = null` when `actorId` is null or
   `SystemActor.isSystemActor(actorId)` (`com.finaxis.platform.common.persistence.SystemActor`);
   otherwise `USER` with `actorUserId = actorId`.
4. `requestId = RequestContexts.current()?.correlation?.requestId`.
5. A present side is `objectMapper.writeValueAsString(MASK)` when `sensitive`, otherwise
   `objectMapper.writeValueAsString(value)` (a `null` value gives `"null"`). No side (old of `ADD`,
   new of `DELETE`) is Kotlin `null`. `valueMasked = sensitive`.
6. One `store.insert(rows)` call per `record`.

The store writes all rows in one multi-row `INSERT` through the application `DSLContext`, setting
`OCCURRED_AT` and `CREATED_AT` to `DSL.currentOffsetDateTime()` (PostgreSQL's transaction time, the
same for every row of one transaction, ERD "the write's transaction time") and JSON through
`JSONB.valueOf`; ids and `guid` by default. Annotate the adapter `@Repository`, as
`JooqAuditEventRepository`.

- [ ] **Step 1: Write the failing unit test** `ConfigurationValuesTests`:

```kotlin
@Test
fun `values normalise to json friendly forms`() {
    val id = uuidV7()
    assertEquals("x", ConfigurationValues.normalise("x"))
    assertEquals(true, ConfigurationValues.normalise(true))
    assertEquals(7L, ConfigurationValues.normalise(7))
    assertEquals("100", ConfigurationValues.normalise(BigDecimal("100.000000")))
    assertEquals("0.25", ConfigurationValues.normalise(BigDecimal("0.250")))
    assertEquals(id.toString(), ConfigurationValues.normalise(id))
    assertEquals("05-03-2027", ConfigurationValues.normalise(LocalDate.of(2027, 3, 5)))
    assertEquals("DEBIT", ConfigurationValues.normalise(NormalSide.DEBIT)) // a local test enum
    assertEquals(listOf(mapOf("a" to 1L)), ConfigurationValues.normalise(listOf(mapOf("a" to 1))))
    assertNull(ConfigurationValues.normalise(null))
}

@Test
fun `an unsupported type is refused without showing the value`() {
    val failure = assertFailsWith<IllegalArgumentException> {
        ConfigurationValues.normalise(StringBuilder("secret"))
    }
    assertFalse(failure.message!!.contains("secret"))
}

@Test
fun `a decimal's scale is not a change`() {
    assertNull(ColumnChange.diff("amount_percentage", BigDecimal("100"), BigDecimal("100.000000")))
    val change = ColumnChange.diff("account_name", "Cash", "Bank")!!
    assertEquals(ConfigurationChangeKind.MODIFY, change.kind)
    assertEquals("Cash", change.oldValue)
    assertEquals("Bank", change.newValue)
}
```

- [ ] **Step 2: Run it to verify it fails**

Run: `./gradlew test --tests 'com.finaxis.platform.common.audit.ConfigurationValuesTests'`
Expected: FAIL at compile, `Unresolved reference 'ConfigurationValues'`.

- [ ] **Step 3: Write `ConfigurationChange.kt`** (everything under Interfaces but the service and
  the adapter), each public type with KDoc citing ADR 0060 D9/W4 and the ERD section.

- [ ] **Step 4: Run it to verify it passes**

Run: `./gradlew test --tests 'com.finaxis.platform.common.audit.ConfigurationValuesTests'`
Expected: PASS.

- [ ] **Step 5: Write the failing integration test** `ConfigurationChangeRecorderIntegrationTests(
  private val recorder: ConfigurationChangeRecorder, private val dsl: DSLContext,
  transactionManager: PlatformTransactionManager)`, every change under `PlatformOrganisation.ID`
  with a fresh `entityId = uuidV7()`, module `lifecycle`, entity type `TEST_ENTITY`, table
  `test_table`, actor `ACTOR = uuidV7()`:

```kotlin
@Test
fun `outside a transaction the recorder refuses and writes nothing`() {
    assertFailsWith<IllegalTransactionStateException> {
        recorder.record(change(entityId, listOf(ColumnChange.added("a", 1))))
    }
    assertEquals(emptyList(), rows.forEntity(PlatformOrganisation.ID, entityId))
}

@Test
fun `one row per column, sharing the transaction's time and the request id`() {
    val context = RequestContext(correlation = CorrelationContext("req-504-abcdef", null))
    tx.execute {
        RequestContexts.with(context) {
            recorder.record(change(entityId, listOf(
                ColumnChange.added("a", null),
                ColumnChange.modified("b", "old", "new"),
                ColumnChange.deleted("c", false),
            )))
        }
    }
    val recorded = rows.forEntity(PlatformOrganisation.ID, entityId)
    assertEquals(listOf("ADD", "MODIFY", "DELETE"), recorded.map { it.changeKind })
    assertEquals(listOf(null, "\"old\"", "false"), recorded.map { it.oldJson })
    assertEquals(listOf("null", "\"new\"", null), recorded.map { it.newJson })
    assertEquals(1, recorded.map { it.occurredAt }.toSet().size)
    assertTrue(recorded.all { it.requestId == "req-504-abcdef" && it.actorUserId == ACTOR })
    assertTrue(recorded.all { it.actorType == "USER" && !it.valueMasked })
}

@Test
fun `a rolled-back caller leaves no row`() {
    tx.execute {
        recorder.record(change(entityId, listOf(ColumnChange.added("a", 1))))
        it.setRollbackOnly()
    }
    assertEquals(emptyList(), rows.forEntity(PlatformOrganisation.ID, entityId))
}

@Test
fun `a sensitive change is masked on every side and flagged`() {
    tx.execute {
        recorder.record(change(entityId, listOf(
            ColumnChange.modified("api_key", "secret-a", "secret-b", sensitive = true),
            ColumnChange.added("token", "secret-c", sensitive = true),
        )))
    }
    val recorded = rows.forEntity(PlatformOrganisation.ID, entityId)
    assertEquals(listOf("***REDACTED***", null), recorded.map { it.oldText })
    assertEquals(listOf("***REDACTED***", "***REDACTED***"), recorded.map { it.newText })
    assertTrue(recorded.all { it.valueMasked })
    assertEquals(0, dsl.fetchCount(CONFIGURATION_CHANGE,
        CONFIGURATION_CHANGE.ENTITY_ID.eq(entityId).and(DSL.condition(
            "coalesce({0}::text, '') || coalesce({1}::text, '') like '%secret%'",
            CONFIGURATION_CHANGE.OLD_VALUE, CONFIGURATION_CHANGE.NEW_VALUE))))
}

@Test
fun `a system actor is recorded as SYSTEM with no user, and an approver is kept`() {
    val approver = uuidV7()
    tx.execute {
        recorder.record(change(entityId, listOf(ColumnChange.added("a", 1)))
            .copy(actorId = SystemActor.ID, approvedBy = approver))
    }
    val row = rows.forEntity(PlatformOrganisation.ID, entityId).single()
    assertEquals("SYSTEM", row.actorType)
    assertNull(row.actorUserId)
    assertEquals(approver, row.approvedBy)
}

@Test
fun `an empty change writes nothing and a free-text name is refused`() {
    tx.execute { recorder.record(change(entityId, emptyList())) }
    assertEquals(emptyList(), rows.forEntity(PlatformOrganisation.ID, entityId))
    assertFailsWith<IllegalArgumentException> {
        tx.execute { recorder.record(change(entityId, listOf(ColumnChange.added("a b", 1)))) }
    }
}
```

  (`tx = TransactionTemplate(transactionManager)`; `rows = ConfigurationChangeRows(dsl)`; `change(
  entityId, columns)` builds `ConfigurationChange(PlatformOrganisation.ID, ACTOR, "lifecycle",
  "TEST_ENTITY", entityId, "test_table", columns)`.)

- [ ] **Step 6: Run it to verify it fails**

Run: `./gradlew test --tests 'com.finaxis.platform.common.audit.ConfigurationChangeRecorderIntegrationTests'`
Expected: FAIL, `NoSuchBeanDefinitionException` for `ConfigurationChangeRecorder` (or compile
failure on `ConfigurationChangeRows` until Step 7 writes it).

- [ ] **Step 7: Write `ConfigurationChangeService`, `JooqConfigurationChangeStore` and
  `ConfigurationChangeRows`** as specified above.

- [ ] **Step 8: Run the tests to verify they pass**

Run: `./gradlew test --tests 'com.finaxis.platform.common.audit.*'
--tests 'com.finaxis.platform.architecture.ModulithArchitectureTest'
--tests 'com.finaxis.platform.architecture.HexagonalArchitectureTest'
--tests 'com.finaxis.platform.architecture.IdentifierGenerationRuleTests'`
Expected: PASS.

- [ ] **Step 9: Documentation** (the design authority first, per CLAUDE.md):
  - `docs/database/regulatory-erd.md`: in the opening status paragraph say "#504's
    `configuration_change` is built (`V60`)"; in "Column definitions for the #504 table" add a
    subsection **"Writing a change row (#504)"**: the port (`ConfigurationChangeRecorder`,
    `common::audit`, `MANDATORY`); one row per changed column, nothing for an unchanged one; the
    value encoding of decision F; the mask `***REDACTED***` on every present side with
    `value_masked`; never recorded: reasons, row versions, audit columns; `approved_by` per
    decision E; a child collection replaced whole is one row (decision C, `posting_rule_leg` /
    `legs`); `occurred_at` and `created_at` are the transaction's time. Add `column_affected`'s
    third meaning to its table row.
  - `docs/architecture/audit-logging.md`: a short section "Configuration change log (#504)": what
    goes there versus `audit_event` (values versus facts), the permission, and that an adopter
    keeps its audit row.
  - `CLAUDE.md` "Security, rate limiting, logging, audit": add the bullet "**A configuration write
    records its change through `ConfigurationChangeRecorder`** (#504, ADR 0060 D9/W4): one row per
    changed column with old and new values in `configuration_change`, in the write's own
    transaction (`MANDATORY`), catalogue-sensitive values masked, never a reason. Its values never
    go to `audit_event`. Tenant settings, GL accounts and posting rules record today; each later
    configuration (packs, bindings, limits, closures) adopts it in its own issue."

- [ ] **Step 10: Commit**

```bash
git add src/main/kotlin/com/finaxis/platform/common/audit src/test/kotlin/com/finaxis/platform/common/audit \
  docs/database/regulatory-erd.md docs/architecture/audit-logging.md CLAUDE.md
git commit -m "feat(common): record configuration changes in the writer's transaction (#504)"
```

---

### Task 4: The read route `GET /api/v1/tenant/configuration-changes`

**Files:**
- Modify: `src/main/kotlin/com/finaxis/platform/common/audit/ConfigurationChange.kt` (read model,
  store `search`), `.../adapter/outbound/persistence/JooqConfigurationChangeStore.kt`
- Create: `src/main/kotlin/com/finaxis/platform/common/audit/ConfigurationChangeQueryService.kt`
- Modify: `src/main/kotlin/com/finaxis/platform/common/web/versioning/ApiPaths.kt`
- Create: `src/main/kotlin/com/finaxis/platform/lifecycle/adapter/inbound/web/ConfigurationChangeController.kt`,
  `.../web/dto/ConfigurationChangeApiDtos.kt`
- Create: `src/test/kotlin/com/finaxis/platform/lifecycle/adapter/inbound/web/ConfigurationChangeApiIntegrationTests.kt`
- Modify: `docs/api/foundation-api.md`

**Interfaces:**
- Consumes: Task 3's recorder, `ConfigurationChangeRows`; `AuditPermissionGuard.requireTenantPermission(
  actorId, organisationId, permissionCode)` (existing, `common.audit`).
- Produces (package `com.finaxis.platform.common.audit`):
  - `data class ConfigurationChangeFilter(val organisationId: UUID, val occurredFrom: Instant? =
    null, val occurredTo: Instant? = null, val entityType: String? = null, val entityId: UUID? =
    null, val actorUserId: UUID? = null, val page: Int = 0, val size: Int = 25)`
  - `data class ConfigurationChangeEntry(val id: UUID, val occurredAt: Instant, val actorType:
    String, val actorUserId: UUID?, val approvedBy: UUID?, val branchId: UUID?, val module: String,
    val entityType: String, val entityId: UUID, val tableAffected: String, val columnAffected:
    String, val changeKind: ConfigurationChangeKind, val oldValueJson: String?, val newValueJson:
    String?, val valueMasked: Boolean, val requestId: String?)`
  - `data class ConfigurationChangePage(val items: List<ConfigurationChangeEntry>, val totalItems:
    Long)`
  - `ConfigurationChangeStore.search(filter: ConfigurationChangeFilter): ConfigurationChangePage` —
    `organisation_id = filter.organisationId` always, each non-null filter ANDed (`occurred_at >=
    from`, `occurred_at < to`, `entity_type =`, `entity_id =`, `actor_user_id =`), ordered
    `occurred_at DESC, id DESC`, `LIMIT size OFFSET page * size`, plus a `COUNT(*)` with the same
    condition.
  - `@Service class ConfigurationChangeQueryService(store: ConfigurationChangeStore,
    permissionGuard: AuditPermissionGuard)` with `@GatedRead fun search(filter:
    ConfigurationChangeFilter, actorId: UUID): ConfigurationChangePage` and `companion object {
    const val VIEW_PERMISSION = "config_change.view" }`. Order: permission (403 naming the code),
    `requireValidPage(page, size)`, then `InvalidPageRequestException("occurred_to", "Must not be
    before occurred_from.")` when `to < from`, and `InvalidPageRequestException("entity_type",
    "Must be an identifier.")` when it fails `^[A-Za-z][A-Za-z0-9_.]{0,127}$`; then the store.
  - `ApiPaths.Routes.CONFIGURATION_CHANGES = "$TENANT/configuration-changes"` and
    `ApiPaths.CONFIGURATION_CHANGES = "$API_V1${Routes.CONFIGURATION_CHANGES}"`, each with KDoc,
    placed after the audit-events constants.
  - `data class ConfigurationChangeResponse(val id: UUID, val occurredAt: Instant, val actorType:
    String, val actorUserId: UUID?, val approvedBy: UUID?, val branchId: UUID?, val module: String,
    val entityType: String, val entityId: UUID, val tableAffected: String, val columnAffected:
    String, val changeKind: String, val oldValueJson: String?, val newValueJson: String?, val
    valueMasked: Boolean, val requestId: String?)` (snake_case on the wire by the global naming,
    as `AuditEventDetailResponse`); `@field:Schema` on `old_value_json`/`new_value_json` saying
    "JSON text of the value before/after; null when the change kind has no such side; the mask
    when value_masked".
- Controller: `@RestController @RequestMapping(ApiPaths.Routes.CONFIGURATION_CHANGES, version =
  ApiPaths.VERSION) @Tag(name = "Configuration Changes") @SecurityRequirement(name = "bearer-key")
  @Validated class ConfigurationChangeController(private val queryService:
  ConfigurationChangeQueryService)`, one `@GetMapping @PreAuthorize("hasAuthority('config_change.view')")`
  handler `searchConfigurationChanges(@RequestParam(required = false, name = "occurred_from")
  occurredFrom: Instant?, ... "occurred_to", "entity_type", "entity_id", "actor_id" (UUID),
  @RequestParam(defaultValue = "0") @Min(0) page: Int, @RequestParam(defaultValue = "25") @Min(1)
  @Max(MAXIMUM_PAGE_SIZE) size: Int): ApiPage<ConfigurationChangeResponse>`, the caller from
  `CallerContextResolver.getTenantCaller()`, returning `apiPageOf(...)` — copy
  `AuditEventController.searchAuditEvents`' shape. `@ApiResponses`: `200` ("Configuration change
  page, newest first") and `400` ("Invalid page or filter: occurred_to before occurred_from, or an
  entity_type that is not an identifier"), **no `content`**, no 401/403 (the shared customizer adds
  them; `ControllerErrorResponseRuleTests`).

- [ ] **Step 1: Write the failing test** `ConfigurationChangeApiIntegrationTests` (MockMvc; copy
  `seedUser()` and the `AppPrincipalAuthenticationToken` builder from
  `AuditEventFilterIntegrationTests`, with `permissions = setOf("config_change.view")`). Setup:
  tenant A via `fixture.createActiveOrganisation("cc-a", adminA)`, tenant B likewise; changes seeded
  with the recorder in `TransactionTemplate`s, entity type `TEST_ENTITY`, module `lifecycle`:

```kotlin
@Test
fun `the tenant administrator reads the tenant's changes newest first, paginated`() {
    val entity = uuidV7()
    seed(tenantA, entity, adminA, ColumnChange.added("a", 1))
    seed(tenantA, entity, adminA, ColumnChange.modified("a", 1, 2))
    seed(tenantA, entity, adminA, ColumnChange.deleted("a", 2))
    val body = get(tenantA, adminA, "entity_type=TEST_ENTITY&entity_id=$entity&size=2")
    assertEquals(3, body["page"]["total_items"].asInt())
    assertEquals(listOf("DELETE", "MODIFY"), body["items"].map { it["change_kind"].asString() })
    assertEquals("2", body["items"][0]["old_value_json"].asString())
    assertTrue(body["items"][0]["new_value_json"].isNull)
}

@Test
fun `filters narrow by entity, actor and window`() {
    // seed: entity X by adminA, entity Y by otherA (a second tenant-A user); then assert
    // actor_id=otherA returns only Y's rows; occurred_from after the last seed returns none of them;
    // occurred_to before occurred_from is 400 naming occurred_to; entity_type=bad! is 400.
}

@Test
fun `another tenant's changes are never returned`() {
    val entity = uuidV7()
    seed(tenantB, entity, adminB, ColumnChange.added("a", 1))
    val body = get(tenantA, adminA, "entity_id=$entity")
    assertEquals(0, body["page"]["total_items"].asInt())
}

@Test
fun `a member without config change view is refused by the service`() {
    val member = seedUser()
    val tenant = fixture.createActiveOrganisationWithMember("cc-noview", member, "audit.view")
    mockMvc.get(ApiPaths.CONFIGURATION_CHANGES) {
        with(authentication(principal(member, tenant))) // claims config_change.view
    }.andExpect {
        status { isForbidden() }
        jsonPath("$.detail") { value("Missing permission: config_change.view.") }
    }
}

@Test
fun `a masked change is served masked`() {
    val entity = uuidV7()
    seed(tenantA, entity, adminA, ColumnChange.modified("k", "secret-a", "secret-b", true))
    val item = get(tenantA, adminA, "entity_id=$entity")["items"][0]
    assertTrue(item["value_masked"].asBoolean())
    assertEquals("\"***REDACTED***\"", item["old_value_json"].asString())
    assertFalse(item.toString().contains("secret"))
}

@Test
fun `bad paging is a 400`() {
    // page=-1 and size=0 each answer 400, as PagingBadInputIntegrationTests asserts for audit.
}
```

  (The two outline tests are written in full by the implementer to the assertions stated; JSON
  node accessors follow `AuditEventFilterIntegrationTests`' Jackson 3 `JsonNode` usage.)

- [ ] **Step 2: Run it to verify it fails**

Run: `./gradlew test --tests 'com.finaxis.platform.lifecycle.adapter.inbound.web.ConfigurationChangeApiIntegrationTests'`
Expected: FAIL at compile, `Unresolved reference 'CONFIGURATION_CHANGES'`.

- [ ] **Step 3: Implement** the read model, store `search`, query service, `ApiPaths` constants,
  DTO (with a `ConfigurationChangeEntry.toResponse()` mapping beside the controller) and controller
  as specified under Interfaces.

- [ ] **Step 4: Run the tests to verify they pass**

Run: `./gradlew test --tests 'com.finaxis.platform.lifecycle.adapter.inbound.web.ConfigurationChangeApiIntegrationTests'
--tests 'com.finaxis.platform.architecture.PermissionFreeReadRuleTests'
--tests 'com.finaxis.platform.architecture.ControllerErrorResponseRuleTests'
--tests 'com.finaxis.platform.common.web.api.OpenApiWireNamingContractTests'
--tests 'com.finaxis.platform.architecture.ModulithArchitectureTest'`
Expected: PASS. (`ControllerErrorResponseRuleTests` and `PermissionFreeReadRuleTests` may live under
another package: find them with `grep -rl "class ControllerErrorResponseRuleTests" src/test`.)

- [ ] **Step 5: Documentation.** `docs/api/foundation-api.md`: add `GET
  /api/v1/tenant/configuration-changes` next to the audit-events route: permission
  `config_change.view` (service-checked, named 403), filters `occurred_from`, `occurred_to`
  (half-open), `entity_type`, `entity_id`, `actor_id`, `page`/`size` (25, max as elsewhere), order
  newest first, the response fields, and that sensitive values arrive as the mask with
  `value_masked`.

- [ ] **Step 6: Commit**

```bash
git add src/main/kotlin/com/finaxis/platform/common src/main/kotlin/com/finaxis/platform/lifecycle/adapter/inbound/web \
  src/test/kotlin/com/finaxis/platform/lifecycle/adapter/inbound/web/ConfigurationChangeApiIntegrationTests.kt \
  docs/api/foundation-api.md
git commit -m "feat(common): serve the configuration change log to its viewers (#504)"
```

---

### Task 5: Tenant settings record their changes

**Files:**
- Modify: `src/main/kotlin/com/finaxis/platform/lifecycle/application/TenantSettingsService.kt`
- Modify: `src/test/kotlin/com/finaxis/platform/lifecycle/application/TenantSettingsServiceTests.kt`
- Create: `src/test/kotlin/com/finaxis/platform/lifecycle/application/TenantSettingsConfigurationChangeIntegrationTests.kt`

**Interfaces:**
- Consumes: `ConfigurationChangeRecorder`, `ConfigurationChange`, `ColumnChange` (Task 3);
  `ConfigurationChangeRows` (test).
- Produces: rows with `module = "lifecycle"`, `entityType = "TENANT_SETTING"`, `entityId =`
  the organisation id, `tableAffected = "organisation_setting"`, `column = ` the setting key,
  values the canonical setting strings, `sensitive = definition.sensitive`.

Wiring: add `private val configurationChanges: ConfigurationChangeRecorder` as the **last**
constructor parameter. In `createOrUpdate`, after `upsertSetting`: `before == null` →
`ColumnChange.added(key, canonical, sensitive)`, else `ColumnChange.diff(key, before.value,
canonical, sensitive)`; record only a non-null change. In `deactivate`, after a successful
`deactivateSetting` with `before != null`: `ColumnChange.deleted(key, before.value, sensitive)`.
The existing `auditChange` call and its `before`/`after` are unchanged (decision A). The unit test
gets a `RecordingConfigurationChangeRecorder` fake (a list of `ConfigurationChange`) passed last.

- [ ] **Step 1: Write the failing integration test** `TenantSettingsConfigurationChangeIntegrationTests(
  private val settings: TenantSettingsService, private val dsl: DSLContext,
  transactionManager: PlatformTransactionManager, organisationProvisioningService:
  OrganisationProvisioningService)`, tenant via `TenantAdminOrganisationFixture.createActiveOrganisation`
  with a seeded admin, key `TenantSettingCatalog.AUDIT_RETENTION_DAYS_KEY` (values `"3000"`,
  `"3100"`; build the commands as `TenantSettingsServiceTests` does):

```kotlin
@Test
fun `a first write records one ADD row with its new value`() {
    write("3000")
    val row = rows.forEntity(tenant, tenant).single { it.columnAffected == KEY }
    assertEquals("ADD", row.changeKind)
    assertEquals("3000", row.newText)
    assertNull(row.oldJson)
    assertEquals(listOf("lifecycle", "TENANT_SETTING", "organisation_setting"),
        listOf(row.module, row.entityType, row.tableAffected))
    assertEquals(admin, row.actorUserId)
}

@Test
fun `changing a setting records one MODIFY row with the old and new value`() {
    write("3000"); write("3100")
    val last = rows.forEntity(tenant, tenant).last { it.columnAffected == KEY }
    assertEquals(Triple("MODIFY", "3000", "3100"), Triple(last.changeKind, last.oldText, last.newText))
}

@Test
fun `rewriting the same value records nothing`() {
    write("3000"); write("3000")
    assertEquals(1, rows.forEntity(tenant, tenant).count { it.columnAffected == KEY })
}

@Test
fun `deactivating a setting records one DELETE row with its old value`() {
    write("3000"); deactivate()
    val last = rows.forEntity(tenant, tenant).last { it.columnAffected == KEY }
    assertEquals(Triple("DELETE", "3000", null), Triple(last.changeKind, last.oldText, last.newJson))
}

@Test
fun `a rolled-back write leaves no change row`() {
    tx.execute { write("3000"); it.setRollbackOnly() }
    assertEquals(0, rows.forEntity(tenant, tenant).count { it.columnAffected == KEY })
}
```

  Unit test additions in `TenantSettingsServiceTests`: `` `a refused write records no
  configuration change` `` (the existing `base_currency` refusal leaves the fake empty) and
  `` `a write records the setting's change through the recorder` `` (one `ConfigurationChange`,
  `tableAffected == "organisation_setting"`, one `ADD` column named the key).

- [ ] **Step 2: Run them to verify they fail**

Run: `./gradlew test --tests 'com.finaxis.platform.lifecycle.application.TenantSettingsConfigurationChangeIntegrationTests'
--tests 'com.finaxis.platform.lifecycle.application.TenantSettingsServiceTests'`
Expected: FAIL (no rows recorded; the unit test fails to compile until the constructor grows).

- [ ] **Step 3: Wire the service** as described above.

- [ ] **Step 4: Run them to verify they pass**

Same command. Expected: PASS. Also run
`./gradlew test --tests 'com.finaxis.platform.lifecycle.*Setting*'` and expect PASS (existing
settings suites unchanged).

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/com/finaxis/platform/lifecycle/application/TenantSettingsService.kt \
  src/test/kotlin/com/finaxis/platform/lifecycle/application
git commit -m "feat(lifecycle): record tenant setting changes in the configuration log (#504)"
```

---

### Task 6: GL accounts record their changes

**Files:**
- Create: `src/main/kotlin/com/finaxis/platform/accounting/application/GlAccountChangeRecorder.kt`
- Modify: `src/main/kotlin/com/finaxis/platform/accounting/application/ChartOfAccountsService.kt`,
  `GlAccountLifecycleService.kt`
- Create: `src/test/kotlin/com/finaxis/platform/accounting/GlAccountConfigurationChangeIntegrationTests.kt`

**Interfaces:**
- Consumes: Task 3's port and value model; `ConfigurationChangeRows` (test).
- Produces: `@Component class GlAccountChangeRecorder(private val recorder:
  ConfigurationChangeRecorder)` with `fun created(actorId: UUID, account: GlAccount)`,
  `fun amended(actorId: UUID, before: GlAccount, after: GlAccount)` and `fun transitioned(actorId:
  UUID, before: GlAccount, after: GlAccount, approvedBy: UUID?)`. Rows: `module = "accounting"`,
  `entityType = "GL_ACCOUNT"`, `entityId = account.id`, `tableAffected = "gl_account"`, columns
  from this fixed list (physical name → value):

  | column | value | column | value |
  | --- | --- | --- | --- |
  | `account_code` | `code.value` | `manual_posting_allowed` | `manualPostingAllowed` |
  | `account_name` | `name` | `is_control_account` | `isControlAccount` |
  | `description` | `description` | `control_subledger_kind` | `controlSubledgerKind` |
  | `account_class` | `accountClass` | `currency_code` | `currencyCode` |
  | `account_usage` | `usage` | `designation` | `designation` |
  | `parent_account_id` | `parentAccountId` | `is_monetary` | `isMonetary` |
  | `is_contra_account` | `isContraAccount` | `balance_watch` | `balanceWatch` |
  | `status` | `status` | | |

  `created` writes `ColumnChange.added` for every column whose value is non-null; `amended` and
  `transitioned` write `ColumnChange.diff` for every column (nulls compare as values). Never
  `status_reason`, `row_version` or audit columns (decision B).

Wiring (behaviour otherwise unchanged; the `GlAccountAuditWriter` rows stay as they are):
- `ChartOfAccountsService` gains `private val changes: GlAccountChangeRecorder` (last parameter):
  `create` calls `changes.created(command.actorId, created)` after `audits.created`; `update` calls
  `changes.amended(command.actorId, current, proposed)` after `audits.amended` (the no-op return
  path stays before it, so a no-op records nothing).
- `GlAccountLifecycleService` gains `private val changes: GlAccountChangeRecorder` (last): in
  `move`, after `recordAudit(...)`, `changes.transitioned(command.actorId, current, moved,
  approvedBy = command.actorId.takeIf { transition == GlAccountTransition.APPROVE })` (decision E;
  `moved` already carries a cancellation's released control columns).

- [ ] **Step 1: Write the failing test** `GlAccountConfigurationChangeIntegrationTests(private val
  lifecycle: GlAccountLifecycleService, private val chart: ChartOfAccountsService, private val dsl:
  DSLContext, transactionManager: PlatformTransactionManager, organisationProvisioningService:
  OrganisationProvisioningService)`. Copy `organisation(label)`, `checker()`, `command(...)` and
  `MAKER` from `GlAccountLifecycleIntegrationTests`; `create()` makes `CreateGlAccountCommand(org,
  MAKER, AccountCode("1010"), "Cash at bank", AccountClass.ASSET, AccountUsage.POSTABLE)`; every
  call inside `withRequestContext { }`:

```kotlin
@Test
fun `creating an account records an ADD row per stored column and none for an absent one`() {
    val account = create(org)
    val recorded = rows.forEntity(org, account.id)
    assertEquals(
        setOf("account_code", "account_name", "account_class", "account_usage",
            "is_contra_account", "manual_posting_allowed", "is_control_account",
            "currency_code", "is_monetary", "status"),
        recorded.map { it.columnAffected }.toSet(),
    )
    assertTrue(recorded.all { it.changeKind == "ADD" && it.tableAffected == "gl_account" })
    assertEquals("Cash at bank", recorded.single { it.columnAffected == "account_name" }.newText)
    assertEquals("DRAFT", recorded.single { it.columnAffected == "status" }.newText)
}

@Test
fun `approval records the status change with the checker as approver`() {
    val account = create(org)
    lifecycle.submit(command(org, account.id, MAKER))
    lifecycle.approve(command(org, account.id, checker))
    val statuses = rows.forEntity(org, account.id).filter { it.changeKind == "MODIFY" }
    assertEquals(
        listOf("DRAFT" to "PENDING_APPROVAL", "PENDING_APPROVAL" to "ACTIVE"),
        statuses.map { it.oldText to it.newText },
    )
    assertEquals(listOf(null, checker), statuses.map { it.approvedBy })
    assertEquals(checker, statuses.last().actorUserId)
}

@Test
fun `deactivation records the status change, no approver and no reason`() {
    val account = activeAccount(org) // create, submit by MAKER, approve by checker
    lifecycle.deactivate(command(org, account.id, MAKER, "Branch closed"))
    val last = rows.forEntity(org, account.id).last()
    assertEquals(Triple("status", "ACTIVE", "INACTIVE"),
        Triple(last.columnAffected, last.oldText, last.newText))
    assertNull(last.approvedBy)
    assertTrue(rows.forEntity(org, account.id).none { it.columnAffected == "status_reason" })
}

@Test
fun `renaming an approved account records one row and puts neither name in audit_event`() {
    val account = activeAccount(org)
    val before = rows.forEntity(org, account.id).size
    chart.update(UpdateGlAccountCommand(org, MAKER, account.id, name = "Cash at bank renamed"))
    val added = rows.forEntity(org, account.id).drop(before)
    assertEquals(listOf(Triple("account_name", "Cash at bank", "Cash at bank renamed")),
        added.map { Triple(it.columnAffected, it.oldText, it.newText) })
    assertEquals(0, dsl.fetchCount(AUDIT_EVENT, AUDIT_EVENT.ORGANISATION_ID.eq(org).and(
        DSL.condition("coalesce({0}::text,'') || coalesce({1}::text,'') || {2}::text " +
            "|| coalesce({3},'') like '%Cash at bank%'", AUDIT_EVENT.BEFORE_JSONB,
            AUDIT_EVENT.AFTER_JSONB, AUDIT_EVENT.METADATA_JSONB, AUDIT_EVENT.REASON))))
}

@Test
fun `an amendment that changes nothing records nothing`() {
    val account = create(org)
    val before = rows.forEntity(org, account.id).size
    chart.update(UpdateGlAccountCommand(org, MAKER, account.id, name = "Cash at bank"))
    assertEquals(before, rows.forEntity(org, account.id).size)
}

@Test
fun `a rolled-back amendment leaves no change row`() {
    val account = create(org)
    val before = rows.forEntity(org, account.id).size
    tx.execute {
        chart.update(UpdateGlAccountCommand(org, MAKER, account.id, name = "Renamed"))
        it.setRollbackOnly()
    }
    assertEquals(before, rows.forEntity(org, account.id).size)
}
```

  (`org` is a fresh `organisation("cc-gl-<n>")` per test.)

- [ ] **Step 2: Run it to verify it fails**

Run: `./gradlew test --tests 'com.finaxis.platform.accounting.GlAccountConfigurationChangeIntegrationTests'`
Expected: FAIL, empty row lists.

- [ ] **Step 3: Write `GlAccountChangeRecorder` and wire both services** as above.

- [ ] **Step 4: Run the tests to verify they pass**

Run: `./gradlew test --tests 'com.finaxis.platform.accounting.GlAccountConfigurationChangeIntegrationTests'
--tests 'com.finaxis.platform.accounting.GlAccountLifecycleIntegrationTests'
--tests 'com.finaxis.platform.accounting.ChartOfAccountsIntegrationTests'
--tests 'com.finaxis.platform.accounting.GlAccountTransitionRaceIntegrationTests'
--tests '*AccountingAuditFreeTextRuleTests'`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/com/finaxis/platform/accounting/application \
  src/test/kotlin/com/finaxis/platform/accounting/GlAccountConfigurationChangeIntegrationTests.kt
git commit -m "feat(accounting): record chart-of-accounts changes in the configuration log (#504)"
```

---

### Task 7: Posting rules record their changes

**Files:**
- Create: `src/main/kotlin/com/finaxis/platform/accounting/application/rules/PostingRuleChangeRecorder.kt`
- Modify: `src/main/kotlin/com/finaxis/platform/accounting/application/rules/PostingRuleService.kt`
- Create: `src/test/kotlin/com/finaxis/platform/accounting/PostingRuleConfigurationChangeIntegrationTests.kt`

**Interfaces:**
- Consumes: Task 3's port; `ConfigurationChangeRows`; `PostingRuleFixture` (test).
- Produces: `@Component class PostingRuleChangeRecorder(private val recorder:
  ConfigurationChangeRecorder)`, all rows `module = "accounting"`:
  - `fun ruleCreated(actorId: UUID, rule: PostingRule)` — entity `POSTING_RULE`, table
    `posting_rule`; `ADD` for each non-null of `rule_code` (`code`), `rule_name` (`name`),
    `description`, `event_code` (`selector.eventCode`), `product_class`, `currency_code`.
  - `fun versionCreated(actorId: UUID, version: PostingRuleVersion, legs: List<PostingRuleLeg>)` —
    entity `POSTING_RULE_VERSION`, `entityId = version.id`; table `posting_rule_version`: `ADD` for
    each non-null of `posting_rule_id` (`ruleId`), `version_number`, `status`, `effective_from`,
    `effective_to`, `description`; then a second `record` call, table `posting_rule_leg`, one `ADD`
    column `legs` = `legsValue(legs)`.
  - `fun draftAmended(actorId: UUID, before: PostingRuleVersion, beforeLegs: List<PostingRuleLeg>,
    after: PostingRuleVersion, afterLegs: List<PostingRuleLeg>)` — `diff` of `effective_from` and
    `description` on `posting_rule_version`; `diff` of `legs` on `posting_rule_leg`.
  - `fun transitioned(actorId: UUID, before: PostingRuleVersion, after: PostingRuleVersion,
    approvedBy: UUID?)` — `diff` of `status` and `effective_to` on `posting_rule_version`.
  - `legsValue(legs)` (private): legs sorted by `legNumber`, each a `LinkedHashMap` keyed by
    physical column: `leg_number`, `direction` (`side`), `account_resolution`, `gl_account_id`
    (`accountId`), `amount_source`, `amount_percentage`, `is_residual`, `narrative`, `is_rounding`,
    `settles_at_carrying` (decision C; normalised by `ConfigurationValues`).

Wiring in `PostingRuleService` (add `private val changes: PostingRuleChangeRecorder` last):
- `createRule`: `changes.ruleCreated(command.actorId, rule)` after `audits.ruleCreated`.
- `createVersion`: after `replaceLegs`, `changes.versionCreated(command.actorId, version,
  rules.findLegs(command.organisationId, version.id))`.
- `amendDraft`: read `beforeLegs = rules.findLegs(...)` before `replaceLegs`; after the update,
  re-read the version once (`val after = requireNotNull(rules.findVersion(...))`), call
  `changes.draftAmended(command.actorId, version, beforeLegs, after, rules.findLegs(...))`, and
  return `after`.
- `move`: replace the final `return requireNotNull(rules.findVersion(...))` with `val after = ...`,
  then `changes.transitioned(command.actorId, current, after, approvedBy =
  command.actorId.takeIf { transition == PostingRuleVersionTransition.APPROVE ||
  transition == PostingRuleVersionTransition.SUPERSEDE })` and `return after`.

- [ ] **Step 1: Write the failing test** `PostingRuleConfigurationChangeIntegrationTests(private val
  rules: PostingRuleService, private val dsl: DSLContext, transactionManager:
  PlatformTransactionManager, organisationProvisioningService: OrganisationProvisioningService)`
  with `fx = PostingRuleFixture(dsl, rules, TenantAdminOrganisationFixture(...),
  JournalSchemaFixture(dsl))`, each test on `fx.provisionTenant("cc-rule-<n>", fx.newUser("cc"))`:

```kotlin
@Test
fun `creating a rule records its columns`() {
    val recorded = rows.forEntity(t.organisationId, t.ruleId)
    assertEquals(
        mapOf("rule_code" to "SAVINGS-DEPOSIT", "rule_name" to "Rule SAVINGS-DEPOSIT",
            "event_code" to "SAVINGS_DEPOSIT"),
        recorded.associate { it.columnAffected to it.newText },
    )
    assertTrue(recorded.all { it.changeKind == "ADD" && it.tableAffected == "posting_rule" })
}

@Test
fun `creating a version records its columns and its leg set`() {
    val version = fx.draftVersion(t, from = t.businessDate.plusDays(1))
    val recorded = rows.forEntity(t.organisationId, version.id)
    assertEquals(
        listOf("posting_rule_id", "version_number", "status", "effective_from", "legs"),
        recorded.map { it.columnAffected },
    )
    val legs = recorded.single { it.columnAffected == "legs" }
    assertEquals("posting_rule_leg", legs.tableAffected)
    assertEquals(listOf(1, 2), ObjectMapper().readTree(legs.newJson).map { it["leg_number"].asInt() })
    assertEquals(t.businessDate.plusDays(1).format(DateTimeFormatter.ofPattern("dd-MM-yyyy")),
        recorded.single { it.columnAffected == "effective_from" }.newText)
}

@Test
fun `amending a draft records only what changed`() {
    val version = fx.draftVersion(t, from = t.businessDate.plusDays(1))
    val before = rows.forEntity(t.organisationId, version.id).size
    withRequestContext {
        rules.amendDraft(AmendPostingRuleVersionCommand(t.organisationId, t.maker, version.id,
            effectiveFrom = t.businessDate.plusDays(2), expectedRowVersion = version.rowVersion,
            legs = fx.legs(t)))
    }
    assertEquals(listOf("effective_from"),
        rows.forEntity(t.organisationId, version.id).drop(before).map { it.columnAffected })
}

@Test
fun `approving a successor records both versions' changes with the checker as approver`() {
    val head = fx.activate(t, fx.draftVersion(t, from = t.businessDate.minusYears(1)))
    val successor = fx.draftVersion(t, from = t.businessDate.plusDays(1), feeShare = "10")
    fx.submit(t, successor)
    val headBefore = rows.forEntity(t.organisationId, head.id).size
    withRequestContext { rules.approve(fx.transition(t, successor.id, t.checker)) }
    val headRows = rows.forEntity(t.organisationId, head.id).drop(headBefore)
    assertEquals(
        setOf(Triple("status", "ACTIVE", "SUPERSEDED"),
            Triple("effective_to", null, fx.ddMMyyyy(t.businessDate))),
        headRows.map { Triple(it.columnAffected, it.oldText, it.newText) }.toSet(),
    )
    assertEquals("null", headRows.single { it.columnAffected == "effective_to" }.oldJson)
    val successorStatus = rows.forEntity(t.organisationId, successor.id).last()
    assertEquals("PENDING_APPROVAL" to "ACTIVE", successorStatus.oldText to successorStatus.newText)
    assertTrue((headRows + successorStatus).all { it.approvedBy == t.checker })
}

@Test
fun `a rolled-back approval leaves no change row`() {
    val version = fx.draftVersion(t, from = t.businessDate.plusDays(1))
    fx.submit(t, version)
    val before = rows.forEntity(t.organisationId, version.id).size
    tx.execute {
        withRequestContext { rules.approve(fx.transition(t, version.id, t.checker)) }
        it.setRollbackOnly()
    }
    assertEquals(before, rows.forEntity(t.organisationId, version.id).size)
}
```

  (`fx.ddMMyyyy` stands for a local `DateTimeFormatter.ofPattern("dd-MM-yyyy")` format; do not add
  it to the fixture.)

- [ ] **Step 2: Run it to verify it fails**

Run: `./gradlew test --tests 'com.finaxis.platform.accounting.PostingRuleConfigurationChangeIntegrationTests'`
Expected: FAIL, empty row lists.

- [ ] **Step 3: Write `PostingRuleChangeRecorder` and wire `PostingRuleService`** as above.

- [ ] **Step 4: Run the tests to verify they pass**

Run: `./gradlew test --tests 'com.finaxis.platform.accounting.PostingRule*'
--tests '*AccountingAuditFreeTextRuleTests'`
Expected: PASS (the new class and every existing posting-rule suite).

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/com/finaxis/platform/accounting/application/rules \
  src/test/kotlin/com/finaxis/platform/accounting/PostingRuleConfigurationChangeIntegrationTests.kt
git commit -m "feat(accounting): record posting-rule changes in the configuration log (#504)"
```

---

### Task 8: Full verification

**Files:** none new (fixes only, folded into the task that owns the failing code).

- [ ] **Step 1: Docker is up.** Run `docker ps`; expected: a table header, no socket error. If it
  fails, start `dockerd` in the background and wait until `docker ps` answers.

- [ ] **Step 2: Warnings.** Run
  `./gradlew compileKotlin compileTestKotlin --rerun-tasks --no-build-cache --warning-mode all`;
  expected: `BUILD SUCCESSFUL` and no `w:` line from a file this branch touched.

- [ ] **Step 3: Static analysis and architecture.** Run `./gradlew staticAnalysis` then
  `./gradlew test --tests 'com.finaxis.platform.architecture.*' --tests '*AccountingAuditFreeTextRuleTests'
  --tests '*ApplicationRolePrivilegesTests' --tests '*PermissionCatalogueMetadataTests'`;
  expected: `BUILD SUCCESSFUL`.

- [ ] **Step 4: The gate.** Run `./gradlew qualityGate`; expected: `BUILD SUCCESSFUL` (both JaCoCo
  verifications included).

- [ ] **Step 5: Spec check.** Confirm against the issue's acceptance criteria: one row per changed
  column, same transaction (Tasks 3, 5-7 rollback tests); no value in `audit_event` from the log
  (Task 6, `AccountingAuditFreeTextRuleTests`); reads need `config_change.view`, cross-tenant
  refused (Task 4); sensitive masked at rest and in the API (Tasks 3, 4). Report decisions A-F for
  the PR description.
