# E0.12 (#505): Per-Tenant Envelope-Encrypted Data Keys Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`)
> syntax for tracking.

**Goal:** Give every tenant its own AES-256 data key (DEK), stored only wrapped by a deployment
key-encryption key (KEK) behind a port, with a `TenantDataCipher` that encrypts in the tenant's own
context, DEK rotation with a JobRunr re-key job, destruction of a retired version, KEK re-wrap, and
sensitive tenant settings as the first adopter (ADR 0060 D11, W6, Q9; SASRA 4.2.k).

**Architecture:** One migration (`V61`) creates `tenant_data_key` (Q9's widened column grant) and
seeds `tenant_data_key.view` and `tenant_data_key.rotate`. All key code lives in `common` (D13), in a
new named interface `common::data-keys` (`com.finaxis.platform.common.datakeys`): the KEK port and
its configured adapter, the store port and its jOOQ adapter, the cipher, the key service, the re-key
service and its JobRunr jobs. `lifecycle` uses it three ways: tenant approval creates version 1 in
the approval transaction, the organisation-setting store encrypts sensitive values and is the first
`TenantCiphertextSource`, and a platform service and controller authorise and serve the routes.

**Tech Stack:** Kotlin, Java 25, Spring Boot 4 (Web MVC, `@ConfigurationProperties`, transactions),
Spring Modulith named interfaces, jOOQ (codegen from Flyway), PostgreSQL, JDK `javax.crypto`
(`AES/GCM/NoPadding`, `SecureRandom`), JobRunr (`JobRequestScheduler`, `@Recurring`), Micrometer,
JUnit 5, MockMvc, Testcontainers via `SharedTestContainers`.

**Spec (read both; the plan argues from them):**
- `docs/adr/0060-regulatory-packs-and-market-policy.md`: D11, D13, W6 (and its "Consequences"), Q9,
  "Also signed off" (the KEK port), "Assumptions" (W6 key at the #221 approval route).
- `docs/database/regulatory-erd.md`: "Column definitions for the #505 table", "Departures from the
  epic's diagram" (`tenant_data_key` row), "Permissions: the `42000000-…` block" (`…005`, `…006`),
  "Database privileges, summary".
- Issue #505 and epic #501 (`gh api repos/kevogaba/finaxis-platform/issues/505 --jq .body`).
  **ADR 0060 and the ERD win where they differ** (list below).

### Where ADR 0060 / the ERD differ from the issue and epic text (the ADR/ERD wins)

1. **Grant (Q9).** Issue/epic: "column-level `UPDATE` on `status` only". ERD: `SELECT, INSERT,
   UPDATE (status, wrapped_key, kek_reference, retired_at, destroyed_at, updated_at, updated_by,
   row_version)`, no `DELETE`. KEK re-wrap and destruction need it.
2. **Columns the epic omits** (ERD "Departures"): `guid`, `algorithm`, `activated_at`, `retired_at`,
   `destroyed_at`, the audit columns, `row_version`; `wrapped_key` **nullable** (`NULL` exactly when
   `DESTROYED`, `chk_tenant_data_key_material`); `chk_tenant_data_key_dates`,
   `chk_tenant_data_key_wrapped_length`; the partial unique index `uq_tenant_data_key_active`.
3. **Permissions.** Issue: "a platform permission for rotation". ERD/Q9: two codes,
   `tenant_data_key.view` (`VIEW`, `PLATFORM`, `LOW`, `…005`) and `tenant_data_key.rotate`
   (`MUTATION`, `PLATFORM`, **`CRITICAL`**, requires the view, `…006`), module code `regulatory`
   (the tables live in `common`, D13).
4. **Two rotations** (D11 "Consequences"): KEK rotation (re-wrap every live DEK under a new KEK) and
   DEK rotation (new tenant version, old one `DECRYPT_ONLY`). The issue names only the second.
5. **Destruction and KEK re-wrap are application writes under `tenant_data_key.rotate`** (W6
   "Consequences", Q9); the issue gives destruction no permission.
6. **The key is created in the tenant-approval transaction** (W6 "Consequences"): a rolled-back
   approval leaves no key. The issue says only "at tenant approval".
7. **A destroyed version is kept** (no `DELETE`): it is evidence that ciphertext under it is
   unreadable (ERD).
8. **First adopter (issue only):** the ADR and ERD are silent; no catalogue key is `sensitive` today
   (`TenantSettingCatalog`), so the adoption is built at the store and is dormant until one is
   (decision A).
9. **Stacking.** The epic lists #505 as depending on #502 only; this branch stacks on #503 and #504
   because the E0 permission ids are allocated in order (`…004` is #504's) and the migration number
   follows `V60`.

### Decisions this plan takes on the owner's behalf (advisor recommendations; record in the PR)

- **A. Sensitive settings are encrypted at the settings store.** `JooqOrganisationSettingsStore`
  encrypts a value written with `sensitive = true` and decrypts on read; it is the first
  `TenantCiphertextSource`. Dormant today (no sensitive catalogue key), proven through the store.
  Alternative: defer adoption until a sensitive key exists (the re-key job would then have no real
  source).
- **B. Context rule.** The cipher serves tenant `X` only when the thread's explicit
  `TenantDataScope` is `X`, or, with no explicit scope, the request context's tenant is `X`. A
  platform caller acting on a tenant (platform settings routes) and a background job open
  `TenantDataScope.within(X) { }` explicitly. Alternative: let any `PLATFORM` request use any
  tenant's key (weakens W6 step 4).
- **C. Destruction waits for the re-key.** A version is destroyed only from `DECRYPT_ONLY` and only
  while every registered source counts zero ciphertexts under it (409 otherwise). Shredding a whole
  tenant (deprovisioning) is out of scope, a follow-up. Alternative: a forced destroy.
- **D. KEK re-wrap is a synchronous, bounded platform route** (`POST
  /api/v1/platform/data-keys/kek-rewrap`, at most `rewrap-batch-size` keys per call, answers
  `rewrapped` and `remaining`; the operator repeats until `remaining` is 0). Keeps it a person's act
  under `tenant_data_key.rotate` (W6). Alternative: a JobRunr job.
- **E. Key creation writes no audit row** (approval and backfill): the row's `created_by`/
  `created_at` is the evidence, and approval is already audited by its transitions; this avoids
  shifting every test that counts a tenant's audit rows. Rotate, destroy, KEK re-wrap (person, `HIGH`
  severity) and each completed re-key (system) are audited, ids and counts only.
- **F. Rotation is single-actor** (a person holding the `CRITICAL` code, a reason required, never the
  system actor). Maker-checker would need a request table, i.e. a second migration.
- **G. No DEK cache.** Each encrypt/decrypt reads its key row (one indexed read), so a destroy takes
  effect at once and no unwrapped key outlives a call; unwrapped bytes are zeroed after use.
- **H. Mutation responses never name a field with the token `key`** (`version`, not `key_version`):
  `SafeReplayResponse` refuses to persist a replay body with such a field.
- **I. A tenant with no key cannot rotate** (409 `data_keys.no_active_key`); the maintenance job
  creates the missing version 1.
- **J. Eligible tenants** for a key (backfill, rotation): status `PROVISIONING`, `ACTIVE`,
  `SUSPENDED` or `DEPROVISIONING`, never the `PLATFORM` organisation.
- **K. Audit ratchet.** `tenant_data_key.rotate` maps to `tenant_data_key.rotate`, emitted at a real
  `auditService` call site through `TenantDataKeyAuditActions`; `MAXIMUM_PENDING_ENFORCEMENT` stays 2.
- **L. Telemetry:** two Micrometer counters, `finaxis.data_keys.operations` (tag `operation`:
  `create`, `rotate`, `destroy`, `rewrap`, `rekey`) and `finaxis.data_keys.reencrypted` (tag
  `source`, the source's name). No organisation id, version or value as a tag.

## Global Constraints

- **Base.** Branch `claude/e0-505-tenant-data-keys`, stacked on the **final** #504 (which is on
  #503). Before Task 1 run `ls src/main/resources/db/migration | sort -V | tail -3` and
  `grep -n "CATALOGUE_SIZE = " src/test/kotlin/com/finaxis/platform/iam/PermissionCatalogueMetadataTests.kt`.
  Expected: `V60__configuration_change_log.sql` is the last migration and `CATALOGUE_SIZE = 101`,
  and `grep -c "config_change.view" src/main/resources/db/migration/V60__configuration_change_log.sql`
  ≥ 1. **If the base lacks #504 (last migration `V59`, size `100`), stop and report**: the controller
  rebases first. Every number below assumes the #504 base.
- **Migration:** exactly one, `src/main/resources/db/migration/V61__tenant_data_keys.sql`. If `V61`
  is taken, use the next free number everywhere this plan says `V61`. One transaction (no
  `.sql.conf`), `SET LOCAL lock_timeout = '5s'`, `CREATE TABLE` without `IF NOT EXISTS`, pre- and
  post-conditions in-file, not idempotent, no trigger. Never edit `V1`-`V60`.
- **Names are the ERD's, character for character** (table, columns, constraints, index). Add no
  constraint the ERD does not list.
- **Permissions:** `42000000-0000-0000-0000-000000000005` `tenant_data_key.view` (`VIEW`,
  `PLATFORM`, `LOW`, module `regulatory`, `ACTIVE`); `42000000-0000-0000-0000-000000000006`
  `tenant_data_key.rotate` (`MUTATION`, `PLATFORM`, `CRITICAL`, module `regulatory`, `ACTIVE`,
  requires `tenant_data_key.view`). Granted to `PLATFORM_SUPER_ADMIN`
  (`50000000-0000-0000-0000-000000000001`) only (both are `PLATFORM` scope, so `V23`'s tenant rule
  gives them to no tenant administrator). Catalogue after `V61`: **103 codes, 102 `ACTIVE`; 23
  `VIEW`, 3 `CONTEXT`, 77 `MUTATION`; 20 `PLATFORM`, 83 `TENANT`.**
- **Crypto, fixed values:** DEK = 32 bytes from one `SecureRandom`; algorithm label `AES-256-GCM`;
  cipher `AES/GCM/NoPadding`, 12-byte random nonce per operation, 128-bit tag. KEK wrap output
  `nonce ‖ ciphertext ‖ tag` = 60 bytes; KEK associated data
  `"finaxis/tenant-dek/v1|<organisationId>|<keyVersion>"`. Data envelope
  `"fdk1.<keyVersion>.<base64url-no-padding(nonce ‖ ciphertext ‖ tag)>"`; data associated data
  `"finaxis/tenant-data/v1|<organisationId>|<keyVersion>|<context>"` (UTF-8). A context matches
  `^[a-z][a-z0-9_.:-]{0,199}$`. `kek_reference` = `"config:<kekId>"`.
- **Never log, audit, return or put in an exception message** a plaintext, a DEK, a KEK or wrapped
  bytes. Every class holding key bytes overrides `toString` to redact them and is not a `data class`
  (Detekt `ArrayInDataClass`).
- **Properties** (`finaxis.security.data-keys.*`, Task 2): `kek.current-id`, `kek.current-key`,
  `kek.retired.<id>`, `rekey-batch-size` (200), `rewrap-batch-size` (500),
  `maintenance.schedule` (`0 20 * * * *`), `maintenance.max-organisations-per-run` (500). No KEK
  default in the `production` profile.
- **Error codes:** `data_keys.no_active_key`, `data_keys.tenant_not_eligible`,
  `data_keys.version_not_found`, `data_keys.version_not_retired`, `data_keys.ciphertext_remains`,
  `data_keys.person_required`.
- **Packages:** `com.finaxis.platform.common.datakeys` (named interface `data-keys`: ports, domain
  types, cipher, services, properties), `...common.datakeys.adapter.outbound.kek`,
  `...common.datakeys.adapter.outbound.persistence`, `...common.datakeys.adapter.outbound.jobrunr`,
  `...common.datakeys.adapter.inbound.jobrunr`. Lifecycle: `lifecycle.application`,
  `lifecycle.adapter.inbound.web(.dto)`, `lifecycle.adapter.outbound.persistence`.
- **Identifiers:** ids by the database default; never `UUID.randomUUID()` in production; tests use
  `uuidV7()`.
- **Tests:** integration classes use `@Import(PostgresTestConfiguration::class) @SpringBootTest
  @TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)` (MockMvc classes add
  `@AutoConfigureMockMvc` and an `@Autowired constructor`, as
  `PlatformTenantSettingsIntegrationTests`). A bare tenant is
  `JournalSchemaFixture(dsl).createOrganisation(label)` (an `ACTIVE` organisation with **no** key,
  since it skips approval). Constraint refusals use `JournalSchemaFixture.assertViolates(name) { }`,
  privilege refusals `JournalSchemaFixture.assertPrivilegeRefused(what) { }`. The shared database
  accumulates rows: filter every assertion by the test's own organisation.
- **Quality:** zero compiler/Gradle warnings; Detekt zero findings, KDoc on every public production
  class and function; max line 100; `./gradlew qualityGate` green locally (`docker ps` must answer)
  before any push. Never push from a task.
- **Commits:** each task commits with a conventional message ending in
  `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>` and
  `Claude-Session: https://claude.ai/code/session_01BmAN9msZ3fkw7g93pyNwGp`. The controller squashes
  to one commit, `feat(common): per-tenant envelope-encrypted data keys with rotation and re-key
  (#505)`, before push.
- **Out of scope:** encrypting member PII (E2), a KMS adapter (later, same port), whole-tenant
  crypto-shredding at deprovisioning, maker-checker on rotation, the segregation suite (#514).

## Review Focus

1. **A key used outside its tenant** (a platform request or a job decrypting any tenant because the
   ambient tenant is `PLATFORM` or absent). Pinned by `a tenant's key is refused outside its own
   context` (Task 3) and `a platform-scope write runs inside the tenant's data scope` (Task 4).
2. **Data lost to a destroy** (a version destroyed while a setting's history row, a closed row, or a
   row written during rotation still sits under it). Pinned by `a retired version is not destroyed
   while ciphertext remains under it` (Task 5) and `rekeying moves every ciphertext, history
   included, without changing its plaintext` (Task 6).
3. **Key material leaking** through `toString`, an exception message, an audit row, a log or an API
   body. Pinned by `no exception message carries the plaintext` (Task 3), `toString never shows key
   material` (Task 2), `audit rows carry ids and counts and never key material` (Task 5), and `the
   list never carries key material` (Task 8).
4. **Envelope substitution** (an envelope copied to another tenant, another setting, or with its
   version digit edited). Pinned by `another tenant cannot decrypt a tenant's envelope`, `an
   envelope moved to another context is refused` and `an envelope whose version is edited is
   refused` (Task 3).
5. **A KEK change that strands keys** (current KEK replaced before every live DEK is re-wrapped, or a
   destroyed row touched by re-wrap). Pinned by `kek rewrap moves every live key to the current kek
   without changing what it decrypts` (Task 5).

---

## File map

| File | Task | Responsibility |
| --- | --- | --- |
| `src/main/resources/db/migration/V61__tenant_data_keys.sql` | 1, 5 | Table and grant (1); permissions (5) |
| `src/main/kotlin/com/finaxis/platform/config/NarrowedTablePrivileges.kt` | 1 | `tenant_data_key` entry |
| `src/test/kotlin/com/finaxis/platform/foundation/{FoundationApplicationTables,ApplicationRoleMigrationTests,ApplicationRolePrivilegesTests}.kt` | 1 | Table name, latest version, column-ACL set |
| `src/test/kotlin/com/finaxis/platform/common/datakeys/schema/TenantDataKeySchemaIntegrationTests.kt` | 1 | Constraints, privileges as the application role |
| `src/main/java/com/finaxis/platform/common/datakeys/package-info.java` | 2 | `@NamedInterface("data-keys")` |
| `src/main/kotlin/com/finaxis/platform/common/datakeys/DataKeyProperties.kt` | 2 | Typed properties |
| `src/main/kotlin/com/finaxis/platform/common/datakeys/KeyEncryptionKeys.kt` | 2 | KEK port, `WrappedDataKey`, KEK exceptions |
| `src/main/kotlin/com/finaxis/platform/common/datakeys/adapter/outbound/kek/ConfiguredKeyEncryptionKeys.kt` | 2 | KEK from configuration |
| `src/main/resources/application.yaml`, `application-production.yaml` | 2 | Local KEK; production without default |
| `src/test/kotlin/com/finaxis/platform/common/datakeys/{DataKeyPropertiesTests,ConfiguredKeyEncryptionKeysTests}.kt` | 2 | Unit tests |
| `src/main/kotlin/com/finaxis/platform/common/datakeys/TenantDataKeys.kt` | 3 | Domain types, store port, cipher port, source SPI, provisioning port, exceptions |
| `src/main/kotlin/com/finaxis/platform/common/datakeys/TenantCiphertext.kt`, `TenantDataScope.kt` | 3 | Envelope codec; explicit scope |
| `src/main/kotlin/com/finaxis/platform/common/datakeys/AesGcmTenantDataCipher.kt` | 3 | Cipher |
| `src/main/kotlin/com/finaxis/platform/common/datakeys/TenantDataKeyService.kt` | 3, 5, 6 | Create (3); rotate, destroy, rewrap, list (5); schedule re-key (6) |
| `src/main/kotlin/com/finaxis/platform/common/datakeys/adapter/outbound/persistence/JooqTenantDataKeyStore.kt` | 3, 5, 6 | Store |
| `src/test/kotlin/com/finaxis/platform/common/datakeys/{TenantCiphertextTests,TenantDataCipherIntegrationTests}.kt` | 3 | Tests |
| `src/main/java/com/finaxis/platform/lifecycle/package-info.java` | 3 | `common::data-keys` dependency |
| `src/main/kotlin/com/finaxis/platform/lifecycle/adapter/outbound/persistence/JooqOrganisationSettingsAndBusinessDateStore.kt` | 4 | Encrypt/decrypt sensitive values |
| `src/main/kotlin/com/finaxis/platform/lifecycle/adapter/outbound/persistence/OrganisationSettingCiphertextSource.kt` | 4, 6 | Source: count (4), re-encrypt (6) |
| `src/main/kotlin/com/finaxis/platform/lifecycle/application/TenantSettingsService.kt` | 4 | Platform paths open the tenant's scope |
| `src/test/kotlin/com/finaxis/platform/lifecycle/adapter/outbound/persistence/OrganisationSettingEncryptionIntegrationTests.kt` | 4, 6 | Tests |
| `src/main/kotlin/com/finaxis/platform/common/datakeys/{TenantDataKeyAuditActions,TenantDataKeyPermissions}.kt` | 5 | Constants |
| `src/test/kotlin/com/finaxis/platform/common/datakeys/{TenantDataKeyRotationIntegrationTests,KekRewrapIntegrationTests,TenantDataKeyPermissionIntegrationTests}.kt` | 5 | Tests |
| `PermissionCatalogueMetadataTests`, `FoundationSeedDataTests`, `JooqIamPermissionQueriesTests`, `HighRiskOperationAuditCoverageTests` | 5 | Catalogue counts, ratchet map |
| `src/main/kotlin/com/finaxis/platform/common/datakeys/TenantDataRekeyService.kt` | 6 | Re-key loop |
| `src/main/kotlin/com/finaxis/platform/common/datakeys/TenantDataKeyMaintenance.kt` | 6 | Backfill and re-key safety net |
| `src/main/kotlin/com/finaxis/platform/common/datakeys/adapter/outbound/jobrunr/TenantDataRekeyJob.kt` | 6 | Request, handler, after-commit scheduler |
| `src/main/kotlin/com/finaxis/platform/common/datakeys/adapter/inbound/jobrunr/TenantDataKeyMaintenanceJob.kt` | 6 | `@Recurring` trigger |
| `src/test/kotlin/com/finaxis/platform/common/datakeys/{TenantDataRekeyIntegrationTests,TenantDataKeyMaintenanceIntegrationTests}.kt` | 6 | Tests |
| `src/main/kotlin/com/finaxis/platform/lifecycle/application/OrganisationProvisioningService.kt` (+ 8 test constructions) | 7 | Version 1 at approval |
| `src/test/kotlin/com/finaxis/platform/lifecycle/TenantApprovalDataKeyIntegrationTests.kt` | 7 | Tests |
| `src/main/kotlin/com/finaxis/platform/lifecycle/application/TenantDataKeyAdministrationService.kt` | 8 | Authorisation |
| `src/main/kotlin/com/finaxis/platform/common/web/versioning/ApiPaths.kt` | 8 | Absolute paths |
| `src/main/kotlin/com/finaxis/platform/lifecycle/adapter/inbound/web/PlatformTenantDataKeyController.kt`, `dto/TenantDataKeyApiDtos.kt` | 8 | Routes |
| `src/test/kotlin/com/finaxis/platform/lifecycle/adapter/inbound/web/PlatformTenantDataKeyIntegrationTests.kt`, `src/test/kotlin/com/finaxis/platform/architecture/TenantDataKeyAdministrationRuleTests.kt` | 8 | Tests |
| `CLAUDE.md`, `docs/database/regulatory-erd.md`, `docs/adr/0060-…md`, `docs/security/authorization-model.md`, `docs/api/foundation-api.md`, `docs/development/configuration-properties.md`, `docs/operations/coolify-deployment.md`, `docs/security/production-hardening.md`, `docs/operations/tenant-data-keys.md` (new runbook) | 1, 2, 5, 8, 9 | Documentation |

---

### Task 1: `V61`, the table and its grant

**Files:**
- Create: `src/main/resources/db/migration/V61__tenant_data_keys.sql`
- Create: `src/test/kotlin/com/finaxis/platform/common/datakeys/schema/TenantDataKeySchemaIntegrationTests.kt`
- Modify: `src/main/kotlin/com/finaxis/platform/config/NarrowedTablePrivileges.kt`,
  `src/test/kotlin/com/finaxis/platform/foundation/FoundationApplicationTables.kt`,
  `src/test/kotlin/com/finaxis/platform/foundation/ApplicationRoleMigrationTests.kt`,
  `src/test/kotlin/com/finaxis/platform/foundation/ApplicationRolePrivilegesTests.kt`, `CLAUDE.md`

**Interfaces:**
- Produces: table `public.tenant_data_key`; generated jOOQ
  `com.finaxis.platform.jooq.tables.references.TENANT_DATA_KEY` with fields `ID`, `GUID`,
  `ORGANISATION_ID`, `KEY_VERSION` (`Int`), `WRAPPED_KEY` (`ByteArray?`), `KEK_REFERENCE`,
  `ALGORITHM`, `STATUS`, `ACTIVATED_AT`, `RETIRED_AT`, `DESTROYED_AT` (`OffsetDateTime`),
  `CREATED_AT`, `CREATED_BY`, `UPDATED_AT`, `UPDATED_BY`, `ROW_VERSION`.

- [ ] **Step 1: Write the failing test** `TenantDataKeySchemaIntegrationTests(private val dsl:
  DSLContext)`. A private helper `insert(organisationId: UUID, version: Int = 1, status: String =
  "ACTIVE", wrapped: ByteArray? = ByteArray(60) { 1 }, retiredAt: OffsetDateTime? = null,
  destroyedAt: OffsetDateTime? = null): UUID` inserts through the application `DSLContext`
  (`kek_reference = "config:test"`, `algorithm = "AES-256-GCM"`, `activated_at`, `created_at`,
  `updated_at` = `OffsetDateTime.now()`), returning the id. Organisations come from
  `JournalSchemaFixture(dsl).createOrganisation("dk-schema")`. Tests:

```kotlin
@Test
fun `a destroyed version holds no material and only a destroyed one may lack it`() {
    val org = organisation()
    JournalSchemaFixture.assertViolates("chk_tenant_data_key_material") {
        insert(org, wrapped = null)
    }
    JournalSchemaFixture.assertViolates("chk_tenant_data_key_material") {
        insert(org, status = "DESTROYED", retiredAt = now(), destroyedAt = now())
    }
    insert(org, version = 2, status = "DESTROYED", wrapped = null, retiredAt = now(),
        destroyedAt = now())
}

@Test
fun `lifecycle dates are recorded and the material is bounded`() {
    val org = organisation()
    JournalSchemaFixture.assertViolates("chk_tenant_data_key_dates") {
        insert(org, status = "DECRYPT_ONLY") // no retired_at
    }
    JournalSchemaFixture.assertViolates("chk_tenant_data_key_dates") {
        insert(org, status = "DESTROYED", wrapped = null, retiredAt = now()) // no destroyed_at
    }
    JournalSchemaFixture.assertViolates("chk_tenant_data_key_wrapped_length") {
        insert(org, wrapped = ByteArray(15))
    }
    JournalSchemaFixture.assertViolates("chk_tenant_data_key_status") { insert(org, status = "LIVE") }
    JournalSchemaFixture.assertViolates("chk_tenant_data_key_number") { insert(org, version = 0) }
}

@Test
fun `a tenant has one active version and unique version numbers`() {
    val org = organisation()
    insert(org, version = 1)
    JournalSchemaFixture.assertViolates("uq_tenant_data_key_active") { insert(org, version = 2) }
    JournalSchemaFixture.assertViolates("uq_tenant_data_key_version") {
        insert(org, version = 1, status = "DECRYPT_ONLY", retiredAt = now())
    }
    insert(organisation(), version = 1) // another tenant's version 1 is its own
}

@Test
fun `the application role updates the lifecycle columns only and never deletes`() {
    val id = insert(organisation())
    dsl.update(TENANT_DATA_KEY)
        .set(TENANT_DATA_KEY.STATUS, "DECRYPT_ONLY")
        .set(TENANT_DATA_KEY.RETIRED_AT, OffsetDateTime.now())
        .set(TENANT_DATA_KEY.KEK_REFERENCE, "config:other")
        .set(TENANT_DATA_KEY.WRAPPED_KEY, ByteArray(60) { 2 })
        .where(TENANT_DATA_KEY.ID.eq(id)).execute()
    JournalSchemaFixture.assertPrivilegeRefused("UPDATE tenant_data_key.key_version") {
        dsl.update(TENANT_DATA_KEY).set(TENANT_DATA_KEY.KEY_VERSION, 9)
            .where(TENANT_DATA_KEY.ID.eq(id)).execute()
    }
    JournalSchemaFixture.assertPrivilegeRefused("UPDATE tenant_data_key.organisation_id") {
        dsl.update(TENANT_DATA_KEY).set(TENANT_DATA_KEY.ORGANISATION_ID, organisation())
            .where(TENANT_DATA_KEY.ID.eq(id)).execute()
    }
    JournalSchemaFixture.assertPrivilegeRefused("DELETE tenant_data_key") {
        dsl.deleteFrom(TENANT_DATA_KEY).where(TENANT_DATA_KEY.ID.eq(id)).execute()
    }
}
```

  (If `assertPrivilegeRefused`'s first parameter means something else, read its KDoc and pass what
  it wants.)

- [ ] **Step 2: Run it to verify it fails**

Run: `./gradlew test --tests 'com.finaxis.platform.common.datakeys.schema.TenantDataKeySchemaIntegrationTests'`
Expected: FAIL at compile, `Unresolved reference 'TENANT_DATA_KEY'`.

- [ ] **Step 3: Write `V61`** (Task 5 appends the permission section and extends the first `DO`
  block):

```sql
-- Issue #505 (E0.12, epic #501): per-tenant envelope-encrypted data keys and their permissions.
-- Design authority: docs/database/regulatory-erd.md ("Column definitions for the #505 table",
-- "Permissions: the 42000000-... block", "Database privileges, summary") and ADR 0060 (D11, W6,
-- Q9). If this file and the ERD disagree, correct this file forward.
--
-- WHAT IT ADDS.
--   * tenant_data_key: one data-encryption key (DEK) per tenant per version, stored ONLY wrapped by
--     the deployment key-encryption key (KEK). ACTIVE encrypts; DECRYPT_ONLY (after a DEK rotation)
--     still decrypts; DESTROYED has no material left (wrapped_key NULL) and is kept as evidence that
--     ciphertext under it is unreadable. No plaintext key is ever stored.
--   * tenant_data_key.view (...005) and tenant_data_key.rotate (...006), added by the section below.
--
-- GRANTS (Q9, widening the epic's status-only grant): SELECT, INSERT and UPDATE on status,
-- wrapped_key, kek_reference, retired_at, destroyed_at, updated_at, updated_by, row_version, after
-- a REVOKE ALL. KEK re-wrap writes wrapped_key and kek_reference, DEK rotation retired_at,
-- destruction wrapped_key = NULL and destroyed_at. No DELETE, TRUNCATE, REFERENCES or TRIGGER.
--
-- No trigger (ADR 0024 does not apply), no data. One transaction under a 5 s lock timeout. CREATE
-- TABLE without IF NOT EXISTS on purpose (V43's precedent). Not idempotent. Pre- and
-- post-conditions in-file.

SET LOCAL lock_timeout = '5s';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = app_role) THEN
        RAISE EXCEPTION 'V61: the application role % does not exist; V42 creates it', app_role;
    END IF;
    IF pg_catalog.to_regclass('public.tenant_data_key') IS NOT NULL THEN
        RAISE EXCEPTION 'V61: table tenant_data_key already exists';
    END IF;
END $$;

CREATE TABLE tenant_data_key (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    guid UUID NOT NULL DEFAULT uuidv7(),
    organisation_id UUID NOT NULL,
    key_version INTEGER NOT NULL,
    wrapped_key BYTEA,
    kek_reference TEXT NOT NULL,
    algorithm TEXT NOT NULL,
    status TEXT NOT NULL,
    activated_at TIMESTAMPTZ NOT NULL,
    retired_at TIMESTAMPTZ,
    destroyed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    created_by UUID,
    updated_at TIMESTAMPTZ NOT NULL,
    updated_by UUID,
    row_version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uq_tenant_data_key_guid UNIQUE (guid),
    CONSTRAINT uq_tenant_data_key_version UNIQUE (organisation_id, key_version),
    CONSTRAINT fk_tenant_data_key_organisation
        FOREIGN KEY (organisation_id) REFERENCES organisation (id),
    CONSTRAINT chk_tenant_data_key_status
        CHECK (status IN ('ACTIVE', 'DECRYPT_ONLY', 'DESTROYED')),
    CONSTRAINT chk_tenant_data_key_material CHECK ((status = 'DESTROYED') = (wrapped_key IS NULL)),
    CONSTRAINT chk_tenant_data_key_wrapped_length
        CHECK (wrapped_key IS NULL OR octet_length(wrapped_key) BETWEEN 16 AND 4096),
    CONSTRAINT chk_tenant_data_key_dates CHECK (
        (status = 'ACTIVE' OR retired_at IS NOT NULL)
        AND (status <> 'DESTROYED' OR destroyed_at IS NOT NULL)
    ),
    CONSTRAINT chk_tenant_data_key_number CHECK (key_version > 0),
    CONSTRAINT chk_tenant_data_key_version CHECK (row_version >= 0)
);

CREATE UNIQUE INDEX uq_tenant_data_key_active
    ON tenant_data_key (organisation_id) WHERE status = 'ACTIVE';

COMMENT ON TABLE public.tenant_data_key IS
    'One data-encryption key per tenant per version, stored only wrapped by the deployment '
    'key-encryption key (ADR 0060 D11, W6, Q9). ACTIVE encrypts, DECRYPT_ONLY still decrypts, '
    'DESTROYED keeps no material. Never holds a plaintext key.';
COMMENT ON COLUMN public.tenant_data_key.wrapped_key IS
    'The DEK wrapped by the KEK named in kek_reference; NULL exactly when DESTROYED.';
COMMENT ON COLUMN public.tenant_data_key.kek_reference IS
    'Which KEK wrapped the key (config:<id>, later a KMS key name); never secret material.';

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
BEGIN
    EXECUTE format('REVOKE ALL ON TABLE public.tenant_data_key FROM %I', app_role);
    EXECUTE format('GRANT SELECT, INSERT ON TABLE public.tenant_data_key TO %I', app_role);
    EXECUTE format(
        'GRANT UPDATE (status, wrapped_key, kek_reference, retired_at, destroyed_at, updated_at, '
        || 'updated_by, row_version) ON TABLE public.tenant_data_key TO %I', app_role);
END $$;

DO $$
DECLARE
    app_role CONSTANT text := '${app-role}';
    privilege text;
    updatable text[];
BEGIN
    IF NOT pg_catalog.has_table_privilege(app_role, 'public.tenant_data_key', 'SELECT')
        OR NOT pg_catalog.has_table_privilege(app_role, 'public.tenant_data_key', 'INSERT') THEN
        RAISE EXCEPTION 'V61 post-condition failed: % must hold SELECT, INSERT on tenant_data_key',
            app_role;
    END IF;
    FOREACH privilege IN ARRAY ARRAY['UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER'] LOOP
        IF pg_catalog.has_table_privilege(app_role, 'public.tenant_data_key', privilege) THEN
            RAISE EXCEPTION 'V61 post-condition failed: % holds table-level % on tenant_data_key',
                app_role, privilege;
        END IF;
    END LOOP;
    SELECT pg_catalog.array_agg(c.column_name::text ORDER BY c.column_name) INTO updatable
    FROM information_schema.columns c
    WHERE c.table_schema = 'public' AND c.table_name = 'tenant_data_key'
      AND pg_catalog.has_column_privilege(app_role, 'public.tenant_data_key', c.column_name,
          'UPDATE');
    IF updatable IS DISTINCT FROM ARRAY['destroyed_at', 'kek_reference', 'retired_at',
        'row_version', 'status', 'updated_at', 'updated_by', 'wrapped_key'] THEN
        RAISE EXCEPTION 'V61 post-condition failed: % may update % on tenant_data_key',
            app_role, updatable;
    END IF;
END $$;
```

- [ ] **Step 4: Register the table.**
  - `NarrowedTablePrivileges`: after the `V60` entry add
    `// V61 (#505, Q9): a key's lifecycle and wrapping columns only; its tenant, version and
    // algorithm are never rewritten, and no row is deleted (a destroyed one is evidence).` and
    `"tenant_data_key" to appendOnly.copy(updatableColumns = setOf("status", "wrapped_key",
    "kek_reference", "retired_at", "destroyed_at", "updated_at", "updated_by", "row_version")),`.
  - `ApplicationRolePrivilegesTests`: add `"tenant_data_key"` to the `withColumnAcl` expected set.
  - `FoundationApplicationTables`: add `"tenant_data_key"` in sort order and append "; `V61` the
    tenant data keys" to its KDoc list.
  - `ApplicationRoleMigrationTests`: `LATEST_VERSION = "61"`.
  - `CLAUDE.md`, after the `V60` bullet: "- `V61__tenant_data_keys.sql` — **one table and two
    permissions, no trigger** (#505, ADR 0060 D11/W6/Q9): `tenant_data_key`, one DEK per tenant per
    version stored **only wrapped** by the deployment KEK (`kek_reference`), `ACTIVE`/`DECRYPT_ONLY`/
    `DESTROYED` (`wrapped_key` `NULL` exactly when destroyed, `chk_tenant_data_key_material`; dates
    by `chk_tenant_data_key_dates`; one `ACTIVE` per tenant, `uq_tenant_data_key_active`). The
    application role holds `SELECT, INSERT` and a column-level `UPDATE` on `status`, `wrapped_key`,
    `kek_reference`, `retired_at`, `destroyed_at`, `updated_*`, `row_version` (Q9, wider than the
    epic's status-only grant; `NarrowedTablePrivileges`), no `DELETE`. One transaction,
    `lock_timeout` 5 s; not idempotent." Append "`V61` is the tenant data keys." to the per-version
    sentence list.

- [ ] **Step 5: Run the tests to verify they pass**

Run: `./gradlew test --tests 'com.finaxis.platform.common.datakeys.schema.TenantDataKeySchemaIntegrationTests'
--tests 'com.finaxis.platform.foundation.ApplicationRolePrivilegesTests'
--tests 'com.finaxis.platform.foundation.ApplicationRoleMigrationTests'`
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add src/main/resources/db/migration/V61__tenant_data_keys.sql \
  src/main/kotlin/com/finaxis/platform/config/NarrowedTablePrivileges.kt \
  src/test/kotlin/com/finaxis/platform/common/datakeys/schema \
  src/test/kotlin/com/finaxis/platform/foundation CLAUDE.md
git commit -m "feat(common): add the tenant_data_key table and its Q9 grant in V61 (#505)"
```

---

### Task 2: The KEK port, its configured adapter and the properties

**Files:**
- Create: `src/main/java/com/finaxis/platform/common/datakeys/package-info.java`
- Create: `src/main/kotlin/com/finaxis/platform/common/datakeys/DataKeyProperties.kt`,
  `KeyEncryptionKeys.kt`
- Create: `src/main/kotlin/com/finaxis/platform/common/datakeys/adapter/outbound/kek/ConfiguredKeyEncryptionKeys.kt`
- Create: `src/test/kotlin/com/finaxis/platform/common/datakeys/DataKeyPropertiesTests.kt`,
  `ConfiguredKeyEncryptionKeysTests.kt`
- Modify: `src/main/resources/application.yaml`, `src/main/resources/application-production.yaml`,
  `docs/development/configuration-properties.md`, `docs/operations/coolify-deployment.md`,
  `docs/security/production-hardening.md`

**Interfaces:**
- Produces (package `com.finaxis.platform.common.datakeys`):
  - `@ConfigurationProperties("finaxis.security.data-keys") @Validated data class
    DataKeyProperties(@field:Valid val kek: Kek, @field:Min(1) @field:Max(1000) val rekeyBatchSize:
    Int = 200, @field:Min(1) @field:Max(5000) val rewrapBatchSize: Int = 500, @field:Valid val
    maintenance: Maintenance = Maintenance())` with nested `data class Kek(currentId: String,
    currentKey: String, retired: Map<String, String> = emptyMap())` and `data class
    Maintenance(schedule: String = "0 20 * * * *", @field:Min(1) maxOrganisationsPerRun: Int = 500)`.
  - `class WrappedDataKey(val wrappedKey: ByteArray, val kekReference: String)` (`toString` →
    `"WrappedDataKey(kekReference=<ref>, wrappedKey=[redacted])"`).
  - `interface KeyEncryptionKeys { fun currentReference(): String; fun wrap(organisationId: UUID,
    keyVersion: Int, dataKey: ByteArray): WrappedDataKey; fun unwrap(organisationId: UUID,
    keyVersion: Int, wrapped: WrappedDataKey): ByteArray }`.
  - `class KeyEncryptionKeyUnavailableException(kekReference: String) : RuntimeException` (message
    `"Key-encryption key <ref> is not configured."`) and `class DataKeyUnwrapException :
    RuntimeException("A tenant data key could not be unwrapped.")`.
  - Bean `ConfiguredKeyEncryptionKeys(properties: DataKeyProperties) : KeyEncryptionKeys`
    (`@Component`).

- [ ] **Step 1: Write the failing tests.**
  `DataKeyPropertiesTests` copies `LedgerCursorPropertiesTests`' `SpringApplicationBuilder` harness
  (`@EnableConfigurationProperties(DataKeyProperties::class)`, `BASE_LOCATION`,
  `PRODUCTION_LOCATIONS`). Constants: `KEK_ENV = "FINAXIS_DATA_KEYS_KEK"`, `KEK_ID_ENV =
  "FINAXIS_DATA_KEYS_KEK_ID"`, `STRONG_KEK = Base64.getEncoder().encodeToString(ByteArray(32) {
  (it * 7).toByte() })`. Tests:
  - `production starts with a supplied key encryption key`: `context(PRODUCTION_LOCATIONS,
    "$KEK_ID_ENV=prod1", "$KEK_ENV=$STRONG_KEK")` → `kek.currentId == "prod1"`,
    `kek.currentKey == STRONG_KEK`.
  - `production fails fast without a key encryption key rather than falling back to the local one`:
    `context(PRODUCTION_LOCATIONS, "$KEK_ID_ENV=prod1")` throws; some cause's message contains
    `KEK_ENV`.
  - `a key that is not thirty two bytes of base64 is refused`: with `KEK_ENV=` base64 of 16 bytes →
    throws; the joined cause messages contain `finaxis.security.data-keys` and `32 bytes`.
  - `a retired key may not reuse the current id`: `--finaxis.security.data-keys.kek.retired.prod1=
    $STRONG_KEK` with current id `prod1` → throws.
  - `the shared profile carries a recognisably local key encryption key`: `context(BASE_LOCATION)`
    → `kek.currentId == "local1"`, decoded `kek.currentKey` as ASCII starts with
    `"local-development-kek"`, `rekeyBatchSize == 200`, `rewrapBatchSize == 500`.
  - `toString never shows key material`: a `DataKeyProperties` built in code with `STRONG_KEK` and a
    retired key → `toString()` contains neither base64 string, contains `"prod1"`.

  `ConfiguredKeyEncryptionKeysTests` (plain unit test, `ConfiguredKeyEncryptionKeys(properties)`
  with current `kek2`, retired `kek1`):

```kotlin
@Test
fun `a wrapped key unwraps to the same bytes under the current reference`() {
    val dek = ByteArray(32) { it.toByte() }
    val wrapped = keks.wrap(ORG_A, 1, dek)
    assertEquals("config:kek2", wrapped.kekReference)
    assertEquals(60, wrapped.wrappedKey.size)
    assertContentEquals(dek, keks.unwrap(ORG_A, 1, wrapped))
}

@Test
fun `a wrap is bound to its tenant and version`() {
    val wrapped = keks.wrap(ORG_A, 1, ByteArray(32))
    assertFailsWith<DataKeyUnwrapException> { keks.unwrap(ORG_B, 1, wrapped) }
    assertFailsWith<DataKeyUnwrapException> { keks.unwrap(ORG_A, 2, wrapped) }
}

@Test
fun `two wraps of one key differ`() =
    assertFalse(keks.wrap(ORG_A, 1, DEK).wrappedKey.contentEquals(keks.wrap(ORG_A, 1, DEK).wrappedKey))

@Test
fun `a retired kek still unwraps what it wrapped`() {
    val old = ConfiguredKeyEncryptionKeys(propertiesWithCurrent("kek1")).wrap(ORG_A, 1, DEK)
    assertContentEquals(DEK, keks.unwrap(ORG_A, 1, old))
}

@Test
fun `an unknown reference is refused by name only`() {
    val failure = assertFailsWith<KeyEncryptionKeyUnavailableException> {
        keks.unwrap(ORG_A, 1, WrappedDataKey(ByteArray(60), "config:nope"))
    }
    assertEquals("Key-encryption key config:nope is not configured.", failure.message)
}
```

- [ ] **Step 2: Run them to verify they fail**

Run: `./gradlew test --tests 'com.finaxis.platform.common.datakeys.DataKeyPropertiesTests'
--tests 'com.finaxis.platform.common.datakeys.ConfiguredKeyEncryptionKeysTests'`
Expected: FAIL at compile (`Unresolved reference 'DataKeyProperties'`).

- [ ] **Step 3: Implement.**
  - `package-info.java`: KDoc naming #505, then `@org.springframework.modulith.NamedInterface(
    "data-keys") package com.finaxis.platform.common.datakeys;`.
  - `DataKeyProperties.Kek` validation, in `init` (so a code-built instance is checked too):
    `currentId` and every retired id match `^[a-z0-9]{1,32}$` (lower-case alphanumerics, so
    `FINAXIS_SECURITY_DATAKEYS_KEK_RETIRED_<ID>` binds); `currentKey` and every retired value
    Base64-decode (`Base64.getDecoder()`) to exactly 32 bytes, otherwise `require` fails with
    `"finaxis.security.data-keys.kek: <field> must be 32 bytes of base64"` (name the id for a retired
    one, never the value); `currentId !in retired`. Also `@field:NotBlank @field:Pattern(regexp =
    "^(?!\\$\\{).+$")` on `currentKey` (the ledger-cursor shape). Override `Kek.toString()` to
    `"Kek(currentId=<id>, currentKey=[redacted], retired=<ids>)"`. KDoc on the class: no default in
    production, the local value is recognisably local, the KEK port allows a KMS adapter later.
  - `ConfiguredKeyEncryptionKeys`: decodes the keys once into `SecretKeySpec(bytes, "AES")` held in a
    private map keyed by `config:<id>`; `currentReference() = "config:${kek.currentId}"`; `wrap`
    uses `Cipher.getInstance("AES/GCM/NoPadding")`, a 12-byte nonce from one private
    `SecureRandom`, `GCMParameterSpec(128, nonce)`, `updateAAD` with the KEK associated data from
    Global Constraints, output `nonce ‖ doFinal`; `unwrap` looks up the reference
    (`KeyEncryptionKeyUnavailableException` if absent), and maps `AEADBadTagException` /
    `GeneralSecurityException` to `DataKeyUnwrapException` **without** a cause (so no stack carries
    bytes). The KDoc says what a production KMS adapter would be: the same port, `kek_reference =
    "kms:<key name>"`, wrap/unwrap delegated to the KMS with the same associated data.
  - `application.yaml`, under `finaxis.security` (after `client-ip` or the last sibling):

```yaml
    # Per-tenant data keys (#505, ADR 0060 D11/W6). Each tenant's data key is stored only wrapped
    # by this key-encryption key (KEK). The value below is a recognisably local development key:
    # production has no default (application-production.yaml). A retired KEK stays listed under
    # retired.<id> (env FINAXIS_SECURITY_DATAKEYS_KEK_RETIRED_<ID>) until the KEK re-wrap route
    # reports nothing remaining. docs/operations/tenant-data-keys.md.
    data-keys:
      kek:
        current-id: ${FINAXIS_DATA_KEYS_KEK_ID:local1}
        current-key: ${FINAXIS_DATA_KEYS_KEK:bG9jYWwtZGV2ZWxvcG1lbnQta2VrLWNoYW5nZS1tZSE=}
      rekey-batch-size: ${FINAXIS_DATA_KEYS_REKEY_BATCH_SIZE:200}
      rewrap-batch-size: ${FINAXIS_DATA_KEYS_REWRAP_BATCH_SIZE:500}
      maintenance:
        schedule: ${FINAXIS_DATA_KEYS_MAINTENANCE_SCHEDULE:0 20 * * * *}
        max-organisations-per-run: ${FINAXIS_DATA_KEYS_MAINTENANCE_MAX_ORGS:500}
```

    (`bG9j…ZSE=` is Base64 of the 32 ASCII bytes `local-development-kek-change-me!`.)
  - `application-production.yaml`, under the existing `finaxis.security`:

```yaml
    # No default: every tenant's data key is wrapped by this KEK, so production refuses to start
    # without one (#505). Generate with `openssl rand -base64 32`.
    data-keys:
      kek:
        current-id: ${FINAXIS_DATA_KEYS_KEK_ID}
        current-key: ${FINAXIS_DATA_KEYS_KEK}
```

  - `docs/development/configuration-properties.md` "Inventory of custom configuration", one row:
    `ConfiguredKeyEncryptionKeys` and `DataKeyProperties` (`common.datakeys`) | the deployment KEK
    that wraps every tenant data key, and the re-key, re-wrap and maintenance bounds
    (`finaxis.security.data-keys.*`) | No Spring Boot property holds an application encryption key:
    `spring.ssl.bundle.*` carries TLS key and trust material for connectors, with no AEAD key or
    retired-key set, and Spring Boot has no envelope-encryption support.
  - `docs/operations/coolify-deployment.md` environment table: `FINAXIS_DATA_KEYS_KEK_ID` (lower-case
    letters and digits, 1-32) and `FINAXIS_DATA_KEYS_KEK` (no default, startup fails fast; 32 bytes
    of base64, `openssl rand -base64 32`; losing it makes every tenant's encrypted data unreadable;
    rotate it by the runbook). `docs/security/production-hardening.md` "Documentation and required
    secret": one sentence naming the two variables beside the ledger-cursor secret.

- [ ] **Step 4: Run the tests to verify they pass** (same command). Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/finaxis/platform/common/datakeys src/main/kotlin/com/finaxis/platform/common/datakeys \
  src/test/kotlin/com/finaxis/platform/common/datakeys src/main/resources/application*.yaml docs
git commit -m "feat(common): add the key-encryption-key port and its configured adapter (#505)"
```

---

### Task 3: The store, the envelope, the scope and the cipher

**Files:**
- Create: `src/main/kotlin/com/finaxis/platform/common/datakeys/TenantDataKeys.kt`,
  `TenantCiphertext.kt`, `TenantDataScope.kt`, `AesGcmTenantDataCipher.kt`,
  `TenantDataKeyService.kt`
- Create: `src/main/kotlin/com/finaxis/platform/common/datakeys/adapter/outbound/persistence/JooqTenantDataKeyStore.kt`
- Create: `src/test/kotlin/com/finaxis/platform/common/datakeys/TenantCiphertextTests.kt`,
  `TenantDataCipherIntegrationTests.kt`
- Modify: `src/main/java/com/finaxis/platform/lifecycle/package-info.java` (add
  `"common::data-keys"` to `allowedDependencies`, sorted)

**Interfaces:**
- Consumes: `KeyEncryptionKeys`, `WrappedDataKey`, `DataKeyProperties` (Task 2).
- Produces (package `com.finaxis.platform.common.datakeys`; all in `TenantDataKeys.kt` unless
  named):
  - `enum class TenantDataKeyStatus { ACTIVE, DECRYPT_ONLY, DESTROYED }`
  - `data class TenantDataKeyMetadata(val id: UUID, val organisationId: UUID, val keyVersion: Int,
    val status: TenantDataKeyStatus, val algorithm: String, val kekReference: String, val
    activatedAt: OffsetDateTime, val retiredAt: OffsetDateTime?, val destroyedAt: OffsetDateTime?)`
  - `class StoredTenantDataKey(val metadata: TenantDataKeyMetadata, val wrappedKey: ByteArray?)`
    (`toString` redacts `wrappedKey`).
  - `interface TenantDataKeyStore` — `findActive(organisationId: UUID): StoredTenantDataKey?`;
    `find(organisationId: UUID, keyVersion: Int): StoredTenantDataKey?`;
    `insertActive(organisationId: UUID, keyVersion: Int, wrapped: WrappedDataKey, algorithm: String,
    actorId: UUID): Boolean` (`ON CONFLICT ON CONSTRAINT uq_tenant_data_key_version DO NOTHING`,
    true when inserted); `organisationStatus(organisationId: UUID): String?`. Task 5 and 6 add
    methods.
  - `interface TenantDataCipher { fun encrypt(organisationId: UUID, context: String, plaintext:
    ByteArray): String; fun decrypt(organisationId: UUID, context: String, envelope: String):
    ByteArray; fun reencrypt(organisationId: UUID, context: String, envelope: String): String }` and
    extensions `TenantDataCipher.encryptText(organisationId, context, text: String): String`,
    `TenantDataCipher.decryptText(organisationId, context, envelope: String): String` (UTF-8).
  - `fun interface TenantDataKeyProvisioning { fun createInitialKey(organisationId: UUID, actorId:
    UUID): Boolean }`.
  - `interface TenantCiphertextSource { val sourceName: String; fun countByKeyVersion(
    organisationId: UUID): Map<Int, Long>; fun reencryptBatch(organisationId: UUID,
    targetKeyVersion: Int, limit: Int): Int }` (KDoc: every store that keeps `TenantDataCipher`
    envelopes registers one bean, or a destroy can strand its data; `reencryptBatch` joins the
    caller's transaction and returns how many it moved).
  - Exceptions: `open class TenantDataCipherException(message: String) : RuntimeException(message)`
    and subclasses `TenantDataContextException`, `TenantDataKeyMissingException`,
    `TenantDataKeyDestroyedException`, `TenantDataDecryptionException`,
    `MalformedTenantCiphertextException`. Messages name an organisation id and a version at most.
  - `TenantCiphertext.kt`: `object TenantCiphertext { const val PREFIX = "fdk1"; fun
    encode(keyVersion: Int, payload: ByteArray): String; fun keyVersionOf(envelope: String): Int;
    fun payloadOf(envelope: String): ByteArray; fun isEnvelope(value: String): Boolean }`.
  - `TenantDataScope.kt`: `object TenantDataScope { fun <T> within(organisationId: UUID, block: () ->
    T): T; fun current(): UUID?; fun requireUsableFor(organisationId: UUID) }`.
  - `@Service class TenantDataKeyService(store, keks, properties, meterRegistry: MeterRegistry) :
    TenantDataKeyProvisioning` with `@Transactional override fun createInitialKey(...)`.
  - `@Component class AesGcmTenantDataCipher(store: TenantDataKeyStore, keks: KeyEncryptionKeys) :
    TenantDataCipher`.

- [ ] **Step 1: Write the failing tests.**
  `TenantCiphertextTests` (unit):
  - `an envelope names its version and round-trips its payload`: `encode(3, bytes)` starts with
    `"fdk1.3."`, `keyVersionOf` → 3, `payloadOf` equals bytes.
  - `a malformed envelope is refused`: each of `"plain"`, `"fdk2.1.AAAA"`, `"fdk1.0.AAAA"`,
    `"fdk1.x.AAAA"`, `"fdk1.1"`, `"fdk1.1.!!"`, `"fdk1.1."` + base64url of 27 bytes (shorter than
    nonce + tag) → `MalformedTenantCiphertextException`; `isEnvelope` false for each.

  `TenantDataCipherIntegrationTests(dsl: DSLContext, cipher: TenantDataCipher, keys:
  TenantDataKeyService)`, `orgA`/`orgB` from `JournalSchemaFixture(dsl).createOrganisation(...)`
  with `keys.createInitialKey(org, SystemActor.ID)`; `CONTEXT = "test:secret"`:

```kotlin
@Test
fun `creating the initial key twice creates one version`() {
    val org = JournalSchemaFixture(dsl).createOrganisation("dk-initial")
    assertTrue(keys.createInitialKey(org, SystemActor.ID))
    assertFalse(keys.createInitialKey(org, SystemActor.ID))
    val row = dsl.selectFrom(TENANT_DATA_KEY).where(TENANT_DATA_KEY.ORGANISATION_ID.eq(org)).fetchSingle()
    assertEquals(1, row.keyVersion); assertEquals("ACTIVE", row.status)
    assertEquals("AES-256-GCM", row.algorithm); assertEquals("config:local1", row.kekReference)
    assertEquals(60, row.wrappedKey!!.size)
}

@Test
fun `a value encrypted in its tenant's context decrypts to the same bytes`() {
    val envelope = TenantDataScope.within(orgA) { cipher.encryptText(orgA, CONTEXT, "s3cret") }
    assertTrue(envelope.startsWith("fdk1.1."))
    assertFalse("s3cret" in envelope)
    assertEquals("s3cret", TenantDataScope.within(orgA) { cipher.decryptText(orgA, CONTEXT, envelope) })
}

@Test
fun `another tenant cannot decrypt a tenant's envelope`() {
    val envelope = TenantDataScope.within(orgA) { cipher.encryptText(orgA, CONTEXT, "s3cret") }
    assertFailsWith<TenantDataDecryptionException> {
        TenantDataScope.within(orgB) { cipher.decrypt(orgB, CONTEXT, envelope) }
    }
}
```

  and further tests, each with its assertion:
  - `an envelope moved to another context is refused` → decrypt with `"test:other"` throws
    `TenantDataDecryptionException`.
  - `a tampered envelope is refused` → flip one character in the payload part (replace it with a
    different base64url character) → `TenantDataDecryptionException`.
  - `an envelope whose version is edited is refused` → encrypt under org A v1, replace the prefix
    `"fdk1.1."` with `"fdk1.2."` → `TenantDataKeyMissingException` (no version 2 yet; once one
    exists the edit still fails, because the version is in the associated data).
  - `a tenant's key is refused outside its own context` → no scope, no request context:
    `TenantDataContextException`; `TenantDataScope.within(orgB) { cipher.encrypt(orgA, ...) }`:
    `TenantDataContextException`; `RequestContexts.with(RequestContext(tenant =
    TenantContext(orgA))) { cipher.encrypt(orgA, ...) }` succeeds; `RequestContexts.with(tenant
    orgA) { TenantDataScope.within(orgB) { cipher.encrypt(orgA, ...) } }` throws (explicit scope
    wins).
  - `a tenant with no key cannot encrypt` → a fresh organisation without `createInitialKey` →
    `TenantDataKeyMissingException`.
  - `no exception message carries the plaintext` → collect the messages of every failure above in
    one list; none contains `"s3cret"`, and `StoredTenantDataKey(...).toString()` contains
    `"[redacted]"`.

- [ ] **Step 2: Run them to verify they fail**

Run: `./gradlew test --tests 'com.finaxis.platform.common.datakeys.TenantCiphertextTests'
--tests 'com.finaxis.platform.common.datakeys.TenantDataCipherIntegrationTests'`
Expected: FAIL at compile.

- [ ] **Step 3: Implement.**
  - `TenantCiphertext.encode` = `"$PREFIX.$keyVersion.${Base64.getUrlEncoder().withoutPadding()
    .encodeToString(payload)}"`; parsing splits on `.` into exactly three parts, version a positive
    `Int`, payload URL-decodes to at least 28 bytes (12 + 16).
  - `TenantDataScope`: a private `ThreadLocal<UUID?>`; `within` sets and restores the previous value
    in `finally`; `requireUsableFor(org)`: allowed when `current() == org`, or when `current()` is
    null and `RequestContexts.current()?.tenant?.organisationId == org`; otherwise
    `TenantDataContextException("Tenant data of <org> is not usable in this context.")`.
  - `AesGcmTenantDataCipher.encrypt`: validate the context regex (`IllegalArgumentException`
    naming the rule, never the value), `requireUsableFor`, `store.findActive` (missing →
    `TenantDataKeyMissingException`), unwrap, AES-GCM with the data associated data, zero the DEK in
    `finally`, return `TenantCiphertext.encode`. `decrypt`: parse, `requireUsableFor`,
    `store.find(org, version)` (missing → `TenantDataKeyMissingException`; `DESTROYED` →
    `TenantDataKeyDestroyedException`), unwrap, decrypt; `AEADBadTagException` →
    `TenantDataDecryptionException` with no cause. `reencrypt`: if the envelope's version equals the
    active version return it unchanged, else `encrypt(org, context, decrypt(...))`, zeroing the
    intermediate plaintext. No caching (decision G).
  - `TenantDataKeyService.createInitialKey`: refuse the `PLATFORM` organisation
    (`PlatformOrganisation.ID`, `IllegalArgumentException`); 32 bytes from a private `SecureRandom`;
    `keks.wrap(org, 1, dek)`; zero the DEK; `store.insertActive(org, 1, wrapped, "AES-256-GCM",
    actorId)`; increment `finaxis.data_keys.operations{operation=create}` when inserted. No audit row
    (decision E).
  - `JooqTenantDataKeyStore` (`@Component`): jOOQ DSL only, every timestamp from the injected
    `Clock`; `insertActive` sets `activated_at`, `created_*`, `updated_*`.

- [ ] **Step 4: Run the tests to verify they pass** (same command, plus
  `--tests 'com.finaxis.platform.architecture.ModulithArchitectureTest'`). Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/com/finaxis/platform/common/datakeys src/test/kotlin/com/finaxis/platform/common/datakeys \
  src/main/java/com/finaxis/platform/lifecycle/package-info.java
git commit -m "feat(common): add the tenant data cipher, its envelope and its store (#505)"
```

---

### Task 4: Sensitive tenant settings, the first adopter

**Files:**
- Modify: `src/main/kotlin/com/finaxis/platform/lifecycle/adapter/outbound/persistence/JooqOrganisationSettingsAndBusinessDateStore.kt`
  (class `JooqOrganisationSettingsStore`)
- Create: `src/main/kotlin/com/finaxis/platform/lifecycle/adapter/outbound/persistence/OrganisationSettingCiphertextSource.kt`
- Modify: `src/main/kotlin/com/finaxis/platform/lifecycle/application/TenantSettingsService.kt`
  (and its unit test, if it constructs the service)
- Create: `src/test/kotlin/com/finaxis/platform/lifecycle/adapter/outbound/persistence/OrganisationSettingEncryptionIntegrationTests.kt`

**Interfaces:**
- Consumes: `TenantDataCipher`, `encryptText`/`decryptText`, `TenantDataScope`,
  `TenantCiphertext`, `TenantCiphertextSource`, `TenantDataKeyService.createInitialKey` (Task 3).
- Produces: `@Component class OrganisationSettingCiphertextSource(dsl: DSLContext, cipher:
  TenantDataCipher) : TenantCiphertextSource` with `sourceName = "organisation_setting"`; the
  setting context is `"organisation_setting:<setting_key>"` (a companion
  `fun contextOf(key: String): String` used by both store and source). `reencryptBatch` throws
  `UnsupportedOperationException` here and is built in Task 6.

- [ ] **Step 1: Write the failing tests** `OrganisationSettingEncryptionIntegrationTests(dsl,
  store: OrganisationSettingsStore, source: OrganisationSettingCiphertextSource, keys:
  TenantDataKeyService)`. Each test makes a tenant with
  `JournalSchemaFixture(dsl).createOrganisation(...)` + `keys.createInitialKey(...)` and calls the
  store inside `TransactionTemplate(transactionManager).execute { TenantDataScope.within(org) { … }
  }`. Private helpers: `write(org, key, value, sensitive = true)` (that wrapper around
  `store.upsertSetting(org, key, value, "STRING", sensitive, actor)`) and `inScope(org) { }`
  (`TenantDataScope.within`). Use the key `"test_secret"` (the store does not consult the
  catalogue):

```kotlin
@Test
fun `a sensitive setting is stored as an envelope and read back in clear`() {
    write(org, "test_secret", "hunter2", sensitive = true)
    val raw = dsl.select(ORGANISATION_SETTING.SETTING_VALUE).from(ORGANISATION_SETTING)
        .where(ORGANISATION_SETTING.ORGANISATION_ID.eq(org))
        .and(ORGANISATION_SETTING.EFFECTIVE_TO.isNull).fetchSingle().value1()!!.data()
    assertTrue(raw.startsWith("\"fdk1.1."), raw)
    assertFalse("hunter2" in raw)
    inScope(org) {
        assertEquals("hunter2", store.currentSetting(org, "test_secret")!!.value)
        assertEquals("hunter2", store.currentSettings(org, setOf("test_secret"))["test_secret"])
        assertEquals("hunter2", store.currentSettingsList(org).single().value)
    }
}
```

  and:
  - `a non-sensitive setting is stored as before` → `sensitive = false`, raw JSON is `"\"plain\""`.
  - `a sensitive setting cannot be read in another tenant's context` → `TenantDataScope.within(other)
    { store.currentSetting(org, "test_secret") }` throws `TenantDataContextException`.
  - `the source counts every sensitive row of its tenant, history included` → write the key twice
    (second write closes the first row) and one non-sensitive key →
    `source.countByKeyVersion(org) == mapOf(1 to 2L)`; another tenant's rows are not counted.
  - In the `TenantSettingsService` unit test (or a new `TenantSettingsDataScopeTests` using its
    existing fakes): `a platform-scope write runs inside the tenant's data scope` → a store fake
    records `TenantDataScope.current()` inside `upsertSetting`; a `platformScope = true`
    `createOrUpdate` of `audit_retention_days` records the tenant id; a tenant-scope call records
    `null`.

- [ ] **Step 2: Run them to verify they fail**

Run: `./gradlew test --tests 'com.finaxis.platform.lifecycle.adapter.outbound.persistence.OrganisationSettingEncryptionIntegrationTests'`
Expected: FAIL (`raw` holds `"hunter2"`; the source class does not exist).

- [ ] **Step 3: Implement.**
  - Inject `TenantDataCipher` into `JooqOrganisationSettingsStore`. `upsertSetting` with `sensitive`
    stores `JSONB.jsonb(objectMapper.writeValueAsString(cipher.encryptText(org, contextOf(key),
    value)))`. Every reader (`storedSetting`, `settingEntry`, so add `IS_SENSITIVE` to
    `currentSettings`' select) decrypts when `IS_SENSITIVE` is true; a sensitive row whose value is
    not an envelope fails closed (`MalformedTenantCiphertextException`). `updateSettings`/
    `insertSetting` (internal, never sensitive) are unchanged. Add to the class KDoc: a sensitive
    value is never read by hand-written SQL elsewhere (`JooqAuditRetentionStore`,
    `JooqAutoAdvanceCandidateStore` and the provisioning store read non-sensitive keys only).
  - `OrganisationSettingCiphertextSource.countByKeyVersion`: select `SETTING_VALUE` of the tenant's
    `IS_SENSITIVE` rows (all, open and closed), `TenantCiphertext.keyVersionOf` on the decoded JSON
    string, group and count.
  - `TenantSettingsService`: a private `fun <T> inDataScope(organisationId: UUID, platformScope:
    Boolean, block: () -> T): T = if (platformScope) TenantDataScope.within(organisationId, block)
    else block()`, wrapping the bodies of `createOrUpdate` and `deactivate` (when
    `command.platformScope`) and of `getAsPlatform` and `listAsPlatform`. No other change (the
    audit and change-log values stay masked by their existing sensitivity rule).

- [ ] **Step 4: Run the tests to verify they pass** (same command, plus the settings suites
  `--tests '*TenantSettings*'`). Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/com/finaxis/platform/lifecycle src/test/kotlin/com/finaxis/platform/lifecycle
git commit -m "feat(lifecycle): encrypt sensitive tenant settings with the tenant data key (#505)"
```

---

### Task 5: DEK rotation, destruction, KEK re-wrap, the permissions and their audit

**Files:**
- Modify: `src/main/resources/db/migration/V61__tenant_data_keys.sql`
- Modify: `TenantDataKeyService.kt`, `TenantDataKeys.kt`, `JooqTenantDataKeyStore.kt`
- Create: `src/main/kotlin/com/finaxis/platform/common/datakeys/TenantDataKeyAuditActions.kt`,
  `TenantDataKeyPermissions.kt`
- Create: `src/test/kotlin/com/finaxis/platform/common/datakeys/TenantDataKeyRotationIntegrationTests.kt`,
  `KekRewrapIntegrationTests.kt`, `TenantDataKeyPermissionIntegrationTests.kt`
- Modify: `src/test/kotlin/com/finaxis/platform/iam/PermissionCatalogueMetadataTests.kt`,
  `src/test/kotlin/com/finaxis/platform/foundation/FoundationSeedDataTests.kt`,
  `src/test/kotlin/com/finaxis/platform/iam/adapter/outbound/persistence/JooqIamPermissionQueriesTests.kt`,
  `src/test/kotlin/com/finaxis/platform/common/audit/HighRiskOperationAuditCoverageTests.kt`,
  `docs/security/authorization-model.md`, `CLAUDE.md`

**Interfaces:**
- Consumes: Task 3's store, cipher, service; Task 4's source (`List<TenantCiphertextSource>`).
- Produces:
  - `object TenantDataKeyPermissions { const val VIEW = "tenant_data_key.view"; const val ROTATE =
    "tenant_data_key.rotate" }`
  - `object TenantDataKeyAuditActions { const val ROTATE = "tenant_data_key.rotate"; const val
    DESTROY = "tenant_data_key.destroy"; const val KEK_REWRAP = "tenant_data_key.kek_rewrap"; const
    val REKEY = "tenant_data_key.rekey" }`
  - `data class DataKeyRotation(val organisationId: UUID, val keyVersion: Int, val
    previousKeyVersion: Int)`, `data class KekRewrapResult(val rewrapped: Int, val remaining:
    Long)`, `data class TenantDataKeyView(val metadata: TenantDataKeyMetadata, val ciphertextCount:
    Long)`, `data class TenantDataKeyPage(val items: List<TenantDataKeyView>, val totalItems: Long)`.
  - On `TenantDataKeyService` (all `@Transactional`): `rotate(organisationId: UUID, actorId: UUID,
    reason: String): DataKeyRotation`; `destroy(organisationId: UUID, keyVersion: Int, actorId:
    UUID, reason: String)`; `rewrapUnderCurrentKek(actorId: UUID, reason: String):
    KekRewrapResult`; `@Transactional(readOnly = true) list(organisationId: UUID, page: Int, size:
    Int): TenantDataKeyPage`; `ciphertextCounts(organisationId: UUID): Map<Int, Long>` (sum over
    sources).
  - New store methods: `lockAll(organisationId: UUID): List<StoredTenantDataKey>` (`FOR UPDATE`,
    ordered by `key_version`); `retire(id: UUID, actorId: UUID)`; `destroy(id: UUID, actorId: UUID)`;
    `rewrap(id: UUID, wrapped: WrappedDataKey, actorId: UUID)`; `lockStaleWrapped(currentKekReference:
    String, limit: Int): List<StoredTenantDataKey>` (`status <> 'DESTROYED' AND kek_reference <>
    ?`, ordered by `id`, `FOR UPDATE`); `countStaleWrapped(currentKekReference: String): Long`;
    `list(organisationId: UUID, offset: Long, limit: Int): List<TenantDataKeyMetadata>` (newest
    version first); `count(organisationId: UUID): Long`. Each update sets `updated_at`,
    `updated_by` and `row_version + 1`.

- [ ] **Step 1: Write the failing tests.**
  `TenantDataKeyPermissionIntegrationTests(jdbcTemplate)`: copy #504's
  `ConfigChangePermissionIntegrationTests` shape:
  - `the data key permissions are platform codes of the regulatory module` → the two rows equal
    `{id …005, module_code regulatory, risk LOW, ACTIVE, VIEW, PLATFORM}` and `{id …006, regulatory,
    CRITICAL, ACTIVE, MUTATION, PLATFORM}`; `tenant_data_key.rotate` requires exactly
    `tenant_data_key.view`; the view requires nothing.
  - `only the platform super administrator holds them` → system-role holders of each code ==
    `setOf("PLATFORM_SUPER_ADMIN")`.

  `TenantDataKeyRotationIntegrationTests(dsl, keys: TenantDataKeyService, cipher, settings:
  OrganisationSettingsStore)`; a person actor `uuidV7()`; tenant with `createInitialKey`:

```kotlin
@Test
fun `rotation retires the active version and encrypts under the next`() {
    val old = inScope(org) { cipher.encryptText(org, CTX, "before") }
    val rotation = keys.rotate(org, person, "scheduled rotation")
    assertEquals(DataKeyRotation(org, 2, 1), rotation)
    val rows = rows(org) // by key_version
    assertEquals(listOf("DECRYPT_ONLY", "ACTIVE"), rows.map { it.status })
    assertNotNull(rows[0].retiredAt)
    assertEquals("before", inScope(org) { cipher.decryptText(org, CTX, old) })
    assertTrue(inScope(org) { cipher.encryptText(org, CTX, "after") }.startsWith("fdk1.2."))
}
```

  and:
  - `rotation without an active key is refused` → organisation without a key:
    `ConflictException` with `code == "data_keys.no_active_key"`.
  - `a system actor cannot rotate` → `rotate(org, SystemActor.ID, ...)` throws
    `InvalidOperationException` `data_keys.person_required`; nothing changed.
  - `destroying the active version is refused` → `destroy(org, 1, ...)` →
    `ConflictException("data_keys.version_not_retired")`; unknown version 9 →
    `ResourceNotFoundException` `data_keys.version_not_found`.
  - `a retired version is not destroyed while ciphertext remains under it` → a sensitive setting
    written under v1 (store `upsertSetting(..., sensitive = true, ...)` in scope), rotate, destroy v1
    → `ConflictException("data_keys.ciphertext_remains")`; row still `DECRYPT_ONLY` with material.
  - `destroying a retired version removes its material and its envelopes become unreadable` →
    envelope made under v1 outside any source, rotate, destroy v1 → row `DESTROYED`,
    `wrapped_key == null`, `destroyed_at` set; decrypting the envelope →
    `TenantDataKeyDestroyedException`; a second destroy → `data_keys.version_not_retired`.
  - `audit rows carry ids and counts and never key material` → after rotate and destroy, the
    tenant's `audit_event` rows with actions `tenant_data_key.rotate` and `tenant_data_key.destroy`:
    one each, `actor_type = 'USER'`, metadata keys exactly `{keyVersion, previousKeyVersion}` and
    `{keyVersion}`; the text of every column of both rows contains no Base64 (standard or URL) of
    any `wrapped_key` read before the destroy.

  `KekRewrapIntegrationTests` with `@TestPropertySource(properties = [
  "finaxis.security.data-keys.kek.current-id=kek2", "finaxis.security.data-keys.kek.current-key=
  <base64 of 32 bytes (it*3)>", "finaxis.security.data-keys.kek.retired.local1=bG9jYWwtZGV2ZWxvcG1lbnQta2VrLWNoYW5nZS1tZSE="])`:
  - `kek rewrap moves every live key to the current kek without changing what it decrypts` → three
    tenants, each with v1 inserted through `store.insertActive` wrapped by a
    `ConfiguredKeyEncryptionKeys` built in the test with current `local1` (the old KEK): tenant A
    keeps v1 `ACTIVE` and encrypts a value (in scope); tenant B is rotated (v1 `DECRYPT_ONLY` under
    `local1`, v2 under `kek2`); tenant C is rotated and its v1 destroyed. Then
    `rewrapUnderCurrentKek(person, "kek rotation")` == `KekRewrapResult(rewrapped = 2, remaining =
    0)` (A v1 and B v1; C's destroyed row untouched, `kek_reference` still `config:local1`); every
    live row is now `config:kek2`; A's value still decrypts; a second call ==
    `KekRewrapResult(0, 0)`; one `tenant_data_key.kek_rewrap` audit row under the `PLATFORM`
    organisation with metadata `{rewrapped=2, remaining=0}`. (This context is its own, so its
    database holds no other key rows.)

- [ ] **Step 2: Run them to verify they fail**

Run: `./gradlew test --tests 'com.finaxis.platform.common.datakeys.TenantDataKeyRotationIntegrationTests'
--tests 'com.finaxis.platform.common.datakeys.KekRewrapIntegrationTests'
--tests 'com.finaxis.platform.common.datakeys.TenantDataKeyPermissionIntegrationTests'`
Expected: FAIL at compile.

- [ ] **Step 3: Extend `V61`.** (a) In the **first** `DO` block, before `END $$;`:

```sql
    IF NOT EXISTS (
        SELECT 1 FROM public.permission
        WHERE id = '42000000-0000-0000-0000-000000000004' AND permission_code = 'config_change.view'
    ) THEN
        RAISE EXCEPTION 'V61: expected V60 (#504) to have taken 42000000-...-004';
    END IF;
    IF EXISTS (
        SELECT 1 FROM public.permission
        WHERE id IN ('42000000-0000-0000-0000-000000000005',
                     '42000000-0000-0000-0000-000000000006')
           OR permission_code IN ('tenant_data_key.view', 'tenant_data_key.rotate')
    ) THEN
        RAISE EXCEPTION 'V61: 42000000-...-005/006 or a tenant_data_key code is already taken';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.role
        WHERE id = '50000000-0000-0000-0000-000000000001'
          AND organisation_id = '00000000-0000-0000-0000-000000000000' AND system_role
    ) THEN
        RAISE EXCEPTION 'V61: expected the V2 PLATFORM_SUPER_ADMIN system role to exist';
    END IF;
```

  (b) Append:

```sql
-- ---------------------------------------------------------------------------------------------
-- The permissions (ERD "Permissions: the 42000000-... block", ids 005 and 006; ADR 0060 Q9)
-- ---------------------------------------------------------------------------------------------

INSERT INTO permission (
    id, permission_code, permission_name, module_code, description, risk_level, status, kind,
    grant_scope, created_at, updated_at
) VALUES
    ('42000000-0000-0000-0000-000000000005', 'tenant_data_key.view', 'View tenant data keys',
     'regulatory',
     'Read a tenant''s data key versions and their status, never key material: a platform read, '
     || 'held by PLATFORM_SUPER_ADMIN (ADR 0060 Q9).',
     'LOW', 'ACTIVE', 'VIEW', 'PLATFORM', NOW(), NOW()),
    ('42000000-0000-0000-0000-000000000006', 'tenant_data_key.rotate', 'Rotate tenant data keys',
     'regulatory',
     'Rotate a tenant''s data key, destroy a retired version once its data is re-keyed, and '
     || 're-wrap every data key under the current key-encryption key (ADR 0060 D11, W6, Q9).',
     'CRITICAL', 'ACTIVE', 'MUTATION', 'PLATFORM', NOW(), NOW());

INSERT INTO permission_view_requirement (
    permission_id, required_view_permission_id, created_at, updated_at
)
SELECT mutation.id, required_view.id, NOW(), NOW()
FROM permission mutation
JOIN permission required_view ON required_view.permission_code = 'tenant_data_key.view'
WHERE mutation.permission_code = 'tenant_data_key.rotate';

-- PLATFORM_SUPER_ADMIN keeps the whole catalogue (V23). Both codes are PLATFORM scope, so no
-- tenant administrator receives them, and no other seeded role does.
INSERT INTO role_permission (
    organisation_id, role_id, permission_id, granted_at, created_at, updated_at
)
SELECT '00000000-0000-0000-0000-000000000000', '50000000-0000-0000-0000-000000000001', p.id,
       NOW(), NOW(), NOW()
FROM permission p
WHERE p.permission_code IN ('tenant_data_key.view', 'tenant_data_key.rotate');

DO $$
DECLARE
    held BIGINT;
    elsewhere BIGINT;
BEGIN
    IF (SELECT COUNT(*) FROM public.permission
        WHERE (id = '42000000-0000-0000-0000-000000000005'
               AND permission_code = 'tenant_data_key.view' AND kind = 'VIEW'
               AND risk_level = 'LOW')
           OR (id = '42000000-0000-0000-0000-000000000006'
               AND permission_code = 'tenant_data_key.rotate' AND kind = 'MUTATION'
               AND risk_level = 'CRITICAL')) <> 2
       OR EXISTS (SELECT 1 FROM public.permission
                  WHERE permission_code IN ('tenant_data_key.view', 'tenant_data_key.rotate')
                    AND (module_code <> 'regulatory' OR grant_scope <> 'PLATFORM'
                         OR status <> 'ACTIVE')) THEN
        RAISE EXCEPTION 'V61 post-condition failed: the tenant_data_key codes are not seeded as '
            'planned';
    END IF;
    IF (SELECT COUNT(*) FROM public.permission_view_requirement r
        JOIN public.permission m ON m.id = r.permission_id
        JOIN public.permission v ON v.id = r.required_view_permission_id
        WHERE m.permission_code = 'tenant_data_key.rotate'
          AND v.permission_code = 'tenant_data_key.view') <> 1
       OR (SELECT COUNT(*) FROM public.permission_view_requirement r
           JOIN public.permission m ON m.id = r.permission_id
           WHERE m.permission_code IN ('tenant_data_key.view', 'tenant_data_key.rotate')) <> 1 THEN
        RAISE EXCEPTION 'V61 post-condition failed: tenant_data_key.rotate must require exactly '
            'tenant_data_key.view';
    END IF;
    SELECT COUNT(*) INTO held FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN ('tenant_data_key.view', 'tenant_data_key.rotate')
      AND rp.role_id = '50000000-0000-0000-0000-000000000001';
    SELECT COUNT(*) INTO elsewhere FROM public.role_permission rp
    JOIN public.permission p ON p.id = rp.permission_id
    WHERE p.permission_code IN ('tenant_data_key.view', 'tenant_data_key.rotate')
      AND rp.role_id <> '50000000-0000-0000-0000-000000000001';
    IF held <> 2 OR elsewhere <> 0 THEN
        RAISE EXCEPTION 'V61 post-condition failed: PLATFORM_SUPER_ADMIN holds % of 2 '
            'tenant_data_key codes and % other grant(s) exist', held, elsewhere;
    END IF;
END $$;
```

- [ ] **Step 4: Implement the service methods.**
  - Every mutation first refuses a system actor (`SystemActor.isSystemActor`) with
    `InvalidOperationException("data_keys.person_required", "A person must perform this key
    operation.")`.
  - `rotate`: `store.organisationStatus` null → `ResourceNotFoundException()`; status not in
    decision J's set or the `PLATFORM` id → `ConflictException("data_keys.tenant_not_eligible", …)`;
    `lockAll`; no `ACTIVE` → `ConflictException("data_keys.no_active_key", …)`; `retire(active)`
    **then** `insertActive(org, max version + 1, keks.wrap(...), "AES-256-GCM", actor)` (ERD order);
    audit; counter `operation=rotate`.
  - `destroy`: `lockAll`; version absent → `ResourceNotFoundException("data_keys.version_not_found",
    …)`; not `DECRYPT_ONLY` → `ConflictException("data_keys.version_not_retired", …)`;
    `ciphertextCounts(org)[version] ?: 0 > 0` → `ConflictException("data_keys.ciphertext_remains",
    "Data is still encrypted under this key version; let the re-key finish first.")`;
    `store.destroy(id)`; audit; counter.
  - `rewrapUnderCurrentKek`: `current = keks.currentReference()`; for each of
    `lockStaleWrapped(current, properties.rewrapBatchSize)`: unwrap with its own reference, wrap
    under current, `store.rewrap`, zero the DEK; `remaining = countStaleWrapped(current)`; audit
    under `PlatformOrganisation.ID`; counter `operation=rewrap` by the count.
  - `list`: unknown organisation → `ResourceNotFoundException()`; `store.list`/`count` with
    `ciphertextCounts` per item (0 when absent).
  - Constructor grows by `auditService: AuditService` and `sources: List<TenantCiphertextSource>`
    (Spring injects every source bean; the lifecycle one is Task 4's).
  - Audit (through the injected `AuditService.record`, in this class, so the ratchet sees a call
    site): `actorType = "USER"`, `actorId`, `tenantId` (the organisation, or `PLATFORM` for
    re-wrap), `action` = the `TenantDataKeyAuditActions` constant, `resourceType =
    "TENANT_DATA_KEY"`, `resourceId` (new or destroyed key id; null for re-wrap), `outcome =
    SUCCESS`, `severity = AuditSeverity.HIGH`, `reason = reason`, `metadata` = rotate
    `{"keyVersion", "previousKeyVersion"}`, destroy `{"keyVersion"}`, re-wrap `{"rewrapped",
    "remaining"}`. Nothing else.
- [ ] **Step 5: Update the catalogue tests and the ratchet** (from the #504 base):
  - `PermissionCatalogueMetadataTests`: `CATALOGUE_SIZE = 103`, `VIEW_COUNT = 23`, `MUTATION_COUNT =
    77`, `PLATFORM_SCOPE_COUNT = 20` (`CONTEXT_COUNT` 3, `TENANT_SCOPE_COUNT` 83 unchanged); message
    "… 101 codes" → "… 103 codes"; rename the count tests to `` `the catalogue holds twenty three
    views, three context codes and seventy seven mutations` `` and `` `twenty codes are platform
    scope and eighty three are tenant scope` ``; add both codes to `PLATFORM_CODES`; add
    `"tenant_data_key.rotate" to setOf("tenant_data_key.view")` to the requirements table.
  - `FoundationSeedDataTests`: `EXPECTED_CATALOGUE_SIZE = 103`; both codes in sort position.
  - `JooqIamPermissionQueriesTests`: total `101` → `103`, last page (page 3, size 30) `11` → `13`,
    `< 101` → `< 103`.
  - `HighRiskOperationAuditCoverageTests.auditedActionByPermission`: add
    `"tenant_data_key.rotate" to "tenant_data_key.rotate",`. **Do not touch `pendingEnforcement` or
    `MAXIMUM_PENDING_ENFORCEMENT` (stays 2)**.
  - If another test pins the catalogue size, `grep -rn "CATALOGUE_SIZE\|totalItems)" src/test` and
    move it by two.
- [ ] **Step 6: Documentation.** `docs/security/authorization-model.md` "Permission catalogue and
  roles", after the `V60` sentence: "`V61` (#505) adds `tenant_data_key.view` (`VIEW`, `PLATFORM`,
  `LOW`, `…005`) and `tenant_data_key.rotate` (`MUTATION`, `PLATFORM`, `CRITICAL`, requires the
  view, `…006`), both module `regulatory`, held by `PLATFORM_SUPER_ADMIN` only; `rotate` covers DEK
  rotation, destroying a retired version and the KEK re-wrap (ADR 0060 Q9)." `CLAUDE.md` `V61`
  bullet: append "Seeds `tenant_data_key.view` (`…005`) and `.rotate` (`…006`, `CRITICAL`) for
  `PLATFORM_SUPER_ADMIN` only; the catalogue is now 103 codes, 102 `ACTIVE`; the E0 block is
  `…001`-`…006`."
- [ ] **Step 7: Run the tests to verify they pass**

Run: the three Step 2 classes plus `--tests 'com.finaxis.platform.iam.PermissionCatalogueMetadataTests'
--tests 'com.finaxis.platform.iam.SeededRolesDriftTests' --tests
'com.finaxis.platform.foundation.FoundationSeedDataTests' --tests
'com.finaxis.platform.iam.adapter.outbound.persistence.JooqIamPermissionQueriesTests' --tests
'com.finaxis.platform.common.audit.HighRiskOperationAuditCoverageTests' --tests
'com.finaxis.platform.foundation.PermissionCatalogueMetadataMigrationTests'`
Expected: PASS.

- [ ] **Step 8: Commit**

```bash
git add src/main/resources/db/migration/V61__tenant_data_keys.sql src/main/kotlin/com/finaxis/platform/common/datakeys \
  src/test/kotlin/com/finaxis/platform docs/security/authorization-model.md CLAUDE.md
git commit -m "feat(common): rotate, destroy and re-wrap tenant data keys under tenant_data_key.rotate (#505)"
```

---

### Task 6: The re-key job and the maintenance job

**Files:**
- Create: `src/main/kotlin/com/finaxis/platform/common/datakeys/TenantDataRekeyService.kt`,
  `TenantDataKeyMaintenance.kt`
- Create: `src/main/kotlin/com/finaxis/platform/common/datakeys/adapter/outbound/jobrunr/TenantDataRekeyJob.kt`
- Create: `src/main/kotlin/com/finaxis/platform/common/datakeys/adapter/inbound/jobrunr/TenantDataKeyMaintenanceJob.kt`
- Modify: `TenantDataKeyService.kt` (rotate schedules), `TenantDataKeys.kt`,
  `JooqTenantDataKeyStore.kt`, `OrganisationSettingCiphertextSource.kt`
- Create: `src/test/kotlin/com/finaxis/platform/common/datakeys/TenantDataRekeyIntegrationTests.kt`,
  `TenantDataKeyMaintenanceIntegrationTests.kt`
- Modify: `OrganisationSettingEncryptionIntegrationTests.kt`

**Interfaces:**
- Consumes: Tasks 3-5.
- Produces:
  - `fun interface TenantDataRekeyScheduler { fun scheduleRekey(organisationId: UUID, keyVersion:
    Int) }` (in `TenantDataKeys.kt`).
  - `data class RekeyResult(val keyVersion: Int, val reencrypted: Map<String, Int>, val remaining:
    Long)`; `@Service class TenantDataRekeyService(store, sources: List<TenantCiphertextSource>,
    properties, transactionManager, auditService, meterRegistry)` with `fun rekey(organisationId:
    UUID): RekeyResult` (not transactional itself: each batch is its own transaction).
  - `@Component class JobRunrTenantDataRekeyScheduler(jobRequestScheduler: JobRequestScheduler) :
    TenantDataRekeyScheduler`; `data class TenantDataRekeyJobRequest(val organisationId: UUID =
    UUID(0, 0)) : JobRequest` (`@JvmOverloads constructor`, as `BuildDailyBalanceJobRequest`);
    `@Component class TenantDataRekeyJobRequestHandler(rekey: TenantDataRekeyService) :
    JobRequestHandler<TenantDataRekeyJobRequest>`. Job id `deterministicJobId("tenant-data-rekey:
    $organisationId:$keyVersion")` (`common.jobs`).
  - `@Service class TenantDataKeyMaintenance(store, keys: TenantDataKeyService, scheduler:
    TenantDataRekeyScheduler, properties)` with `fun run(): MaintenanceResult` where `data class
    MaintenanceResult(val created: Int, val rekeysScheduled: Int)`.
  - Store additions: `organisationsAwaitingKey(limit: Int): List<UUID>` (status in decision J's set,
    not `PLATFORM`, no `tenant_data_key` row, ordered by `organisation.id`);
    `organisationsWithRetiredKeys(limit: Int): List<UUID>` (has a `DECRYPT_ONLY` row, ordered by
    organisation id).
  - `OrganisationSettingCiphertextSource.reencryptBatch` built.

- [ ] **Step 1: Write the failing tests.**
  `TenantDataRekeyIntegrationTests(dsl, keys, rekey: TenantDataRekeyService, settings:
  OrganisationSettingsStore, storageProvider: StorageProvider)`:

```kotlin
@Test
fun `rekeying moves every ciphertext, history included, without changing its plaintext`() {
    write(org, "test_secret", "v-one"); write(org, "test_secret", "v-two") // closes the first row
    write(org, "test_other", "v-three")
    keys.rotate(org, person, "rotate")
    val result = rekey.rekey(org)
    assertEquals(2, result.keyVersion)
    assertEquals(mapOf("organisation_setting" to 3), result.reencrypted)
    assertEquals(0, result.remaining)
    assertEquals(mapOf(2 to 3L), keys.ciphertextCounts(org))
    assertEquals("v-two", inScope(org) { settings.currentSetting(org, "test_secret")!!.value })
    keys.destroy(org, 1, person, "re-keyed")
    assertEquals("v-three", inScope(org) { settings.currentSetting(org, "test_other")!!.value })
}
```

  and:
  - `rekeying twice moves nothing the second time` → second `rekey(org).reencrypted ==
    mapOf("organisation_setting" to 0)`.
  - `a re-key leaves other tenants alone` → another tenant's sensitive row keeps its envelope text.
  - `rotation enqueues the re-key job after commit under a deterministic id` →
    `storageProvider.getJobById(deterministicJobId("tenant-data-rekey:$org:2"))` exists and is
    `ENQUEUED` after `keys.rotate` returns (the test JVM's background server is off).
  - `the re-key job opens the tenant's data scope` → `handler.run(TenantDataRekeyJobRequest(org))`
    with no ambient context re-keys (rows under v2 afterwards).
  - `a completed re-key is audited with counts only` → one `tenant_data_key.rekey` row,
    `actor_type = 'SYSTEM'`, metadata keys `{keyVersion, reencrypted, remaining}` (`reencrypted` the
    total).

  `TenantDataKeyMaintenanceIntegrationTests(dsl, maintenance, keys)`:
  - `the maintenance job gives every eligible tenant without a key its first version` → an `ACTIVE`
    organisation from `JournalSchemaFixture.createOrganisation` and a second one set to `DRAFT`
    (`dsl.update(ORGANISATION).set(ORGANISATION.STATUS, "DRAFT")`; the application role may) →
    call `maintenance.run()` until the
    `ACTIVE` one has a key (at most 10 runs; the shared database holds other tenants); it has
    exactly one `ACTIVE` v1 with `created_by = SystemActor.ID`; the `DRAFT` one and `PLATFORM` have
    none; another run adds no row for it.
  - `the maintenance job reschedules a re-key while ciphertext remains under a retired version` →
    sensitive row under v1, rotate, delete the enqueued job
    (`storageProvider.deletePermanently(id)`), `maintenance.run()` → the job exists again.

  In `OrganisationSettingEncryptionIntegrationTests`: `the source re-encrypts in bounded batches` →
  five sensitive rows under v1, rotate, `TransactionTemplate { source.reencryptBatch(org, 2, 2) }`
  returns 2, then 2, then 1, then 0.

- [ ] **Step 2: Run them to verify they fail**

Run: `./gradlew test --tests 'com.finaxis.platform.common.datakeys.TenantDataRekeyIntegrationTests'
--tests 'com.finaxis.platform.common.datakeys.TenantDataKeyMaintenanceIntegrationTests'
--tests 'com.finaxis.platform.lifecycle.adapter.outbound.persistence.OrganisationSettingEncryptionIntegrationTests'`
Expected: FAIL at compile.

- [ ] **Step 3: Implement.**
  - `reencryptBatch`: select up to `limit` of the tenant's `IS_SENSITIVE` rows whose
    `SETTING_VALUE.cast(String::class.java)` is `notLike("\"fdk1.$target.%")`, ordered by `ID`,
    `forUpdate()`; for each, `cipher.reencrypt(org, contextOf(key), envelope)` and update **only**
    `SETTING_VALUE` (a re-encryption is not a change of the setting: no `updated_*`, no change-log
    row); return the count.
  - `TenantDataRekeyService.rekey`: read the active version (none → `RekeyResult(0, emptyMap(),
    0)`); `TenantDataScope.within(org)`; per source, loop `TransactionTemplate(transactionManager)
    .execute { source.reencryptBatch(org, active, properties.rekeyBatchSize) }` until it returns 0;
    `remaining` = ciphertexts under any other non-destroyed version after the loop; increment
    `finaxis.data_keys.reencrypted{source}` by each source's total and `operations{operation=rekey}`;
    record one SYSTEM audit row (`SystemActor.ID`, action `TenantDataKeyAuditActions.REKEY`, severity
    left to the policy, metadata `{keyVersion, reencrypted (total), remaining}`); log one INFO line
    with the organisation id and the counts only. A ciphertext written under the old version while
    the loop ran is caught by the next maintenance run (no lock against writers).
  - `JobRunrTenantDataRekeyScheduler.scheduleRekey`: the after-commit pattern of
    `JobRunrDailyBalanceBuildScheduler` (enqueue directly outside a transaction).
  - `TenantDataKeyService.rotate`: inject `TenantDataRekeyScheduler`, call
    `scheduleRekey(org, newVersion)` after the insert.
  - Handler: `@Job(name = "Re-key a tenant's encrypted data", retries = 3)` on `run`, calling
    `rekey.rekey(request.organisationId)`.
  - `TenantDataKeyMaintenance.run`: for each of `organisationsAwaitingKey(max)`,
    `keys.createInitialKey(org, SystemActor.ID)`; for each of `organisationsWithRetiredKeys(max)`
    whose `keys.ciphertextCounts(org)` has a positive count under a non-active version,
    `scheduler.scheduleRekey(org, active)`. KDoc: the backfill for tenants that predate #505 and the
    safety net for a lost after-commit enqueue.
  - `TenantDataKeyMaintenanceJob`: `@Job(name = "Create missing tenant data keys and resume
    re-keys", retries = 0)`, `@Recurring(id = "tenant-data-key-maintenance", cron =
    $$"""${finaxis.security.data-keys.maintenance.schedule}""")`, calls `maintenance.run()`.
- [ ] **Step 4: Run the tests to verify they pass** (same command). Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/com/finaxis/platform src/test/kotlin/com/finaxis/platform
git commit -m "feat(common): re-key tenant data after rotation and backfill missing keys (#505)"
```

---

### Task 7: Version 1 at tenant approval

**Files:**
- Modify: `src/main/kotlin/com/finaxis/platform/lifecycle/application/OrganisationProvisioningService.kt`
- Modify (constructor call sites): `TenantCodeConflictIntegrationTests.kt`,
  `OrganisationCheckerRuleServiceTests.kt`, `OrganisationInitialAdministratorBootstrapServiceTests.kt`,
  `OrganisationReturnServiceTests.kt`, `OrganisationBranchProvisioningServiceTests.kt` (two),
  `OrganisationProvisioningPlatformGuardTests.kt`, `OrganisationProvisioningLockOrderTests.kt`
  (re-run `grep -rn "OrganisationProvisioningService(" src/test` for any other)
- Create: `src/test/kotlin/com/finaxis/platform/lifecycle/TenantApprovalDataKeyIntegrationTests.kt`

**Interfaces:**
- Consumes: `TenantDataKeyProvisioning` (Task 3).
- Produces: `OrganisationProvisioningService(…, clock: Clock, tenantDataKeys:
  TenantDataKeyProvisioning)` (new last constructor parameter).

- [ ] **Step 1: Write the failing test** `TenantApprovalDataKeyIntegrationTests(dsl,
  organisationProvisioningService, transactionManager)`:
  - `approving a tenant creates its first data key` → `TenantAdminOrganisationFixture(…)
    .createActiveOrganisation("dk-approve", actor)` → exactly one `tenant_data_key` row, v1
    `ACTIVE`, `created_by` = the approving checker (not `SystemActor.ID`).
  - `a rolled-back approval leaves no key` → create and submit a draft as
    `TenantAdminOrganisationFixture.provisionActiveOrganisation` does (copy its maker/checker steps),
    then `TransactionTemplate(transactionManager).execute { withRequestContext {
    service.approveProvisioning(command) }; it.setRollbackOnly() }` → no `tenant_data_key` row for
    the organisation.
- [ ] **Step 2: Run it to verify it fails**

Run: `./gradlew test --tests 'com.finaxis.platform.lifecycle.TenantApprovalDataKeyIntegrationTests'`
Expected: FAIL (no row).

- [ ] **Step 3: Implement.** Add the parameter; in `approveProvisioning`, right after
  `bootstrapStore.createDefaultRoles(command.organisationId)`, call
  `tenantDataKeys.createInitialKey(command.organisationId, command.actorId)`. Update every manual
  construction with `tenantDataKeys = TenantDataKeyProvisioning { _, _ -> true }` (named argument).
  KDoc of `approveProvisioning`: "creates key version 1 in this transaction (ADR 0060 W6)".
- [ ] **Step 4: Run the tests to verify they pass**

Run: `./gradlew test --tests 'com.finaxis.platform.lifecycle.TenantApprovalDataKeyIntegrationTests'
--tests 'com.finaxis.platform.lifecycle.application.*' --tests '*TenantCodeConflictIntegrationTests'`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/com/finaxis/platform/lifecycle src/test/kotlin/com/finaxis/platform/lifecycle
git commit -m "feat(lifecycle): create a tenant's first data key in the approval transaction (#505)"
```

---

### Task 8: The platform routes

**Files:**
- Create: `src/main/kotlin/com/finaxis/platform/lifecycle/application/TenantDataKeyAdministrationService.kt`
- Create: `src/main/kotlin/com/finaxis/platform/lifecycle/adapter/inbound/web/PlatformTenantDataKeyController.kt`,
  `.../web/dto/TenantDataKeyApiDtos.kt`
- Modify: `src/main/kotlin/com/finaxis/platform/common/web/versioning/ApiPaths.kt`
- Create: `src/test/kotlin/com/finaxis/platform/lifecycle/adapter/inbound/web/PlatformTenantDataKeyIntegrationTests.kt`,
  `src/test/kotlin/com/finaxis/platform/architecture/TenantDataKeyAdministrationRuleTests.kt`
- Modify: `docs/api/foundation-api.md`

**Interfaces:**
- Consumes: `TenantDataKeyService` (Task 5), `TenantDataRekeyService` (Task 6, tests only),
  `TenantDataKeyPermissions`, lifecycle `PermissionGuard`, `PlatformCaller`, `Reason`,
  `requireNotPlatformOrganisation`.
- Produces:
  - `@Service class TenantDataKeyAdministrationService(permissionGuard: PermissionGuard,
    auditService: AuditService, dataKeys: TenantDataKeyService)`:
    `@GatedRead @Transactional(readOnly = true) fun list(organisationId: UUID, caller:
    PlatformCaller, page: Int, size: Int): TenantDataKeyPage`;
    `@Transactional fun rotate(organisationId: UUID, caller: PlatformCaller, reason: Reason):
    DataKeyRotation`; `@Transactional fun destroy(organisationId: UUID, keyVersion: Int, caller:
    PlatformCaller, reason: Reason)`; `@Transactional fun rewrap(caller: PlatformCaller, reason:
    Reason): KekRewrapResult`. Each first `permissionGuard.requirePlatformPermission(caller.actorId,
    <code>)` (view for `list`, rotate otherwise), then (tenant routes)
    `auditService.requireNotPlatformOrganisation(organisationId, <action>, caller.actorId)`, then
    delegates.
  - Routes (controller `@RequestMapping(ApiPaths.Routes.PLATFORM, version = ApiPaths.VERSION)` in
    `PlatformTenantController`'s style; mutations `@IdempotentMutation(scope =
    IdempotencyScopeKind.PLATFORM)`):

| Method and path (under `/api/v1/platform`) | Authority | Body | Answer |
| --- | --- | --- | --- |
| `GET /tenants/{tenant_id}/data-keys?page&size` | `tenant_data_key.view` | | 200 `ApiPage<TenantDataKeyResponse>` |
| `POST /tenants/{tenant_id}/data-keys/rotate` | `tenant_data_key.rotate` | `{reason}` | 200 `{version, previous_version}` |
| `POST /tenants/{tenant_id}/data-keys/{version}/destroy` | `tenant_data_key.rotate` | `{reason}` | 204 |
| `POST /data-keys/kek-rewrap` | `tenant_data_key.rotate` | `{reason}` | 200 `{rewrapped, remaining}` |

  - DTOs: `TenantDataKeyResponse(version: Int, status: String, algorithm: String, kekReference:
    String, activatedAt: OffsetDateTime, retiredAt: OffsetDateTime?, destroyedAt: OffsetDateTime?,
    ciphertextCount: Long)`; `DataKeyReasonRequest(@field:NotBlank @field:Size(min =
    Reason.MIN_LENGTH, max = Reason.MAX_LENGTH) val reason: String?)`;
    `DataKeyRotationResponse(version: Int, previousVersion: Int)`; `KekRewrapResponse(rewrapped:
    Int, remaining: Long)`. **No field named with the token `key`** (decision H).
  - `ApiPaths`: `const val PLATFORM_DATA_KEYS = "$PLATFORM/data-keys"` and a helper or constant for
    the tenant path, for tests and docs.

- [ ] **Step 1: Write the failing tests.**
  `PlatformTenantDataKeyIntegrationTests` (MockMvc, the `PlatformTenantSettingsIntegrationTests`
  harness: `seedUser`, `fixture.grantPlatformSuperAdmin`, a token with the needed permission(s);
  tenants from `fixture.createActiveOrganisation`, which now have v1):
  - `the list never carries key material` → GET answers `items[0].version == 1`, `status ==
    "ACTIVE"`, `kek_reference == "config:local1"`, `ciphertext_count == 0`; the body contains no
    `wrapped` and neither Base64 form of the row's `wrapped_key`.
  - `rotation answers the new version and destroy waits for the re-key` → POST rotate (with an
    `Idempotency-Key`) → 200 `{"version":2,"previous_version":1}`; a sensitive setting written under
    v1 before the rotation (store, in scope) makes POST destroy v1 answer 409 `code ==
    "data_keys.ciphertext_remains"`; after `rekeyService.rekey(tenant)` it answers 204; GET shows v1
    `DESTROYED` with `destroyed_at` set.
  - `a repeated rotate with the same idempotency key replays and rotates once` → two POSTs with one
    key → same body; the tenant has exactly two versions.
  - `the key routes refuse a caller without the permission and name it` → token with
    `tenant_data_key.view` only: POST rotate → 403, detail `"Missing permission:
    tenant_data_key.rotate."`; token with no code: GET → 403.
  - `the reserved platform organisation and an unknown tenant are refused` → rotate on
    `PlatformOrganisation.ID` → 409 `lifecycle.platform_organisation_protected`; GET and rotate on
    `uuidV7()` → 404.
  - `kek rewrap answers counts under a single kek` → 200 `{"rewrapped":0,"remaining":0}`.
  - `a reason is required` → rotate with `{}` → 400 `validation_failed`.

  `TenantDataKeyAdministrationRuleTests` (ArchUnit on `ProductionClasses.all`, the
  `ScheduledProofRuleTests` shape): `` `only the administration service rotates destroys or re-wraps
  data keys` `` → no class other than `TenantDataKeyAdministrationService` and
  `TenantDataKeyService` itself accesses `TenantDataKeyService.rotate`, `.destroy` or
  `.rewrapUnderCurrentKek`.

- [ ] **Step 2: Run them to verify they fail**

Run: `./gradlew test --tests 'com.finaxis.platform.lifecycle.adapter.inbound.web.PlatformTenantDataKeyIntegrationTests'
--tests 'com.finaxis.platform.architecture.TenantDataKeyAdministrationRuleTests'`
Expected: FAIL (404 for every route; the rule finds no service).

- [ ] **Step 3: Implement** the service, the controller (`@PreAuthorize("hasAuthority('<code>')")`
  per route, `@Operation`, error `@ApiResponse`s for `404` (tenant or version), `409`
  (platform organisation, no active key, not retired, ciphertext remains) without `content`, per
  `docs/development/openapi-error-responses.md`), the DTOs and `ApiPaths`. Build commands only from
  `CallerContextResolver.getPlatformCaller()` and `Reason.required(request.reason)`.
  `docs/api/foundation-api.md`: a "Tenant data keys (platform)" section listing the four routes,
  their permissions, bodies, answers and error codes, and that no route returns key material.
- [ ] **Step 4: Run the tests to verify they pass** (same command, plus
  `--tests 'com.finaxis.platform.iam.config.MutationRouteForbiddenContractTests' --tests
  '*PermissionFreeReadRuleTests' --tests '*ControllerErrorResponseRuleTests' --tests
  '*RequestBodyValidationArchitectureTest'`). Expected: PASS. If
  `MutationRouteForbiddenContractTests` lists routes explicitly, add the three mutations there.
- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/com/finaxis/platform src/test/kotlin/com/finaxis/platform docs/api/foundation-api.md
git commit -m "feat(lifecycle): platform routes to list, rotate, destroy and re-wrap tenant data keys (#505)"
```

---

### Task 9: Documentation and full verification

**Files:**
- Create: `docs/operations/tenant-data-keys.md`
- Modify: `CLAUDE.md`, `docs/database/regulatory-erd.md`,
  `docs/adr/0060-regulatory-packs-and-market-policy.md`

- [ ] **Step 1: Write the runbook** `docs/operations/tenant-data-keys.md`: what is encrypted (sensitive
  tenant settings today; E2 adopts the cipher for member data); the two variables and generating a
  KEK; **KEK rotation**: set the new `FINAXIS_DATA_KEYS_KEK_ID`/`FINAXIS_DATA_KEYS_KEK`, move the old
  key to `FINAXIS_SECURITY_DATAKEYS_KEK_RETIRED_<OLDID>`, restart, `POST
  /api/v1/platform/data-keys/kek-rewrap` until `remaining` is 0, then drop the retired variable;
  **DEK rotation**: `POST …/data-keys/rotate`, the re-key job (`tenant-data-rekey:<tenant>:<version>`
  in the JobRunr dashboard), `ciphertext_count` in the list, then `…/{version}/destroy`; the
  maintenance job (`tenant-data-key-maintenance`: backfill for tenants older than #505, re-key safety
  net); losing a KEK or destroying a version is irreversible; the two counters; nothing logs key
  material.
- [ ] **Step 2: Status lines.**
  - `CLAUDE.md` "Implementation status": in the regulatory paragraph, say #505 is built: per-tenant
    data keys live in `common` (`common::data-keys`: `TenantDataCipher`, the KEK port with
    `finaxis.security.data-keys.*`, no KEK default in production), created at tenant approval and by
    `tenant-data-key-maintenance`, rotated, re-keyed, destroyed and re-wrapped through
    `/api/v1/platform/.../data-keys` under `tenant_data_key.rotate`; sensitive tenant settings are
    the first adopter; see `docs/operations/tenant-data-keys.md`. Under "Security, rate limiting,
    logging, audit" add one bullet: **a store that keeps `TenantDataCipher` envelopes registers a
    `TenantCiphertextSource`**, or a destroy can strand its data, and no key material is logged,
    audited or returned.
  - `docs/database/regulatory-erd.md`: change "#503's four tables are built (`V59`)…" to add
    "`tenant_data_key` (#505, `V61`)"; in the migration table, `#505` → `V61`; in the permissions
    table, mark `…005`/`…006` allocated.
  - ADR 0060 status "Partly built": add "#505 built `V61`, the per-tenant data keys (D11, W6, Q9)".
- [ ] **Step 3: Static analysis and architecture**

Run: `./gradlew staticAnalysis --rerun-tasks --no-build-cache --warning-mode all`
Expected: BUILD SUCCESSFUL, no compiler or Gradle warning in the output (`grep -i "warning"` finds
none from Kotlin, Java or Gradle).

Run: `./gradlew test --tests 'com.finaxis.platform.architecture.*' --tests '*BianModuleMappingTests'
--tests '*IdentifierGenerationRuleTests' --tests '*RawSqlSchemaQualificationIntegrationTests'`
Expected: PASS.

- [ ] **Step 4: The full gate** (`docker ps` must answer first; start `dockerd` if not)

Run: `./gradlew qualityGate`
Expected: BUILD SUCCESSFUL (static analysis, all tests, both JaCoCo verifications, `bootJar`).

- [ ] **Step 5: Commit**

```bash
git add CLAUDE.md docs
git commit -m "docs: record the tenant data keys and their runbook (#505)"
```

The controller then squashes the branch to one commit (Global Constraints) and records decisions
A-L in the pull request description as advisor decisions taken on the owner's behalf.
