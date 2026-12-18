# E0.5 (#510): The `RegulatoryPolicy` Port And Typed Policy Snapshots Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`)
> syntax for tracking.

## Assumptions (read first; each is a decision taken without the owner, recorded in the PR)

1. **No migration.** `V59` already holds the version, parameter and transition-log tables and the
   index `idx_regulatory_pack_version_in_force` that W3's "version in force on date `d`" needs.
   `organisation_regulatory_binding` is #512's table and migration. #510 adds no `V64`, no grant,
   no permission and no route.
2. **No binding exists yet.** `TenantPackBindingLookup` is the port #512 implements. Until then the
   Spring context starts with a placeholder implementation that reports no binding
   (`UnboundTenantPackBindingLookup`, decision G), so the context's `forTenant` always refuses with
   `regulatory.binding_missing`. Tests that need bindings construct the service by hand with an
   in-memory fake; no test changes the Spring context (a new context per variation is expensive).
3. **No production consumer yet.** Nothing outside `regulatory` calls `RegulatoryPolicy` in this
   issue; the first consumers are #512 (market guard), #513 (tenant profile) and #515 (readiness).
   No module's `allowedDependencies` changes.
4. **The daily content check is in scope.** ADR 0060 W3 ("a daily JobRunr job owned by #510") and
   Q1 ("**a daily JobRunr job owned by #510**") and the ERD ("On a schedule, daily ... owned by
   #510") all place it here, so it is planned as Task 5, not deferred.
5. **Approved content is checked, never re-judged.** A snapshot load recomputes the digest and
   compares it with the version and its `APPROVE` log row (Q1); it does not run the catalogue's
   set rules again (decision I), so a later catalogue release that adds a required key cannot take
   every existing approved version offline.
6. **Jackson 2** (`com.fasterxml.jackson`), as `CanonicalJson` uses it.
7. **The repository rule "a design change amends ADR 0060 first" is not triggered**: every
   decision below either names a code the ADR left as a suggestion
   (`regulatory.pack_version_missing`), fills a gap the ADR left open, or narrows the Q1 residual
   (decision H). Task 7 records them in the ADR's status line and the ERD's "As built (#510)".

**Goal:** Give every module one read path for market rules: `RegulatoryPolicy.forTenant
(organisationId, businessDate)` and `forPack(packCode, date)` resolve the binding (port), then the
approved pack version in force on the date, and return an immutable, typed `PolicySnapshot`
carrying its `packVersionId`; snapshots are cached per version id in the process (so cleared on
every start); the first load of a version id recomputes its content digest and compares it, and
its revision, with the stored digest and the `APPROVE` transition-log row, refusing a mismatch; a
daily JobRunr job repeats the comparison for every approved and superseded version; ArchUnit and
source rules keep other modules on the public API and keep country and pack codes out of code.

**Architecture:** The `regulatory` module gains a public named interface
`regulatory.application.policy` (`@NamedInterface("policy")`): the `RegulatoryPolicy` port,
`PolicySnapshot`, `RegulatoryMoney`, the strategy enums (moved from `regulatory.domain`) and
`RegulatoryPolicyErrors`. The implementation lives in `regulatory.application.resolution`
(`RegulatoryPolicyService`, `PolicySnapshotLoader`, `PolicySnapshotCache`, `PolicySnapshots`,
`PolicySnapshotDecoder`, `PackVersionContentCheck`, `PackVersionContentSweep`,
`RegulatoryPolicyTelemetry`, the internal `TenantPackBindingLookup` port and its placeholder). The
recurring trigger is `regulatory.adapter.inbound.jobrunr.PackVersionContentCheckJob`; its switch is
`regulatory.config.RegulatoryContentCheckProperties`. The version store gains two reads.

**Tech Stack:** Kotlin, Java 25, Spring Boot Web MVC, Spring Modulith, jOOQ (generated from the
migrations), JobRunr (`@Recurring`), Micrometer, PostgreSQL 18 via Testcontainers
(`SharedTestContainers`), Jackson 2, JUnit 5 and kotlin.test, ArchUnit.

**Spec (read all three; the plan argues from them):**
- `docs/adr/0060-regulatory-packs-and-market-policy.md`: **W3** (resolution, steps 1-6 and its
  consequences), **D4** (bind to a pack, not a version; consumers persist `packVersionId`), **D6**
  (strategies are enum parameters; "no country checks in code, enforced by ArchUnit from #510"),
  **Q1** (detection on first load and daily; the residual), **Q15** (a missing key makes
  `PolicySnapshot` refuse the accessor), D3 (approved versions immutable, non-overlapping).
- `docs/database/regulatory-erd.md`: `regulatory_pack_version` ("What the application role may
  do", "On load", "On a schedule, daily"), `regulatory_pack_version_transition_log` (the `APPROVE`
  row carries `contentDigest` and `parameterRevision`), `organisation_regulatory_binding` (#512's
  shape the port anticipates), "As built (#509)" (decisions H and N, the digest's canonical form,
  "The residual"), "The keys" (catalogue v1).
- Issue #510 (`gh api repos/kevogaba/finaxis-platform/issues/510 --jq .body`).

### Decisions this plan takes on the owner's behalf (advisor recommendations; record in the PR)

- **A. The public API is one named interface, `regulatory::policy`.** Package
  `com.finaxis.platform.regulatory.application.policy`, with
  `src/main/java/com/finaxis/platform/regulatory/application/policy/package-info.java` declaring
  `@org.springframework.modulith.NamedInterface("policy")`. It holds exactly: `RegulatoryPolicy`,
  `PolicySnapshot`, `RegulatoryMoney`, `BusinessDayConvention`, `MemberIdentityDocument`,
  `RegulatoryPolicyErrors`. A consumer module adds `"regulatory::policy"` to its
  `allowedDependencies` (none does in this issue). The module's base package stays its other API
  (`RegulatoryPermissionGuard`, which `iam` implements through `"regulatory"`). Under
  `application` (not a new top-level package) because `HexagonalArchitectureTest`'s
  "web adapters only depend on approved layers" admits `..application..`, so #513's web adapters
  can read a snapshot without widening that rule; accounting's `application.posting` named
  interface is the precedent. Alternatives (rejected): the module base package (mixes the
  permission port with the read API, and `ModulithArchitectureTest` cannot tell them apart); a
  top-level `regulatory.policy` (fails the web-adapter layer rule later).
- **B. The strategy enums move into the API package.** `BusinessDayConvention` and
  `MemberIdentityDocument` move from `regulatory/domain/RegulatoryStrategies.kt` to
  `regulatory/application/policy/RegulatoryStrategies.kt` unchanged (same constants, same KDoc),
  because a snapshot accessor returns them and consumers may depend on `regulatory::policy` only.
  `RegulatoryLicenceClasses` stays in `regulatory.domain` (new file
  `regulatory/domain/RegulatoryLicenceClasses.kt`): a licence class is a pack identity, and a
  consumer that could name one could branch on it (D6). `RegulatoryParameterEntries` updates its
  two imports. `weekend_days` is returned as `java.time.DayOfWeek` (the catalogue's allowed values
  are `DayOfWeek.entries`).
- **C. The snapshot.** `class PolicySnapshot internal constructor(packVersionId: UUID,
  versionNumber: Int, effectiveFrom: LocalDate, values: Map<String, Any>)`, a plain class (not a
  `data class`: a public `copy` would let anyone build one). Public `val packVersionId: UUID`,
  `val versionNumber: Int`, `val effectiveFrom: LocalDate`; **no pack code, market code, regulator
  or licence class** (a consumer that cannot read the market cannot branch on it, D6; the version
  id is the evidence D4 asks for). One public function per catalogue key, named the key in lower
  camel case (decision C's accessor table in Task 1); each returns the decoded value or throws
  `RegulatoryPolicyErrors.parameterMissing(key)` (409 `regulatory.parameter_missing`, Q15). Values
  are decoded **eagerly** by `PolicySnapshotDecoder` at load into immutable types (`String`,
  `BigDecimal`, `Boolean`, `Currency`, `ZoneId`, `MonthDay`, `RegulatoryMoney`, `List.copyOf`,
  `Set` from `Collections.unmodifiableSet(EnumSet.copyOf(...))`); the map is `Map.copyOf`. A
  stored key the catalogue no longer defines is ignored by the decoder (it stays in the digest).
  Only `PolicySnapshots.of` calls the constructor (an ArchUnit rule, Task 6). A test fails when a
  catalogue key has no accessor, so a later epic's key (D7) arrives with its accessor. Accessors
  are functions, not properties, because they throw; detekt's `allowedFunctionsPerClass: 20`
  leaves room for three more keys, after which the snapshot is split into grouped views (note in
  its KDoc).
- **D. Refusals and their HTTP status** (`RegulatoryPolicyErrors`, in the API package; the
  `PostingPeriodResolver` precedent: "no fiscal period covers the posting date" is a 409):

  | Code | Exception (status) | When |
  | --- | --- | --- |
  | `regulatory.binding_missing` | `ConflictException` (409) | `forTenant`: no binding in force on the date (W3 step 6) |
  | `regulatory.pack_version_missing` | `ConflictException` (409) | a pack with no `APPROVED`/`SUPERSEDED` version whose window holds the date (W3's consequence, the ADR's suggested code) |
  | `regulatory.pack_not_found` | `ResourceNotFoundException` (404) | `forPack`: no pack of that code (the #509 code, reused) |
  | `regulatory.pack_version_content_mismatch` | `ConflictException` (409) | first load of a version whose content check fails (the #509 code, reused) |
  | `regulatory.parameter_missing` | `ConflictException` (409) | an accessor whose key the version does not hold (Q15) |

  Every `safeDetail` is fixed text; `parameter_missing` names the key (a public catalogue name,
  never a value). `ApiExceptionHandler` already maps `ApplicationException` subclasses, so no
  handler change. The constants `PACK_NOT_FOUND` and `CONTENT_MISMATCH` are defined as
  `= RegulatoryPackVersionErrors.PACK_NOT_FOUND` / `.CONTENT_MISMATCH`, so the strings cannot
  drift. None of these refusals is audited (decision L).
- **E. Resolution, per call.** `forTenant`: `bindings.boundPackId(organisationId, businessDate)`
  (null: `binding_missing`) -> `packs.findById` (null: `IllegalStateException`, the binding's
  foreign key makes it impossible) -> `versions.findInForce(packId, date)` (null:
  `pack_version_missing`) -> `loader.snapshotOf(version, pack)`. `forPack`: `packs.findByCode`
  (null: `pack_not_found`) -> same. The binding and the version in force are read **on every
  call** (two indexed lookups), never cached; only a version's content is cached. So a version
  boundary, a supersession's new `effective_to` and a binding change are visible on the next call
  with no invalidation. A retired pack still resolves (its bindings keep their history, D2).
  Resolution opens no transaction of its own: it joins the caller's (a posting's `SERIALIZABLE`
  one included) or runs autocommit reads.
- **F. The cache.** `PolicySnapshotCache`, a `@Component` over a
  `ConcurrentHashMap<UUID, PolicySnapshot>` keyed by version id. In-process, so it is empty at
  every start ("cleared on start", W3 step 5) by construction; no Redis (it would outlive a
  restart and need iam's clear-at-start machinery, and a snapshot is a few hundred bytes). No TTL
  and no size bound (one entry per approved version, dozens). A load is `get`, else verify and
  `putIfAbsent` (two racing first loads both verify; the first stored wins). A mismatch is
  **never** cached, so every call on a tampered version re-verifies and refuses (fail closed).
  `evict(versionId)` is called by the daily sweep on a mismatch (decision K).
- **G. The binding port and its placeholder.** `interface TenantPackBindingLookup { fun
  boundPackId(organisationId: UUID, businessDate: LocalDate): UUID? }` in
  `regulatory.application.resolution` (internal to the module: #512 implements it over its own
  table). The placeholder `@Component class UnboundTenantPackBindingLookup` returns `null` and its
  KDoc says #512 deletes it. When #512 adds its jOOQ implementation, two beans of the interface
  fail the context, which forces the deletion. Alternative (rejected): `@ConditionalOnMissingBean`
  on an application `@Component`, whose ordering is reliable only in auto-configuration.
- **H. The content check** (`PackVersionContentCheck.check(version, pack): ContentVerdict`), in
  this order, the first failure being the reason:
  1. `recomputed = PackVersionDigest.of(pack.packCode, version.versionNumber,
     version.effectiveFrom, storedParameters.revision(version))`; `recomputed !=
     version.contentDigest` (a `null` digest included) -> `DIGEST`;
  2. the version's log rows with `transitionName == "APPROVE"`: none -> `APPROVAL_RECORD_MISSING`;
     more than one -> `APPROVAL_RECORD_AMBIGUOUS`;
  3. that row's `metadata_jsonb.contentDigest` (text) `!= version.contentDigest` (absent
     included) -> `APPROVAL_DIGEST`;
  4. its `metadata_jsonb.parameterRevision` (int) `!= version.parameterRevision` (absent
     included) -> `APPROVAL_REVISION`;
  otherwise `Verified(parameters)`. **Exactly one `APPROVE` row is required**: the lifecycle
  graph has one edge into `APPROVED` and none back, so a second row can only be planted. This is
  stricter than the ADR's residual text ("a second `APPROVE` log row consistently defeats all
  three"): the original row is insert-only and cannot be removed, so re-pointing an approved
  version is now always detected, whatever else the forger inserts. What remains undetected is a
  version **inserted whole** by the application role (an `APPROVED` row, its parameters and its
  single `APPROVE` log row, all consistent). Task 7 records the narrower residual in the ERD (O3).
  A migration-seeded version (#511) passes, since its seed writes both values in its `APPROVE`
  row (ERD "What #511 needs before it seeds").
- **I. No catalogue re-judgement at load.** The load uses `PackVersionStoredParameters.revision`
  (canonicalised stored rows, the same text the digest was taken over at approval), not
  `validated`. Approved content passed the catalogue at approval; re-judging it would make a
  catalogue release an outage. The decoder still fails (`IllegalStateException`, no value in the
  message) if an approved value cannot decode, which only a catalogue bug can cause.
- **J. Transactions.** Resolution: none of its own (decision E). The sweep: each version in its
  own read-only `REPEATABLE_READ` transaction (`TransactionTemplate` over the
  `PlatformTransactionManager`), so its row, parameters and log rows are one snapshot; a version
  whose check throws is counted `failed` and the sweep goes on.
- **K. The daily check (ADR 0060 W3 and Q1 require it in #510).** `PackVersionContentSweep.run()`
  pages every `APPROVED` and `SUPERSEDED` version (`versions.listInForce(afterId, limit = 200)`,
  id-keyset), checks each (decision H), evicts a mismatched one from this instance's cache, logs
  one `ERROR` per mismatch (`versionId` and the reason enum, never a digest or value), publishes
  telemetry, and returns `ContentSweepResult`. Triggered by
  `regulatory.adapter.inbound.jobrunr.PackVersionContentCheckJob`, `@Job(name = "Verify approved
  regulatory pack versions against their approval", retries = 0)`, `@Recurring(id =
  "regulatory-content-check", cron = ${finaxis.regulatory.content-check.schedule})`, default
  `0 45 2 * * *` (UTC, daily, before `accounting-proof-sweep` at 03:15), on by default
  (`finaxis.regulatory.content-check.enabled`, `true`; the proof sweep's reasoning: a detective
  control that is off until remembered is the gap). Hosted in `regulatory`, not in
  `accounting-proof-sweep` (Q1: the content is not accounting's) and not in lifecycle (regulatory
  may use JobRunr; only accounting is barred, `AccountingBoundaryRuleTests`). A mismatch does not
  fail the job (it is a finding, reported by meter and log, as the proof sweep's findings are);
  the job throws `PackVersionContentCheckFailedException(firstFailureClassName)` only when a check
  itself threw, the `TenantDataKeyMaintenanceJob` precedent (message is a class name, no cause).
  The eviction is per instance; other replicas keep serving their cached snapshot until restart
  (O1).
- **L. Telemetry, not audit.** A content mismatch, a refusal of resolution and a sweep run are not
  acts by an actor, so they write **no** `audit_event` row (and so cannot leak a value into it);
  they are meters and one structured `ERROR` log line. `RegulatoryPolicyTelemetry` (the only class
  in `regulatory` that touches Micrometer, Task 6 rule) takes closed enums only:
  - `finaxis.regulatory.policy.resolutions` (`{resolution}`), tags `entry` (`tenant`, `pack`) and
    `outcome` (`resolved`, `binding_missing`, `pack_not_found`, `pack_version_missing`,
    `content_mismatch`);
  - `finaxis.regulatory.content_check.checks` (`{check}`), tags `source` (`load`, `sweep`),
    `outcome` (`verified`, `mismatch`, `error`) and `reason` (`none`, `digest`,
    `approval_record_missing`, `approval_record_ambiguous`, `approval_digest`,
    `approval_revision`);
  - gauges `finaxis.regulatory.content_check.mismatched_versions` (last sweep's count) and
    `finaxis.regulatory.content_check.last_run_epoch_seconds`, registered by the first sweep with
    the value already held (the `BusinessDateAutoAdvance` pattern: Micrometer holds gauge sources
    weakly, so the class holds `AtomicLong`s).
  Tag values are the enum names lower-cased. No organisation, pack, version id or code is a tag.
  The log line is `regulatory pack version content mismatch` with `versionId`, `reason` and
  `source` as placeholders (O2).
- **M. Boundary rules (ArchUnit, bytecode).** In `RegulatoryPolicyBoundaryRuleTests`:
  (1) no class outside `com.finaxis.platform.regulatory..` depends on a class in
  `com.finaxis.platform.regulatory..` other than those in exactly
  `com.finaxis.platform.regulatory.application.policy` or exactly
  `com.finaxis.platform.regulatory` (the permission port), proved to bite on a planted fixture
  class that imports `PackVersionDigest`; (2) only `PolicySnapshots` calls a `PolicySnapshot`
  constructor, proved on a planted fixture that calls it; (3) inside `regulatory`, only
  `RegulatoryPolicyTelemetry` depends on `io.micrometer..`. Spring Modulith's `verify()` already
  refuses a dependency on a non-exposed type; rule (1) is the issue's explicit, fixture-proved
  restatement and also covers code Modulith does not model (the test-only `architecture`
  package).
- **N. "No code outside `regulatory` compares country or pack codes" is a source rule.** A
  country or pack code in code is a string literal, and ArchUnit does not see literals (a `const
  val` is inlined, an `ldc` constant is not a dependency): the reason `KotlinSourceText` exists.
  `MarketCodeLiteralRule` scans every `.kt` and `.java` file under `src/main/kotlin` and
  `src/main/java` except `com/finaxis/platform/regulatory/`, takes
  `KotlinSourceText.stringLiterals`, and reports a literal whose text is an ISO 3166-1 alpha-2 code
  (`Locale.getISOCountries()`) or has the pack-code shape `^[A-Z]{2}-[A-Z][A-Z0-9]{1,15}-[A-Z]
  [A-Z0-9]{1,15}$`, unless the code text immediately before the literal matches
  `example\s*=\s*$` (an OpenAPI `@Schema(example = "KE")`, three of which exist in lifecycle
  DTOs). A literal country code outside the module has no use but a comparison or a default
  market, and both are forbidden (D6, W3 step 6). Proved to bite on a planted, compiled test
  fixture (`PlantedMarketChecks.kt`: `countryCode == "TZ"` and `packCode == "KE-SASRA-DT"`). The
  rule's own scan of production finds none today (verified while planning: the only two-letter
  uppercase literals outside regulatory are the three `example = "KE"`). Alternative (rejected):
  a bytecode rule flagging a method that both calls `getCountryCode` and `Intrinsics.areEqual`
  (false positives on amend-change detection and data-class equality; blind to constants) (O5).
- **O. Modulith descriptors unchanged.** `regulatory` needs no new module dependency (JobRunr and
  Micrometer are libraries; `common::authority` is not used by #510; `RegulatoryMoney` is the
  API's own type because no common money type exists). `iam` keeps `"regulatory"`. The first
  consumer adds `"regulatory::policy"`.
- **P. Test reservations** (grepped before planning; earlier classes hold markets `XA`-`XI`, `XY`,
  `XZ`, organisation countries `XX`, `YY`, `KE`, `TZ`, `MW`, `NO`, `UG`, `RW`, `ZM`, ..., and
  years 2041-2047 and 2094-2099; regulators `R509`, `R5D`, `R5H`, `TST`, `RC`+tag). #510 uses
  regulator prefix `R510` and:

  | Test class | Market | Years | Regulators |
  | --- | --- | --- | --- |
  | `JooqRegulatoryPackVersionInForceIntegrationTests` | `XM` | 2048 | `R510M` + n |
  | `PackVersionContentCheckIntegrationTests` | `XK` | 2049 | `R510K` + n |
  | `RegulatoryPolicyServiceIntegrationTests` | `XJ` | 2050 | `R510J` + n |
  | `RegulatoryPolicyBindingIntegrationTests` | `XL` | 2051 | `R510L` + n |
  | `PackVersionContentSweepIntegrationTests` | `XN` | 2052 | `R510N` + n |

  Each pack is `TIER3A` under its own regulator (`"R510J" + counter.incrementAndGet()`), so the
  full typed parameter set validates and `uq_regulatory_pack_identity` never collides (a
  regulator is `^[A-Z][A-Z0-9]{1,15}$`). No tenant is created in these markets, so the approval's
  current date is the UTC date and every year above is in the future. Every tampering runs in a
  `TransactionTemplate` block ended by `status.setRollbackOnly()`, so no tampered row is ever
  committed into the shared database. The shared database holds other classes' planted
  `APPROVED` rows with a fake digest (`RegulatorySchemaFixture.DIGEST`), so a sweep assertion is
  always narrowed to the test's own version ids.
- **Q. No route, no permission, no `@GatedRead`.** `RegulatoryPolicy` is a module port: each
  consumer authorises its own act (W3). #513 adds the tenant-profile route and its gate; note for
  it: `ReadGateRules` refuses a web adapter depending on an interface bean, so #513 reads the
  snapshot through a `@GatedRead` service of its own.

## Global Constraints

- Kotlin only (the one `package-info.java` is the Modulith declaration); lines at most 100; KDoc
  on every public production class and function; detekt zero findings (LongMethod 59 lines,
  `TooManyFunctions` per object 8 / per class 20, `LongParameterList` 5 function / 6 constructor
  parameters, `ThrowsCount`) honoured by splitting, never by suppressing.
- Zero compiler or Gradle warnings; check with
  `./gradlew compileKotlin compileTestKotlin --rerun-tasks --no-build-cache --warning-mode all`.
- Never `UUID.randomUUID()`; ids in tests from `uuidV7()`.
- Hand-written SQL qualifies every table with `public.` and every function with `pg_catalog.`;
  prefer the jOOQ DSL (the two new store reads are DSL).
- Module boundaries: `ModulithArchitectureTest`, the hexagonal rules and the new boundary rules
  pass; `regulatory/package-info.java` keeps exactly its six dependencies.
- No `audit_event` row from any #510 class; no value, citation or digest in any log line, meter
  tag or exception message.
- No migration, no route, no permission, no change to `PackVersionWritePathRuleTests`' allowed
  writers (the two new store methods are reads).
- Test hygiene: `@Import(PostgresTestConfiguration::class) @SpringBootTest
  @TestConstructor(autowireMode = ALL)`; packs inserted as the owner
  (`IsolatedPostgresDatabase.ownerDsl`); operators from
  `TenantAdminOrganisationFixture.createPlatformOperator(label)`; service calls inside
  `withRequestContext { }`; reservations per decision P.
- One conventional commit for the whole branch at the end (Task 7); intermediate `wip` commits are
  squashed. Trailers: `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>` and
  `Claude-Session: https://claude.ai/code/session_01BmAN9msZ3fkw7g93pyNwGp`.
- `./gradlew qualityGate` passes before push (`docker ps` answers first).

## Review Focus

1. **Version boundaries and binding changes resolve by date on every call** (decision E): the
   in-force query's window predicate (`effective_from <= d AND (effective_to IS NULL OR
   effective_to >= d)`, statuses `APPROVED` and `SUPERSEDED` only) and that nothing but content
   is cached (Tasks 2 and 4).
2. **The content check closes the #509 residual for re-pointing** (decision H, O3): a re-pointed
   revision with a rewritten digest fails `APPROVAL_DIGEST`; a second `APPROVE` row fails
   `APPROVAL_RECORD_AMBIGUOUS`; the planted-whole version is the only named residual (Task 3).
3. **Fail closed**: a mismatch is never cached and always refused; the sweep evicts (Tasks 4, 5).
4. **Snapshot immutability**: every field final, every collection unmodifiable, no public
   constructor or `copy`, no pack or market code exposed (Tasks 1 and 6).
5. **The two boundary rules bite** on their planted fixtures and pass on production (Task 6).
6. **No value in telemetry, logs or exceptions** (decisions D and L).

---

## File map

Create (main, `src/main/kotlin/com/finaxis/platform/regulatory/`):
- `application/policy/RegulatoryPolicy.kt`, `PolicySnapshot.kt`, `RegulatoryMoney.kt`,
  `RegulatoryStrategies.kt` (moved), `RegulatoryPolicyErrors.kt`
- `src/main/java/com/finaxis/platform/regulatory/application/policy/package-info.java`
- `domain/RegulatoryLicenceClasses.kt` (split out of the moved file)
- `application/resolution/TenantPackBindingLookup.kt` (port + `UnboundTenantPackBindingLookup`),
  `PolicySnapshotDecoder.kt`, `PolicySnapshots.kt`, `PolicySnapshotCache.kt`,
  `PackVersionContentCheck.kt`, `PolicySnapshotLoader.kt`, `RegulatoryPolicyService.kt`,
  `RegulatoryPolicyTelemetry.kt`, `PackVersionContentSweep.kt`
- `config/RegulatoryContentCheckProperties.kt`
- `adapter/inbound/jobrunr/PackVersionContentCheckJob.kt`

Modify: `regulatory/domain/RegulatoryStrategies.kt` (deleted after the move),
`application/catalog/RegulatoryParameterEntries.kt` (imports),
`application/packs/RegulatoryPackPorts.kt` + `adapter/outbound/persistence/
JooqRegulatoryPackVersionStore.kt` (two reads), `src/main/resources/application.yaml`, test
`regulatory/application/packs/PackVersionImmutabilityIntegrationTests.kt` (KDoc pointer only),
docs (Task 7).

Create (test): see each task; fixtures under
`src/test/kotlin/com/finaxis/platform/architecture/fixtures/regulatorypolicy/` and
`.../fixtures/marketcode/`.

---

### Task 1: The public API package: port, snapshot, money, strategies, errors, decoder

**Files:**
- Create: `regulatory/application/policy/{RegulatoryPolicy,PolicySnapshot,RegulatoryMoney,
  RegulatoryStrategies,RegulatoryPolicyErrors}.kt`, the policy `package-info.java`,
  `regulatory/domain/RegulatoryLicenceClasses.kt`,
  `regulatory/application/resolution/{PolicySnapshotDecoder,PolicySnapshots}.kt`
- Delete: `regulatory/domain/RegulatoryStrategies.kt` (contents moved/split; fix every import:
  `grep -rn "regulatory.domain.BusinessDayConvention\|regulatory.domain.MemberIdentityDocument\|
  regulatory.domain.RegulatoryLicenceClasses" src` - `RegulatoryLicenceClasses` keeps its package,
  so only the two enums' importers change)
- Test: `src/test/kotlin/com/finaxis/platform/regulatory/application/resolution/
  PolicySnapshotTests.kt`, `src/test/kotlin/com/finaxis/platform/regulatory/application/policy/
  RegulatoryPolicyErrorsTests.kt`,
  `src/test/kotlin/com/finaxis/platform/regulatory/application/resolution/PolicyParameterSets.kt`
  (test helper)

**Interfaces (produce exactly):**

```kotlin
// application/policy/RegulatoryPolicy.kt
interface RegulatoryPolicy {
    /** W3: the binding in force for [organisationId] on [businessDate], then its version. */
    fun forTenant(organisationId: UUID, businessDate: LocalDate): PolicySnapshot
    /** The version of the pack [packCode] in force on [date] (platform reads, #513, #515). */
    fun forPack(packCode: String, date: LocalDate): PolicySnapshot
}

// application/policy/RegulatoryMoney.kt
data class RegulatoryMoney(val amount: BigDecimal, val currency: Currency)

// application/policy/PolicySnapshot.kt
class PolicySnapshot internal constructor(
    val packVersionId: UUID,
    val versionNumber: Int,
    val effectiveFrom: LocalDate,
    values: Map<String, Any>,
) { private val values: Map<String, Any> = Map.copyOf(values) /* accessors below */ }

// application/policy/RegulatoryPolicyErrors.kt
object RegulatoryPolicyErrors {
    const val BINDING_MISSING = "regulatory.binding_missing"
    const val PACK_VERSION_MISSING = "regulatory.pack_version_missing"
    const val PARAMETER_MISSING = "regulatory.parameter_missing"
    const val PACK_NOT_FOUND = RegulatoryPackVersionErrors.PACK_NOT_FOUND
    const val CONTENT_MISMATCH = RegulatoryPackVersionErrors.CONTENT_MISMATCH
    val bindingMissing: ConflictException get()      // "The organisation has no regulatory pack binding in force on the business date."
    val packVersionMissing: ConflictException get()  // "The regulatory pack has no approved version in force on the date."
    val packNotFound: ResourceNotFoundException get() // "The regulatory pack was not found."
    val contentMismatch: ConflictException get()     // "The regulatory pack version's content does not match its approval."
    fun parameterMissing(key: String): ConflictException // "The regulatory pack version in force has no value for parameter <key>."
}

// application/resolution/PolicySnapshotDecoder.kt
internal class PolicySnapshotDecoder {
    /** Typed values by key; keys the catalogue does not define are skipped. */
    fun decode(parameters: List<ValidatedParameter>): Map<String, Any>
}

// application/resolution/PolicySnapshots.kt
object PolicySnapshots {
    /** The only caller of PolicySnapshot's constructor (Task 6 rule). */
    fun of(version: RegulatoryPackVersion, parameters: List<ValidatedParameter>): PolicySnapshot
}
```

Accessor table (the function name is the key in lower camel case; the decoded type by value
type; the stored canonical form is what `CanonicalJson` writes):

| Key | Accessor | Return | Decoding of the canonical JSON |
| --- | --- | --- | --- |
| `supported_languages` | `supportedLanguages()` | `List<String>` | array of text, `List.copyOf` |
| `default_language` | `defaultLanguage()` | `String` | text |
| `market_currency` | `marketCurrency()` | `Currency` | `Currency.getInstance(text)` |
| `market_timezone` | `marketTimezone()` | `ZoneId` | `ZoneId.of(text)` |
| `member_identity_document` | `memberIdentityDocument()` | `MemberIdentityDocument` | text, `valueOf` in the accessor |
| `financial_year_start` | `financialYearStart()` | `MonthDay` | text `dd-MM` -> `MonthDay.of(MM, dd)` |
| `min_core_capital_amount` | `minCoreCapitalAmount()` | `RegulatoryMoney` | object `{amount: text, currency: text}` |
| `min_core_capital_to_total_assets_pct` | `minCoreCapitalToTotalAssetsPct()` | `BigDecimal` | text -> `BigDecimal(text)` (scale kept) |
| `min_institutional_capital_to_total_assets_pct` | `minInstitutionalCapitalToTotalAssetsPct()` | `BigDecimal` | same |
| `min_net_institutional_capital_to_total_assets_pct` | `minNetInstitutionalCapitalToTotalAssetsPct()` | `BigDecimal` | same |
| `min_core_capital_to_deposits_pct` | `minCoreCapitalToDepositsPct()` | `BigDecimal` | same |
| `min_retained_and_reserves_share_of_core_capital_pct` | `minRetainedAndReservesShareOfCoreCapitalPct()` | `BigDecimal` | same |
| `min_liquidity_ratio_pct` | `minLiquidityRatioPct()` | `BigDecimal` | same |
| `max_external_borrowing_to_total_assets_pct` | `maxExternalBorrowingToTotalAssetsPct()` | `BigDecimal` | same |
| `authority_limits_required` | `authorityLimitsRequired()` | `Boolean` | JSON boolean |
| `business_day_convention` | `businessDayConvention()` | `BusinessDayConvention` | text, `valueOf` in the accessor |
| `weekend_days` | `weekendDays()` | `Set<DayOfWeek>` | array of text; the accessor returns `Collections.unmodifiableSet(EnumSet.copyOf(...))`, or `emptySet()` for `[]` (`EnumSet.copyOf` of an empty collection throws) |

The decoder decodes by the stored `RegulatoryParameterValueType`: `LANGUAGE`, `CURRENCY`,
`TIMEZONE`, `MONTH_DAY` and a non-list `ENUM` to `String` first (the accessor converts
`CURRENCY`/`TIMEZONE`/`MONTH_DAY` eagerly in the decoder, enums lazily); `LANGUAGE_LIST` and a list
`ENUM` (`RegulatoryParameterCatalog.definition(key)!!.list`) to `List<String>`; `PERCENT` and
`DECIMAL` to `BigDecimal`; `INTEGER` to `Long`; `BOOLEAN` to `Boolean`; `MONEY` to
`RegulatoryMoney`. A node of the wrong shape throws `IllegalStateException("A stored regulatory
parameter does not decode: <key>.")` (the key only). Parse with `CanonicalJson.parseOrNull`. The
private helper is `private inline fun <reified T : Any> required(key: String): T =
values[key] as? T ?: throw RegulatoryPolicyErrors.parameterMissing(key)`, keys taken from
`RegulatoryParameterCatalog`'s constants.

Test helper `PolicyParameterSets` (test source, `internal object`):
`fun everyKey(licenceClass: String): List<ProposedParameter>` = `CatalogueSamples.validVersion
(licenceClass)` plus, for every `CatalogueSamples.samples` key not already in it, `ProposedParameter
(key, null, sample.accepted.first(), sample.citation)`; and `fun validated(licenceClass: String):
List<ValidatedParameter> = RegulatoryParameterCatalog.checkVersion(licenceClass,
everyKey(licenceClass)).requireValid()`. For `TIER3A` this is all 17 keys.

- [ ] **Step 1: Write the failing tests.**
  `PolicySnapshotTests` (pure; a `RegulatoryPackVersion` built in the test with `uuidV7()` ids,
  `effectiveFrom = LocalDate.of(2050, 1, 1)`, `versionNumber = 3`):
  - `the snapshot records its version id, number and start` - the three vals equal the version's.
  - `every accessor returns the typed value of a TIER3A version` - for
    `PolicyParameterSets.validated("TIER3A")`: `listOf("en", "sw")`, `"en"`,
    `Currency.getInstance("TZS")`, `ZoneId.of("Africa/Dar_es_Salaam")`,
    `MemberIdentityDocument.NATIONAL_ID`, `MonthDay.of(1, 1)`,
    `RegulatoryMoney(BigDecimal("10000000"), Currency.getInstance("TZS"))`, `BigDecimal("8")`,
    `BigDecimal("6")`, `BigDecimal("6")`, `BigDecimal("5")`, `BigDecimal("50")`,
    `BigDecimal("15")`, `BigDecimal("25")`, `true`, `BusinessDayConvention.FOLLOWING`,
    `setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)` (compare `BigDecimal` with `assertEquals`, the
    scale is the stored one).
  - `a key the version does not hold refuses its accessor` - `CatalogueSamples.validVersion
    ("TIER3A")` validated (no `business_day_convention`): `assertFailsWith<ConflictException> {
    snapshot.businessDayConvention() }` with `code == "regulatory.parameter_missing"` and
    `safeDetail` containing `business_day_convention`.
  - `the collections it returns cannot be changed` - `assertFailsWith<UnsupportedOperationException>
    { (snapshot.supportedLanguages() as MutableList<String>).add("fr") }` and the same for
    `weekendDays()` (`as MutableSet<DayOfWeek>`).
  - `an empty weekend is an empty set` - a set whose `weekend_days` is `[]` returns `emptySet()`.
  - `every field of the snapshot is final` - `PolicySnapshot::class.java.declaredFields.all {
    Modifier.isFinal(it.modifiers) }`.
  - `the snapshot is not a data class and has no copy` - `assertFalse(PolicySnapshot::class
    .isData)` and `PolicySnapshot::class.java.methods.none { it.name.startsWith("copy") }`. (A
    Kotlin `internal` constructor is public in bytecode, so who constructs one is Task 6's
    ArchUnit rule, not a reflection test.)
  - `every catalogue key has an accessor` - for each `RegulatoryParameterCatalog.keys()`, the
    camel-cased name (`key.split('_').mapIndexed { i, p -> if (i == 0) p else
    p.replaceFirstChar(Char::titlecase) }.joinToString("")`) is a public, zero-argument method of
    `PolicySnapshot`.
  - `the snapshot exposes no pack, market or licence code` - no public method or field name
    contains `packCode`, `marketCode`, `regulator` or `licenceClass` (case-insensitive).
  - `a stored key the catalogue does not define is ignored` - a `ValidatedParameter("retired_key",
    LANGUAGE, "\"en\"", "ADR 0060 W7")` added to the set builds without error.
  `RegulatoryPolicyErrorsTests`:
  - `each refusal has its code and status class` - `assertIs<ConflictException>` for
    `bindingMissing`, `packVersionMissing`, `contentMismatch`, `parameterMissing("x")`;
    `assertIs<ResourceNotFoundException>(packNotFound)`; codes equal the table in decision D.
  - `the reused codes are the lifecycle's own` - `PACK_NOT_FOUND ==
    RegulatoryPackVersionErrors.PACK_NOT_FOUND` and the same for `CONTENT_MISMATCH`.
  - `each access builds a new exception` - `assertNotSame(bindingMissing, bindingMissing)`.

- [ ] **Step 2: Run them to see them fail.**
  `./gradlew test --tests '*PolicySnapshotTests' --tests '*RegulatoryPolicyErrorsTests'`
  Expected: compilation failure on the missing types.

- [ ] **Step 3: Implement** the files above. Move the two enums; create
  `domain/RegulatoryLicenceClasses.kt` with the object unchanged; delete the old file; fix
  imports (`RegulatoryParameterEntries.kt` and any test). KDoc of `PolicySnapshot` states:
  immutable, built only by `PolicySnapshots`, consumers store `packVersionId` with any persisted
  result (D4), values read only through accessors (W3 step 4), the 20-function budget note.

- [ ] **Step 4: Run them to see them pass**, plus the catalogue suite and Modulith:
  `./gradlew test --tests '*PolicySnapshotTests' --tests '*RegulatoryPolicyErrorsTests'
  --tests 'com.finaxis.platform.regulatory.application.catalog.*' --tests
  '*ModulithArchitectureTest'`. Expected: PASS.

- [ ] **Step 5: Commit** `git commit -m "wip(regulatory): policy API, snapshot and errors"`

---

### Task 2: The version-in-force reads and the binding port

**Files:**
- Modify: `regulatory/application/packs/RegulatoryPackPorts.kt`,
  `regulatory/adapter/outbound/persistence/JooqRegulatoryPackVersionStore.kt`
- Create: `regulatory/application/resolution/TenantPackBindingLookup.kt`
- Test: `src/test/kotlin/com/finaxis/platform/regulatory/adapter/outbound/persistence/
  JooqRegulatoryPackVersionInForceIntegrationTests.kt` (market `XM`, 2048, regulators `R510M`+n)

**Interfaces (produce exactly):**

```kotlin
// RegulatoryPackVersionStore (add)
/** The APPROVED or SUPERSEDED version of [packId] whose window holds [date], or null. No lock. */
fun findInForce(packId: UUID, date: LocalDate): RegulatoryPackVersion?
/** APPROVED and SUPERSEDED versions of every pack, id order, strictly after [afterId]. */
fun listInForce(afterId: UUID?, limit: Int): List<RegulatoryPackVersion>

// application/resolution/TenantPackBindingLookup.kt
interface TenantPackBindingLookup {
    /** The pack bound to [organisationId] on [businessDate] (ACTIVE or ENDED binding), or null. */
    fun boundPackId(organisationId: UUID, businessDate: LocalDate): UUID?
}
@Component
class UnboundTenantPackBindingLookup : TenantPackBindingLookup {
    override fun boundPackId(organisationId: UUID, businessDate: LocalDate): UUID? = null
}
```

`findInForce` (jOOQ DSL): `STATUS.in("APPROVED", "SUPERSEDED")`, `PACK_ID.eq(packId)`,
`EFFECTIVE_FROM.le(date)`, `EFFECTIVE_TO.isNull.or(EFFECTIVE_TO.ge(date))`, `orderBy
(EFFECTIVE_FROM.desc())`, `limit(1)`, mapped with the store's existing `toVersion`. The exclusion
constraint makes at most one row match; the order and limit keep the plan on
`idx_regulatory_pack_version_in_force`. `listInForce`: same statuses, `ID.gt(afterId)` when not
null, `orderBy(ID)`, `limit(limit)`; `require(limit in 1..1000)`.

- [ ] **Step 1: Write the failing tests.** Packs via `RegulatorySchemaFixture.insertPackRow(
  PackDraft(marketCode = "XM", regulator = "R510M" + n, licenceClass = "P10M"))`; versions via
  `insertVersion(packId, VersionRow(...).asStatus(...))` (the app role; planted rows need no real
  digest for a read test). Dates in 2048.
  - `findInForce is null before the first version starts` - v1 `APPROVED` from 2048-03-01;
    `findInForce(pack, 2048-02-29)` is null.
  - `findInForce returns the superseded version up to its last day and its successor from its
    first` - v1 `SUPERSEDED` 2048-03-01..2048-06-30, v2 `APPROVED` from 2048-07-01: 03-01 -> v1,
    06-30 -> v1, 07-01 -> v2, 2099-12-31 -> v2 (assert ids).
  - `findInForce ignores DRAFT, PENDING_APPROVAL, REJECTED and CANCELLED versions` - each of those
    from 2048-01-01 on a fresh pack with no approved version: every call null.
  - `findInForce does not cross packs` - another `XM` pack's approved version is never returned.
  - `listInForce pages in id order and returns only APPROVED and SUPERSEDED` - three packs of
    yours, page through the whole table with `limit = 2` collecting every row; filter to your ids;
    assert they are your approved and superseded ids, in ascending `id` order, and that none of
    your draft or rejected ids appear.
  - `listInForce refuses a limit outside 1 to 1000` - `assertFailsWith<IllegalArgumentException>`.
  - `the context's binding lookup reports no binding` - the autowired `TenantPackBindingLookup`
    `isA UnboundTenantPackBindingLookup` and returns null for `uuidV7()` on 2048-01-01.

- [ ] **Step 2: Run them to see them fail.**
  `./gradlew test --tests '*JooqRegulatoryPackVersionInForceIntegrationTests'` - compilation
  failure.

- [ ] **Step 3: Implement.** No transaction requirement on either read (no
  `requireActiveTransaction`).

- [ ] **Step 4: Run them to see them pass**, plus
  `--tests '*JooqRegulatoryPackVersionStoreIntegrationTests' --tests
  '*PackVersionWritePathRuleTests'`. Expected: PASS.

- [ ] **Step 5: Commit** `git commit -m "wip(regulatory): version-in-force reads and binding port"`

---

### Task 3: The content check and the telemetry

**Files:**
- Create: `regulatory/application/resolution/PackVersionContentCheck.kt`,
  `RegulatoryPolicyTelemetry.kt`
- Modify: test `regulatory/application/packs/PackVersionImmutabilityIntegrationTests.kt` (KDoc of
  the residual test: "detected by `PackVersionContentCheckIntegrationTests`"; no behaviour change)
- Test: `src/test/kotlin/com/finaxis/platform/regulatory/application/resolution/
  PackVersionContentCheckTests.kt` (pure, fakes), `PackVersionContentCheckIntegrationTests.kt`
  (market `XK`, 2049, `R510K`+n), `RegulatoryPolicyTelemetryTests.kt` (pure,
  `SimpleMeterRegistry`), `PolicyTestSupport.kt` (shared helper)

**Interfaces (produce exactly):**

```kotlin
enum class ContentMismatchReason {
    DIGEST, APPROVAL_RECORD_MISSING, APPROVAL_RECORD_AMBIGUOUS, APPROVAL_DIGEST, APPROVAL_REVISION,
}
sealed interface ContentVerdict {
    data class Verified(val parameters: List<ValidatedParameter>) : ContentVerdict
    data class Mismatch(val reason: ContentMismatchReason) : ContentVerdict
}
@Component
class PackVersionContentCheck(
    private val storedParameters: PackVersionStoredParameters,
    private val transitionLog: RegulatoryPackVersionTransitionLog,
) {
    /** Decision H, in its order. Reads only; joins any ambient transaction. */
    fun check(version: RegulatoryPackVersion, pack: RegulatoryPack): ContentVerdict
}

enum class PolicyEntry { TENANT, PACK }
enum class ResolutionOutcome {
    RESOLVED, BINDING_MISSING, PACK_NOT_FOUND, PACK_VERSION_MISSING, CONTENT_MISMATCH,
}
enum class ContentCheckSource { LOAD, SWEEP }
enum class ContentCheckOutcome { VERIFIED, MISMATCH, ERROR }
@Component
class RegulatoryPolicyTelemetry(private val registry: MeterRegistry, private val clock: Clock) {
    fun resolution(entry: PolicyEntry, outcome: ResolutionOutcome)
    fun contentCheck(source: ContentCheckSource, outcome: ContentCheckOutcome,
        reason: ContentMismatchReason?)  // reason tag "none" when null
    fun mismatchDetected(versionId: UUID, reason: ContentMismatchReason, source: ContentCheckSource)
        // the ERROR log line of decision L, then contentCheck(source, MISMATCH, reason)
    fun sweepCompleted(mismatchedVersions: Int)  // sets both gauges (registers on first call)
}
```

The metadata is read with `CanonicalJson.parseOrNull(entry.metadataJson)`: `contentDigest` by
`get("contentDigest")?.takeIf { it.isTextual }?.asText()`, `parameterRevision` by
`get("parameterRevision")?.takeIf { it.isInt }?.asInt()`. The `ERROR` log is
`logger.error("regulatory pack version content mismatch versionId={} reason={} source={}",
versionId, reason, source)`.

`PolicyTestSupport` (test, `internal class PolicyTestSupport(proposals, decisions, schema:
RegulatorySchemaFixture, tenants: TenantAdminOrganisationFixture)`):
- `fun pack(market: String, regulatorPrefix: String): PackRef` - inserts an `ACTIVE` `TIER3A`
  pack with regulator `regulatorPrefix + counter.incrementAndGet()` (a companion
  `AtomicInteger`), returns `PackRef(id, packCode = "$market-$regulator-TIER3A")`.
- `fun approve(pack: PackRef, effectiveFrom: LocalDate, parameters: List<ProposedParameter> =
  PolicyParameterSets.everyKey("TIER3A")): RegulatoryPackVersion` - a fresh maker and checker
  (`tenants.createPlatformOperator("policy-maker")`, `"policy-checker"`), then
  `propose -> submit -> approve` inside `withRequestContext { }` (copy
  `PackVersionDecisionServiceIntegrationTests.approvedVersion`), returns the approved version.
- `data class PackRef(val id: UUID, val packCode: String)`.

- [ ] **Step 1: Write the failing tests.**
  `PackVersionContentCheckTests` (fakes: an in-memory `RegulatoryParameterStore` returning a fixed
  revision and an in-memory `RegulatoryPackVersionTransitionLog`; the version's digest computed
  with `PackVersionDigest.of` over `PolicyParameterSets.validated("TIER3A")`):
  - `a consistent version is verified with its parameters`
  - `a digest that differs from the recomputed one is DIGEST` (and a `null` digest too)
  - `no APPROVE row is APPROVAL_RECORD_MISSING`
  - `two APPROVE rows are APPROVAL_RECORD_AMBIGUOUS`
  - `an APPROVE row with another digest is APPROVAL_DIGEST` (and one with no `contentDigest`)
  - `an APPROVE row with another revision is APPROVAL_REVISION` (and one with no revision)
  - `DIGEST is reported before the approval record` - both wrong: reason is `DIGEST`.
  `RegulatoryPolicyTelemetryTests`:
  - `a resolution counts by entry and outcome` - `registry.get("finaxis.regulatory.policy
    .resolutions").tags("entry", "tenant", "outcome", "binding_missing").counter().count() == 1.0`.
  - `a mismatch counts by source, outcome and reason and logs no digest` - capture with
    `CapturedLogEvents` (repository helper): one `ERROR` event whose formatted message contains the
    version id and `APPROVAL_DIGEST` and no 64-hex substring.
  - `the sweep gauges hold the last run` - two `sweepCompleted` calls (3, then 0) leave
    `mismatched_versions == 0.0` and `last_run_epoch_seconds` equal to a fixed `Clock`'s seconds.
  `PackVersionContentCheckIntegrationTests` (real approved versions from `PolicyTestSupport`;
  every tamper inside `transactions.execute { status -> ...; status.setRollbackOnly() }` as the
  **application role** (`appDsl`, the autowired `DSLContext`), checking inside the same block):
  - `an approved version verifies`
  - `a superseded version still verifies` - approve v1 2049-01-01 and v2 2049-07-01, check v1.
  - `a key inserted into the approved revision is a DIGEST mismatch` - approve a version with
    `CatalogueSamples.validVersion("TIER3A")` (no `business_day_convention`), then insert
    `ParameterDraft(revision = version.parameterRevision, key = "business_day_convention",
    valueType = "ENUM", valueJson = "\"FOLLOWING\"", citation = "owner decision 17-12-2026")`
    through `RegulatorySchemaFixture.insertParameter` (the application role may insert it).
  - `re-pointing to a new revision with a matching digest is an APPROVAL_DIGEST mismatch` (the
    #509 residual) - copy the revision to `parameter_revision + 1` with one changed citation
    (`INSERT ... SELECT` as `PackVersionImmutabilityIntegrationTests.COPY_REVISION_SQL` does, then
    change by inserting rather than updating: copy every row except `market_currency`, insert
    `market_currency` with citation `ISO 4217:2015`), `UPDATE` the version's
    `parameter_revision` and `content_digest` to the recomputed digest of the new rows.
  - `re-pointing to an identical copy is an APPROVAL_REVISION mismatch` - copy unchanged, re-point
    the revision only.
  - `a second APPROVE row is APPROVAL_RECORD_AMBIGUOUS` - `schema.insertLogRow(id, "APPROVE")`.
  - `a version planted whole with a consistent APPROVE row verifies, the named residual` - insert
    an `APPROVED` row (`VersionRow` with the real digest of the parameters you insert, version
    number 1, a fresh `XK` pack) plus its parameters and an `APPROVE` log row whose
    `metadata_jsonb` carries that digest and revision (owner DSL `INSERT` with
    `CAST(? AS JSONB)`), and assert `Verified`: this pins O3's residual so a later control is a
    visible decision.

- [ ] **Step 2: Run them to see them fail.**
  `./gradlew test --tests '*PackVersionContentCheck*' --tests '*RegulatoryPolicyTelemetryTests'`

- [ ] **Step 3: Implement.**

- [ ] **Step 4: Run them to see them pass** (same command plus
  `--tests '*PackVersionImmutabilityIntegrationTests'`). Expected: PASS.

- [ ] **Step 5: Commit** `git commit -m "wip(regulatory): pack version content check"`

---

### Task 4: The resolution service, the loader and the cache

**Files:**
- Create: `regulatory/application/resolution/PolicySnapshotCache.kt`, `PolicySnapshotLoader.kt`,
  `RegulatoryPolicyService.kt`
- Test: `src/test/kotlin/com/finaxis/platform/regulatory/application/resolution/
  RegulatoryPolicyServiceIntegrationTests.kt` (market `XJ`, 2050, `R510J`+n),
  `RegulatoryPolicyBindingIntegrationTests.kt` (market `XL`, 2051, `R510L`+n),
  `FakeTenantPackBindingLookup.kt`, `CountingParameterStore.kt` (test helpers)

**Interfaces (produce exactly):**

```kotlin
@Component
class PolicySnapshotCache {
    fun get(versionId: UUID): PolicySnapshot?
    /** Stores [snapshot] unless one is present; returns the one kept. */
    fun putIfAbsent(snapshot: PolicySnapshot): PolicySnapshot
    fun evict(versionId: UUID)
    fun size(): Int
}

@Component
class PolicySnapshotLoader(
    private val cache: PolicySnapshotCache,
    private val contentCheck: PackVersionContentCheck,
    private val telemetry: RegulatoryPolicyTelemetry,
) {
    /** The cached snapshot, else decision H then PolicySnapshots.of then the cache. A
     *  mismatch calls telemetry.mismatchDetected(id, reason, LOAD) and throws
     *  RegulatoryPolicyErrors.contentMismatch; nothing is cached. A verified first load counts
     *  contentCheck(LOAD, VERIFIED, null). A cache hit counts nothing. */
    fun snapshotOf(version: RegulatoryPackVersion, pack: RegulatoryPack): PolicySnapshot
}

@Service
class RegulatoryPolicyService(
    private val bindings: TenantPackBindingLookup,
    private val packs: RegulatoryPackStore,
    private val versions: RegulatoryPackVersionStore,
    private val loader: PolicySnapshotLoader,
    private val telemetry: RegulatoryPolicyTelemetry,
) : RegulatoryPolicy
```

Each `forTenant`/`forPack` records exactly one `telemetry.resolution(entry, outcome)`: the
outcome of its refusal, `CONTENT_MISMATCH` when the loader throws `ConflictException` with code
`CONTENT_MISMATCH`, else `RESOLVED`; then rethrows the same instance.

Test helpers: `FakeTenantPackBindingLookup` (`bind(organisationId, packId, from: LocalDate, to:
LocalDate? = null)`, resolution by window, `CopyOnWriteArrayList`); `CountingParameterStore
(delegate: RegulatoryParameterStore)` counting `findByRevision` calls in an `AtomicInteger
reads`. A "fresh process" is `RegulatoryPolicyService(bindings, packs, versions,
PolicySnapshotLoader(PolicySnapshotCache(), PackVersionContentCheck(PackVersionStoredParameters(
store), transitionLog), telemetry), telemetry)` built in the test from autowired beans.

- [ ] **Step 1: Write the failing tests.**
  `RegulatoryPolicyServiceIntegrationTests` (`XJ`; v1 approved from 2050-01-01, v2 from
  2050-07-01 on one pack, set up once per test with `PolicyTestSupport`):
  - `forPack resolves the version in force at each boundary` - 2049-12-31 throws
    `ConflictException` code `regulatory.pack_version_missing`; 2050-01-01 and 2050-06-30 give v1's
    id (`snapshot.packVersionId`); 2050-07-01 and 2099-12-31 give v2's.
  - `forPack ignores a version in preparation` - a v3 proposed and submitted from 2051-01-01
    (not approved): `forPack(code, 2051-01-01).packVersionId == v2.id`.
  - `forPack of an unknown pack is regulatory pack_not_found` - `ResourceNotFoundException`,
    code `regulatory.pack_not_found`, for `"XJ-R510J0-NONE"`.
  - `the snapshot reads the approved values` - `marketCurrency() == Currency.getInstance("TZS")`,
    `minLiquidityRatioPct() == BigDecimal("15")`, `versionNumber == 1` on 2050-01-01.
  - `a second resolution of a version is served from the cache` - a fresh-process service over a
    `CountingParameterStore`: two `forPack` calls on 2050-02-01 give `assertSame` snapshots and
    `reads.get() == 1`; a call on 2050-08-01 (v2) makes it 2.
  - `a fresh process verifies again, so a change is refused after a restart` - in one rolled-back
    block: service A loads v1 (cached); tamper v1 as in Task 3's `APPROVAL_DIGEST` case; A still
    returns the cached snapshot (the window the daily check closes); a new fresh-process service B
    throws `regulatory.pack_version_content_mismatch`, twice (never cached), and its cache
    `size() == 0`.
  - `the context's policy refuses every tenant until #512 binds them` - the autowired
    `RegulatoryPolicy` throws `regulatory.binding_missing` for `forTenant(uuidV7(), 2050-01-01)`.
  - `the context's policy resolves a pack` - the autowired `RegulatoryPolicy.forPack(code,
    2050-01-01).packVersionId == v1.id`.
  - `each resolution is counted once` - the context `MeterRegistry`'s
    `finaxis.regulatory.policy.resolutions{entry=pack,outcome=resolved}` grows by exactly 2 over
    two calls (read before and after).
  `RegulatoryPolicyBindingIntegrationTests` (`XL`; packs A and B, each with v1 from 2051-01-01; A
  also v2 from 2051-09-01; a fresh-process service over a `FakeTenantPackBindingLookup`;
  organisation ids from `uuidV7()`, no tenant rows needed):
  - `an organisation with no binding is regulatory binding_missing` (and the counter outcome).
  - `a date before the binding starts is binding_missing` - bound to A from 2051-03-01; ask
    2051-02-28.
  - `a pack change takes effect on its first day` - bound to A 2051-03-01..2051-06-30 and to B
    from 2051-07-01: 2051-06-30 -> A v1's id, 2051-07-01 -> B v1's id.
  - `under one binding the version follows the pack's boundary` - bound to A from 2051-03-01:
    2051-08-31 -> A v1, 2051-09-01 -> A v2.
  - `a binding with no version in force is pack_version_missing` - bound to B from 2050-12-01
    (B's v1 starts 2051-01-01): ask 2050-12-15.
  - `two tenants bound to one pack share one cached snapshot` - `assertSame`.
  - `a changed binding is visible on the next call with no eviction` - rebind (replace the fake's
    entries) between two calls on the same date; the second call returns the new pack's version.

- [ ] **Step 2: Run them to see them fail.**
  `./gradlew test --tests '*RegulatoryPolicyServiceIntegrationTests' --tests
  '*RegulatoryPolicyBindingIntegrationTests'`

- [ ] **Step 3: Implement.**

- [ ] **Step 4: Run them to see them pass.** Expected: PASS.

- [ ] **Step 5: Commit** `git commit -m "wip(regulatory): RegulatoryPolicy resolution and cache"`

---

### Task 5: The daily content check: sweep, job, properties

**Files:**
- Create: `regulatory/application/resolution/PackVersionContentSweep.kt`,
  `regulatory/config/RegulatoryContentCheckProperties.kt`,
  `regulatory/adapter/inbound/jobrunr/PackVersionContentCheckJob.kt`
- Modify: `src/main/resources/application.yaml` (under `finaxis:`, a new `regulatory:` block;
  `grep -n "^  regulatory:" src/main/resources/application.yaml` first: none exists today)
- Test: `src/test/kotlin/com/finaxis/platform/regulatory/application/resolution/
  PackVersionContentSweepIntegrationTests.kt` (market `XN`, 2052, `R510N`+n),
  `src/test/kotlin/com/finaxis/platform/regulatory/adapter/inbound/jobrunr/
  PackVersionContentCheckJobTests.kt` (pure)

**Interfaces (produce exactly):**

```kotlin
@ConfigurationProperties(prefix = "finaxis.regulatory.content-check")
data class RegulatoryContentCheckProperties(
    /** false: a run reads nothing and publishes nothing. */
    val enabled: Boolean = true,
)

data class ContentSweepResult(
    val checked: Int,
    val verified: Int,
    val mismatched: List<UUID>,
    val failed: Int,
    val failureClass: String?,
) { companion object { val DISABLED = ContentSweepResult(0, 0, emptyList(), 0, null) } }

@Component
class PackVersionContentSweep(
    private val versions: RegulatoryPackVersionStore,
    private val packs: RegulatoryPackStore,
    private val contentCheck: PackVersionContentCheck,
    private val cache: PolicySnapshotCache,
    private val telemetry: RegulatoryPolicyTelemetry,
    private val support: ContentSweepSupport,
) { fun run(): ContentSweepResult }

/** The sweep's switch and transaction, grouped to keep the constructor at six parameters. */
@Component
class ContentSweepSupport(
    val properties: RegulatoryContentCheckProperties,
    transactionManager: PlatformTransactionManager,
) { fun <T> inReadSnapshot(block: () -> T): T }  // read-only, REPEATABLE_READ TransactionTemplate

@Component
class PackVersionContentCheckJob(private val sweep: PackVersionContentSweep) {
    @Job(name = "Verify approved regulatory pack versions against their approval", retries = 0)
    @Recurring(id = "regulatory-content-check",
        cron = $$"""${finaxis.regulatory.content-check.schedule}""")
    fun run()
}
class PackVersionContentCheckFailedException(detail: String) : RuntimeException(detail)
```

`run()`: when `!enabled` return `DISABLED` and publish nothing. Otherwise page `listInForce(after,
200)` until a page is shorter than 200; per version, inside `inReadSnapshot`: `packs.findById(
version.packId)` (non-null by foreign key) and `contentCheck.check`; `Verified` ->
`contentCheck(SWEEP, VERIFIED, null)`; `Mismatch` -> `cache.evict(id)`,
`telemetry.mismatchDetected(id, reason, SWEEP)`; an exception (any `RuntimeException`) ->
`failed++`, the first one's `javaClass.name` kept, `contentCheck(SWEEP, ERROR, null)`, a `WARN`
log with the version id and the class name only. At the end `telemetry.sweepCompleted(
mismatched.size)`. The job: `val result = sweep.run(); if (result.failed > 0) throw
PackVersionContentCheckFailedException(checkNotNull(result.failureClass))`.

`application.yaml`, under `finaxis:` (two-space indent, comment lines at most 100 characters):

```yaml
  regulatory:
    # The daily content check of every approved and superseded regulatory pack version (#510,
    # ADR 0060 Q1): the digest recomputed from the stored parameters and compared, with the
    # revision, against the version and its APPROVE log row. On by default; it writes nothing but
    # meters and logs. docs/operations/regulatory-content-check.md.
    content-check:
      enabled: ${FINAXIS_REGULATORY_CONTENT_CHECK_ENABLED:true}
      schedule: ${FINAXIS_REGULATORY_CONTENT_CHECK_SCHEDULE:0 45 2 * * *}
```

- [ ] **Step 1: Write the failing tests.**
  `PackVersionContentSweepIntegrationTests` (`XN`; every case inside one rolled-back
  `TransactionTemplate` block, so the sweep's per-version templates join it and see the tamper;
  assertions narrowed to the test's own ids):
  - `the sweep verifies an untampered version and reports a tampered one by id` - approve v on
    pack P and w on pack Q (2052-01-01); tamper w (`APPROVAL_DIGEST` case); `run()`: `w.id in
    mismatched`, `v.id !in mismatched`, `checked >= 2`.
  - `the sweep evicts a tampered version's cached snapshot` - `policy.forPack(Q.code,
    2052-02-01)` (the context bean, so the context cache) before the tamper; after `run()`,
    `cache.get(w.id) == null` and `cache.get(v.id)` unchanged when it was cached.
  - `the sweep checks superseded versions too` - v1 2052-01-01, v2 2052-07-01 on pack R; tamper
    v1 (second `APPROVE` row); `v1.id in mismatched`.
  - `a disabled sweep reads nothing` - a sweep built by hand with
    `ContentSweepSupport(RegulatoryContentCheckProperties(enabled = false), manager)` returns
    `ContentSweepResult.DISABLED`.
  - `the defaults bind from application yaml` - the autowired
    `RegulatoryContentCheckProperties.enabled` is true and
    `environment.getProperty("finaxis.regulatory.content-check.schedule") == "0 45 2 * * *"`.
  `PackVersionContentCheckJobTests` (a hand-written fake sweep: `PackVersionContentSweep` is a
  class, so make the job depend on it through an `open` method or extract `fun interface
  ContentSweep { fun run(): ContentSweepResult }` implemented by `PackVersionContentSweep`; take
  the latter):
  - `a run with mismatches completes` - result with two mismatched ids, `failed = 0`: no throw.
  - `a run with a failed check fails with the class name only` -
    `assertFailsWith<PackVersionContentCheckFailedException>`, `message ==
    "java.lang.IllegalStateException"`, `cause == null`.
  - `the job is the daily regulatory-content-check` - reflection on `run`: `@Recurring.id ==
    "regulatory-content-check"`, `cron == "\${finaxis.regulatory.content-check.schedule}"`,
    `@Job.retries == 0`.

- [ ] **Step 2: Run them to see them fail.**
  `./gradlew test --tests '*PackVersionContentSweepIntegrationTests' --tests
  '*PackVersionContentCheckJobTests'`

- [ ] **Step 3: Implement** (job depends on `ContentSweep`).

- [ ] **Step 4: Run them to see them pass.** Expected: PASS.

- [ ] **Step 5: Commit** `git commit -m "wip(regulatory): daily pack version content check"`

---

### Task 6: The boundary rules and their planted violations

**Files:**
- Create (test): `src/test/kotlin/com/finaxis/platform/architecture/
  RegulatoryPolicyBoundaryRuleTests.kt`, `MarketCodeLiteralRule.kt`,
  `MarketCodeLiteralRuleTests.kt`;
  fixtures `architecture/fixtures/regulatorypolicy/RegulatoryInternalsReach.kt`,
  `architecture/fixtures/regulatorypolicy/SnapshotForgery.kt`,
  `architecture/fixtures/marketcode/PlantedMarketChecks.kt`

**Interfaces (produce exactly):**

```kotlin
// fixtures/regulatorypolicy/RegulatoryInternalsReach.kt
internal object RegulatoryInternalsReach {
    fun digest(): String = PackVersionDigest.of("XJ-R510J0-TIER3A", 1, LocalDate.of(2050, 1, 1),
        emptyList())
}
// fixtures/regulatorypolicy/SnapshotForgery.kt
internal object SnapshotForgery {
    fun forge(): PolicySnapshot = PolicySnapshot(uuidV7(), 1, LocalDate.of(2050, 1, 1), emptyMap())
}
// fixtures/marketcode/PlantedMarketChecks.kt
internal object PlantedMarketChecks {
    fun isTanzanian(countryCode: String): Boolean = countryCode == "TZ"
    fun isKenyanDepositTaker(packCode: String): Boolean = packCode == "KE-SASRA-DT"
}

// MarketCodeLiteralRule.kt (test source, internal object)
internal object MarketCodeLiteralRule {
    /** "<path>:<line> <literal>" for each finding in [source]. */
    fun violationsIn(path: String, source: String): List<String>
    /** Every finding in the .kt and .java files under [roots], skipping paths containing
     *  [excludedPathFragment] ("/com/finaxis/platform/regulatory/"). */
    fun violationsUnder(roots: List<File>, excludedPathFragment: String?): List<String>
}
```

`violationsIn`: `KotlinSourceText.stringLiterals(source)`; a literal is a finding when its text is
in `Locale.getISOCountries().toSet()` or matches `PACK_CODE`, and `KotlinSourceText.codeOnly(
source).substring(0, literal.start)` does not match `Regex("example\\s*=\\s*$")`; the line is
`KotlinSourceText.lineOf(source, literal.start)`. Paths are normalised with `replace('\\', '/')`.

- [ ] **Step 1: Write the tests** (they fail only if a rule is wrong; the fixtures make them bite).
  `RegulatoryPolicyBoundaryRuleTests` (production from `ProductionClasses.all`; fixtures from
  `ClassFileImporter().importPackages("com.finaxis.platform.architecture.fixtures
  .regulatorypolicy")`, the `CheckpointRuleOnceRuleTests` shape):
  - `other modules use only the regulatory policy interface and the permission port` -
    `rule().check(production)`.
  - `a class reaching into regulatory internals is refused` - `rule().evaluate(fixtures)
    .hasViolation()` and a detail containing `RegulatoryInternalsReach`.
  - `only PolicySnapshots constructs a policy snapshot` - production passes; on the fixtures it
    has a violation naming `SnapshotForgery`. The rule: `noClasses().that(not equivalentTo
    PolicySnapshots).should().callConstructorWhere(target owner is PolicySnapshot)`; exclude
    `PolicySnapshot` itself (Kotlin's synthetic default-argument constructor, if any).
  - `only the regulatory telemetry writes meters in regulatory` - `noClasses().that()
    .resideInAPackage("com.finaxis.platform.regulatory..").and(not equivalentTo
    RegulatoryPolicyTelemetry).should().dependOnClassesThat().resideInAPackage(
    "io.micrometer..")`, production.
  The dependency rule: `noClasses().that().resideOutsideOfPackage(
  "com.finaxis.platform.regulatory..").should().dependOnClassesThat(DescribedPredicate {
  it.packageName.startsWith("com.finaxis.platform.regulatory") && it.packageName !in setOf(
  "com.finaxis.platform.regulatory", "com.finaxis.platform.regulatory.application.policy") })`,
  `.because("modules read market rules only through regulatory::policy (ADR 0060 W3)")`.
  `MarketCodeLiteralRuleTests`:
  - `no production code outside regulatory names a market or pack code` -
    `violationsUnder(listOf(File("src/main/kotlin"), File("src/main/java")),
    "/com/finaxis/platform/regulatory/")` is empty (assertion message lists them).
  - `a planted country check is refused` - `violationsUnder(listOf(File("src/test/kotlin/com/
    finaxis/platform/architecture/fixtures/marketcode")), null)` has exactly two findings, one
    ending ` TZ` and one ending ` KE-SASRA-DT`, both naming `PlantedMarketChecks.kt`.
  - `an OpenAPI example is not a finding` - `violationsIn("Dto.kt", "@field:Schema(example =
    \"KE\")\nval c: String")` is empty.
  - `a comment or a currency is not a finding` - `violationsIn("A.kt", "// \"TZ\"\nval c =
    \"TZS\"")` is empty.
  - `the regulatory module itself is not scanned` - a finding-free result for
    `violationsUnder(listOf(File("src/main/kotlin")), "/com/finaxis/platform/regulatory/")` while
    `violationsUnder(listOf(File("src/main/kotlin/com/finaxis/platform/regulatory")), null)` may
    hold findings (assert nothing about it; it documents the exemption).

- [ ] **Step 2: Run them.**
  `./gradlew test --tests '*RegulatoryPolicyBoundaryRuleTests' --tests
  '*MarketCodeLiteralRuleTests' --tests '*ModulithArchitectureTest' --tests
  '*HexagonalArchitectureTest'`. Expected: PASS (fix production, never the fixture, if a
  production check fails). Then delete one planted line temporarily and see the planted test fail,
  restore it.

- [ ] **Step 3: Commit** `git commit -m "wip(regulatory): policy boundary and market code rules"`

---

### Task 7: Documentation, quality gate and the single commit

**Files:**
- Modify: `CLAUDE.md` (the module list line "regulatory (... no lifecycle or service yet)" -> the
  pack schema, the lifecycle and the policy port; the "Partly built" paragraph: add "#510 built
  the read path: `RegulatoryPolicy` (`regulatory::policy`, `forTenant` and `forPack`), immutable
  typed `PolicySnapshot`s with `packVersionId`, cached per version id in the process, the content
  check on first load and the daily `regulatory-content-check` job; the binding port's only
  implementation reports no binding until #512, so `forTenant` refuses
  `regulatory.binding_missing`; a consumer depends on `regulatory::policy` only and no code
  outside `regulatory` names a country or pack code (`RegulatoryPolicyBoundaryRuleTests`,
  `MarketCodeLiteralRuleTests`)", drop `RegulatoryPolicy` and the daily check from "still
  planned", and change "only detected (#510)" to "detected on first load and daily (#510)"),
  `docs/database/regulatory-erd.md` (new "## As built (#510)" after "As built (#509)": decisions
  A-Q one line each, the error table of decision D, the content-check order and reasons, the
  meters; and amend "The residual" and the version's "On load"/"On a schedule" bullets: exactly
  one `APPROVE` row is required, so re-pointing is always detected; the named residual is a
  version inserted whole with one consistent `APPROVE` row, pinned by
  `PackVersionContentCheckIntegrationTests`), `docs/adr/0060-regulatory-packs-and-market-policy.md`
  (status line: "#510 built W3: ... no migration"; leave decisions untouched),
  `docs/architecture/audit-logging.md` (one sentence: content-check findings and resolution
  refusals are telemetry, never `audit_event` rows),
  `docs/database/regulatory-erd.md` "Cross-links" row for #510 (built).
- Create: `docs/operations/regulatory-content-check.md` (what the job does and when; the property
  names and defaults; the meters and suggested alerts:
  `finaxis.regulatory.content_check.mismatched_versions > 0`, `last_run_epoch_seconds` older
  than 26 hours, any `checks{outcome=error}`, `resolutions{outcome=binding_missing}` rising after
  #512; what each reason means; the operator steps: read the version, its parameters at the stored
  revision and its transition log by version id (read-only SQL, `public.`-qualified), restore the
  approved pointer and digest **as the owner** from the `APPROVE` row's metadata if the change was
  an error, then restart every replica (each holds its own cache; the sweep evicts only on the
  instance that ran it); a version that cannot be restored is replaced by a new version through
  the lifecycle).

- [ ] **Step 1: Write the docs** (lines at most 100; no claim that a binding or route exists).
- [ ] **Step 2: Warnings check**: `./gradlew compileKotlin compileTestKotlin --rerun-tasks
  --no-build-cache --warning-mode all` - expected: no `w:` lines, no deprecation output.
- [ ] **Step 3: Quality gate**: `docker ps` answers, then `./gradlew qualityGate` - expected:
  `BUILD SUCCESSFUL`.
- [ ] **Step 4: Squash to one commit** over `89143ac`: `git reset --soft 89143ac && git commit`
  with message `feat(regulatory): RegulatoryPolicy port and typed policy snapshots (#510)`, a body
  listing decisions A-Q in one line each and O1-O6, then the two trailers.

---

## Open questions for the owner (with recommendations)

- **O1. A sweep mismatch evicts only on the instance that ran it.** Other replicas serve their
  cached snapshot until restart; a newly started instance refuses at once. Options: (a) as
  planned, the runbook says restart every replica; (b) a cache TTL (e.g. 24 h) so every replica
  re-verifies daily; (c) a broadcast eviction (RabbitMQ). **Recommend (a)** now: the change it
  detects needs an operator anyway, and (b) can be added by property later without design change.
- **O2. Detections are telemetry and a log line, not `audit_event` rows.** No actor acts, and an
  audit row per refused call would flood the log. **Recommend** as planned; #515's readiness gate
  can surface the count.
- **O3. Exactly one `APPROVE` row is required** (decision H), narrowing ADR 0060 Q1's residual to a
  version inserted whole. **Recommend** adopting it and amending the ERD's residual text (Task 7),
  which is a strengthening, not a change of design.
- **O4. The binding placeholder is a plain `@Component` that #512 deletes** (decision G), so the
  context's `forTenant` refuses every tenant until then. **Recommend** as planned (no consumer
  calls it before #512).
- **O5. The "no country or pack code" rule reads source, not bytecode** (decision N), flagging any
  ISO 3166 alpha-2 or pack-code-shaped literal outside `regulatory`, OpenAPI `example =` values
  exempt. **Recommend** as planned; a future legitimate literal (none is foreseen) goes in a
  commented allow-list in the test, which makes it a reviewed decision.
- **O6. The snapshot exposes no pack, market or licence code** (decision C). A consumer that needs
  to display the pack reads it from #513's tenant profile, not from the snapshot. **Recommend** as
  planned (D6).
